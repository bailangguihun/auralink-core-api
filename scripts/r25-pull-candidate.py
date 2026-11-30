#!/usr/bin/env python3
"""Deliver the verified Core Actions artifact to an R25 incoming directory."""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import stat
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urljoin, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
import zipfile


JAR = "auralink-backend-0.0.1-SNAPSHOT.jar"
REPORT = "r25-artifact-verification.json"
MANIFEST = "core-release-candidate.json"
FILES = (JAR, REPORT, MANIFEST)
IDENTITY_FIELDS = ("repository", "commit_sha", "github_run_id", "github_run_attempt")
INCOMING = Path("/root/autodl-tmp/auralink-core-deploy/incoming")
REMOTE_PYTHON = "/root/miniconda3/bin/python3"
ARCHIVE_LIMIT = 512 * 1024 * 1024
METADATA_LIMIT = 1024 * 1024
PULL_SECONDS = 245
STORAGE_SUFFIXES = (".blob.core.windows.net", ".actions.githubusercontent.com", ".githubusercontent.com")


def require(condition, code):
    if not condition:
        raise ValueError(code)


def sha256(path):
    result = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            result.update(block)
    return result.hexdigest()


def artifact_url(value):
    target = urlsplit(value)
    require(target.scheme == "https" and target.hostname and not target.username
            and not target.password and target.port in (None, 443) and not target.fragment
            and target.hostname.endswith(STORAGE_SUFFIXES), "artifact_url")
    return value


def incoming_folder(identity):
    repo, commit, run, attempt = (identity[name] for name in IDENTITY_FIELDS)
    require(re.fullmatch(r"[A-Za-z0-9-]+/[A-Za-z0-9_.-]+", repo), "repository_binding")
    require(re.fullmatch(r"[a-f0-9]{40}", commit), "commit_identity")
    require(all(re.fullmatch(r"[1-9][0-9]{0,19}", value) for value in (run, attempt)),
            "run_identity")
    return INCOMING / f"{commit}-{run}-{attempt}"


def private_directory(path):
    facts = path.lstat()
    require(path.resolve() == path and stat.S_ISDIR(facts.st_mode)
            and facts.st_uid == os.geteuid() and facts.st_gid == os.getegid()
            and stat.S_IMODE(facts.st_mode) == 0o700, "incoming_directory_identity")


def validate_incoming_files(incoming):
    for name in FILES:
        with contextlib.suppress(FileNotFoundError):
            facts = (incoming / name).lstat()
            require(stat.S_ISREG(facts.st_mode) and facts.st_nlink == 1
                    and facts.st_uid == os.geteuid() and facts.st_gid == os.getegid()
                    and stat.S_IMODE(facts.st_mode) == 0o600, "incoming_file_identity")


def extract_verified_files(archive, archive_sha256, destination, identity):
    require(re.fullmatch(r"[a-f0-9]{64}", archive_sha256) and
            sha256(archive) == archive_sha256, "archive_digest")
    with zipfile.ZipFile(archive) as bundle:
        for name in FILES:
            members = [item for item in bundle.infolist() if item.filename == name]
            require(len(members) == 1, "archive_member_count")
            member = members[0]
            mode_type = stat.S_IFMT(member.external_attr >> 16)
            require(not member.is_dir() and mode_type in (0, stat.S_IFREG), "archive_member_type")
            limit = ARCHIVE_LIMIT if name == JAR else METADATA_LIMIT
            require(0 < member.file_size <= limit, "archive_member_size")
            target = destination / name
            with bundle.open(member) as source, target.open("xb") as output:
                target.chmod(0o600)
                shutil.copyfileobj(source, output, length=1024 * 1024)
                output.flush()
                os.fsync(output.fileno())

    manifest = json.loads((destination / MANIFEST).read_bytes())
    require(isinstance(manifest, dict) and
            manifest.get("schema") == "AURALINK_CORE_RELEASE_CANDIDATE_V1" and
            manifest.get("ref") == "refs/heads/release" and
            manifest.get("production_approved") is False and
            all(manifest.get(name) == identity[name] for name in IDENTITY_FIELDS),
            "candidate_identity")
    jar, report = destination / JAR, destination / REPORT
    artifact = manifest.get("artifact", {})
    verification = manifest.get("verification", {})
    require(isinstance(artifact, dict) and isinstance(verification, dict)
            and artifact.get("name") == JAR and artifact.get("bytes") == jar.stat().st_size
            and artifact.get("sha256") == sha256(jar) and verification.get("name") == REPORT
            and verification.get("sha256") == sha256(report), "candidate_file_digest")


