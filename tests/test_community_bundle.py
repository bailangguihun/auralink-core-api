import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
import zipfile
import io

spec = importlib.util.spec_from_file_location('community_bundle', Path(__file__).resolve().parents[1] / 'scripts/community-release-bundle.py')
bundle = importlib.util.module_from_spec(spec); spec.loader.exec_module(bundle)


class CommunityBundleTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        for name in bundle.FILES:
            path = self.root/name; path.parent.mkdir(parents=True, exist_ok=True); path.write_text('fixture')
        (self.root/'package.json').write_text(json.dumps({'dependencies': {'fixture': '1.0.0'}}))
        (self.root/'package-lock.json').write_text(json.dumps({'lockfileVersion':3,'packages':{
            '': {'dependencies': {'fixture': '1.0.0'}}, 'node_modules/fixture': {
                'version':'1.0.0','integrity':'sha512-fixture','resolved':'https://registry.npmjs.org/fixture/-/fixture-1.0.0.tgz'}}}))
        path = self.root/'node_modules/fixture'; path.mkdir(parents=True)
        (path/'package.json').write_text('{"version":"1.0.0"}')
        self.provenance = dict(repository='bailangguihun/auralink-core-api',ref='refs/heads/release',commit='a'*40,run_id='1',run_attempt='1')

    def build(self):
        return bundle.materialize(self.root,self.provenance,'v22.13.0')

    def test_reproducible_full_inventory_and_mutation(self):
        a,m = self.build(); self.assertEqual((a,m),self.build())
        manifest=json.loads(m); z=zipfile.ZipFile(io.BytesIO(a))
        self.assertEqual(z.namelist(),[p['path'] for p in manifest['files']])
        (self.root/'src/main.mjs').write_text('changed'); self.assertNotEqual(self.build(),(a,m))

    def test_unlisted_transitive_import_fails_even_when_present_in_checkout(self):
        for name in bundle.REFERENCE_FILES:
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('fixture')
        (self.root/'src/main.mjs').write_text("import './v2/gateway.mjs'")
        (self.root/'src/v2/gateway.mjs').write_text("export * from './rooms.mjs'")
        (self.root/'src/v2/rooms.mjs').write_text("import /* split out */ './rtc.mjs'")
        (self.root/'src/v2/rtc.mjs').write_text("export const rtc = true")
        with self.assertRaisesRegex(ValueError, 'src/v2/rooms.mjs.*src/v2/rtc.mjs'):
            self.build()

    def test_graph_uses_only_reachable_archive_modules_without_executing_them(self):
        (self.root/'src/main.mjs').write_text("""
            import './server.mjs';
            import 'node:crypto';
            import 'fixture';
            // import './missing.mjs';
            const message = "export {x} from './missing.mjs'";
            throw Error('do not start the service');
        """)
        (self.root/'src/server.mjs').write_text("export * from './store.mjs'")
        (self.root/'src/store.mjs').write_text("import './main.mjs'")
        (self.root/'src/errors.mjs').write_text("import './unreachable.mjs'")
        raw, _ = self.build()
        (self.root/'src/main.mjs').unlink()
        self.assertEqual(bundle.verify_module_graph(raw),
                         ['src/main.mjs', 'src/server.mjs', 'src/store.mjs'])

    def test_relative_import_and_reexport_cannot_escape_source_tree(self):
        for target in ('../outside.mjs', '../../src/store.mjs', './%2e%2e/outside.mjs',
                       './\t../\t../src/server.mjs', 'file:///tmp/other.mjs', '/src/store.mjs'):
            with self.subTest(target=target):
                (self.root/'src/main.mjs').write_text(f"export * from '{target}'")
                with self.assertRaisesRegex(ValueError, 'src/main.mjs'):
                    self.build()

    def test_module_urls_keep_directory_suffix_and_ignore_query_and_fragment(self):
        for request in ('./server.mjs/.', './server.mjs/%2e', './server.mjs/no/..'):
            with self.subTest(request=request):
                (self.root/'src/main.mjs').write_text(f"import '{request}'")
                with self.assertRaisesRegex(ValueError, 'src/main.mjs'):
                    self.build()
        (self.root/'src/main.mjs').write_text("""
            import './server.mjs#version:2';
            import './server.mjs?q=https://example.invalid/';
        """)
        raw, _ = self.build()
        self.assertEqual(bundle.verify_module_graph(raw), ['src/main.mjs', 'src/server.mjs'])

    def test_syntax_errors_are_not_treated_as_empty_dependencies(self):
        (self.root/'src/main.mjs').write_text("import {")
        with self.assertRaisesRegex(ValueError, 'src/main.mjs'):
            self.build()

    def test_unexpected_dependency_and_symlink_rejected(self):
        other=self.root/'node_modules/dev-only';other.mkdir();(other/'package.json').write_text('{}')
        with self.assertRaisesRegex(ValueError,'unexpected/dev'): self.build()
        (other/'package.json').unlink();other.rmdir()
        (self.root/'node_modules/fixture/link').symlink_to('/etc/passwd')
        with self.assertRaisesRegex(ValueError,'symlink'):self.build()

    def test_dependency_drift_and_missing_file_rejected(self):
        (self.root/'node_modules/fixture/package.json').write_text('{"version":"2"}')
        with self.assertRaisesRegex(ValueError,'dependency version'):self.build()
        (self.root/'node_modules/fixture/package.json').unlink()
        with self.assertRaisesRegex(ValueError,'missing production'):self.build()

    def test_wrong_source_and_runtime_rejected(self):
        self.provenance['ref']='refs/heads/main'
        with self.assertRaisesRegex(ValueError,'release branch'):self.build()
        self.provenance['ref']='refs/heads/release'
        with self.assertRaisesRegex(ValueError,'Node minimum'):bundle.materialize(self.root,self.provenance,'v22.1.0')

    def test_npm_omitted_optional_transitive_package_and_cli_shims_are_not_shipped(self):
        path = self.root/'package-lock.json'
        lock = json.loads(path.read_text())
        lock['packages']['node_modules/optional-runtime'] = dict(version='1.0.0', optional=True,
            integrity='sha512-fixture', resolved='https://registry.npmjs.org/optional-runtime/-/optional-runtime-1.0.0.tgz')
        path.write_text(json.dumps(lock))
        shims = self.root/'node_modules/.bin'
        shims.mkdir()
        (shims/'fixture').symlink_to('../fixture/package.json')
        raw, _ = self.build()
        self.assertFalse(any('/.bin/' in name for name in zipfile.ZipFile(io.BytesIO(raw)).namelist()))
