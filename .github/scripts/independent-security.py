#!/usr/bin/env python3
"""Fail-closed private CI report checks. Raw findings remain in runner scratch."""
from __future__ import annotations

import argparse
import json
from pathlib import Path, PurePosixPath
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


def sast_report(raw: object, expected: list[str], exit_code: int) -> dict[str, object]:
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
    passed = exit_code == 0 and not findings and not errors and not missing and not unexpected
    return {'status': 'PASS' if passed else 'FAIL', 'scanner_exit': exit_code,
            'targets': len(target_set), 'scanned': len(scanned), 'errors': len(errors),
            'missing': missing, 'unexpected': unexpected, 'findings': findings}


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


def secrets_report(raw: object, exit_code: int) -> dict[str, object]:
    results = json_array(raw, 'Missing Gitleaks finding list')
    findings = []
    for value in results:
        row = json_object(value, 'Malformed Gitleaks finding')
        # Never pass matched text, secret, author, email, message or raw scanner output.
        findings.append(finding_location(row['RuleID'], row['File'], row['StartLine']))
    return {'status': 'PASS' if exit_code == 0 and not findings else 'FAIL',
            'scanner_exit': exit_code, 'findings': findings}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    target = commands.add_parser('targets')
    target.add_argument('scope', choices=SAST_SUFFIXES)
    target.add_argument('output', type=Path)
    for command in ('sast', 'osv', 'secrets'):
        p = commands.add_parser(command)
        p.add_argument('raw', type=Path)
        p.add_argument('output', type=Path)
        p.add_argument('exit_code', type=int)
        if command in ('sast', 'osv'):
            p.add_argument('inventory', type=Path)
    args = parser.parse_args()
    try:
        if args.command == 'targets':
            args.output.write_text(json.dumps(targets(Path.cwd(), args.scope)) + '\n', encoding='utf-8')
            return 0
        raw = load_json(args.raw)
        if args.command == 'sast':
            entries = json_array(load_json(args.inventory), 'Invalid target inventory')
            inventory = [json_text(entry, 'Invalid target inventory') for entry in entries]
            report = sast_report(raw, inventory, args.exit_code)
        elif args.command == 'osv':
            report = osv_report(raw, sbom_packages(load_json(args.inventory)), args.exit_code)
        else:
            report = secrets_report(raw, args.exit_code)
        status = json_text(report['status'], 'Invalid report status')
        require(status in ('PASS', 'FAIL'), 'Invalid report status')
        args.output.write_text(json.dumps(report, indent=2, ensure_ascii=True) + '\n', encoding='utf-8')
        print(f'{args.command.upper()}: {status}; scanner exit {args.exit_code}')
        return int(status != 'PASS')
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError):
        # Do not expose malformed/raw report content or arbitrary tool diagnostics.
        print('FAIL: missing, incomplete or malformed scanner evidence', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
