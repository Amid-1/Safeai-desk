#!/usr/bin/env python3
"""Fail-closed private CI report checks. Raw findings remain in runner scratch."""
from __future__ import annotations

import argparse
from collections.abc import Mapping
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
from urllib.parse import unquote

SAST_SUFFIXES = {
    'backend-java': (('.java', '.kt'), ('backend/', 'infra/')),
    'attestation-java': (('.java', '.kt'), ('attestation-service/',)),
    'frontend-and-workflows': (('.js', '.jsx', '.ts', '.tsx', '.mjs', '.cjs', '.html', '.yml', '.yaml'),
                               ('frontend/', 'backend/', 'e2e/', 'scripts/', 'infra/', '.github/workflows/')),
}


def require(ok: bool, message: str) -> None:
    if not ok:
        raise ValueError(message)


def json_object(value: object, message: str) -> dict[str, object]:
    """Validate a JSON object and establish the type of its keys and values."""
    if not isinstance(value, dict):
        raise ValueError(message)
    result: dict[str, object] = {}
    for key, child in value.items():
        if not isinstance(key, str):
            raise ValueError(message)
        result[key] = child
    return result


def json_array(value: object, message: str) -> list[object]:
    if not isinstance(value, list):
        raise ValueError(message)
    return list(value)


def json_text(value: object, message: str) -> str:
    if not isinstance(value, str) or not value:
        raise ValueError(message)
    return value


def load_json(path: Path) -> object:
    def unique(pairs: list[tuple[str, object]]) -> dict[str, object]:
        data: dict[str, object] = {}
        for key, value in pairs:
            require(key not in data, 'Duplicate JSON key')
            data[key] = value
        return data
    return json.loads(path.read_text(encoding='utf-8'), object_pairs_hook=unique)


def relative_path(value: object) -> str:
    text = json_text(value, 'Missing report path')
    if text.startswith('/src/'):
        text = text[len('/src/'):]
    path = PurePosixPath(text)
    require(bool(path.parts) and not path.is_absolute() and '..' not in path.parts, 'Unexpected report path')
    return path.as_posix()


def finding_location(rule: object, path: object, line: object) -> dict[str, str | int]:
    name = json_text(rule, 'Missing finding rule')
    if not isinstance(line, int) or type(line) is not int or line <= 0:
        raise ValueError('Invalid finding line')
    return {'rule': name, 'path': relative_path(path), 'line': line}


def targets(root: Path, scope: str) -> list[str]:
    suffixes, prefixes = SAST_SUFFIXES[scope]
    raw = subprocess.check_output(['git', 'ls-files', '-z'], cwd=root)
    selected = []
    for data in raw.split(b'\0'):
        if not data:
            continue
        name = data.decode('utf-8')
        if (name.startswith(prefixes) and name.endswith(suffixes)
                and (not name.endswith(('.yml', '.yaml')) or name.startswith('.github/workflows/'))):
            path = root / relative_path(name)
            require(path.is_file() and not path.is_symlink(), 'Missing or symlinked SAST target')
            require(path.resolve().is_relative_to(root.resolve()), 'SAST target outside checkout')
            selected.append(name)
    require(bool(selected) and len(selected) == len(set(selected)), 'Empty or duplicate SAST target set')
    return sorted(selected)


# Reviewed findings are not hidden from the report. An exact whole-file SHA-256,
# rule and location bind each disposition; new or changed findings remain blocking.
REASONS = frozenset({
    'semgrep_multiline_detection_pattern',
    'semgrep_public_slack_sample',
    'pem_parser_marker', 'invalid_pem_fixture', 'synthetic_idempotency_fixture',
    'synthetic_uuid_fixture', 'deliberately_invalid_token_example', 'invalid_pem_template',
    'public_signature_verification_vector', 'bound_prepared_statement',
    'loopback_negative_test', 'loopback_port_reservation',
})
REVIEWED_MANIFEST_PATHS = frozenset({
    'backend/src/main/resources/db/migration/V12__enforce_tenant_and_refresh_token_integrity.sql',
    'backend/src/main/resources/db/migration/V25__organization_auth_version.sql',
})
# These two source digests were independently verified against the accepted V114 tree.
# Even a consistent edit to both source and manifest needs a new review.
REVIEWED_MESSAGE_DIGESTS = frozenset({
    ('77763ccc7678868e5f8daff07101c1b6edbedeb09803c04cf7fef62f755a95fb',
     '.github/scripts/run-message-api-acceptance.sh'),
    ('3c14b8b6be5f16eebf5d9c075284da6fefae4b4389e9aae2082aea4571687276',
     'backend/src/test/java/ru/safeai/gateway/chat/service/MessageErasureAccessTest.java'),
})
GITLEAKS_FINDINGS_EXIT = 42
TRIVY_FINDINGS_EXIT = 42


