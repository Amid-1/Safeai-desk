"""Offline regression checks for independent report validation and CI gates."""
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parent
WORKFLOW = SCRIPTS.parent / 'workflows/security-ci.yml'
SPEC = importlib.util.spec_from_file_location('independent_security', SCRIPTS / 'independent-security.py')
if SPEC is None or SPEC.loader is None:
    raise ImportError('Cannot load independent security validator')
security = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(security)


class ReportTests(unittest.TestCase):
    def test_sast_complete(self):
        target = 'backend/Example.java'
        raw = {'paths': {'scanned': [target]}, 'results': [], 'errors': []}
        self.assertEqual('PASS', security.sast_report(raw, [target], 0)['status'])
        self.assertEqual('FAIL', security.sast_report(raw, [target], 2)['status'])

    def test_sast_missing_unexpected_or_errors_block(self):
        target = 'backend/Example.java'
        for scanned, errors in (([], []), ([target, 'other.java'], []), ([target], [{}])):
            with self.subTest(scanned=scanned, errors=errors):
                raw = {'paths': {'scanned': scanned}, 'results': [], 'errors': errors}
                self.assertEqual('FAIL', security.sast_report(raw, [target], 0)['status'])

    def test_sast_finding_blocks_and_source_not_exported(self):
        target = 'backend/Example.java'
        raw = {'paths': {'scanned': ['/src/' + target]}, 'errors': [],
               'results': [{'path': target, 'check_id': 'example.rule', 'start': {'line': 1},
                            'extra': {'lines': 'PRIVATE_EXAMPLE'}}]}
        report = security.sast_report(raw, [target], 0)
        self.assertEqual('FAIL', report['status'])
        self.assertNotIn('PRIVATE_EXAMPLE', json.dumps(report))

    def test_malformed_sast_rejected(self):
        with self.assertRaises(ValueError):
            security.sast_report({'paths': {'scanned': []}}, ['x.java'], 0)
        with self.assertRaises(ValueError):
            security.sast_report({'paths': {'scanned': ['/else/x.java']},
                                  'results': [], 'errors': []}, ['x.java'], 0)

    @staticmethod
    def sbom() -> dict[str, object]:
        return {'bomFormat': 'CycloneDX', 'components': [
            {'purl': 'pkg:maven/example.group/library@1.2.3?type=jar'},
            {'purl': 'pkg:npm/%40scope/example@4.5.6'}]}

    @staticmethod
    def osv(*, omit_last: bool = False,
            vulnerabilities: list[dict[str, str]] | None = None) -> dict[str, object]:
        first: dict[str, object] = {
            'package': {'ecosystem': 'Maven', 'name': 'example.group:library', 'version': '1.2.3'},
        }
        if vulnerabilities is not None:
            first['vulnerabilities'] = vulnerabilities
        packages: list[dict[str, object]] = [first]
        if not omit_last:
            packages.append({'package': {'ecosystem': 'npm', 'name': '@scope/example', 'version': '4.5.6'}})
        return {'results': [{'packages': packages}]}

    def test_full_inventory(self):
        inventory = security.sbom_packages(self.sbom())
        self.assertEqual({('Maven', 'example.group:library', '1.2.3'),
                          ('npm', '@scope/example', '4.5.6')}, inventory)
        self.assertEqual('PASS', security.osv_report(self.osv(), inventory, 0)['status'])

    def test_omitted_dependency_blocks(self):
        raw = self.osv(omit_last=True)
        report = security.osv_report(raw, security.sbom_packages(self.sbom()), 0)
        self.assertEqual('FAIL', report['status'])
        self.assertEqual([('npm', '@scope/example', '4.5.6')], report['missing'])

    def test_all_advisories_block_including_low_and_unknown(self):
        for severity in ('LOW', 'UNKNOWN'):
            raw = self.osv(vulnerabilities=[
                {'id': 'TEST-1', 'severity': severity, 'details': 'PRIVATE_EXAMPLE'}])
            report = security.osv_report(raw, security.sbom_packages(self.sbom()), 0)
            self.assertEqual('FAIL', report['status'])
            self.assertNotIn('PRIVATE_EXAMPLE', json.dumps(report))

    def test_incomplete_or_failed_dependency_scan_blocks(self):
        inventory = security.sbom_packages(self.sbom())
        self.assertEqual('FAIL', security.osv_report(self.osv(), inventory, 127)['status'])
        for invalid in ({}, {'results': [{'packages': [{'package': {'name': 'no-version'}}]}]}):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                security.osv_report(invalid, inventory, 0)
        for sbom in ({}, {'bomFormat': 'CycloneDX', 'components': []},
                     {'bomFormat': 'CycloneDX', 'components': [{}]}):
            with self.subTest(sbom=sbom), self.assertRaises(ValueError):
                security.sbom_packages(sbom)

    def test_secret_failure_and_redaction(self):
        self.assertEqual('PASS', security.secrets_report([], 0)['status'])
        self.assertEqual('FAIL', security.secrets_report([], 1)['status'])
        report = security.secrets_report([{'RuleID': 'example', 'File': '/src/a.txt',
                                           'StartLine': 2, 'Secret': 'PRIVATE_EXAMPLE'}], 0)
        self.assertEqual('FAIL', report['status'])
        self.assertNotIn('PRIVATE_EXAMPLE', json.dumps(report))
        with self.assertRaises(ValueError):
            security.secrets_report(None, 0)

    def test_invalid_sast_value_types_block(self):
        target = 'backend/Example.java'
        invalid_reports = (
            None, [], {'paths': []},
            {'paths': {'scanned': target}, 'results': [], 'errors': []},
            {'paths': {'scanned': [42]}, 'results': [], 'errors': []},
            {'paths': {'scanned': [target]}, 'results': {}, 'errors': []},
            {'paths': {'scanned': [target]}, 'results': [], 'errors': {}},
            {'paths': {'scanned': [target]}, 'results': [False], 'errors': []},
            {'paths': {'scanned': [target]}, 'results': [
                {'path': target, 'check_id': 'example', 'start': []}], 'errors': []},
        )
        for report in invalid_reports:
            with self.subTest(report=report), self.assertRaises(ValueError):
                security.sast_report(report, [target], 0)

    def test_invalid_sbom_and_osv_value_types_block(self):
        for value in (None, {}, 42, False, ''):
            with self.subTest(purl=value), self.assertRaises(ValueError):
                security.sbom_packages({'bomFormat': 'CycloneDX', 'components': [{'purl': value}]})
        inventory = security.sbom_packages(self.sbom())
        for value in (None, {}, 42, False, ''):
            with self.subTest(version=value), self.assertRaises(ValueError):
                security.osv_report({'results': [{'packages': [{
                    'package': {'ecosystem': 'Maven', 'name': 'example.group:library', 'version': value},
                }]}]}, inventory, 0)
        for value in (None, {}, 42, False, ''):
            with self.subTest(vulnerabilities=value), self.assertRaises(ValueError):
                security.osv_report({'results': [{'packages': [{
                    'package': {'ecosystem': 'Maven', 'name': 'example.group:library', 'version': '1.2.3'},
                    'vulnerabilities': value,
                }]}]}, inventory, 0)

    def test_invalid_finding_location_types_block(self):
        cases = (
            (42, 'a.txt', 1), ('example', False, 1),
            ('example', 'a.txt', True), ('example', 'a.txt', 1.0),
            ('example', 'a.txt', '1'), ('example', 'a.txt', 0),
        )
        for rule, path, line in cases:
            with self.subTest(rule=rule, path=path, line=line), self.assertRaises(ValueError):
                security.secrets_report([{'RuleID': rule, 'File': path, 'StartLine': line}], 0)

    def test_cli_invalid_inventory_value_types_fail_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            raw = root / 'raw.json'
            raw.write_text('{"paths": {"scanned": []}, "results": [], "errors": []}', encoding='utf-8')
            inventory = root / 'inventory.json'
            for value in ({}, [42], [None], [False], ['']):
                with self.subTest(value=value):
                    inventory.write_text(json.dumps(value), encoding='utf-8')
                    result = subprocess.run(
                        [sys.executable, str(SCRIPTS / 'independent-security.py'),
                         'sast', str(raw), str(root / 'out.json'), '0', str(inventory)],
                        capture_output=True, text=True, timeout=10,
                    )
                    self.assertEqual(1, result.returncode)
                    self.assertIn('FAIL: missing, incomplete or malformed scanner evidence', result.stderr)
                    self.assertFalse((root / 'out.json').exists())

    def test_cli_malformed_json_fails_without_raw_output(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            raw = root / 'raw.json'
            raw.write_text('{"PRIVATE_EXAMPLE":', encoding='utf-8')
            result = subprocess.run([sys.executable, str(SCRIPTS / 'independent-security.py'),
                                     'secrets', str(raw), str(root / 'out.json'), '0'],
                                    capture_output=True, text=True, timeout=10)
            self.assertEqual(1, result.returncode)
            self.assertNotIn('PRIVATE_EXAMPLE', result.stdout + result.stderr)
            self.assertFalse((root / 'out.json').exists())

    def test_duplicate_json_keys_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            raw = Path(directory) / 'raw.json'
            raw.write_text('{"key": 1, "key": 2}', encoding='utf-8')
            with self.assertRaises(ValueError):
                security.load_json(raw)


class WorkflowTests(unittest.TestCase):
    def setUp(self):
        self.workflow = WORKFLOW.read_text(encoding='utf-8')

    def test_no_paid_api_dependency_or_nonblocking_scanner(self):
        for forbidden in ('github/codeql-action', 'actions/dependency-review-action',
                          'continue-on-error:', 'security-events: write', 'pull_request_target:'):
            self.assertNotIn(forbidden, self.workflow)
        for script in ('run-independent-sast.sh', 'run-independent-osv.sh', 'run-independent-secrets.sh'):
            self.assertIn(script, self.workflow)
        self.assertEqual(4, self.workflow.count('persist-credentials: false'))
        self.assertEqual(4, self.workflow.count('if-no-files-found: error'))

    def test_existing_trivy_gates_preserved(self):
        blocks = self.workflow.split('      - name: ')
        trivy = [block for block in blocks if 'uses: aquasecurity/trivy-action@v0.36.0' in block]
        gates = [block for block in trivy if "exit-code: '1'" in block]
        self.assertEqual(3, len(gates))
        for gate in gates:
            self.assertIn('version: v0.76.2', gate)
            self.assertNotIn('if:', gate)
        for terms in (('scanners: vuln', 'severity: HIGH,CRITICAL', 'ignore-unfixed: true'),
                      ('scanners: vuln', 'severity: CRITICAL', 'ignore-unfixed: false'),
                      ('scanners: secret',)):
            self.assertTrue(any(all(term in gate for term in terms) for gate in gates))
        self.assertNotIn('scanners: secret', next(block for block in trivy if 'format: sarif' in block))

    def test_dependency_inventory_for_three_modules_and_test_scope(self):
        for text in ('-DincludeTestScope=true', '-DincludeRuntimeScope=true',
                     '-DincludeProvidedScope=true', '-DincludeSystemScope=true',
                     '-DincludeCompileScope=true', '-DoutputName=backend.cdx',
                     '-DoutputName=attestation.cdx', 'npm sbom --package-lock-only',
                     '--include=dev --include=optional --include=peer', 'frontend.cdx.json'):
            self.assertIn(text, self.workflow)
        command = (SCRIPTS / 'run-independent-osv.sh').read_text(encoding='utf-8')
        self.assertIn('for module in backend attestation frontend', command)
        self.assertIn('--all-packages', command)
        self.assertIn('--offline', command)
        self.assertIn('--network none', command)
        self.assertIn('OSV_SCANNER_LOCAL_DB_CACHE_DIRECTORY=/db', command)
        self.assertIn('exit "$failed"', command)


if __name__ == '__main__':
    unittest.main()
