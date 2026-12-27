#!/usr/bin/env python3
# SafeAI-Desk/.github/scripts/check-attestation-reports.py
"""Fail closed on missing Attestation JUnit cases, SQL/Flyway suites or coverage."""
from __future__ import annotations

import argparse
import os
import re
import sys
from pathlib import Path
from xml.etree import ElementTree

CLASS = 'ru.safeai.attestation.AttestationRegressionTest'
JAVA: dict[str, tuple[str, int]] = {
    'identityBinding': ('IDENTITY BINDING JAVA PASS: 31 tests; no evidence or permit issued', 31),
    'stepUp': ('STEP-UP JAVA PASS: 36 checks; lab diagnostic only', 36),
    'candidateHandoff': ('CANDIDATE HANDOFF JAVA PASS: 31 checks; diagnostic only', 31),
    'persistentIntent': ('PERSISTENT INTENT JAVA PASS: 27 checks; lab only', 27),
    'sourceEvidenceV3': ('SOURCE EVIDENCE V3 JAVA PASS: 120 checks; diagnostic only', 120),
    'inventoryVerification': ('INDEPENDENT INVENTORY JAVA PASS: 130 checks; simulated JDBC, V111 not provisioned', 130),
    'trustVerification': ('INDEPENDENT TRUST JAVA PASS: 79 checks; real Ed25519; external lab pin; no permit', 79),
    'trustedContextIntegration': ('TRUSTED CONTEXT JAVA PASS: 67 checks; real signed trust; simulated JDBC; no permit', 67),
    'cryptographicEvidenceV3': ('CRYPTOGRAPHIC EVIDENCE V3 JAVA PASS: 141 checks; real Ed25519; strict lab commitments; no PERMIT', 141),
    'securityHardening': ('ATTESTATION HARDENING JAVA PASS: 82 checks; offline only', 82),
    'sourceAdmissionContract': ('SOURCE ADMISSION CONTRACT JAVA PASS: 45 checks; diagnostic only; no PERMIT', 45),
    'committedReceiptJdbc': ('COMMITTED RECEIPT JDBC JAVA PASS: 109 checks; simulated JDBC; no PERMIT', 109),
    'independentAdmission': ('INDEPENDENT ADMISSION JAVA PASS: 111 checks; simulated sources; no PERMIT', 111),
    'signingRevalidation': ('SIGNING REVALIDATION JAVA PASS: 68 checks; ordered fresh sources; no PERMIT', 68),
    'persistentWitness': ('PERSISTENT WITNESS JAVA PASS: 32 checks; separate JVMs; signed CAS; no PERMIT', 32),
    'externalTrustWitness': ('EXTERNAL WITNESS JAVA PASS: 77 checks; signed fresh head; simulated witness; no PERMIT', 77),
    'durableTrustFloor': ('DURABLE TRUST FLOOR OFFLINE PASS: 23 checks; signed witness; fresh JVM; no released PERMIT', 23),
    'canonicalReceiptChronology': ('CANONICAL RECEIPT CHRONOLOGY PASS: 16 checks; retained simulated receipt; no PERMIT', 16),
    'canonicalMfaAdmission': ('CANONICAL MFA ADMISSION PASS: 22 checks; signed RSA/Ed25519, simulated realm and event rows; no PERMIT', 22),
    'mfaEventReaderJdbc': ('MFA EVENT READER JDBC JAVA PASS: 132 checks; simulated JDBC; no PERMIT', 132),
    'trustedSemanticEvidence': ('TRUSTED SEMANTIC EVIDENCE JAVA PASS: 60 checks; verified lab commitments and independent sources; no PERMIT', 60),
}
SQL = {
    'IDENTITY BINDING POSTGRES PASS': 54,
    'STEP-UP POSTGRES PASS': 49,
    'PERMIT JOURNAL POSTGRES PASS': 30,
    'PERSISTENT INTENT POSTGRES PASS': 69,
    'PERSISTENT RECEIPT READER POSTGRES PASS': 73,
    'SIGNING CONFIRMATION HARDENING POSTGRES PASS': 39,
    'MFA EVENT READER POSTGRES PASS': 61,
}
JDBC_CASES = {
    'valid': '1|1|1', 'race2': '1|1|1', 'race10': '1|1|1',
    'close-fault': '1|1|1', 'unavailable': '0|0|0', 'nonautocommit': '0|0|0',
    'drift': '1|1|1', 'swapped': '0|0|0', 'legacy': '1|0|0', 'rollback': '1|1|1',
    'crash-after-close': '1|1|1', 'login-denied': '0|0|0',
}
AUTHORITY_MARKER = 'AUTHORITY JDBC HARDENING PASS: 91 checks; simulated JDBC'
JDBC_MARKER = 'SOURCE EVIDENCE V3 JDBC POSTGRES PASS: 12 checks; disposable DB only'
RECEIPT_LIVE_MARKERS = (
    'COMMITTED RECEIPT JDBC LIVE CASE PASS: exact receipt; fresh read; wrong role denied; revoked identity denied',
    'COMMITTED RECEIPT JDBC POSTGRES PASS: V1-V7; unchanged ledgers; no PERMIT',
    'MFA V7 ROLE UPGRADE PASS: one-time NOLOGIN provisioning; exact V1-V7 history',
    'MFA EVENT READER JDBC POSTGRES PASS: exact commitments; fresh reads; denied writer and revocation; no PERMIT',
)
PACKAGE = 'ru/safeai/attestation'
CONTRACTS = 'ru/safeai/gateway/erasure'
LIMITS_PACKAGE = 'ru/safeai/gateway/chat/service'
CONTRACT_SOURCES = ['ChatExecutionAuthorityReader.java', 'ChatExecutionFrozenManifest.java', 'ChatExecutionPermitVerifier.java', 'ChatExecutionTrustStore.java']
# Exact Fix3.1 XML (10.12.2026), no relaxation of previously accepted floors.
BASELINE = {'LINE': (772, 1017), 'BRANCH': (655, 1009), 'INSTRUCTION': (5213, 6683)}
AUTHORITY_BASELINE = {'LINE': (66, 66), 'BRANCH': (80, 96), 'INSTRUCTION': (501, 501)}
# New source-specific minimums (targets, not measured coverage).
INVENTORY_MIN = {'LINE': 90, 'BRANCH': 75, 'INSTRUCTION': 90}
MANIFEST_MIN = {'LINE': 80, 'BRANCH': 65, 'INSTRUCTION': 80}
TRUST_MIN = {'LINE': 85, 'BRANCH': 70, 'INSTRUCTION': 85}
CRYPTO_MIN = {'LINE': 85, 'BRANCH': 70, 'INSTRUCTION': 85}
ADMISSION_MIN = {'LINE': 90, 'BRANCH': 80, 'INSTRUCTION': 90}
RECEIPT_MIN = {'LINE': 85, 'BRANCH': 75, 'INSTRUCTION': 85}
INDEPENDENT_ADMISSION_MIN = {'LINE': 85, 'BRANCH': 75, 'INSTRUCTION': 85}
SEMANTIC_MIN = {'LINE': 85, 'BRANCH': 75, 'INSTRUCTION': 85}
REVALIDATION_MIN = {'LINE': 85, 'BRANCH': 75, 'INSTRUCTION': 85}
WITNESS_MIN = {'LINE': 85, 'BRANCH': 70, 'INSTRUCTION': 85}
MFA_EVENT_MIN = {'LINE': 85, 'BRANCH': 75, 'INSTRUCTION': 85}
CANONICAL_MFA_SOURCES = ('LabCanonicalMfaPolicy.java', 'LabCanonicalMfaSession.java', 'LabCanonicalMfaAdmission.java')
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
        root = ElementTree.parse(report).getroot()
        need(root.tag == 'testsuite', 'Invalid Surefire root')
        cases = root.findall('testcase')
        need(bool(cases), 'Empty Surefire suite')
        need(int(root.attrib['tests']) == len(cases), 'Surefire test count mismatch')
        for attr in ('failures', 'errors', 'skipped'):
            need(int(root.attrib[attr]) == 0, f'Surefire {attr} is not zero')
        for case in cases:
            name = case.attrib.get('name')
            if case.attrib.get('classname') != CLASS or name is None or name not in JAVA:
                raise ValueError(f'Unexpected test: {case.attrib!r}')
            need(name not in seen, f'Duplicate test: {name}')
            need(not any(case.find(t) is not None for t in
                         ('skipped', 'failure', 'error', 'flakyFailure', 'flakyError',
                          'rerunFailure', 'rerunError')), f'Failed, skipped or flaky test: {name}')
            need(len(case.findall('system-out')) == 1, f'Missing or duplicate system-out: {name}')
            output = case.findtext('system-out') or ''
            for other, (expected, _) in JAVA.items():
                if other != name:
                    need(not any(line.startswith(expected.split(':', 1)[0] + ':') for line in lines(output)),
                         f'Misplaced suite marker: {name} / {other}')
            if name != 'sourceEvidenceV3':
                need(not any(line.startswith(AUTHORITY_MARKER.split(':', 1)[0] + ':') for line in lines(output)),
                     f'Misplaced Authority marker: {name}')
            marker(output, JAVA[name][0])
            if name == 'sourceEvidenceV3':
                marker(output, AUTHORITY_MARKER)
            seen.add(name)
    need(seen == set(JAVA), f'Missing tests: {sorted(set(JAVA) - seen)}')