def checked_file(root: Path, relative: str) -> Path:
    require(relative == relative_path(relative), 'Noncanonical reviewed path')
    path = root
    for part in PurePosixPath(relative).parts:
        path = path / part
        require(not path.is_symlink(), 'Symlink in reviewed evidence')
    require(path.is_file() and path.resolve().is_relative_to(root.resolve()), 'Missing reviewed evidence')
    return path


def finding_key(row: Mapping[str, object]) -> tuple[str, str, int]:
    location = finding_location(row['rule'], row['path'], row['line'])
    return str(location['rule']), str(location['path']), int(location['line'])


def reviewed_entries(root: Path, scanner: str) -> dict[tuple[str, str, int], tuple[str, str]]:
    raw = json_object(load_json(checked_file(root, '.github/security/reviewed-findings.json')),
                      'Invalid reviewed finding ledger')
    require(set(raw) == {'schema', 'entries'} and type(raw['schema']) is int and raw['schema'] == 1,
            'Unexpected reviewed finding schema')
    entries: dict[tuple[str, str, int], tuple[str, str]] = {}
    seen: set[tuple[str, str, str, int]] = set()
    for value in json_array(raw['entries'], 'Invalid reviewed finding entries'):
        row = json_object(value, 'Invalid reviewed finding entry')
        require(set(row) == {'scanner', 'rule', 'path', 'line', 'content_sha256', 'reason'},
                'Unexpected reviewed finding fields')
        scan = json_text(row['scanner'], 'Invalid reviewed scanner')
        require(scan in ('sast', 'gitleaks', 'trivy'), 'Unexpected reviewed scanner')
        reason = json_text(row['reason'], 'Invalid reviewed reason')
        require(reason in REASONS, 'Unknown reviewed reason')
        digest = json_text(row['content_sha256'], 'Invalid reviewed SHA-256')
        require(re.fullmatch(r'[0-9a-f]{64}', digest) is not None, 'Invalid reviewed SHA-256')
        key = finding_key(row)
        review_key: tuple[str, str, str, int] = (scan, key[0], key[1], key[2])
        require(key[1] == row['path'] and review_key not in seen, 'Duplicate or noncanonical review')
        seen.add(review_key)
        if scan == scanner:
            entries[key] = (digest, reason)
    return entries


def proven_manifest_digest(root: Path, finding: tuple[str, str, int]) -> bool:
    rule, path, number = finding
    if rule != 'generic-api-key' or path != '.github/trusted-source-v3-lab.sha256.json':
        return False
    try:
        manifest = checked_file(root, path)
        lines = manifest.read_text(encoding='utf-8').splitlines()
        if not 1 <= number <= len(lines):
            return False
        match = re.fullmatch(r'\s*"([A-Za-z0-9._/-]+)":\s*"([0-9a-f]{64})",?\s*', lines[number - 1])
        if match is None:
            return False
        if match[1] not in REVIEWED_MANIFEST_PATHS and (match[2], match[1]) not in REVIEWED_MESSAGE_DIGESTS:
            return False
        raw = json_object(load_json(manifest), 'Invalid trusted source manifest')
        if (set(raw) != {'schema', 'scope', 'files'} or type(raw['schema']) is not int
                or raw['schema'] != 1 or raw['scope'] != 'LAB_ONLY_NO_PERMIT'):
            return False
        files = json_object(raw['files'], 'Invalid trusted source hashes')
        return (files.get(match[1]) == match[2]
                and hashlib.sha256(checked_file(root, match[1]).read_bytes()).hexdigest() == match[2])
    except (OSError, ValueError, TypeError, KeyError):
        return False


def classify_findings(findings: list[dict[str, str | int]], root: Path | None,
                      scanner: str) -> tuple[list[dict[str, str | int]], list[dict[str, str | int]]]:
    if root is None:
        return [], list(findings)
    entries = reviewed_entries(root, scanner)
    approved: list[dict[str, str | int]] = []
    blocking: list[dict[str, str | int]] = []
    seen: set[tuple[str, str, int]] = set()
    for row in findings:
        key = finding_key(row)
        if key in seen:
            blocking.append(row)
            continue
        seen.add(key)
        disposition = entries.get(key)
        if disposition is not None:
            digest, reason = disposition
            try:
                if hashlib.sha256(checked_file(root, key[1]).read_bytes()).hexdigest() == digest:
                    approved.append({**row, 'reason': reason})
                    continue
            except (OSError, ValueError):
                pass
        if scanner == 'gitleaks' and proven_manifest_digest(root, key):
            approved.append({**row, 'reason': 'verified_trusted_source_digest'})
            continue
        blocking.append(row)
    return approved, blocking


