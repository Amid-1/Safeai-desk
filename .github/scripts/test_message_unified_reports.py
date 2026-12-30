"""Offline R3b Surefire gate regressions. Real JDBC evidence comes from Backend CI."""
from pathlib import Path
import runpy
import tempfile
import unittest
from xml.etree import ElementTree

GATE = runpy.run_path(str(Path(__file__).with_name('check-message-unified-reports.py')))
EXPECTED = GATE['EXPECTED']
REVIEW = GATE['REVIEW']
COMBINED = GATE['COMBINED']
MARKER = GATE['MARKER']
VERIFY = GATE['verify_reports']


class UnifiedMessageReportsTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        for cls, methods in EXPECTED.items():
            suite = ElementTree.Element('testsuite', name=cls, tests=str(len(methods)),
                                        failures='0', errors='0', skipped='0')
            for method in methods:
                case = ElementTree.SubElement(suite, 'testcase', classname=cls, name=method)
                if method == COMBINED:
                    ElementTree.SubElement(case, 'system-out').text = MARKER + '\n'
            ElementTree.ElementTree(suite).write(self.directory / f'TEST-{cls}.xml')
        self.path = self.directory / f'TEST-{REVIEW}.xml'
        self.suite = ElementTree.parse(self.path).getroot()
        self.owner = next(case for case in self.suite.findall('testcase') if case.get('name') == COMBINED)
        self.other = next(case for case in self.suite.findall('testcase') if case is not self.owner)

    def rejected(self):
        ElementTree.ElementTree(self.suite).write(self.path)
        with self.assertRaises(ValueError):
            VERIFY(self.directory)

    def test_exact_matrix_and_all_six_reports_required(self):
        self.assertEqual(6, len(EXPECTED))
        self.assertEqual(10, VERIFY(self.directory))
        for cls in EXPECTED:
            path = self.directory / f'TEST-{cls}.xml'
            content = path.read_bytes()
            path.unlink()
            with self.subTest(cls=cls), self.assertRaises(ValueError):
                VERIFY(self.directory)
            path.write_bytes(content)

    def test_failures_reruns_and_skips_override_zero_counters(self):
        for tag in ('failure', 'error', 'skipped', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError'):
            item = ElementTree.SubElement(self.other, tag)
            with self.subTest(tag=tag):
                self.rejected()
            self.other.remove(item)

    def test_rejects_bad_counters_names_and_duplicate_cases(self):
        for node, attr, value in ((self.suite, 'tests', '1'), (self.suite, 'errors', '1'),
                                  (self.suite, 'name', 'wrong'), (self.other, 'classname', 'wrong'),
                                  (self.other, 'name', COMBINED), (self.other, 'name', 'other')):
            before = node.attrib[attr]
            node.set(attr, value)
            with self.subTest(attr=attr, value=value):
                self.rejected()
            node.set(attr, before)
        self.suite.append(self.other)
        self.rejected()

    def test_marker_belongs_only_to_combined_jdbc_case(self):
        output = self.owner.find('system-out')
        self.assertIsNotNone(output)
        for text in ('', MARKER + '\n' + MARKER, MARKER + ' extra', MARKER + '\nMESSAGE UNIFIED JDBC FAIL'):
            output.text = text
            with self.subTest(text=text):
                self.rejected()
        output.text = MARKER
        for location in (self.other, self.suite, self.owner):
            item = ElementTree.SubElement(location, 'system-out')
            item.text = MARKER
            self.rejected()
            location.remove(item)
        self.owner.remove(output)
        self.other.append(output)
        self.rejected()

    def test_authority_requires_exact_matrix_and_mutual_tls_evidence(self):
        with self.assertRaises(ValueError):
            VERIFY(self.directory, authority=True)
        for cls, methods in GATE['AUTHORITY'].items():
            suite = ElementTree.Element('testsuite', name=cls, tests=str(len(methods)),
                                        failures='0', errors='0', skipped='0')
            for method in methods:
                case = ElementTree.SubElement(suite, 'testcase', classname=cls, name=method)
                if method == GATE['RECOVERED']:
                    ElementTree.SubElement(case, 'system-out').text = GATE['AUTHORITY_MARKER']
            ElementTree.ElementTree(suite).write(self.directory / f'TEST-{cls}.xml')
        self.assertEqual(11, VERIFY(self.directory, authority=True))
        for cls in GATE['AUTHORITY']:
            path = self.directory / f'TEST-{cls}.xml'
            content = path.read_bytes()
            path.unlink()
            with self.subTest(cls=cls), self.assertRaises(ValueError):
                VERIFY(self.directory, authority=True)
            path.write_bytes(content)
        path = self.directory / ('TEST-' + GATE['RECOVERY'] + '.xml')
        xml = ElementTree.parse(path)
        node = xml.find('.//system-out')
        self.assertIsNotNone(node)
        for invalid in ('', MARKER, GATE['AUTHORITY_MARKER'] + ' extra',
                        (GATE['AUTHORITY_MARKER'] + '\n') * 2):
            node.text = invalid
            xml.write(path)
            with self.assertRaises(ValueError):
                VERIFY(self.directory, authority=True)
        node.text = GATE['AUTHORITY_MARKER']
        ElementTree.SubElement(xml.find('testcase'), 'flakyFailure')
        xml.write(path)
        with self.assertRaises(ValueError):
            VERIFY(self.directory, authority=True)

    def write_matrix(self, matrix: dict[str, set[str]], owner: str, marker: str) -> None:
        for cls, methods in matrix.items():
            suite = ElementTree.Element('testsuite', name=cls, tests=str(len(methods)),
                                        failures='0', errors='0', skipped='0')
            ordered: list[str] = list(methods)
            ordered.sort()
            for method in ordered:
                case = ElementTree.SubElement(suite, 'testcase', classname=cls, name=method)
                if method == owner:
                    ElementTree.SubElement(case, 'system-out').text = marker + '\n'
            ElementTree.ElementTree(suite).write(self.directory / f'TEST-{cls}.xml')

    def test_worker_requires_both_suites_and_all_seven_cases(self):
        with self.assertRaises(ValueError):
            VERIFY(self.directory, worker=True)
        self.write_matrix(GATE['WORKER'], GATE['CRASH_RECOVERY'], GATE['WORKER_MARKER'])
        self.assertEqual(2, len(GATE['WORKER']))
        self.assertEqual(7, VERIFY(self.directory, worker=True))
        with self.assertRaises(ValueError):
            VERIFY(self.directory, worker=True, authority=True)
        for cls in GATE['WORKER']:
            path = self.directory / f'TEST-{cls}.xml'
            content = path.read_bytes()
            path.unlink()
            with self.subTest(cls=cls), self.assertRaises(ValueError):
                VERIFY(self.directory, worker=True)
            for tag in ('missing', 'duplicate', 'skipped', 'failure', 'flakyError', 'rerunFailure'):
                suite = ElementTree.fromstring(content)
                cases = suite.findall('testcase')
                if tag == 'missing':
                    suite.remove(cases[0])
                elif tag == 'duplicate':
                    cases[0].set('name', cases[1].attrib['name'])
                else:
                    ElementTree.SubElement(cases[0], tag)
                ElementTree.ElementTree(suite).write(path)
                with self.subTest(cls=cls, tag=tag), self.assertRaises(ValueError):
                    VERIFY(self.directory, worker=True)
            path.write_bytes(content)

    def test_worker_requires_only_the_crash_case_to_report_recovery(self):
        self.write_matrix(GATE['WORKER'], GATE['CRASH_RECOVERY'], GATE['WORKER_MARKER'])
        path = self.directory / ('TEST-' + GATE['ISOLATED'] + '.xml')
        xml = ElementTree.parse(path)
        cases = xml.findall('testcase')
        owner = next(case for case in cases if case.get('name') == GATE['CRASH_RECOVERY'])
        other = next(case for case in cases if case is not owner)
        output, = owner.findall('system-out')
        marker = GATE['WORKER_MARKER']
        for invalid in ('', MARKER, GATE['AUTHORITY_MARKER'], marker + ' extra', (marker + '\n') * 2):
            output.text = invalid
            xml.write(path)
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                VERIFY(self.directory, worker=True)
        output.text = marker
        for location, tag in ((other, 'system-out'), (owner, 'system-out'), (other, 'system-err'),
                              (xml.getroot(), 'system-out'), (output, 'extra')):
            extra = ElementTree.SubElement(location, tag)
            extra.text = marker
            xml.write(path)
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                VERIFY(self.directory, worker=True)
            location.remove(extra)
        owner.remove(output)
        other.append(output)
        xml.write(path)
        with self.assertRaises(ValueError):
            VERIFY(self.directory, worker=True)

    def test_api_requires_http_and_access_control_suites(self):
        self.write_matrix(GATE['WORKER'], GATE['CRASH_RECOVERY'], GATE['WORKER_MARKER'])
        with self.assertRaises(ValueError):
            VERIFY(self.directory, api=True)
        self.write_matrix(GATE['API'], GATE['SUBMISSION'], GATE['API_MARKER'])
        self.assertEqual(2, len(GATE['API']))
        self.assertEqual(10, VERIFY(self.directory, api=True))
        with self.assertRaises(ValueError):
            VERIFY(self.directory, api=True, worker=True)
        for cls in GATE['API']:
            path = self.directory / f'TEST-{cls}.xml'
            content = path.read_bytes()
            path.unlink()
            with self.subTest(cls=cls), self.assertRaises(ValueError):
                VERIFY(self.directory, api=True)
            for change in ('missing', 'duplicate', 'skipped', 'error', 'flakyFailure', 'rerunError'):
                suite = ElementTree.fromstring(content)
                cases = suite.findall('testcase')
                if change == 'missing':
                    suite.remove(cases[0])
                elif change == 'duplicate':
                    cases[0].set('name', cases[1].attrib['name'])
                else:
                    ElementTree.SubElement(cases[0], change)
                ElementTree.ElementTree(suite).write(path)
                with self.subTest(cls=cls, change=change), self.assertRaises(ValueError):
                    VERIFY(self.directory, api=True)
            path.write_bytes(content)

    def test_api_requires_v114_jdbc_jwt_marker_only_on_submission(self):
        marker = 'MESSAGE API JDBC JWT V114 REQUESTS PASS'
        self.write_matrix(GATE['API'], 'submitsAndWithdrawsWithoutChangingContent', marker)
        self.assertEqual(10, VERIFY(self.directory, api=True))
        path = self.directory / 'TEST-ru.safeai.gateway.chat.service.MessageErasureHttpIT.xml'
        xml = ElementTree.parse(path)
        output, = xml.findall('.//system-out')
        for invalid in ('', GATE['WORKER_MARKER'], marker.replace('V114', 'V113'),
                        marker + ' extra', (marker + '\n') * 2):
            output.text = invalid
            xml.write(path)
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                VERIFY(self.directory, api=True)
        output.text = marker
        other = next(case for case in xml.findall('testcase') if case.get('name') != GATE['SUBMISSION'])
        ElementTree.SubElement(other, 'system-out').text = marker
        for original in (marker, ''):
            output.text = original
            xml.write(path)
            with self.subTest(original=original), self.assertRaises(ValueError):
                VERIFY(self.directory, api=True)

    def test_symlink_and_doctype_rejected(self):
        copy = self.path.rename(self.directory / 'copy.xml')
        self.path.symlink_to(copy)
        with self.assertRaises(ValueError):
            VERIFY(self.directory)
        self.path.unlink()
        self.path.write_bytes(b'<!DOCTYPE testsuite>' + copy.read_bytes())
        with self.assertRaises(ValueError):
            VERIFY(self.directory)


if __name__ == '__main__':
    unittest.main()
