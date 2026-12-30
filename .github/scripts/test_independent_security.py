"""Offline regression checks for independent report validation and CI gates."""
import importlib.util
import hashlib
import re
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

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
        cases: tuple[tuple[list[str], list[dict[str, object]]], ...] = (
            ([], []), ([target, 'other.java'], []), ([target], [{}]),
        )
        for scanned, errors in cases:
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
        invalid_reports: tuple[object, ...] = (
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
        invalid_values: tuple[object, ...] = (None, {}, 42, False, '')
        for value in invalid_values:
            with self.subTest(purl=value), self.assertRaises(ValueError):
                security.sbom_packages({'bomFormat': 'CycloneDX', 'components': [{'purl': value}]})
        inventory = security.sbom_packages(self.sbom())
        for value in invalid_values:
            with self.subTest(version=value), self.assertRaises(ValueError):
                security.osv_report({'results': [{'packages': [{
                    'package': {'ecosystem': 'Maven', 'name': 'example.group:library', 'version': value},
                }]}]}, inventory, 0)
        for value in invalid_values:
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
            invalid_inventories: tuple[object, ...] = ({}, [42], [None], [False], [''])
            for value in invalid_inventories:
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


class ReviewedFindingTests(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.target = 'backend/Example.java'
        self.code = self.root / self.target
        self.code.parent.mkdir()
        self.code.write_text('reviewed fixture\n', encoding='utf-8')
        self.ledger = self.root / '.github/security/reviewed-findings.json'
        self.ledger.parent.mkdir(parents=True)
        self.entry: dict[str, object] = {
            'scanner': 'sast', 'rule': 'example.rule', 'path': self.target, 'line': 1,
            'content_sha256': hashlib.sha256(self.code.read_bytes()).hexdigest(),
            'reason': 'bound_prepared_statement',
        }
        self.write_ledger([self.entry])

    def write_ledger(self, entries: list[dict[str, object]]) -> None:
        self.ledger.write_text(json.dumps({'schema': 1, 'entries': entries}), encoding='utf-8')

    def raw(self, findings: list[dict[str, object]] | None = None,
            errors: list[dict[str, object]] | None = None) -> dict[str, object]:
        return {'paths': {'scanned': [self.target]},
                'results': findings if findings is not None else [
                    {'check_id': 'example.rule', 'path': self.target, 'start': {'line': 1}}],
                'errors': errors or []}

    def test_exact_review_requires_consistent_scanner_exit(self) -> None:
        result = security.sast_report(self.raw(), [self.target], 1, self.root)
        self.assertEqual('PASS', result['status'])
        self.assertEqual(1, len(result['reviewed_findings']))
        self.assertEqual([], result['blocking_findings'])
        for exit_code in (0, 2, 127):
            self.assertEqual('FAIL', security.sast_report(
                self.raw(), [self.target], exit_code, self.root)['status'])

    def test_changed_contents_rule_location_or_duplicate_block(self) -> None:
        for rule, line in (('other.rule', 1), ('example.rule', 2)):
            result = security.sast_report(self.raw([
                {'check_id': rule, 'path': self.target, 'start': {'line': line}}]),
                [self.target], 1, self.root)
            self.assertEqual('FAIL', result['status'])
        duplicate: dict[str, object] = {
            'check_id': 'example.rule', 'path': self.target, 'start': {'line': 1},
        }
        self.assertEqual('FAIL', security.sast_report(
            self.raw([duplicate, duplicate]), [self.target], 1, self.root)['status'])
        self.code.write_text('changed fixture\n', encoding='utf-8')
        self.assertEqual('FAIL', security.sast_report(
            self.raw(), [self.target], 1, self.root)['status'])

    def test_duplicate_ledger_rejected(self) -> None:
        self.write_ledger([self.entry, self.entry])
        with self.assertRaises(ValueError):
            security.sast_report(self.raw(), [self.target], 1, self.root)

    def test_scanner_errors_block_even_reviewed_findings_and_are_redacted(self) -> None:
        result = security.sast_report(self.raw(errors=[
            {'type': 'Timeout', 'level': 'warn', 'path': self.target, 'message': 'PRIVATE_EXAMPLE'},
            {'type': 'PRIVATE_EXAMPLE', 'path': '/else/PRIVATE_EXAMPLE'}]),
            [self.target], 1, self.root)
        self.assertEqual('FAIL', result['status'])
        self.assertNotIn('PRIVATE_EXAMPLE', json.dumps(result))
        self.assertEqual('Timeout', result['error_diagnostics'][0]['type'])
        self.assertEqual(self.target, result['error_diagnostics'][0]['path'])

    def test_tagged_semgrep_error_blocks_without_leaking_payload(self) -> None:
        result = security.sast_report(self.raw(errors=[
            {'type': ['PartialParsing', {'source': 'PRIVATE_EXAMPLE'}],
             'level': 'warn', 'path': self.target},
            {'type': ['PRIVATE_EXAMPLE', {}], 'level': 'warn'},
        ]), [self.target], 0, self.root)
        self.assertEqual('FAIL', result['status'])
        self.assertNotIn('PRIVATE_EXAMPLE', json.dumps(result))
        self.assertEqual('PartialParsing', result['error_diagnostics'][0]['type'])
        self.assertEqual(self.target, result['error_diagnostics'][0]['path'])
        self.assertEqual('other', result['error_diagnostics'][1]['type'])

    def test_gitleaks_exit_42_is_for_findings_not_runtime_error(self) -> None:
        self.write_ledger([{**self.entry, 'scanner': 'gitleaks', 'reason': 'pem_parser_marker'}])
        raw = [{'RuleID': 'example.rule', 'File': self.target, 'StartLine': 1}]
        self.assertEqual('PASS', security.secrets_report(raw, 42, self.root)['status'])
        for exit_code in (0, 1, 2, 127):
            self.assertEqual('FAIL', security.secrets_report(raw, exit_code, self.root)['status'])
        self.assertEqual('FAIL', security.secrets_report([], 42, self.root)['status'])

    def test_manifest_digest_requires_actual_file_and_exact_location(self) -> None:
        reviewed_paths: frozenset[str] = security.REVIEWED_MANIFEST_PATHS
        name = sorted(reviewed_paths)[0]
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text('SELECT 1;\n', encoding='utf-8')
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        manifest = self.root / '.github/trusted-source-v3-lab.sha256.json'
        manifest.write_text(json.dumps({
            'schema': 1, 'scope': 'LAB_ONLY_NO_PERMIT', 'files': {name: digest}
        }, indent=2) + '\n', encoding='utf-8')
        line = next(i for i, text in enumerate(manifest.read_text().splitlines(), 1) if digest in text)
        finding = {'RuleID': 'generic-api-key', 'File': '.github/trusted-source-v3-lab.sha256.json',
                   'StartLine': line}
        self.assertEqual('PASS', security.secrets_report([finding], 42, self.root)['status'])
        self.assertEqual('FAIL', security.secrets_report(
            [{**finding, 'StartLine': line + 1}], 42, self.root)['status'])
        path.write_text('SELECT 2;\n', encoding='utf-8')
        self.assertEqual('FAIL', security.secrets_report([finding], 42, self.root)['status'])


    def test_message_manifest_requires_reviewed_pair_and_source_bytes(self) -> None:
        location = '.github/trusted-source-v3-lab.sha256.json'
        manifest = self.root / location
        self.assertEqual(2, len(security.REVIEWED_MESSAGE_DIGESTS))
        for digest, relative in security.REVIEWED_MESSAGE_DIGESTS:
            with self.subTest(source=relative):
                source = self.root / relative
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_bytes((SCRIPTS.parents[1] / relative).read_bytes())
                self.assertEqual(digest, hashlib.sha256(source.read_bytes()).hexdigest())
                data = {'schema': 1, 'scope': 'LAB_ONLY_NO_PERMIT', 'files': {relative: digest}}
                manifest.write_text(json.dumps(data, indent=2) + '\n', encoding='utf-8')
                line = next(i for i, row in enumerate(manifest.read_text().splitlines(), 1) if digest in row)
                finding = {'RuleID': 'generic-api-key', 'File': location, 'StartLine': line}
                report = security.secrets_report([finding], 42, self.root)
                self.assertEqual('PASS', report['status'])
                self.assertEqual('verified_trusted_source_digest', report['reviewed_findings'][0]['reason'])
                self.assertEqual(1, len(report['findings']))
                for findings in ([finding, finding], [{**finding, 'RuleID': 'private-key'}],
                                 [{**finding, 'StartLine': line + 1}], [{**finding, 'File': relative}]):
                    self.assertEqual('FAIL', security.secrets_report(findings, 42, self.root)['status'])
                source.write_bytes(b'changed source\n')
                self.assertEqual('FAIL', security.secrets_report([finding], 42, self.root)['status'])
                changed = hashlib.sha256(source.read_bytes()).hexdigest()
                manifest.write_text(json.dumps({**data, 'files': {relative: changed}}, indent=2) + '\n',
                                    encoding='utf-8')
                self.assertEqual('FAIL', security.secrets_report([finding], 42, self.root)['status'])


class SnapshotTests(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.repo = self.root / 'repo'
        self.repo.mkdir()
        self.git('init', '-q')

    def git(self, *args: str) -> bytes:
        return subprocess.check_output(['git', *args], cwd=str(self.repo), stderr=subprocess.PIPE)

    def commit(self) -> None:
        self.git('add', '--all')
        self.git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                 'commit', '-qm', 'Snapshot fixture')

    def snapshot(self, destination: Path) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, '-B', str(SCRIPTS / 'create-security-snapshot.py'), str(destination)],
            cwd=str(self.repo), capture_output=True, text=True, timeout=30,
        )

    def test_exact_blobs_ignore_archive_and_checkout_transforms(self) -> None:
        (self.repo / '.gitattributes').write_bytes(
            b'*.cmd text eol=crlf\nexcluded.txt export-ignore\nversion.txt export-subst\n',
        )
        (self.repo / 'launch.cmd').write_bytes(b'@echo off\r\nexit /b 0\r\n')
        (self.repo / 'excluded.txt').write_bytes(b'fixture included despite export-ignore\n')
        (self.repo / 'version.txt').write_bytes(b'$Format:%H$\n')
        (self.repo / 'empty.bin').write_bytes(b'')
        (self.repo / 'binary.dat').write_bytes(b'\x00\xff\r\n')
        (self.repo / 'space name.txt').write_bytes(b'first\n')
        self.commit()
        tracked = self.git('ls-files', '-z').decode('utf-8').split('\0')
        expected = {name: self.git('show', 'HEAD:' + name) for name in tracked if name}
        self.assertIn(b'\n', expected['launch.cmd'])
        self.assertNotIn(b'\r\n', expected['launch.cmd'])
        (self.repo / 'launch.cmd').write_bytes(b'changed working tree')
        (self.repo / 'untracked.txt').write_bytes(b'not in commit')
        destination = self.root / 'scan'
        result = self.snapshot(destination)
        self.assertEqual(0, result.returncode, result.stderr)
        actual = {p.relative_to(destination).as_posix(): p.read_bytes()
                  for p in destination.rglob('*') if p.is_file()}
        self.assertEqual(expected, actual)
        self.assertFalse((destination / '.git').exists())

    def test_existing_destination_rejected_without_overwrite(self) -> None:
        (self.repo / 'file.txt').write_bytes(b'tracked')
        self.commit()
        destination = self.root / 'scan'
        destination.mkdir()
        prior = destination / 'file.txt'
        prior.write_bytes(b'preserve me')
        result = self.snapshot(destination)
        self.assertEqual(1, result.returncode)
        self.assertEqual(b'preserve me', prior.read_bytes())

    def test_symlink_rejected(self) -> None:
        (self.repo / 'file.txt').write_bytes(b'tracked')
        try:
            (self.repo / 'link.txt').symlink_to('file.txt')
        except OSError:
            self.skipTest('symlinks unavailable')
        self.commit()
        destination = self.root / 'scan'
        result = self.snapshot(destination)
        self.assertEqual(1, result.returncode)
        self.assertFalse(destination.exists())

    def test_submodule_entry_rejected(self) -> None:
        (self.repo / 'file.txt').write_bytes(b'tracked')
        self.commit()
        commit = self.git('rev-parse', 'HEAD').decode('ascii').strip()
        self.git('update-index', '--add', '--cacheinfo', '160000,' + commit + ',module')
        self.git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                 'commit', '-qm', 'Gitlink fixture')
        destination = self.root / 'scan'
        result = self.snapshot(destination)
        self.assertEqual(1, result.returncode)
        self.assertFalse(destination.exists())