ERROR_TYPES = frozenset({
    'Timeout', 'ParseError', 'PartialParsing', 'LexicalError', 'SyntaxError',
    'InternalError', 'FatalError', 'InvalidRuleSchema', 'InvalidRule', 'MatchingError',
    'RuleParseError', 'SemgrepError', 'OutOfMemory', 'TooManyMatches',
})


def error_diagnostics(errors: list[object], expected_targets: set[str]) -> list[dict[str, str]]:
    diagnostics: list[dict[str, str]] = []
    for value in errors:
        row = json_object(value, 'Malformed scanner error')
        kind = row.get('type')
        if isinstance(kind, list) and kind:
            kind = kind[0]
        level = row.get('level')
        item = {'type': kind if isinstance(kind, str) and kind in ERROR_TYPES else 'other',
                'level': level if isinstance(level, str) and level in ('error', 'warn', 'warning', 'info') else 'other'}
        path = row.get('path')
        if isinstance(path, str) and path:
            try:
                relative = relative_path(path)
                if relative in expected_targets:
                    item['path'] = relative
            except ValueError:
                pass
        diagnostics.append(item)
    return diagnostics


def sast_report(raw: object, expected: list[str], exit_code: int,
                source_root: Path | None = None) -> dict[str, object]:
    report = json_object(raw, 'Invalid Semgrep report')
    paths = json_object(report.get('paths'), 'Missing scanned path inventory')
    scanned_paths = json_array(paths.get('scanned'), 'Missing scanned path inventory')
    scanned = {relative_path(path) for path in scanned_paths}
    target_set = set(expected)
    require(bool(target_set) and len(target_set) == len(expected), 'Empty or duplicate expected targets')
    results = json_array(report.get('results'), 'Missing Semgrep findings or errors')
    errors = json_array(report.get('errors'), 'Missing Semgrep findings or errors')
    findings = []
    for value in results:
        row = json_object(value, 'Malformed Semgrep finding')
        start = json_object(row.get('start'), 'Malformed Semgrep finding')
        path = relative_path(row['path'])
        require(path in target_set, 'Finding outside reviewed scope')
        findings.append(finding_location(row['check_id'], path, start['line']))
    missing = sorted(target_set - scanned)
    unexpected = sorted(scanned - target_set)
    approved, blocking = classify_findings(findings, source_root, 'sast')
    consistent_exit = exit_code == (1 if findings else 0)
    passed = consistent_exit and not blocking and not errors and not missing and not unexpected
    return {'status': 'PASS' if passed else 'FAIL', 'scanner_exit': exit_code,
            'targets': len(target_set), 'scanned': len(scanned), 'errors': len(errors),
            'error_diagnostics': error_diagnostics(errors, target_set),
            'missing': missing, 'unexpected': unexpected, 'findings': findings,
            'reviewed_findings': approved, 'blocking_findings': blocking}


def sbom_packages(raw: object) -> set[tuple[str, str, str]]:
    report = json_object(raw, 'Not a CycloneDX SBOM')
    require(report.get('bomFormat') == 'CycloneDX', 'Not a CycloneDX SBOM')
    entries = json_array(report.get('components'), 'Empty dependency inventory')
    require(bool(entries), 'Empty dependency inventory')
    result: set[tuple[str, str, str]] = set()
    for value in entries:
        row = json_object(value, 'Malformed SBOM component')
        purl = json_text(row.get('purl'), 'Missing component package URL')
        require(purl.startswith('pkg:'), 'Missing component package URL')
        without_qualifiers = purl.split('?', 1)[0].split('#', 1)[0][4:]
        ecosystem, _, name_version = without_qualifiers.partition('/')
        name, sep, version = name_version.rpartition('@')
        require(bool(sep and name and version), 'Package URL missing exact name/version')
        name, version = unquote(name), unquote(version)
        if ecosystem == 'maven':
            group, slash, artifact = name.partition('/')
            require(bool(slash and group and artifact) and '/' not in artifact, 'Malformed Maven purl')
            result.add(('Maven', group + ':' + artifact, version))
        elif ecosystem == 'npm':
            result.add(('npm', name, version))
        else:
            raise ValueError('Unexpected SBOM ecosystem')
    require(bool(result), 'No packages to scan')
    return result


