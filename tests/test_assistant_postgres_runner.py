"""Regression tests for the PostgreSQL execution evidence, independent of Maven."""
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock
import xml.etree.ElementTree as ET

import run_assistant_postgres as runner
from run_assistant_postgres import ROOT, SUITES, verify_reports


class PostgresReportsTest(unittest.TestCase):
    execution = 'com.auralink.assistant.AssistantExecutionStorePostgresTest'
    pagination = 'com.auralink.assistant.AssistantPaginationPostgresTest'

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        for name in SUITES:
            self.report(name, 'ordinaryTest')
        self.report(self.execution, 'closingMissingChatPreventsLateAdmissionAndPreservesAcceptedResult')
        self.report(self.pagination, 'requestResolutionIsReadOnlyOwnerBoundAndNeverReleasesExpiredOrDeletedKeys')

    def report(self, name, method=None, failure=None):
        suite = f'{name}(current)'
        count = SUITES[name] if method else 0
        xml = ET.Element('testsuite', name=suite, tests=str(count), skipped='0', errors='0', failures='0')
        if method:
            case = ET.SubElement(xml, 'testcase', name=method, classname=suite)
            if failure:
                ET.SubElement(case, failure)
            for index in range(1, count):
                ET.SubElement(xml, 'testcase', name=f'case[{index}]', classname=suite)
        path = self.dir / f'TEST-{name}-current.xml'
        ET.ElementTree(xml).write(path)
        return path

    def verify(self):
        return verify_reports(self.dir, 'current')

    def test_includes_every_suite_using_the_assistant_test_database(self):
        root = ROOT / 'src/test/java'
        enabled = [file.relative_to(root).with_suffix('').as_posix().replace('/', '.')
                   for file in root.rglob('*Test.java') if '"ASSISTANT_TEST_JDBC_URL"' in file.read_text()]
        self.assertCountEqual(SUITES, enabled)

    def test_requires_actual_cases_from_every_selected_suite(self):
        results = self.verify()
        self.assertIn('requestResolutionIsReadOnlyOwnerBoundAndNeverReleasesExpiredOrDeletedKeys', results[self.pagination])
        name = 'com.auralink.catalogread.CreationCatalogInputPostgresTest'
        path = self.report(name)
        with self.assertRaises(ValueError):
            self.verify()
        path.rename(path.with_name(f'TEST-{name}-older.xml'))
        with self.assertRaises(ValueError):
            self.verify()

    def test_rejects_missing_recovery_cases_even_when_suite_has_other_passes(self):
        for name in (self.execution, self.pagination):
            with self.subTest(suite=name):
                path = self.dir / f'TEST-{name}-current.xml'
                original = path.read_bytes()
                self.report(name, 'otherPassingMethod')
                with self.assertRaises(ValueError):
                    self.verify()
                path.write_bytes(original)

    def test_rejects_failed_or_skipped_case_even_if_counts_say_zero(self):
        for status in ('skipped', 'failure', 'error', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError'):
            with self.subTest(status=status):
                self.report('com.auralink.assistant.AssistantStorePostgresTest', 'case', status)
                with self.assertRaises(ValueError):
                    self.verify()

    def test_requires_consistent_counters_even_if_cases_appear_to_pass(self):
        for key in ('tests', 'errors', 'failures', 'skipped'):
            with self.subTest(counter=key):
                path = self.report('com.auralink.assistant.AssistantStorePostgresTest', 'case')
                xml = ET.parse(path)
                xml.getroot().set(key, '2')
                xml.write(path)
                with self.assertRaises(ValueError):
                    self.verify()
                del xml.getroot().attrib[key]
                xml.write(path)
                with self.assertRaises(ValueError):
                    self.verify()

    def test_rejects_truncation_with_matching_totals_and_duplicate_names(self):
        for duplicate in (False, True):
            with self.subTest(duplicate=duplicate):
                path = self.report('com.auralink.catalogread.CreationCatalogInputPostgresTest', 'case')
                xml = ET.parse(path)
                root = xml.getroot()
                if duplicate:
                    root[-1].set('name', root[0].get('name'))
                else:
                    root.remove(root[-1])
                    root.set('tests', str(len(root)))
                xml.write(path)
                with self.assertRaises(ValueError):
                    self.verify()

    def test_rejects_stale_xml_renamed_to_current_report(self):
        file = self.report('com.auralink.assistant.AssistantStorePostgresTest', 'case')
        file.write_bytes(file.read_bytes().replace(b'(current)', b'(older)'))
        with self.assertRaises(ValueError):
            self.verify()


class DatabaseCleanupTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.work = Path(tempfile.mkdtemp(dir=tmp.name))
        self.pid = self.work / 'data/postmaster.pid'
        self.pid.parent.mkdir()
        self.pid.touch()

    def test_keeps_live_data_private_when_both_stops_fail(self):
        pg = Mock(side_effect=subprocess.TimeoutExpired('pg_ctl', 60))
        with self.assertRaisesRegex(RuntimeError, str(self.work)):
            runner.stop_and_remove(pg, self.work)
        self.assertEqual(pg.call_count, 2)
        self.assertTrue(self.pid.is_file())
        self.assertEqual(self.work.stat().st_mode & 0o777, 0o700)

    def test_retries_before_removing_stopped_cluster(self):
        def stop(*args):
            if pg.call_count == 1:
                raise subprocess.CalledProcessError(1, 'pg_ctl')
            self.pid.unlink()

        pg = Mock(side_effect=stop)
        runner.stop_and_remove(pg, self.work)
        self.assertEqual(pg.call_count, 2)
        self.assertFalse(self.work.exists())
