#!/usr/bin/env python3
# SafeAI-Desk/.github/scripts/check-attestation-reports.py
"""Fail closed on missing Attestation JUnit cases, SQL/Flyway suites or coverage."""
from __future__ import annotations

import argparse
import os
import re
import sys
from pathlib import Path
from xml.etree import ElementTree as ET

CLASS = 'ru.safeai.attestation.AttestationRegressionTest'
JAVA = {
    'identityBinding': ('IDENTITY BINDING JAVA PASS: 31 tests; no evidence or permit issued', 31),
    'stepUp': ('STEP-UP JAVA PASS: 36 checks; lab diagnostic only', 36),
    'candidateHandoff': ('CANDIDATE HANDOFF JAVA PASS: 31 checks; diagnostic only', 31),
    'persistentIntent': ('PERSISTENT INTENT JAVA PASS: 27 checks; lab only', 27),
    'sourceEvidenceV3': ('SOURCE EVIDENCE V3 JAVA PASS: 120 checks; diagnostic only', 120),
    'securityHardening': ('ATTESTATION HARDENING JAVA PASS: 82 checks; offline only', 82),
}
SQL = {
    'IDENTITY BINDING POSTGRES PASS': 54,
    'STEP-UP POSTGRES PASS': 49,
    'PERMIT JOURNAL POSTGRES PASS': 30,
    'PERSISTENT INTENT POSTGRES PASS': 69,
}
JDBC_CASES = {
    'valid': '1|1|1', 'race2': '1|1|1', 'race10': '1|1|1',
    'close-fault': '1|1|1', 'unavailable': '0|0|0', 'nonautocommit': '0|0|0',
    'drift': '1|1|1', 'swapped': '0|0|0', 'legacy': '1|0|0', 'rollback': '1|1|1',
    'crash-after-close': '1|1|1', 'login-denied': '0|0|0',
}
AUTHORITY_MARKER = 'AUTHORITY JDBC HARDENING PASS: 91 checks; simulated JDBC'
JDBC_MARKER = 'SOURCE EVIDENCE V3 JDBC POSTGRES PASS: 12 checks; disposable DB only'
PACKAGE = 'ru/safeai/attestation'
CONTRACTS = 'ru/safeai/gateway/erasure'
# Exact Fix2 XML (09.12.2026). All three package floors are stronger than Fix1.
BASELINE = {'LINE': (682, 927), 'BRANCH': (561, 911), 'INSTRUCTION': (4644, 6116)}
# Previously this shared contract had no independent floor. Preserve at least its
# measured Fix2 coverage until the next actual JaCoCo run can raise the threshold.
AUTHORITY_BASELINE = {'LINE': (14, 45), 'BRANCH': (32, 66), 'INSTRUCTION': (219, 380)}
ANSI = re.compile(r'\x1b\[[0-9;]*m')