def osv_report(raw: object, expected: set[tuple[str, str, str]], exit_code: int) -> dict[str, object]:
    require(bool(expected), 'Empty expected dependency inventory')
    report = json_object(raw, 'Missing OSV results')
    results = json_array(report.get('results'), 'Missing OSV results')
    scanned: set[tuple[str, str, str]] = set()
    findings = []
    for source_value in results:
        source = json_object(source_value, 'Malformed OSV source')
        packages = json_array(source.get('packages'), 'Malformed OSV source')
        for item_value in packages:
            item = json_object(item_value, 'Missing OSV package')
            pkg = json_object(item.get('package'), 'Missing OSV package')
            key = (
                json_text(pkg.get('ecosystem'), 'Missing OSV package fields'),
                json_text(pkg.get('name'), 'Missing OSV package fields'),
                json_text(pkg.get('version'), 'Missing OSV package fields'),
            )
            scanned.add(key)
            vulns = json_array(item.get('vulnerabilities', []), 'Malformed OSV vulnerabilities')
            for vuln_value in vulns:
                vuln = json_object(vuln_value, 'Malformed OSV vulnerability')
                advisory = json_text(vuln.get('id'), 'Malformed OSV vulnerability')
                findings.append({'ecosystem': key[0], 'name': key[1], 'version': key[2], 'id': advisory})
    missing = sorted(expected - scanned)
    # Extra packages do not exempt any findings; a missing package is always blocking.
    passed = exit_code == 0 and not missing and not findings
    return {'status': 'PASS' if passed else 'FAIL', 'scanner_exit': exit_code,
            'expected_packages': len(expected), 'scanned_packages': len(scanned),
            'missing': missing, 'findings': findings}


def secrets_report(raw: object, exit_code: int,
                   source_root: Path | None = None) -> dict[str, object]:
    results = json_array(raw, 'Missing Gitleaks finding list')
    findings = []
    for value in results:
        row = json_object(value, 'Malformed Gitleaks finding')
        # Never pass matched text, secret, author, email, message or raw scanner output.
        findings.append(finding_location(row['RuleID'], row['File'], row['StartLine']))
    approved, blocking = classify_findings(findings, source_root, 'gitleaks')
    consistent_exit = exit_code == (GITLEAKS_FINDINGS_EXIT if findings else 0)
    passed = consistent_exit and not blocking
    return {'status': 'PASS' if passed else 'FAIL', 'scanner_exit': exit_code,
            'findings': findings, 'reviewed_findings': approved, 'blocking_findings': blocking}