def counter(node: ElementTree.Element, kind: str) -> tuple[int, int]:
    values = [c for c in node.findall('counter') if c.attrib.get('type') == kind]
    need(len(values) == 1, f'Missing or duplicated {kind} counter: {node.attrib}')
    covered, missed = (int(values[0].attrib[k]) for k in ('covered', 'missed'))
    need(covered >= 0 and missed >= 0, 'Negative JaCoCo counter')
    return covered, missed


def check_minimum(source: ElementTree.Element, thresholds: dict[str, int]) -> None:
    for kind, percent in thresholds.items():
        covered, missed = counter(source, kind)
        total = covered + missed
        need(total > 0 and covered * 100 >= percent * total,
             f'{source.get("name")} {kind} below {percent}%: {covered}/{total}')


def coverage(report: Path, sources: Path) -> dict[str, tuple[int, int]]:
    root = ElementTree.parse(report).getroot()
    need(root.tag == 'report', 'Invalid JaCoCo report')
    packages = root.findall('package')
    need(sorted(p.attrib.get('name', '') for p in packages) == sorted([PACKAGE, CONTRACTS, LIMITS_PACKAGE]),
         'JaCoCo must contain the Attestation and generated-contract packages exactly once')
    pkg = next(p for p in packages if p.attrib['name'] == PACKAGE)
    contract_pkg = next(p for p in packages if p.attrib['name'] == CONTRACTS)
    actual = [s.attrib.get('name') for s in pkg.findall('sourcefile')]
    expected = {p.name for p in sources.glob('*.java') if p.is_file() and not p.is_symlink()}
    need(len(expected) >= 20 and {'LabSourceEvidenceV3.java', 'JdbcInventorySource.java', 'IndependentTrustReader.java', 'LabCryptographicEvidenceV3.java', 'LabSourceAdmissionContract.java', 'JdbcCommittedReceiptReader.java', 'LabIndependentAdmission.java', 'LabTrustedSemanticEvidence.java', 'LabSigningRevalidation.java', 'LabExternalTrustWitness.java', 'JdbcMfaEventReader.java'} <= expected, 'Missing Attestation sources')
    need(len(actual) == len(set(actual)) and set(actual) == expected, 'Missing or unexpected JaCoCo source files')
    need(sorted(s.attrib.get('name', '') for s in contract_pkg.findall('sourcefile')) ==
         CONTRACT_SOURCES,
         'Unexpected generated contract sources')
    limits_pkg = next(p for p in packages if p.attrib['name'] == LIMITS_PACKAGE)
    need([f.get('name') for f in limits_pkg.findall('sourcefile')] == ['ChatErasureLimits.java'],
         'Missing or unexpected shared row-limit source')
    manifest = contract_pkg.find("sourcefile[@name='ChatExecutionFrozenManifest.java']")
    inventory = pkg.find("sourcefile[@name='JdbcInventorySource.java']")
    if manifest is None or inventory is None:
        raise ValueError('Missing inventory coverage')
    check_minimum(manifest, MANIFEST_MIN)
    check_minimum(inventory, INVENTORY_MIN)
    trust = pkg.find("sourcefile[@name='IndependentTrustReader.java']")
    trust_contract = contract_pkg.find("sourcefile[@name='ChatExecutionTrustStore.java']")
    if trust is None or trust_contract is None:
        raise ValueError('Missing trust reader or shared trust contract')
    check_minimum(trust, TRUST_MIN)
    crypto = pkg.find("sourcefile[@name='LabCryptographicEvidenceV3.java']")
    if crypto is None:
        raise ValueError('Missing cryptographic evidence verifier coverage')
    check_minimum(crypto, CRYPTO_MIN)
    admission = pkg.find("sourcefile[@name='LabSourceAdmissionContract.java']")
    if admission is None:
        raise ValueError('Missing source admission contract coverage')
    check_minimum(admission, ADMISSION_MIN)
    receipt = pkg.find("sourcefile[@name='JdbcCommittedReceiptReader.java']")
    if receipt is None:
        raise ValueError('Missing committed receipt reader coverage')
    check_minimum(receipt, RECEIPT_MIN)
    independent_admission = pkg.find("sourcefile[@name='LabIndependentAdmission.java']")
    if independent_admission is None:
        raise ValueError('Missing independent admission coverage')
    check_minimum(independent_admission, INDEPENDENT_ADMISSION_MIN)
    semantic = pkg.find("sourcefile[@name='LabTrustedSemanticEvidence.java']")
    if semantic is None:
        raise ValueError('Missing trusted semantic evidence coverage')
    check_minimum(semantic, SEMANTIC_MIN)
    revalidation = pkg.find("sourcefile[@name='LabSigningRevalidation.java']")
    if revalidation is None:
        raise ValueError('Missing signing revalidation coverage')
    check_minimum(revalidation, REVALIDATION_MIN)
    witness = pkg.find("sourcefile[@name='LabExternalTrustWitness.java']")
    if witness is None:
        raise ValueError('Missing external witness coverage')
    check_minimum(witness, WITNESS_MIN)
    mfa_event = pkg.find("sourcefile[@name='JdbcMfaEventReader.java']")
    if mfa_event is None:
        raise ValueError('Missing MFA event reader coverage')
    check_minimum(mfa_event, MFA_EVENT_MIN)
    canonical_mfa = [pkg.find(f"sourcefile[@name='{name}']") for name in CANONICAL_MFA_SOURCES]
    need(all(source is not None for source in canonical_mfa), 'Missing canonical MFA coverage')
    for source in canonical_mfa:
        for kind in BASELINE:
            covered, missed = counter(source, kind)
            need(covered > 0 and covered + missed > 0, 'Unexercised canonical MFA source: ' + source.get('name'))
    for kind in TRUST_MIN:
        covered, missed = counter(trust_contract, kind)
        need(covered > 0 and covered + missed > 0, f'Shared trust contract {kind} not exercised')
    authority = contract_pkg.find("sourcefile[@name='ChatExecutionAuthorityReader.java']")
    if authority is None:
        raise ValueError('Missing Authority contract coverage')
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
        # Newly covered admission code cannot compensate for regression in the prior package.
        admission_covered, admission_missed = counter(admission, kind)
        receipt_covered, receipt_missed = counter(receipt, kind)
        independent_covered, independent_missed = counter(independent_admission, kind)
        semantic_covered, semantic_missed = counter(semantic, kind)
        revalidation_covered, revalidation_missed = counter(revalidation, kind)
        witness_covered, witness_missed = counter(witness, kind)
        mfa_covered, mfa_missed = counter(mfa_event, kind)
        # Moving the issuer components into Maven must not mask regressions in the older modules.
        canonical_counts = [counter(source, kind) for source in canonical_mfa]
        canonical_covered = sum(c for c, _ in canonical_counts)
        canonical_total = sum(c + m for c, m in canonical_counts)
        v8_covered = covered - canonical_covered
        v8_total = total - canonical_total
        need(v8_total >= floor_total and v8_covered * floor_total >= floor_covered * v8_total,
             f'Pre-canonical-MFA Attestation {kind} regression')
        pre_v8_covered = v8_covered - mfa_covered
        pre_v8_total = v8_total - mfa_covered - mfa_missed
        need(pre_v8_total >= floor_total, f'Pre-V8 Attestation {kind} denominator shrank')
        need(pre_v8_covered * floor_total >= floor_covered * pre_v8_total,
             f'Pre-V8 Attestation {kind} regression')
        prior_covered = pre_v8_covered - witness_covered
        prior_total = pre_v8_total - witness_covered - witness_missed
        need(prior_total >= floor_total, f'Pre-witness Attestation {kind} denominator shrank')
        need(prior_covered * floor_total >= floor_covered * prior_total,
             f'Pre-witness Attestation {kind} regression')
        previous_covered = (prior_covered - admission_covered - receipt_covered - independent_covered
                            - semantic_covered - revalidation_covered)
        previous_total = (prior_total - admission_covered - admission_missed - receipt_covered - receipt_missed
                          - independent_covered - independent_missed - semantic_covered - semantic_missed
                          - revalidation_covered - revalidation_missed)
        need(previous_total >= floor_total, f'Pre-admission Attestation {kind} denominator shrank')
        need(previous_covered * floor_total >= floor_covered * previous_total,
             f'Pre-admission Attestation {kind} regression')
        # Newly covered crypto/trust/admission code must not mask regression in the old package.
        trust_covered, trust_missed = counter(trust, kind)
        crypto_covered, crypto_missed = counter(crypto, kind)
        legacy_covered = previous_covered - trust_covered - crypto_covered
        legacy_total = previous_total - trust_covered - trust_missed - crypto_covered - crypto_missed
        need(legacy_total >= floor_total, f'Legacy Attestation {kind} denominator shrank')
        need(legacy_covered * floor_total >= floor_covered * legacy_total,
             f'Legacy Attestation {kind} regression: {legacy_covered}/{legacy_total}')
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
    marker(psql, 'ATTESTATION MIGRATION PASS: 15 checks; transactional psql, no network')
    marker(maven, 'ATTESTATION MIGRATION PASS: 32 checks; real Flyway')
    for mode, state in JDBC_CASES.items():
        marker(maven, f'PASS V3 JDBC {mode}: durable state {state}')
    marker(maven, JDBC_MARKER)
    for expected in RECEIPT_LIVE_MARKERS:
        marker(maven, expected)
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
                f'| JUnit (без пропусков) | {len(JAVA)}/{len(JAVA)} |\n'
                f'| Java-сценарии (автономный runner) | {sum(count for _, count in JAVA.values())} |\n'
                '| Trusted Source Admission Contract | 45/45 (diagnostic consistency only; no PERMIT) |\n'
                '| Committed receipt adapter | 109/109 (simulated JDBC; real V1–V7 JDBC separately) |\n'
                '| Committed receipt JDBC live | PASS; exact receipt, role, revocation, unchanged ledgers |\n'
                '| Independent authority / inventory admission | 111/111 (lab contract; V111 live gate separate) |\n'
                '| Signing revalidation | 68/68 (four ordered fresh checkpoints; V111 live gate separate) |\n'
                '| External trust witness | 77/77 (signed response and floor contract; simulated head) |\n'
                '| Persistent witness | 32/32 (separate lab JVMs, signed CAS, synthetic digests) |\n'
                '| Trusted semantic evidence | 60/60 (signed lab commitments + independent sources; V111 live gate separate) |\n'
                '| Authority JDBC hardening (simulated) | 91/91 (included in Java total) |\n'
                '| Inventory contract / simulated JDBC | 130/130 (included in Java total; V111 pending) |\n'
                '| Independent Trust Reader | 79/79 (included in Java total; external lab pin) |\n'
                '| Trusted Context | 67/67 (real signatures, simulated JDBC; live V111 gate separate) |\n'
                '| Cryptographic Evidence V3 | 141/141 (lab commitments; live V111 gate separate) |\n'
                f'| PostgreSQL / psql, без сети | {sum(SQL.values())} + 15 |\n'
                f'| PostgreSQL / Flyway (Maven verify) | {sum(SQL.values())} + 32 |\n'
                '| Persistent receipt reader (SQL only) | 73/73; no signing |\n'
                '| Signing confirmation hardening (SQL only) | 39/39; no released PERMIT |\n'
                '| Durable trust floor | 23/23 (partial/failed writes; signed witness; bounded child termination) |\n'
                '| Canonical receipt chronology | 16/16 (exact boundary; prior proof and invalid list denied) |\n'
                '| Canonical MFA admission | 22/22 (Maven + offline runner; signed policy and JWT, simulated rows) |\n'
                '| MFA event reader V8 | 132 simulated JDBC; 61 SQL; real JDBC and V7 upgrade |\n'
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
    except (OSError, ValueError, KeyError, ElementTree.ParseError) as exc:
        print(f'ATTESTATION REPORTS FAILED: {exc}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
