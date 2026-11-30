import hashlib
import json
import os
from pathlib import Path
import runpy
import stat
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

SCRIPT = Path(__file__).parents[1] / "scripts" / "r25-pull-candidate.py"
JAR = "auralink-backend-0.0.1-SNAPSHOT.jar"
REPORT = "r25-artifact-verification.json"
MANIFEST = "core-release-candidate.json"
IDENTITY = {
    "repository": "bailangguihun/auralink-core-api",
    "commit_sha": "1" * 40,
    "github_run_id": "46348781439",
    "github_run_attempt": "1",
}


def digest(data):
    return hashlib.sha256(data).hexdigest()


class CandidatePullTests(unittest.TestCase):
    def setUp(self):
        self.assertTrue(SCRIPT.is_file(), "missing the remote artifact pull implementation")
        self.module = runpy.run_path(str(SCRIPT))
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        self.incoming = root / "incoming"
        self.incoming.mkdir(mode=0o700)
        self.archive = root / "candidate.zip"

    def build_archive(self, change=None):
        jar, report = b"candidate jar", b'{"verification":"candidate"}'
        manifest = {
            **IDENTITY, "schema": "AURALINK_CORE_RELEASE_CANDIDATE_V1",
            "ref": "refs/heads/release", "production_approved": False,
            "artifact": {"name": JAR, "bytes": len(jar), "sha256": digest(jar)},
            "verification": {"name": REPORT, "sha256": digest(report)},
        }
        with zipfile.ZipFile(self.archive, "w") as archive:
            if change == "symlink":
                link = zipfile.ZipInfo(JAR)
                link.create_system = 3
                link.external_attr = (stat.S_IFLNK | 0o600) << 16
                archive.writestr(link, jar)
            else:
                archive.writestr(JAR, jar if change != "jar" else b"different")
            archive.writestr(REPORT, report)
            archive.writestr(MANIFEST, json.dumps(manifest))
            archive.writestr("surefire-reports/TEST-sample.xml", "<test/>")
        return digest(self.archive.read_bytes())

    def preserve_partial(self):
        path = self.incoming / JAR
        path.write_bytes(b"partial")
        path.chmod(0o600)
        return path

    def install(self, archive_sha, identity=IDENTITY):
        self.module["install_candidate"](self.archive, archive_sha, self.incoming, identity)

    def test_installs_only_the_three_verified_files_with_private_modes(self):
        partial = self.preserve_partial()
        self.install(self.build_archive())
        self.assertEqual({p.name for p in self.incoming.iterdir()}, {JAR, REPORT, MANIFEST})
        self.assertEqual(partial.read_bytes(), b"candidate jar")
        self.assertTrue(all(stat.S_IMODE(p.stat().st_mode) == 0o600 for p in self.incoming.iterdir()))

    def test_wrong_archive_digest_keeps_the_existing_partial_candidate(self):
        partial = self.preserve_partial()
        self.build_archive()
        with self.assertRaisesRegex(ValueError, "archive_digest"):
            self.install("0" * 64)
        self.assertEqual(partial.read_bytes(), b"partial")
        self.assertFalse((self.incoming / MANIFEST).exists())

    def test_manifest_cannot_reassign_a_candidate_to_another_attempt(self):
        with self.assertRaisesRegex(ValueError, "candidate_identity"):
            self.install(self.build_archive(), {**IDENTITY, "github_run_attempt": "2"})
        self.assertEqual(list(self.incoming.iterdir()), [])

    def test_unverified_jar_does_not_replace_any_incoming_files(self):
        partial = self.preserve_partial()
        with self.assertRaisesRegex(ValueError, "candidate_file_digest"):
            self.install(self.build_archive(change="jar"))
        self.assertEqual(partial.read_bytes(), b"partial")

    def test_zip_symlink_is_rejected_before_installing_files(self):
        with self.assertRaisesRegex(ValueError, "archive_member_type"):
            self.install(self.build_archive(change="symlink"))
        self.assertEqual(list(self.incoming.iterdir()), [])

    def test_existing_incoming_symlink_is_refused(self):
        target = self.incoming.parent / "external-jar"
        target.write_bytes(b"preserve me")
        (self.incoming / JAR).symlink_to(target)
        with self.assertRaisesRegex(ValueError, "incoming_file_identity"):
            self.install(self.build_archive())
        self.assertEqual(target.read_bytes(), b"preserve me")

    def test_signed_link_must_use_https_and_github_artifact_storage(self):
        allow = self.module["artifact_url"]
        valid = "https://productionresultssa10.blob.core.windows.net/artifact?secret=value"
        self.assertEqual(allow(valid), valid)
        for value in ("http://productionresultssa10.blob.core.windows.net/x",
                      "https://blob.core.windows.net.example/x",
                      "https://user@productionresultssa10.blob.core.windows.net/x"):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "artifact_url"):
                allow(value)


    def test_sender_fetches_a_fresh_link_after_a_failed_transfer(self):
        send = self.module["send"]
        fresh_links = [
            "https://productionresultssa10.blob.core.windows.net/archive?sig=first",
            "https://productionresultssa10.blob.core.windows.net/archive?sig=second",
        ]
        payloads = []

        def ssh(command, *, input, **kwargs):
            payloads.append(json.loads(input))
            self.assertNotIn("GITHUB_TOKEN", os.environ)
            self.assertNotIn("sig=", " ".join(command))
            self.assertNotIn("test-token", " ".join(command))
            failed = len(payloads) == 1
            receipt = "" if failed else "R25 status CANDIDATE_HTTPS_PULL_VERIFIED\n"
            return subprocess.CompletedProcess(command, int(failed), stdout=receipt)

        env = {"GITHUB_REPOSITORY": IDENTITY["repository"], "GITHUB_SHA": IDENTITY["commit_sha"],
               "GITHUB_RUN_ID": IDENTITY["github_run_id"], "GITHUB_RUN_ATTEMPT": IDENTITY["github_run_attempt"],
               "GITHUB_TOKEN": "test-token"}
        with patch.dict(os.environ, env), patch.object(subprocess, "run", side_effect=ssh),              patch("time.sleep"), patch.dict(send.__globals__, {"download_url": lambda *args: fresh_links[len(payloads)]}):
            send("1234", "a" * 64, ["ssh", "root@server"])
        self.assertEqual([p["url"] for p in payloads], fresh_links)
        self.assertEqual([{k: p[k] for k in IDENTITY} for p in payloads], [IDENTITY, IDENTITY])