class TrivyEvidenceError(ValueError):
    """Only fixed diagnostic codes, never scanner-controlled data."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


def require_trivy(ok: bool, code: str) -> None:
    if not ok:
        raise TrivyEvidenceError(code)


def trivy_secrets_report(raw: object, exit_code: int,
                         source_root: Path | None = None, *,
                         expected_commit: str) -> dict[str, object]:
    report = json_object(raw, 'Invalid Trivy report')
    require_trivy(type(report.get('SchemaVersion')) is int
                  and report['SchemaVersion'] == 2, 'unexpected-schema')
    # Since Trivy 0.68, fs scans of Git worktrees are reported as repository
    # artifacts. Bind the report to the checkout HEAD, not an arbitrary repo.
    # This gate always scans the Git checkout, not a non-Git directory.
    require_trivy(report.get('ArtifactType') == 'repository', 'unexpected-artifact-type')
    expected_names = {'.'}
    if source_root is not None:
        expected_names.add(str(source_root.resolve()))
    name = report.get('ArtifactName')
    require_trivy(isinstance(name, str) and name in expected_names, 'unexpected-artifact-name')
    require_trivy(isinstance(expected_commit, str)
                  and re.fullmatch(r'[0-9a-f]{40}|[0-9a-f]{64}', expected_commit) is not None,
                  'invalid-expected-commit')
    metadata = report.get('Metadata')
    require_trivy(isinstance(metadata, dict), 'missing-repository-metadata')
    # Narrow the type for static analysis as well as runtime validation.
    metadata = json_object(metadata, 'Invalid Trivy repository metadata')
    require_trivy(metadata.get('Commit') == expected_commit, 'repository-commit-mismatch')
    single_line: list[dict[str, str | int]] = []
    multiline: list[dict[str, str | int]] = []
    findings: list[dict[str, str | int]] = []
    # Trivy may omit Results altogether for a clean filesystem scan.
    for value in json_array(report.get('Results', []), 'Invalid Trivy results'):
        result = json_object(value, 'Malformed Trivy result')
        rows = json_array(result.get('Secrets', []), 'Malformed Trivy secrets')
        if rows:
            require(result.get('Class') == 'secret', 'Unexpected Trivy result class')
        for item in rows:
            row = json_object(item, 'Malformed Trivy secret')
            finding = finding_location(row['RuleID'], result['Target'], row['StartLine'])
            end = row['EndLine']
            if not isinstance(end, int) or type(end) is not int:
                raise ValueError('Invalid Trivy line range')
            require(end >= int(finding['line']), 'Invalid Trivy line range')
            findings.append(finding)
            # A single-line reviewed secret must not qualify a larger match.
            (single_line if end == finding['line'] else multiline).append(finding)

    reviewed, blocking = classify_findings(single_line, source_root, 'trivy')
    blocking.extend(multiline)
    consistent_exit = exit_code == (TRIVY_FINDINGS_EXIT if findings else 0)
    return {
        'status': 'PASS' if consistent_exit and not blocking else 'FAIL',
        'scanner_exit': exit_code, 'artifact_type': 'repository', 'commit': expected_commit,
        'reason': ('scanner-exit-mismatch' if not consistent_exit else
                   'unreviewed-findings' if blocking else ''),
        'findings': findings, 'reviewed_findings': reviewed, 'blocking_findings': blocking,
    }


def trivy_report_failure(output: Path, exit_code: int, code: str) -> int:
    # Preserve a safe diagnostic even if the raw report is missing or malformed.
    summary = {'status': 'FAIL', 'stage': 'report', 'scanner_exit': exit_code, 'reason': code}
    try:
        output.write_text(json.dumps(summary) + '\n', encoding='utf-8')
    except OSError:
        pass  # The job still fails; the fixed code remains visible in CI.
    print(f'TRIVY-SECRETS: FAIL; stage=report; reason={code}; scanner_exit={exit_code}',
          file=sys.stderr)
    return 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    target = commands.add_parser('targets')
    target.add_argument('scope', choices=SAST_SUFFIXES)
    target.add_argument('output', type=Path)
    for command in ('sast', 'osv', 'secrets', 'trivy-secrets'):
        p = commands.add_parser(command)
        p.add_argument('raw', type=Path)
        p.add_argument('output', type=Path)
        p.add_argument('exit_code', type=int)
        if command in ('sast', 'osv'):
            p.add_argument('inventory', type=Path)
        if command in ('sast', 'secrets', 'trivy-secrets'):
            p.add_argument('--source-root', type=Path, required=command == 'trivy-secrets')
        if command == 'trivy-secrets':
            p.add_argument('--expected-commit', required=True)
    args = parser.parse_args()
    try:
        if args.command == 'targets':
            args.output.write_text(json.dumps(targets(Path.cwd(), args.scope)) + '\n', encoding='utf-8')
            return 0
        if args.command == 'trivy-secrets':
            try:
                raw = load_json(args.raw)
            except FileNotFoundError:
                return trivy_report_failure(args.output, args.exit_code, 'missing-report')
            except (OSError, ValueError):
                return trivy_report_failure(args.output, args.exit_code, 'invalid-report-json')
        else:
            raw = load_json(args.raw)
        if args.command == 'sast':
            entries = json_array(load_json(args.inventory), 'Invalid target inventory')
            inventory = [json_text(entry, 'Invalid target inventory') for entry in entries]
            report = sast_report(raw, inventory, args.exit_code, args.source_root)
        elif args.command == 'osv':
            report = osv_report(raw, sbom_packages(load_json(args.inventory)), args.exit_code)
        elif args.command == 'trivy-secrets':
            report = trivy_secrets_report(raw, args.exit_code, args.source_root,
                                           expected_commit=args.expected_commit)
        else:
            report = secrets_report(raw, args.exit_code, args.source_root)
        status = json_text(report['status'], 'Invalid report status')
        require(status in ('PASS', 'FAIL'), 'Invalid report status')
        args.output.write_text(json.dumps(report, indent=2, ensure_ascii=True) + '\n', encoding='utf-8')
        print(f'{args.command.upper()}: {status}; scanner exit {args.exit_code}')
        return int(status != 'PASS')
    except TrivyEvidenceError as error:
        return trivy_report_failure(args.output, args.exit_code, error.code)
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError):
        # Do not expose malformed/raw report content or arbitrary tool diagnostics.
        if args.command == 'trivy-secrets':
            return trivy_report_failure(args.output, args.exit_code, 'malformed-evidence')
        print('FAIL: missing, incomplete or malformed scanner evidence', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