def has_posix_tool(name: str) -> bool:
    if os.name != 'posix' or os.environ.get('PATH') == '':
        return False
    for directory in os.get_exec_path():
        candidate = Path(directory) / name
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return True
    return False


@unittest.skipUnless(os.name == 'posix', 'POSIX permissions required')
class ToolAvailabilityTests(unittest.TestCase):
    def test_only_executable_files_on_path_qualify(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, PATH=directory):
            tool = Path(directory) / 'fixture'
            self.assertFalse(has_posix_tool('fixture'))
            tool.mkdir()
            self.assertFalse(has_posix_tool('fixture'))
            tool.rmdir()
            tool.touch(mode=0o600)
            self.assertFalse(has_posix_tool('fixture'))
            tool.chmod(0o700)
            self.assertTrue(has_posix_tool('fixture'))


@unittest.skipUnless(has_posix_tool('bash'), 'POSIX Bash required')
class GitleaksLauncherTests(unittest.TestCase):
    IMAGES = {
        'linux/amd64': 'ghcr.io/gitleaks/gitleaks:v8.30.1@sha256:b109bc5f8f76a38196a3e413704fc5b9e3c32360bce4e4b603bd6f45b3721dbb',
        'linux/arm64': 'ghcr.io/gitleaks/gitleaks:v8.30.1@sha256:6b2d52241f9d176fc59e6e3b026ea52c98f390070587d9475d6ee2bc64941815',
    }

    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.repo = self.root / 'repo'
        self.repo.mkdir()
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.git('init', '-q')
        (self.repo / 'example.txt').write_text('fixture only\n', encoding='utf-8')
        ledger = self.repo / '.github/security/reviewed-findings.json'
        ledger.parent.mkdir(parents=True)
        ledger.write_text(json.dumps({'schema': 1, 'entries': []}), encoding='utf-8')
        self.git('add', '--all')
        self.git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                 'commit', '-qm', 'Fixture')
        scripts = self.repo / '.github/scripts'
        scripts.mkdir()
        for name in ('create-security-snapshot.py', 'independent-security.py'):
            shutil.copyfile(SCRIPTS / name, scripts / name)
        docker = self.bin / 'docker'
        docker.write_text('''#!/usr/bin/env python3
import json
import os
from pathlib import Path
import sys
args = sys.argv[1:]
with Path(os.environ['FAKE_DOCKER_TRACE']).open('a', encoding='utf-8') as trace:
    trace.write(json.dumps(args) + '\\n')
if args[0] == 'version':
    print(os.environ['FAKE_DOCKER_PLATFORM'])
    sys.exit(int(os.environ['FAKE_DOCKER_VERSION_EXIT']))
if args[0] == 'pull':
    sys.exit(int(os.environ['FAKE_DOCKER_PULL_EXIT']))
if args[0] == 'run':
    payload = os.environ.get('FAKE_DOCKER_REPORT')
    if payload is not None:
        mount = next(arg for arg in args if arg.endswith(':/out:rw'))
        (Path(mount[:-len(':/out:rw')]) / 'findings.json').write_text(payload, encoding='utf-8')
    print('PRIVATE_EXAMPLE', file=sys.stderr)
    sys.exit(int(os.environ['FAKE_DOCKER_RUN_EXIT']))
sys.exit(99)
''', encoding='utf-8')
        docker.chmod(0o755)

    def git(self, *args: str) -> bytes:
        return subprocess.check_output(['git', *args], cwd=str(self.repo), stderr=subprocess.PIPE)

    def launch(self, platform: str, *, scanner_exit: int = 0, raw: str | None = '[]',
               version_exit: int = 0, pull_exit: int = 0) -> tuple[
                   subprocess.CompletedProcess[str], Path, Path, list[list[str]]]:
        case = Path(tempfile.mkdtemp(dir=self.root))
        trace = case / 'docker.jsonl'
        work, reports = case / 'work', case / 'report'
        env = dict(os.environ, PATH=str(self.bin) + os.pathsep + os.environ['PATH'],
                   DOCKER_DEFAULT_PLATFORM='linux/386', FAKE_DOCKER_PLATFORM=platform,
                   FAKE_DOCKER_TRACE=str(trace), FAKE_DOCKER_RUN_EXIT=str(scanner_exit),
                   FAKE_DOCKER_VERSION_EXIT=str(version_exit), FAKE_DOCKER_PULL_EXIT=str(pull_exit))
        env.pop('FAKE_DOCKER_REPORT', None)
        if raw is not None:
            env['FAKE_DOCKER_REPORT'] = raw
        result = subprocess.run(
            ['bash', str(SCRIPTS / 'run-independent-secrets.sh'), str(work), str(reports)],
            env=env, cwd=str(self.repo), capture_output=True, text=True, timeout=30,
        )
        calls = [json.loads(line) for line in trace.read_text(encoding='utf-8').splitlines()]
        self.assertNotIn('PRIVATE_EXAMPLE', result.stdout + result.stderr)
        return result, work, reports, calls

    def test_native_platform_is_pinned_for_pull_and_run(self) -> None:
        for platform, image in self.IMAGES.items():
            with self.subTest(platform=platform):
                result, work, reports, calls = self.launch(platform)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertEqual(['version', '--format', '{{.Server.Os}}/{{.Server.Arch}}'], calls[0])
                self.assertEqual(['pull', '--platform', platform, image], calls[1])
                self.assertEqual([
                    'run', '--platform', platform, '--rm', '--network', 'none', '--read-only',
                    '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
                    '--tmpfs', '/tmp:rw,nosuid,nodev,size=128m,mode=1777',
                    '--user', f'{os.getuid()}:{os.getgid()}', '-e', 'HOME=/tmp',
                    '-v', str(work / 'source') + ':/src:ro',
                    '-v', str(work / 'raw') + ':/out:rw', '-w', '/src',
                    image, 'dir', '/src', '--redact=100', '--ignore-gitleaks-allow',
                    '--exit-code', '42', '--report-format', 'json', '--report-path', '/out/findings.json',
                ], calls[2])
                self.assertEqual(3, len(calls))
                self.assertEqual(platform, (reports / 'platform.txt').read_text().strip())
                self.assertEqual(image, (reports / 'image.txt').read_text().strip())
                self.assertEqual('0', (reports / 'scanner-exit.txt').read_text().strip())
                self.assertEqual('PASS', json.loads((reports / 'findings.json').read_text())['status'])
                self.assertEqual({'platform.txt', 'image.txt', 'scanner-exit.txt', 'findings.json'},
                                 {p.name for p in reports.iterdir()})

    def test_unsupported_or_malformed_platform_stops_before_pull(self) -> None:
        for platform in ('', 'linux/386', 'windows/amd64', 'linux/arm64/v8', 'linux/amd64\nlinux/arm64'):
            with self.subTest(platform=platform):
                result, work, reports, calls = self.launch(platform)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('unsupported Docker Engine platform', result.stderr)
                self.assertEqual(['version'], [call[0] for call in calls])
                self.assertFalse((work / 'source').exists())
                self.assertFalse((reports / 'findings.json').exists())

    def test_engine_query_failure_stops_before_pull(self) -> None:
        result, work, reports, calls = self.launch('linux/arm64', version_exit=1)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('cannot determine Docker Engine platform', result.stderr)
        self.assertEqual(['version'], [call[0] for call in calls])
        self.assertFalse((work / 'source').exists())
        self.assertFalse((reports / 'findings.json').exists())

    def test_pull_failure_never_runs_scanner(self) -> None:
        result, work, reports, calls = self.launch('linux/amd64', pull_exit=1)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(['version', 'pull'], [call[0] for call in calls])
        self.assertFalse((work / 'source').exists())
        self.assertFalse((reports / 'scanner-exit.txt').exists())
        self.assertFalse((reports / 'findings.json').exists())

    def test_runtime_failure_without_report_is_blocking_and_retains_exit(self) -> None:
        result, work, reports, calls = self.launch('linux/arm64', scanner_exit=2, raw=None)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('2', (reports / 'scanner-exit.txt').read_text().strip())
        self.assertIn('Gitleaks scanner exit: 2', result.stdout)
        self.assertIn('missing, incomplete or malformed scanner evidence', result.stderr)
        self.assertFalse((reports / 'findings.json').exists())
        self.assertIn('PRIVATE_EXAMPLE', (work / 'raw/scan.log').read_text())
        self.assertFalse((reports / 'scan.log').exists())
        self.assertEqual(['version', 'pull', 'run'], [call[0] for call in calls])

    def test_runtime_failure_with_empty_report_is_not_success(self) -> None:
        result, _, reports, _ = self.launch('linux/amd64', scanner_exit=2)
        self.assertNotEqual(0, result.returncode)
        report = json.loads((reports / 'findings.json').read_text())
        self.assertEqual('FAIL', report['status'])
        self.assertEqual(2, report['scanner_exit'])

    def test_missing_or_malformed_report_with_zero_exit_is_blocking(self) -> None:
        for raw in (None, '{broken'):
            with self.subTest(raw=raw):
                result, _, reports, _ = self.launch('linux/arm64', raw=raw)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual('0', (reports / 'scanner-exit.txt').read_text().strip())
                self.assertFalse((reports / 'findings.json').exists())

    def test_exit_42_with_exact_reviewed_finding_is_accepted(self) -> None:
        fixture = self.repo / 'example.txt'
        ledger = self.repo / '.github/security/reviewed-findings.json'
        ledger.write_text(json.dumps({'schema': 1, 'entries': [{
            'scanner': 'gitleaks', 'rule': 'example.rule', 'path': 'example.txt', 'line': 1,
            'content_sha256': hashlib.sha256(fixture.read_bytes()).hexdigest(),
            'reason': 'synthetic_idempotency_fixture',
        }]}), encoding='utf-8')
        self.git('add', '--', '.github/security/reviewed-findings.json')
        self.git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                 'commit', '-qm', 'Reviewed fixture')
        raw = json.dumps([{'RuleID': 'example.rule', 'File': '/src/example.txt', 'StartLine': 1}])
        result, _, reports, _ = self.launch('linux/arm64', scanner_exit=42, raw=raw)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads((reports / 'findings.json').read_text())
        self.assertEqual('PASS', report['status'])
        self.assertEqual(42, report['scanner_exit'])
        self.assertEqual(1, len(report['reviewed_findings']))
        self.assertEqual([], report['blocking_findings'])

    def test_exit_42_with_unknown_finding_is_blocking(self) -> None:
        raw = json.dumps([{'RuleID': 'example.rule', 'File': '/src/example.txt',
                           'StartLine': 1, 'Secret': 'PRIVATE_EXAMPLE'}])
        result, _, reports, _ = self.launch('linux/arm64', scanner_exit=42, raw=raw)
        self.assertNotEqual(0, result.returncode)
        report = json.loads((reports / 'findings.json').read_text())
        self.assertEqual('FAIL', report['status'])
        self.assertEqual(42, report['scanner_exit'])
        self.assertEqual(1, len(report['blocking_findings']))
        self.assertNotIn('PRIVATE_EXAMPLE', json.dumps(report))


