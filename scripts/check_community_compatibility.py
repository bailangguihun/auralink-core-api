"""Offline rehearsal using the local Core candidate and a trusted Deploy commit.

Only diagnostic JSON leaves the temporary directory. The run identity is synthetic.
"""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('packager', ROOT/'scripts/community-release-bundle.py')
packager = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(packager)


def git(repo, *args):
    env = dict(PATH=os.environ['PATH'], LANG='C.UTF-8', GIT_NO_LAZY_FETCH='1',
               GIT_ALLOW_PROTOCOL='', GIT_OPTIONAL_LOCKS='0', GIT_TERMINAL_PROMPT='0')
    run = subprocess.run(['git', '--no-replace-objects', '-C', repo, *args], capture_output=True,
                         env=env, timeout=20)
    if run.returncode:
        raise ValueError(f'Unavailable local Git object in {repo}: {args[-1]}')
    return run.stdout


def verify_receiver(repo, commit, candidate, expected):
    """Read both validator sources from the same Git object, never from a dirty checkout."""
    if not re.fullmatch('[0-9a-f]{40}', commit) or git(repo, 'cat-file', '-t', commit).strip() != b'commit':
        raise ValueError('A full, locally available Deploy commit is required')
    with TemporaryDirectory() as folder:
        for name in ('community_bundle.py', 'r25_storage.py'):
            (Path(folder)/name).write_bytes(git(repo, 'cat-file', 'blob', f'{commit}:r25/{name}'))
        # Keep the receiver and similarly named packager modules in different interpreters.
        run = subprocess.run([sys.executable, '-I', '-B', '-S', '-c', """
import json, sys
from pathlib import Path
sys.path.insert(0, sys.argv[1])
from community_bundle import verify_archive
bundle = Path(sys.argv[2])
verify_archive((bundle/'community.zip').read_bytes(), (bundle/'manifest.json').read_bytes(),
               json.loads(sys.argv[3]))
""", folder, candidate.resolve(), json.dumps(expected)], cwd=folder, env={'LANG': 'C.UTF-8'},
                             capture_output=True, text=True, timeout=60)
        if run.returncode:
            raise ValueError('Deploy rejected the candidate: ' + run.stderr.strip())


def rehearse(deploy, commit):
    source = ROOT / 'community-service'
    head = git(ROOT, 'rev-parse', 'HEAD').decode().strip()
    changed = git(ROOT, 'status', '--porcelain', '--', 'community-service', 'scripts/community-release-bundle.py',
                  'scripts/community-module-graph.mjs')
    expected = dict(commit=head, run_id='1', run_attempt='1')
    provenance = dict(repository='bailangguihun/auralink-core-api', ref='refs/heads/release', **expected)
    env = {k: os.environ[k] for k in ('PATH', 'HOME', 'LANG', 'NPM_CONFIG_CACHE') if k in os.environ}
    env['NPM_CONFIG_USERCONFIG'] = os.devnull
    node = subprocess.check_output(['node', '--version'], text=True, env=env).strip()
    with TemporaryDirectory(prefix='community-contract-') as folder:
        work = Path(folder)
        for name in ('package.json', 'package-lock.json'):
            shutil.copyfile(source/name, work/name, follow_symlinks=False)
            if (work/name).is_symlink():
                raise ValueError('Unexpected link in Community package metadata')
        for name in ('src', 'db'):
            if (source/name).is_symlink():
                raise ValueError(f'Unexpected link: {name}')
            shutil.copytree(source/name, work/name, symlinks=True)
        # The ordinary CI install warms npm's cache. Do not remove local development dependencies.
        subprocess.run(['npm', 'ci', '--offline', '--omit=dev', '--ignore-scripts', '--no-fund', '--no-audit'],
                       cwd=work, env=env, check=True, stdout=sys.stderr, timeout=120)
        raw, manifest = packager.materialize(work, provenance, node)
        (work/'community.zip').write_bytes(raw)
        (work/'manifest.json').write_bytes(manifest)
        verify_receiver(deploy, commit, work, expected)
        modules = packager.verify_module_graph((work/'community.zip').read_bytes())
        inventory = json.loads(manifest)
        return dict(status='PASS', mode='offline-rehearsal', deployed=False, synthetic_run=True,
                    core_head=head, candidate_paths_modified=bool(changed), deploy_commit=commit,
                    node=node, archive_sha256=hashlib.sha256(raw).hexdigest(),
                    files=[item['path'] for item in inventory['files'] if not item['path'].startswith('node_modules/')],
                    modules=modules)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--deploy', type=Path, required=True, help='Local, trusted Deploy repository')
    parser.add_argument('--deploy-commit', required=True, help='Exact receiver commit, 40 hex characters')
    args = parser.parse_args()
    try:
        print(json.dumps(rehearse(args.deploy, args.deploy_commit), indent=2))
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        parser.exit(1, f'Community compatibility check failed: {error}\n')
