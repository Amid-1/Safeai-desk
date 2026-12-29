"""Offline gate regressions. Real PostgreSQL behavior is proved by the dedicated IT."""
import runpy
from pathlib import Path
import tempfile
import unittest
from xml.etree import ElementTree

GATE = runpy.run_path(str(Path(__file__).with_name('check-message-resource-reports.py')))
CLASS, METHOD, MARKER = (GATE[k] for k in ('CLASS','METHOD','MARKER'))


class MessageResourceReportTests(unittest.TestCase):
    def test_exact_case_and_marker_required(self):
        with tempfile.TemporaryDirectory() as name:
            path = Path(name)
            file = path / f'TEST-{CLASS}.xml'
            suite = ElementTree.Element('testsuite', name=CLASS,tests='1',failures='0',errors='0',skipped='0')
            case = ElementTree.SubElement(suite,'testcase',name=METHOD,classname=CLASS)
            out = ElementTree.SubElement(case,'system-out')
            out.text = MARKER + '\n'
            ElementTree.ElementTree(suite).write(file)
            GATE['verify_reports'](path)
            for tag in ('failure','skipped','flakyFailure','rerunError'):
                item = ElementTree.SubElement(case,tag)
                ElementTree.ElementTree(suite).write(file)
                with self.subTest(tag=tag), self.assertRaises(ValueError):
                    GATE['verify_reports'](path)
                case.remove(item)
            for content in ('', MARKER+'\n'+MARKER, MARKER.replace('actual V114', 'actual V113')):
                out.text = content
                ElementTree.ElementTree(suite).write(file)
                with self.subTest(content=content), self.assertRaises(ValueError):
                    GATE['verify_reports'](path)
            out.text = MARKER+'\n'
            ElementTree.SubElement(suite,'testcase',name=METHOD,classname=CLASS)
            ElementTree.ElementTree(suite).write(file)
            with self.assertRaises(ValueError):
                GATE['verify_reports'](path)
            file.unlink()
            with self.assertRaises(ValueError):
                GATE['verify_reports'](path)