@unittest.skipUnless(has_posix_tool('bash') and has_posix_tool('sha256sum'),
                     'POSIX Bash and GNU SHA-256 required')
class SastLauncherTests(unittest.TestCase):
    PACKS = ('javascript', 'typescript', 'github-actions', 'default', 'java')

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.repo = self.root / 'repo'
        self.repo.mkdir()
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.work = self.root / 'work'
        self.report = self.root / 'report'
        self.trace = self.root / 'docker.jsonl'
        subprocess.run(['git', 'init', '-q'], cwd=self.repo, check=True)
        self.target = 'frontend/Example.ts'
        source = self.repo / self.target
        source.parent.mkdir()
        source.write_text('export const fixture = 1;\n', encoding='utf-8')
        for target in ('backend/Example.java', 'attestation-service/Example.java'):
            java = self.repo / target
            java.parent.mkdir()
            java.write_text('class Example {}\n', encoding='utf-8')
        subprocess.run(['git', 'add', '--', self.target, 'backend/Example.java',
                        'attestation-service/Example.java'], cwd=self.repo, check=True)
        scripts = self.repo / '.github/scripts'
        scripts.mkdir(parents=True)
        shutil.copyfile(SCRIPTS / 'independent-security.py', scripts / 'independent-security.py')
        self.lock = self.repo / '.github/security/semgrep-rules.sha256'
        self.lock.parent.mkdir()
        (self.lock.parent / 'reviewed-findings.json').write_text(
            json.dumps({'schema': 1, 'entries': []}), encoding='utf-8')
        self.digests = {
            pack: hashlib.sha256((pack + '\n').encode()).hexdigest() for pack in self.PACKS
        }
        self.lock.write_text(''.join(f'{self.digests[p]}  {p}.yml\n' for p in self.PACKS),
                             encoding='utf-8')
        self.rules = self.lock.parent / 'semgrep-rules'
        self.rules.mkdir()
        for pack in self.PACKS:
            (self.rules / f'{pack}.yml').write_text(pack + '\n', encoding='utf-8')
        # A registry request must never be attempted, even if a rule is missing.
        self.curl_trace = self.root / 'curl-attempt'
        curl = self.bin / 'curl'
        curl.write_text('''#!/usr/bin/env python3
import os
from pathlib import Path
Path(os.environ['FAKE_CURL_TRACE']).touch()
raise SystemExit(99)
''', encoding='utf-8')
        curl.chmod(0o755)
        docker = self.bin / 'docker'
        docker.write_text('''#!/usr/bin/env python3
import json
import os
from pathlib import Path
import sys
args = sys.argv[1:]
with Path(os.environ['FAKE_DOCKER_TRACE']).open('a', encoding='utf-8') as trace:
    trace.write(json.dumps(args) + '\\n')
if args[0] == 'pull':
    sys.exit(0)
if args[:2] == ['image', 'inspect']:
    print('sha256:' + 'a' * 64 if args[3] == '{{.Id}}' else '[]')
    sys.exit(0)
if args[0] == 'run' and '--version' in args:
    print('1.189.0')
    sys.exit(0)
if args[0] == 'run':
    mount = next(arg for arg in args if arg.endswith(':/out:rw'))
    if os.environ.get('FAIL_SCAN') != '1':
        files = args[args.index('/out/findings.json') + 1:]
        (Path(mount[:-len(':/out:rw')]) / 'findings.json').write_text(
            json.dumps({'paths': {'scanned': files}, 'results': [], 'errors': []}),
            encoding='utf-8')
        sys.exit(0)
    print('PRIVATE_EXAMPLE', file=sys.stderr)
    sys.exit(2)
sys.exit(99)
''', encoding='utf-8')
        docker.chmod(0o755)

    def launch(self, scope='frontend-and-workflows', **overrides):
        env = dict(os.environ, PATH=str(self.bin) + os.pathsep + os.environ['PATH'],
                   FAKE_DOCKER_TRACE=str(self.trace), FAKE_CURL_TRACE=str(self.curl_trace))
        env.pop('FAIL_SCAN', None)
        env.update(overrides)
        result = subprocess.run(
            ['bash', str(SCRIPTS / 'run-independent-sast.sh'), scope,
             str(self.work), str(self.report)], cwd=self.repo, env=env,
            capture_output=True, text=True, timeout=30)
        status = json.loads((self.report / 'run-status.json').read_text(encoding='utf-8'))
        self.assertFalse(self.curl_trace.exists())
        return result, status

    def test_digest_drift_fails_before_docker_and_exports_only_public_metadata(self):
        (self.rules / 'github-actions.yml').write_bytes(b'github-actions\nchanged\n')
        result, status = self.launch()
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('FAIL', status['status'])
        self.assertEqual('rule-digest', status['stage'])
        self.assertEqual('github-actions', status['rule_pack'])
        self.assertEqual(self.digests['github-actions'], status['expected_sha256'])
        self.assertEqual(hashlib.sha256(b'github-actions\nchanged\n').hexdigest(),
                         status['observed_sha256'])
        self.assertIsNone(status['scanner_exit'])
        self.assertFalse(self.trace.exists())
        self.assertEqual({'run-status.json'}, {p.name for p in self.report.iterdir()})

    def test_missing_rule_reports_stage_and_stays_blocking(self):
        (self.rules / 'typescript.yml').unlink()
        result, status = self.launch()
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('FAIL', status['status'])
        self.assertEqual('rule-source', status['stage'])
        self.assertEqual('typescript', status['rule_pack'])
        self.assertEqual('', status['observed_sha256'])
        self.assertFalse(self.trace.exists())

    def test_symlink_rule_is_rejected_even_with_matching_bytes(self):
        rule = self.rules / 'default.yml'
        other = self.root / 'default.yml'
        rule.rename(other)
        rule.symlink_to(other)
        result, status = self.launch()
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('rule-source', status['stage'])
        self.assertEqual('default', status['rule_pack'])
        self.assertFalse(self.trace.exists())

    def test_reused_work_directory_cannot_supply_extra_rules(self):
        (self.work / 'rules').mkdir(parents=True)
        (self.work / 'rules' / 'unreviewed.yml').write_text('extra', encoding='utf-8')
        result, status = self.launch()
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('prepare', status['stage'])
        self.assertFalse(self.trace.exists())

    def test_backend_scope_copies_only_java(self):
        result, status = self.launch('backend-java')
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual('PASS', status['status'])
        self.assertEqual({'java.yml'}, {p.name for p in (self.work / 'rules').iterdir()})

    def test_attestation_scope_copies_only_java(self):
        result, status = self.launch('attestation-java')
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual('PASS', status['status'])
        self.assertEqual({'java.yml'}, {p.name for p in (self.work / 'rules').iterdir()})

    def test_duplicate_lock_entry_fails_before_copy_or_docker(self):
        with self.lock.open('a', encoding='utf-8') as lock:
            lock.write(f'{self.digests["javascript"]}  javascript.yml\n')
        result, status = self.launch()
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('rule-lock', status['stage'])
        self.assertEqual('FAIL', status['status'])
        self.assertFalse(self.trace.exists())
        self.assertFalse((self.work / 'rules/javascript.yml').exists())

    def test_complete_scanner_and_validator_are_required_for_pass(self):
        result, status = self.launch()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual('PASS', status['status'])
        self.assertEqual('complete', status['stage'])
        self.assertEqual(0, status['scanner_exit'])
        evidence = json.loads((self.report / 'findings.json').read_text(encoding='utf-8'))
        self.assertEqual('PASS', evidence['status'])
        expected = {p + '.yml' for p in self.PACKS if p != 'java'}
        self.assertEqual(expected, {p.name for p in (self.work / 'rules').iterdir()})
        self.assertEqual(expected, {line.split()[-1] for line in
                                    (self.report / 'rules.sha256').read_text().splitlines()})

    def test_scanner_crash_without_json_is_blocking_and_reported(self):
        result, status = self.launch(FAIL_SCAN='1')
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('FAIL', status['status'])
        self.assertEqual('report-validation', status['stage'])
        self.assertEqual(2, status['scanner_exit'])
        self.assertNotIn('PRIVATE_EXAMPLE', result.stdout + result.stderr)
        self.assertIn('PRIVATE_EXAMPLE', (self.work / 'raw/scan.log').read_text(encoding='utf-8'))
        self.assertFalse((self.report / 'findings.json').exists())
        self.assertFalse((self.report / 'scan.log').exists())


