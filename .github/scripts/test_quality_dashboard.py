#SafeAI-Desk/.github/scripts/test_quality_dashboard.py
#!/usr/bin/env python3
"""Offline regression tests for reports and incremental Java style."""
from __future__ import annotations
import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent


def load(filename: str):
    spec = importlib.util.spec_from_file_location(filename.replace('.', '_'), HERE / filename)
    if spec is None or spec.loader is None:
        raise ImportError(f"Cannot load {filename}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


report = load('quality-report.py')
style = load('check-java-style.py')


class DashboardTests(unittest.TestCase):
    def test_java_jacoco_and_junit(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            xml = root / 'jacoco.xml'
            xml.write_text('''<report><package name="ru/safeai/gateway/knowledge">
<counter type="LINE" covered="3" missed="1"/>
<counter type="BRANCH" covered="1" missed="1"/>
</package></report>''', encoding='utf-8')
            baseline = root / 'baseline.json'
            modules: dict[str, dict[str, float | None]] = {k: {'line': None, 'branch': None} for k in report.MODULES}
            modules['_total'] = {'line': 0.6, 'branch': 0.4}
            baseline.write_text(json.dumps({'_format': 1, 'modules': modules}), encoding='utf-8')
            reports = root / 'junit'; reports.mkdir()
            (reports / 'TEST-one.xml').write_text(
                '<testsuite><testcase classname="a.KnowledgeIT" '
                'name="test1"/></testsuite>',
                encoding='utf-8',
            )
            data = report.backend_stats(xml, baseline, reports)
            self.assertEqual(data['overall']['line'], 0.75)
            self.assertEqual(data['overall']['branch'], 0.5)
            rows = {row['name']: row for row in data['rows']}
            self.assertEqual(rows['knowledge'], {
                'name': 'knowledge', 'line': 0.75, 'branch': 0.5, 'line_count': 4, 'branch_count': 2,
                'baseline_line': None, 'baseline_branch': None,
            })
            self.assertEqual(rows['chat']['line_count'], 0)
            self.assertIsNone(rows['chat']['line'])
            self.assertEqual(data['tests']['integration'], 1)
            self.assertIn('<table>', report.html_page(data))

    def test_frontend_groups(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / 'coverage-summary.json'
            entry = {'lines': {'total': 10, 'covered': 8}, 'branches': {'total': 4, 'covered': 2}}
            p.write_text(
                json.dumps({'total': entry, '/repo/frontend/src/features/chat/App.tsx': entry}),
                encoding='utf-8',
            )
            data = report.frontend_stats(p)
            self.assertEqual(data['rows'], [{
                'name': 'chat', 'line': 0.8, 'branch': 0.5, 'line_count': 10, 'branch_count': 4,
            }])
            self.assertEqual(data['overall']['line'], 0.8)

    def test_invalid_vitest_counter_is_not_truncated(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'coverage-summary.json'
            for covered in (1.5, True, '1'):
                with self.subTest(covered=covered):
                    entry = {'lines': {'covered': covered, 'total': 4},
                             'branches': {'covered': 1, 'total': 2}}
                    path.write_text(json.dumps({'total': entry, '/repo/frontend/src/features/chat/App.tsx': entry}),
                                    encoding='utf-8')
                    with self.assertRaisesRegex(ValueError, 'Invalid Vitest lines counters'):
                        report.frontend_stats(path)

    def test_frontend_knowledge_controller_moves_preserve_logical_coverage(self):
        files = (
            'useKnowledgeDeletionController.ts',
            'useKnowledgeDetailsData.ts',
            'useKnowledgeDetailsPageController.ts',
            'useKnowledgeDirectoryController.ts',
            'useKnowledgeDocumentActions.ts',
            'useKnowledgeUploadController.ts',
            'useKnowledgeVersionsController.ts',
        )
        entry = {'lines': {'total': 10, 'covered': 8}, 'branches': {'total': 4, 'covered': 2}}
        chat_entry = {'lines': {'total': 12, 'covered': 6}, 'branches': {'total': 8, 'covered': 4}}
        total = {'lines': {'total': 82, 'covered': 62}, 'branches': {'total': 36, 'covered': 18}}
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'coverage-summary.json'
            for folder in ('knowledge/controller/', 'chat/controller/controller/'):
                data = {'total': total, '/repo/frontend/src/features/chat/controller/ChatKnowledgeModeSelector.tsx': chat_entry}
                data.update({f'/repo/frontend/src/features/{folder}{name}': entry for name in files})
                path.write_text(json.dumps(data), encoding='utf-8')
                rows = {row['name']: row for row in report.frontend_stats(path)['rows']}
                self.assertEqual(rows['knowledge']['line_count'], 70)
                self.assertEqual(rows['knowledge']['branch_count'], 28)
                line = rows['knowledge']['line']
                branch = rows['knowledge']['branch']
                if line is None or branch is None:
                    self.fail('Knowledge coverage measurements are missing')
                self.assertAlmostEqual(line, 0.8)
                self.assertAlmostEqual(branch, 0.5)
                self.assertEqual(rows['chat']['line_count'], 12)
                self.assertEqual(rows['chat']['branch_count'], 8)

    def test_java_style_regression(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            file = repo / 'backend/src/main/java/A.java'; file.parent.mkdir(parents=True)
            file.write_bytes(b'class A {\n\tint a;\n}\n')
            before = style.issues(repo)
            self.assertEqual(style.check(before, {'_format': 1, 'issues': before}), [])
            file.write_bytes(b'class A {\n\tint a;\n\tint b;\n}\n')
            self.assertTrue(style.check(style.issues(repo), {'_format': 1, 'issues': before}))

    def test_style_baseline_invalid(self):
        with self.assertRaises(ValueError):
            style.check({}, {'_format': 999, 'issues': {}})


if __name__ == '__main__':
    unittest.main()