def need(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def lines(text: str) -> list[str]:
    return [ANSI.sub('', line).removeprefix('[INFO] ').strip()
            for line in text.splitlines()]


def marker(text: str, expected: str) -> None:
    label = expected.split(':', 1)[0] + ':'
    actual = [line for line in lines(text) if line.startswith(label)]
    need(actual == [expected], f'Expected exactly one marker {expected!r}; got {actual!r}')


def check_junit(reports: Path) -> None:
    files = sorted(reports.glob('TEST-*.xml'))
    need(bool(files), 'Missing Surefire XML')
    seen = set()
    for report in files:
        root = ET.parse(report).getroot()
        need(root.tag == 'testsuite', 'Invalid Surefire root')
        cases = root.findall('testcase')
        need(bool(cases), 'Empty Surefire suite')
        need(int(root.attrib['tests']) == len(cases), 'Surefire test count mismatch')
        for attr in ('failures', 'errors', 'skipped'):
            need(int(root.attrib[attr]) == 0, f'Surefire {attr} is not zero')
        for case in cases:
            name = case.attrib.get('name')
            need(case.attrib.get('classname') == CLASS and name in JAVA,
                 f'Unexpected test: {case.attrib!r}')
            need(name not in seen, f'Duplicate test: {name}')
            need(not any(case.find(t) is not None for t in
                         ('skipped', 'failure', 'error', 'flakyFailure', 'flakyError',
                          'rerunFailure', 'rerunError')), f'Failed, skipped or flaky test: {name}')
            output = case.findtext('system-out') or ''
            marker(output, JAVA[name][0])
            if name == 'sourceEvidenceV3':
                marker(output, AUTHORITY_MARKER)
            seen.add(name)
    need(seen == set(JAVA), f'Missing tests: {sorted(set(JAVA) - seen)}')


def counter(node: ET.Element, kind: str) -> tuple[int, int]:
    values = [c for c in node.findall('counter') if c.attrib.get('type') == kind]
    need(len(values) == 1, f'Missing or duplicated {kind} counter: {node.attrib}')
    covered, missed = (int(values[0].attrib[k]) for k in ('covered', 'missed'))
    need(covered >= 0 and missed >= 0, 'Negative JaCoCo counter')
    return covered, missed


def coverage(report: Path, sources: Path) -> dict[str, tuple[int, int]]:
    root = ET.parse(report).getroot()
    need(root.tag == 'report', 'Invalid JaCoCo report')
    packages = root.findall('package')
    need(sorted(p.attrib.get('name', '') for p in packages) == sorted([PACKAGE, CONTRACTS]),
         'JaCoCo must contain the Attestation and generated-contract packages exactly once')
    pkg = next(p for p in packages if p.attrib['name'] == PACKAGE)
    contract_pkg = next(p for p in packages if p.attrib['name'] == CONTRACTS)
    actual = [s.attrib.get('name') for s in pkg.findall('sourcefile')]
    expected = {p.name for p in sources.glob('*.java') if p.is_file() and not p.is_symlink()}
    need(len(expected) >= 17 and 'LabSourceEvidenceV3.java' in expected, 'Missing Attestation sources')
    need(len(actual) == len(set(actual)) and set(actual) == expected, 'Missing or unexpected JaCoCo source files')
    need(sorted(s.attrib.get('name', '') for s in contract_pkg.findall('sourcefile')) ==
         ['ChatExecutionAuthorityReader.java', 'ChatExecutionPermitVerifier.java'],
         'Unexpected generated contract sources')
    authority = contract_pkg.find("sourcefile[@name='ChatExecutionAuthorityReader.java']")
    need(authority is not None, 'Missing Authority contract coverage')
    for kind, (floor_covered, floor_total) in AUTHORITY_BASELINE.items():
        covered, missed = counter(authority, kind)
        total = covered + missed
        need(total >= floor_total, f'Authority {kind} denominator shrank: {total} < {floor_total}')
        need(covered * floor_total >= floor_covered * total,
             f'Authority {kind} regression: {covered}/{total} < {floor_covered}/{floor_total}')
    results = {}
    for kind, (floor_covered, floor_total) in BASELINE.items():
        covered, missed = counter(pkg, kind)
        total = covered + missed
        source_counters = [counter(s, kind) for s in pkg.findall('sourcefile')
                           if any(c.attrib.get('type') == kind for c in s.findall('counter'))]
        need((covered, missed) == tuple(map(sum, zip(*source_counters))),
             f'JaCoCo {kind} source counters do not reconcile')
        need(total >= floor_total, f'JaCoCo {kind} denominator shrank: {total} < {floor_total}')
        need(covered * floor_total >= floor_covered * total,
             f'JaCoCo {kind} regression: {covered}/{total} < {floor_covered}/{floor_total}')
        results[kind] = (covered, total)
    return results


def check_logs(java: str, psql: str, maven: str) -> None:
    for expected, _ in JAVA.values():
        marker(java, expected)
        marker(maven, expected)
    marker(java, AUTHORITY_MARKER)
    marker(maven, AUTHORITY_MARKER)
    for name, count in SQL.items():
        expected = f'{name}: {count} checks; disposable DB only'
        marker(psql, expected)
        marker(maven, expected)
    marker(psql, 'ATTESTATION MIGRATION PASS: 9 checks; transactional psql, no network')
    marker(maven, 'ATTESTATION MIGRATION PASS: 19 checks; real Flyway')
    for mode, state in JDBC_CASES.items():
        marker(maven, f'PASS V3 JDBC {mode}: durable state {state}')
    marker(maven, JDBC_MARKER)
    marker(maven, 'ATTESTATION PACKAGE PASS: contract bytes, runtime boundary, help and fail-closed CLI')
    need('BUILD SUCCESS' in lines(maven), 'Missing Maven BUILD SUCCESS')
    need('BUILD FAILURE' not in lines(maven), 'Maven BUILD FAILURE present')


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo', type=Path, default=Path('.'))
    parser.add_argument('--java-log', type=Path, required=True)
    parser.add_argument('--psql-log', type=Path, required=True)
    parser.add_argument('--maven-log', type=Path, required=True)
    args = parser.parse_args()
    module = args.repo / 'attestation-service'
    try:
        check_junit(module / 'target/surefire-reports')
        metrics = coverage(module / 'target/site/jacoco/jacoco.xml',
                           module / 'src/main/java/ru/safeai/attestation')
        check_logs(*(p.read_text(encoding='utf-8') for p in
                     (args.java_log, args.psql_log, args.maven_log)))
        text = ('## Attestation Service — результаты CI\n\n'
                '| Проверка | Результат |\n|---|---:|\n'
                '| JUnit (без пропусков) | 6/6 |\n'
                '| Java-сценарии (автономный runner) | 327 |\n'
                '| Authority JDBC hardening (simulated) | 91/91 (included in Java total) |\n'
                '| PostgreSQL / psql, без сети | 202 + 9 |\n'
                '| PostgreSQL / Flyway (Maven verify) | 202 + 19 |\n'
                '| V3 real JDBC, disposable DB | 12/12 |\n'
                '| JAR / CLI boundary | PASS |\n')
        for kind, (covered, total) in metrics.items():
            text += f'| JaCoCo {kind} (только Attestation) | {covered}/{total} ({covered/total:.2%}) |\n'
        text += '\nПовторные прогоны не суммируются как новые сценарии. Production HOLD.\n'
        print(text)
        if summary := os.environ.get('GITHUB_STEP_SUMMARY'):
            with Path(summary).open('a', encoding='utf-8') as stream:
                stream.write(text)
        return 0
    except (OSError, ValueError, KeyError, ET.ParseError) as exc:
        print(f'ATTESTATION REPORTS FAILED: {exc}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
