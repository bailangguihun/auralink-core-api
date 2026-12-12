"""Execute assistant admission and catalog tests in a private PostgreSQL 16 instance."""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import secrets
import shutil
import signal
import socket
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
# Minimum counts include parameterized invocations.
SUITES = {
    'com.auralink.assistant.AssistantExecutionStorePostgresTest': 35,
    'com.auralink.assistant.AssistantPaginationPostgresTest': 6,
    'com.auralink.assistant.AssistantStorePostgresTest': 13,
    'com.auralink.assistant.AssistantStorageControlsPostgresTest': 9,
    'com.auralink.assistant.AssistantAttachmentPostgresTest': 8,
    'com.auralink.catalogread.AssistantArtworkReadPostgresTest': 14,
    'com.auralink.catalogread.GalleryDailyOrderPostgresTest': 7,
    'com.auralink.catalogread.GalleryKeywordPostgresTest': 36,
    'com.auralink.catalogread.CreationCatalogInputPostgresTest': 3,
}
REQUIRED = {
    'com.auralink.assistant.AssistantExecutionStorePostgresTest':
        'closingMissingChatPreventsLateAdmissionAndPreservesAcceptedResult',
    'com.auralink.assistant.AssistantPaginationPostgresTest':
        'requestResolutionIsReadOnlyOwnerBoundAndNeverReleasesExpiredOrDeletedKeys',
}


def verify_reports(directory, suffix):
    """A zero Maven exit can mean all conditional tests were skipped."""
    passed = {}
    for name, minimum in SUITES.items():
        report = directory / f'TEST-{name}-{suffix}.xml'
        if not report.is_file():
            raise ValueError(f'Missing current Surefire report for {name}')
        suite = ET.parse(report).getroot()
        cases = suite.findall('testcase')
        identity = f'{name}({suffix})'
        if (suite.tag != 'testsuite' or suite.get('name') != identity
                or len(cases) < minimum or suite.get('tests') != str(len(cases))):
            raise ValueError(f'Stale or incomplete Surefire report for {name} (minimum {minimum})')
        rejected = {'skipped', 'failure', 'error', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError'}
        for case in cases:
            if (case.get('classname') != identity or not case.get('name')
                    or any(child.tag in rejected for child in case)):
                raise ValueError(f'Unverified PostgreSQL case: {name}.{case.get("name")}')
        if any(suite.get(tag) != '0' for tag in ('errors', 'failures', 'skipped')):
            raise ValueError(f'Nonzero or missing Surefire counters for {name}')
        passed[name] = [case.get('name') for case in cases]
        if len(set(passed[name])) != len(cases):
            raise ValueError(f'Duplicate PostgreSQL cases for {name}')
        if name in REQUIRED and REQUIRED[name] not in passed[name]:
            raise ValueError(f'Missing recovery test: {name}.{REQUIRED[name]}')
    return passed


def stop_and_remove(pg, work):
    data = work / 'data'
    pid = data / 'postmaster.pid'
    error = None
    for _ in range(2):
        if not pid.exists():
            break
        try:
            pg('pg_ctl', '-D', data, '-m', 'fast', '-w', '-t', '30', 'stop')
        except (OSError, subprocess.SubprocessError) as exc:
            error = exc
    if pid.exists():
        raise RuntimeError(f'PostgreSQL shutdown unconfirmed. Private cluster retained in {work}') from error
    shutil.rmtree(work)


@contextmanager
def database(pg_bin, pg_lib):
    # Use a new cluster and random password. Never reuse a local service or JDBC configuration.
    # Automatic cleanup would delete live data if pg_ctl could not stop the cluster.
    work = Path(tempfile.mkdtemp(prefix='assistant-pg-'))
    data = work / 'data'
    env = dict(HOME=str(work), PATH='/usr/bin:/bin', LANG='C.UTF-8', PGHOST='127.0.0.1')

    def pg(tool, *args):
        subprocess.run([pg_bin / tool, *args], check=True, cwd=work, env=env, timeout=60)

    try:
        user = 'assistant_fixture'
        db = 'assistant_foundation_test'
        secret = secrets.token_hex(24)
        password = work / 'init-password'
        password.write_text(secret + '\n')
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = sock.getsockname()[1]
        env.update(PGPORT=str(port), PGUSER=user)
        if pg_lib:
            env['LD_LIBRARY_PATH'] = str(pg_lib)

        pg('initdb', '-D', data, '-U', user, '--locale=C', '--encoding=UTF8', '--auth=scram-sha-256',
           '--pwfile', password)
        password.unlink()
        if (data / 'PG_VERSION').read_text().strip() != '16':
            raise RuntimeError('PostgreSQL 16 required')
        pg('pg_ctl', '-D', data, '-w', '-t', '30', '-l', work / 'postgres.log', '-o',
           f"-h 127.0.0.1 -p {port} -c unix_socket_directories='' -c jit=off", 'start')
        env['PGPASSWORD'] = secret
        pg('createdb', '-w', db)
        yield dict(ASSISTANT_TEST_JDBC_URL=f'jdbc:postgresql://127.0.0.1:{port}/{db}',
                   ASSISTANT_TEST_JDBC_USER=user, ASSISTANT_TEST_JDBC_PASSWORD=secret)
    finally:
        env.pop('PGPASSWORD', None)
        stop_and_remove(pg, work)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--pg-bin', type=Path, default=Path('/usr/lib/postgresql/16/bin'))
    parser.add_argument('--pg-lib', type=Path)
    parser.add_argument('--fixture', type=Path, required=True, help='New directory for RESULT.json')
    args = parser.parse_args()
    args.fixture.mkdir(mode=0o700)
    # Ordinary builds and previous runs may have populated target/surefire-reports.
    suffix = 'assistant-' + secrets.token_hex(8)
    result = {'status': 'FAIL', 'requested': list(SUITES), 'reportSuffix': suffix}
    try:
        with database(args.pg_bin.resolve(), args.pg_lib.resolve() if args.pg_lib else None) as jdbc:
            env = {key: os.environ[key] for key in ('PATH', 'JAVA_HOME', 'LANG', 'HOME') if key in os.environ}
            env.update(jdbc)
            run = subprocess.run(['mvn', '-B', '-ntp', '-o', '-Dtest=' + ','.join(SUITES),
                                  '-Dsurefire.reportNameSuffix=' + suffix, 'test'],
                                 env=env, cwd=ROOT, timeout=360)
            result['mavenExit'] = run.returncode
            cases = verify_reports(ROOT / 'target/surefire-reports', suffix)
            run.check_returncode()
        result.update(status='PASS', passed=sum(map(len, cases.values())), skipped=0, cases=cases)
    finally:
        (args.fixture / 'RESULT.json').write_text(json.dumps(result, indent=2) + '\n')
    print(f"PostgreSQL 16: {result['passed']} passed, 0 skipped. See {args.fixture / 'RESULT.json'}")


if __name__ == '__main__':
    def terminate(signum, frame):
        raise SystemExit(128 + signum)

    signal.signal(signal.SIGTERM, terminate)
    main()
