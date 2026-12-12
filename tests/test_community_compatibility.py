"""Offline tests of the candidate/receiver boundary using a disposable Git repository."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'scripts'))
import check_community_compatibility as check


class CommunityCompatibilityTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.repo = self.root / 'receiver'
        self.repo.mkdir()
        self.git('init', '-q')
        (self.repo/'r25').mkdir()
        (self.repo/'r25/r25_storage.py').write_text('value = 42')
        self.validator = self.repo / 'r25/community_bundle.py'
        self.validator.write_text(
            'import os\n'
            'if "UNRELATED_TEST_SENTINEL" in os.environ: raise ValueError("environment leak")\n'
            'from r25_storage import value\n'
            'def verify_archive(raw, manifest, expected):\n'
            '    if value != 42 or raw != b"zip" or manifest != b"json" or expected["commit"] != "a"*40:\n'
            '        raise ValueError("candidate mismatch")\n')
        self.git('add', 'r25')
        self.git('-c', 'user.name=fixture', '-c', 'user.email=test@example.invalid', 'commit', '-qm', 'fixture')
        self.commit = self.git('rev-parse', 'HEAD')
        (self.root/'community.zip').write_bytes(b'zip')
        (self.root/'manifest.json').write_bytes(b'json')
        self.expected = {'commit': 'a'*40, 'run_id': '1', 'run_attempt': '1'}

    def git(self, *args):
        return subprocess.check_output(['git', '-C', self.repo, *args], text=True).strip()

    def test_pinned_receiver_ignores_dirty_checkout_and_checks_actual_candidate(self):
        self.validator.write_text('raise AssertionError("wrong revision")')
        check.verify_receiver(self.repo, self.commit, self.root, self.expected)
        for name in ('community.zip', 'manifest.json'):
            path = self.root / name
            prior = path.read_bytes()
            path.write_bytes(b'changed')
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'candidate mismatch'):
                check.verify_receiver(self.repo, self.commit, self.root, self.expected)
            path.write_bytes(prior)
        with self.assertRaisesRegex(ValueError, 'candidate mismatch'):
            check.verify_receiver(self.repo, self.commit, self.root, {**self.expected, 'commit': 'b'*40})

    @patch.dict(os.environ, UNRELATED_TEST_SENTINEL='test-only')
    def test_receiver_does_not_inherit_caller_configuration(self):
        check.verify_receiver(self.repo, self.commit, self.root, self.expected)

    def test_no_fallback_to_unpinned_receiver(self):
        for value in ('HEAD', self.commit[:8], '0'*40, self.git('rev-parse', 'HEAD^{tree}')):
            with self.subTest(value=value), self.assertRaises(ValueError):
                check.verify_receiver(self.repo, value, self.root, self.expected)

    def test_rehearsal_uses_disposable_production_install_and_propagates_rejection(self):
        # A dependency-free package exercises the actual offline npm and ZIP path.
        service = self.repo / 'community-service'
        for name in check.packager.FILES:
            path = service / name
            path.parent.mkdir(exist_ok=True, parents=True)
            path.write_text('export {};')
        (service/'package.json').write_text('{"name":"fixture","version":"1.0.0","dependencies":{}}')
        (service/'package-lock.json').write_text('{"lockfileVersion":3,"packages":{"":{"dependencies":{}}}}')
        local = service/'node_modules/development'
        local.parent.mkdir()
        local.write_text('untouched')
        self.validator.write_text(
            'import json, hashlib\n'
            'def verify_archive(raw, manifest, expected):\n'
            '    data = json.loads(manifest)\n'
            '    if not all(data[k] == v for k, v in expected.items()): raise ValueError("version")\n'
            '    if data["archive_sha256"] != hashlib.sha256(raw).hexdigest(): raise ValueError("zip")\n')
        self.git('-c', 'user.name=fixture', '-c', 'user.email=test@example.invalid', 'commit', '-qam', 'receiver')
        current = self.git('rev-parse', 'HEAD')
        with patch.object(check, 'ROOT', self.repo):
            result = check.rehearse(self.repo, current)
            self.assertEqual(result['deploy_commit'], current)
            self.assertEqual(result['modules'], ['src/main.mjs'])
            self.assertFalse(result['deployed'])
            with self.assertRaisesRegex(ValueError, 'candidate mismatch'):
                check.rehearse(self.repo, self.commit)
        self.assertEqual(local.read_text(), 'untouched')
        self.assertFalse((service/'community.zip').exists())