def install_candidate(archive, archive_sha256, incoming, identity):
    private_directory(incoming)
    lock = os.open(incoming, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        validate_incoming_files(incoming)
        with tempfile.TemporaryDirectory(prefix=".r25-verified-", dir=incoming.parent) as temp:
            verified = Path(temp)
            extract_verified_files(archive, archive_sha256, verified, identity)
            for name in FILES:
                os.replace(verified / name, incoming / name)
            os.fsync(lock)
    finally:
        os.close(lock)


def receive():
    os.umask(0o077)
    payload = json.loads(sys.stdin.read(16384))
    url = artifact_url(payload["url"])
    incoming = incoming_folder(payload)
    private_directory(incoming)
    with tempfile.TemporaryDirectory(prefix=".r25-artifact-", dir=incoming.parent) as temp:
        archive = Path(temp) / "candidate.zip"
        # The short-lived URL travels over SSH stdin and is absent from curl's argv.
        config = f"url = {json.dumps(url)}\n"
        result = subprocess.run([
            "curl", "--disable", "--config", "-", "--noproxy", "*", "--proto", "=https", "--silent", "--fail",
            "--connect-timeout", "10", "--max-time", str(PULL_SECONDS),
            "--max-filesize", str(ARCHIVE_LIMIT), "--output", str(archive),
            "--write-out", "%{http_code}",
        ], input=config, capture_output=True, text=True, timeout=PULL_SECONDS + 5)
        require(result.returncode == 0 and result.stdout == "200", "archive_download")
        install_candidate(archive, payload["sha256"], incoming, payload)
    print("R25 status CANDIDATE_HTTPS_PULL_VERIFIED", flush=True)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def download_url(repository, artifact_id, token):
    api = f"https://api.github.com/repos/{repository}/actions/artifacts/{artifact_id}/zip"
    opener = build_opener(NoRedirect())
    headers = {"Authorization": f"Bearer {token}", "Accept": "application/vnd.github+json",
               "X-GitHub-Api-Version": "2022-11-28"}
    for _ in range(3):
        try:
            with opener.open(Request(api, headers=headers), timeout=12):
                raise ValueError("artifact_api_redirect")
        except HTTPError as error:
            with error:
                status = error.code
                location = urljoin(api, error.headers.get("Location", ""))
            target = urlsplit(location)
            # A renamed repository can return a canonical API path. The token
            # is only sent to GitHub's HTTPS API, never to artifact storage.
            if (status in (301, 302, 307, 308) and target.netloc == "api.github.com"
                    and target.scheme == "https"
                    and target.path.endswith(f"/actions/artifacts/{artifact_id}/zip")):
                api = location
                continue
            require(status == 302, "artifact_api_redirect")
            return artifact_url(location)
    raise ValueError("artifact_api_redirect")


def send(artifact_id, digest, ssh):
    identity = {name: os.environ[env] for name, env in zip(
        IDENTITY_FIELDS, ("GITHUB_REPOSITORY", "GITHUB_SHA", "GITHUB_RUN_ID", "GITHUB_RUN_ATTEMPT"))}
    incoming_folder(identity)
    digest = digest.removeprefix("sha256:")
    require(re.fullmatch(r"[1-9][0-9]{0,19}", artifact_id), "artifact_id")
    require(re.fullmatch(r"[a-f0-9]{64}", digest), "archive_digest")
    require(ssh and ssh[0] == "ssh", "ssh_command")
    token = os.environ.pop("GITHUB_TOKEN")
    source = Path(__file__).read_text()
    command = f"{REMOTE_PYTHON} -B -c {shlex.quote(source)} receive"
    for attempt in range(2):
        try:
            payload = {**identity, "sha256": digest,
                       "url": download_url(identity["repository"], artifact_id, token)}
            result = subprocess.run([*ssh, command], input=json.dumps(payload), text=True,
                                    capture_output=True, timeout=PULL_SECONDS + 25)
            receipt = "R25 status CANDIDATE_HTTPS_PULL_VERIFIED"
            if result.returncode == 0 and receipt in result.stdout.splitlines():
                print(receipt, flush=True)
                return
        except (ValueError, URLError, subprocess.TimeoutExpired):
            pass
        if attempt == 0:
            print("R25 status CANDIDATE_HTTPS_PULL_RETRY", flush=True)
            time.sleep(3)
    raise ValueError("https_pull_unverified")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    modes.add_parser("receive")
    sender = modes.add_parser("send")
    sender.add_argument("artifact_id")
    sender.add_argument("digest")
    sender.add_argument("ssh", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    try:
        if args.mode == "receive":
            receive()
        else:
            send(args.artifact_id, args.digest, args.ssh)
    except (OSError, ValueError, KeyError, TypeError, zipfile.BadZipFile, subprocess.TimeoutExpired) as error:
        reason = str(error) if re.fullmatch("[a-z_]+", str(error)) else type(error).__name__
        print(f"R25 status CANDIDATE_HTTPS_PULL_FAILED reason={reason}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