class ReviewedRuleSnapshotTests(unittest.TestCase):
    PACKS: tuple[str, ...] = ('default.yml', 'github-actions.yml', 'java.yml', 'javascript.yml', 'typescript.yml')

    def setUp(self) -> None:
        spec = importlib.util.spec_from_file_location(
            'restore_rules', SCRIPTS / 'restore-reviewed-semgrep-rules.py')
        if spec is None or spec.loader is None:
            raise ImportError('Cannot load rule snapshot restorer')
        self.restorer = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.restorer)
        self.assertEqual(frozenset(self.PACKS), self.restorer.PACKS)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.security = self.root / '.github/security'
        self.destination = self.security / 'semgrep-rules'
        self.destination.mkdir(parents=True)
        self.source = self.root / 'old-scan'
        self.source.mkdir()
        self.lock = self.security / 'semgrep-rules.sha256'
        entries = []
        for name in self.PACKS:
            data = (name + '\r\n').encode()
            (self.source / name).write_bytes(data)
            entries.append(f'{hashlib.sha256(data).hexdigest()}  {name}\n')
        self.lock.write_text(''.join(entries), encoding='ascii')
        self.original_lock = self.lock.read_bytes()

    def test_complete_snapshot_preserves_raw_bytes_and_lock(self):
        self.assertEqual(5, self.restorer.restore(self.root, [self.source]))
        self.assertEqual(self.original_lock, self.lock.read_bytes())
        for name in self.PACKS:
            self.assertEqual((self.source / name).read_bytes(),
                             (self.destination / name).read_bytes())
        self.assertEqual(5, self.restorer.restore(self.root, [], verify_only=True))

    def test_mismatch_refuses_partial_import(self):
        (self.source / 'default.yml').write_bytes(b'changed')
        with self.assertRaisesRegex(ValueError, 'default.yml'):
            self.restorer.restore(self.root, [self.source])
        self.assertEqual([], list(self.destination.iterdir()))
        self.assertEqual(self.original_lock, self.lock.read_bytes())

    def test_wrong_existing_bytes_never_overwritten(self):
        existing = self.destination / 'java.yml'
        existing.write_bytes(b'changed')
        with self.assertRaisesRegex(ValueError, 'java.yml'):
            self.restorer.restore(self.root, [self.source])
        self.assertEqual(b'changed', existing.read_bytes())
        self.assertEqual([existing], list(self.destination.iterdir()))

    def test_invalid_lock_is_rejected_before_copy(self):
        with self.lock.open('ab') as stream:
            stream.write(self.original_lock.splitlines()[0] + b'\n')
        with self.assertRaisesRegex(ValueError, 'duplicate'):
            self.restorer.restore(self.root, [self.source])
        self.assertEqual([], list(self.destination.iterdir()))

    def test_lock_requires_exactly_two_ascii_spaces(self):
        for separator in (b'', b' ', b'   ', b'\t', b' \t', b'\t '):
            with self.subTest(separator=separator):
                self.lock.write_bytes(self.original_lock.replace(b'  ', separator, 1))
                with self.assertRaisesRegex(ValueError, 'Malformed rule lock'):
                    self.restorer.load_lock(self.lock)

    def test_verify_only_never_restores_missing_file(self):
        with self.assertRaisesRegex(ValueError, 'No exact reviewed bytes'):
            self.restorer.restore(self.root, [self.source], verify_only=True)
        self.assertEqual([], list(self.destination.iterdir()))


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
        trivy = [block for block in blocks if re.search(r'(?m)^\s+uses: aquasecurity/trivy-action@[0-9a-f]{40} # v0\.36\.0\s*$', block)]
        gates = [block for block in trivy if "exit-code: '1'" in block]
        self.assertEqual(2, len(gates))
        for gate in gates:
            self.assertIn('version: v0.76.2', gate)
            self.assertNotIn('if:', gate)
        for terms in (('scanners: vuln', 'severity: HIGH,CRITICAL', 'ignore-unfixed: true'),
                      ('scanners: vuln', 'severity: CRITICAL', 'ignore-unfixed: false')):
            self.assertTrue(any(all(term in gate for term in terms) for gate in gates))
        self.assertNotIn('scanners: secret', next(block for block in trivy if 'format: sarif' in block))
        secret = [block for block in blocks if 'run-trivy-secret-gate.sh' in block]
        self.assertEqual(1, len(secret))
        self.assertIn('bash .github/scripts/run-trivy-secret-gate.sh "$RUNNER_TEMP/safeai-trivy-secret-report.json"', secret[0])
        self.assertNotIn('if:', secret[0])
        self.assertIn('${{ runner.temp }}/safeai-trivy-secret-report.json', self.workflow)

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
