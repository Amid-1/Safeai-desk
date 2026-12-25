#!/usr/bin/env python3
# SafeAI-Desk/.github/scripts/check-v111-inventory-reports.py
"""Require the real V111 inventory tests in Backend CI, with no skipped cases."""
from pathlib import Path
import re
import runpy
import sys
from xml.etree import ElementTree

CLASS = 'ru.safeai.gateway.common.db.ChatExecutionV106MigrationIT'
MAIN_CASE = 'v111ProvisioningUpgradeAndInventoryIsolation'
BOUNDARY_CASE = 'v111MessageBoundariesAndMutation'
RETRIEVAL_CASE = 'v111HistoricalRetrievalBoundaries'
CONCURRENCY_CASE = 'v111ConcurrentObservationsAndDrift'
PERFORMANCE_CASE = 'v111CombinedInventoryLoadAndMutations'
CASES = frozenset({MAIN_CASE, BOUNDARY_CASE, RETRIEVAL_CASE, CONCURRENCY_CASE, PERFORMANCE_CASE})
# Frozen minimum for the accepted Fix3.2p inventory migration suite.
# Full runs must not silently lose historical security tests.
LEGACY_CASES = frozenset({
    'cleanInstallRunsActualMigrationMainAndEnforcesV106AndV107Guards',
    'upgradeFromV105PreservesChatAndRequestEvidenceAndEnforcesAllGuards',
    'upgradeFromV106PreservesExistingEpochsAndInstallsV107',
    'upgradeSealedV106RetainsRevokedCandidateAndAllReservedIdentifiers',
    'v105HoldBlocksRealV86WorkerAndResumeButAllowsTwoPersonCancellation',
    'upgradeFromV107RevokesHistoricalInvokerGrantsWithoutChangingEvidence',
    'privateV105GuardsPreserveIndependentAuthorityAndProofAfterV108',
    'nullDecisionReasonAndWithdrawalDuringHoldFailClosed',
    'expiredPreviewCannotBeUsedByLongLivedTransaction',
    'upgradeV108ToLatestUsesIndependentGrantRegistryAndRealInventory',
    'populatedV109UpgradeInvalidatesOldGrantsAndRejectsUnsafeSource',
    'productionMigrationResourceIsolationExcludesTestV0WithoutChangingGlobalClasspath',
})
MIN_FULL_TESTS = 3287
FAILURE_TAGS = ('failure', 'error', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError')
PERFORMANCE_MARKERS = (
    'V111 EXTENDED MUTATION PASS: request binding and enabled reviewer grant killed; exact function restored; no permit or deletion',
    'V111 COMBINED INVENTORY PASS: 10000 messages and 10000 retrievals; exact UUIDs; 4 valid and 8 denied queries; 4 clients; 5s query limits',
)
CONCURRENCY_MARKERS = (
    'V111 CONCURRENCY POLICY PASS: uncommitted hidden; committed visible in READ COMMITTED; stale isolation rejected',
    'V111 CONCURRENCY AUTHORITY PASS: revocation commit; inventory asymmetry; new grant generation',
    'V111 CONCURRENCY HOLD PASS: rollback invisible; commit denies both; two-person release changes epoch',
    'V111 CONCURRENCY LOCK PASS: source lock timeout; same connection recovered; exactly one deadlock victim',
    'V111 CONCURRENCY INVENTORY PASS: archived write denied; restore and rearchive invalidate old scope; no permit or deletion',
    'V111 CONCURRENCY PASS: 5 parallel batches of 4 clients; policy, authority, hold, timeout, deadlock and inventory drift',
    'V111 RESOURCE VERSION MUTATION PASS: stale archived scope exposed by mutant; exact function restored; original denies',
)
RETRIEVAL_MARKER = 'V111 HISTORICAL RETRIEVAL PASS: V75 upgrade; exact 10000 UUIDs; 10001 denied; 2 mutations killed'
RETRIEVAL_PERFORMANCE_MARKER = 'V111 RETRIEVAL PERFORMANCE PASS: analyzed plans; all source calls bounded at 5s'
BOUNDARY_MARKER = 'V111 MESSAGE BOUNDARY PASS: 10000 accepted, 10001 denied; redaction and overflow predicates killed; 8 bounded queries'


MARKERS = (
    'V111 POLICY DRIFT PASS: both sources deny; policy predicate killed; restored',
    'V111 DIFFERENTIAL PASS: valid, wrong-request, wrong-org, approver-asymmetry, legal-hold; hold predicate killed',
    'V111 HARDENING PASS: 12 ACL mutations; tenant predicate killed',
    'V111 TWO DB RECONCILIATION PASS: valid 1|1|1',
    'V111 TWO DB RECONCILIATION PASS: wrong-manifest 0|0|0',
    'V111 TWO DB RECONCILIATION PASS: login-denied 0|0|0',
    'V111 TWO DB RECONCILIATION PASS: post-consumption-hold 1|1|1',
    'V111 TWO DB RECONCILIATION PASS: trust-invalid-signature 0|0|0',
    'V111 TWO DB RECONCILIATION PASS: trust-stale-snapshot 0|0|0',
    'V111 TWO DB RECONCILIATION PASS: trust-pre-consumption-rotation 0|0|0',
    'V111 TWO DB RECONCILIATION PASS: trust-post-consumption-rotation 1|1|1',
    'V111 TWO DB RECONCILIATION PASS: concurrent-replay 1|1|1',
    'V111 TWO DB RECONCILIATION PASS: crash-recovery 1|1|1',
    'V111 TWO DB ADMISSION PASS: committed V6 receipt; V110 authority; V111 manifest; wrong credentials denied; unchanged ledgers; no PERMIT',
    'V111 TWO DB CRYPTO EVIDENCE PASS: 3 isolated signer JVMs; strict receipt binding; tamper denied; no PERMIT',
    'V111 TWO DB SEMANTIC EVIDENCE PASS: exact signed commitments; independent V6 V110 V111 and pinned trust; tamper and wrong credential denied; unchanged ledgers; no PERMIT',
    'V111 TWO DB REVALIDATION PASS: four fresh checkpoints; lab diagnostic signature; unchanged ledgers; no PERMIT',
    'V111 TWO DB CRASH RECOVERY PASS: JVM halt 73 after commit; separate restart; SQLSTATE 23505; exact ledger unchanged',
    'V111 TWO DB FULL LIVE CASE PASS: full-success; VERIFIED; 1 KMS calls; no PERMIT',
    'V111 TWO DB FULL LIVE CASE PASS: full-pre-sign-denied; UNKNOWN; 0 KMS calls; no PERMIT',
    'V111 TWO DB FULL LIVE CASE PASS: full-post-sign-denied; DENIED; 1 KMS calls; no PERMIT',
    'V111 TWO DB FINAL WITNESS PASS: 3 pre-consumption anchors; 9 fresh challenges; 4/2/3 checkpoints; no PERMIT',
    'V111 TWO DB SIGNER ISOLATION PASS: 2 disposable workers; 2 committed starts matched; no JDBC; no PERMIT',
    'V111 TWO DB FULL LIVE PASS: 3 exact receipts; 3 reservations; 33 refs; 3 starts; 1 verified; 1 unknown; 1 denied; 2 KMS calls; no PERMIT',
    'V111 TWO DB ACCEPTANCE PASS: 10 cases; signed Trust with external lab pin; synthetic step-up events; no PERMIT',
    'V111 RESTORE BACKEND PASS: old and latest dumps; exact history and evidence; source ACL; revoked grant and hold',
    'V111 RESTORE CORRUPTION PASS: truncated Backend archive rejected; no restored history',
    'V111 TWO DB WITNESS RESTORE PASS: latest verified; stale, mixed and joint rollback denied; no PERMIT',
    'V111 RESTORE PAIR PASS: latest pair matches external lab checkpoint; three stale combinations and missing evidence blocked',
    'V111 RESTORE ATTESTATION PASS: pre-consumption intent and events; latest receipt and consumption preserved; role isolation; no PERMIT',
    'V111 RESTORE FULL LIVE JOURNAL PASS: old empty; latest exact reservations, refs, starts and outcomes; no PERMIT',
    'V111 RESTORE ATTESTATION CORRUPTION PASS: truncated archive rejected; no restored history',
    'V111 RESTORE ACL NORMALIZATION PASS: null and empty ACL; explicit grant option; rollback mutation',
    'V111 RESTORE ATTESTATION V7 HISTORY PASS: source, old and latest; exact reviewed versions V1-V7',
)

def need(ok: bool, message: str) -> None:
    if not ok:
        raise ValueError(message)


CASE_MARKERS = {MAIN_CASE: MARKERS, BOUNDARY_CASE: (BOUNDARY_MARKER,),
                RETRIEVAL_CASE: (RETRIEVAL_MARKER, RETRIEVAL_PERFORMANCE_MARKER),
                CONCURRENCY_CASE: CONCURRENCY_MARKERS, PERFORMANCE_CASE: PERFORMANCE_MARKERS}
MARKER_OWNERS = {marker: name for name, markers in CASE_MARKERS.items() for marker in markers}


def verify(directory: Path, *, complete: bool = False) -> None:
    root = ElementTree.parse(directory / f'TEST-{CLASS}.xml').getroot()
    need(root.tag == 'testsuite' and root.get('name') == CLASS, 'Invalid V111 suite')
    cases = root.findall('testcase')
    need(int(root.attrib['tests']) == len(cases), 'V111 test count mismatch')
    for field in ('failures', 'errors', 'skipped'):
        need(int(root.attrib[field]) == 0, f'V111 suite {field} not zero')
    seen: set[str] = set()
    for case in cases:
        name = case.get('name')
        if not name or case.get('classname') != CLASS or name in seen:
            raise ValueError('Invalid or duplicate V111 case')
        need(not any(case.find(t) is not None for t in ('failure', 'error', 'skipped', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError')), f'Failed, skipped or flaky case: {name}')
        outputs = case.findall('system-out')
        need(len(outputs) <= 1, f'Duplicate V111 system-out: {name}')
        output = (case.findtext('system-out') or '').splitlines()
        if name in CASES:
            for marker in CASE_MARKERS[name]:
                need(output.count(marker) == 1, f'Missing or duplicate V111 result: {marker}')
            if name == PERFORMANCE_CASE:
                metrics = [line for line in output if line.startswith('V111 COMBINED LOAD METRICS:')]
                need(len(metrics) == 1, 'Missing or duplicate combined load metrics')
                need(re.fullmatch(r'V111 COMBINED LOAD METRICS: samples=12; valid_max_ms=[0-9]+; wrong_request_max_ms=[0-9]+; wrong_org_max_ms=[0-9]+', metrics[0]) is not None,
                     'Malformed combined load metrics')
            if name == MAIN_CASE:
                # Reject extra/contradictory claims, not just missing expected lines.
                expected_two_db = [m for m in MARKERS if m.startswith('V111 TWO DB ')]
                actual_two_db = [line for line in output if line.startswith('V111 TWO DB ')]
                need(sorted(actual_two_db) == sorted(expected_two_db), 'Unexpected two-database evidence')
                checkpoints = [line for line in output if line.startswith('V111 RESTORE ATTESTATION CHECKPOINT:')]
                need(len(checkpoints) == 1, 'Missing or duplicate restore checkpoint')
                checkpoint = re.fullmatch(r'V111 RESTORE ATTESTATION CHECKPOINT: expected=([0-9a-f]{64}) old=([0-9a-f]{64}) latest=([0-9a-f]{64})', checkpoints[0])
                if checkpoint is None:
                    raise ValueError('Malformed restore checkpoint')
                expected, old, latest = checkpoint.groups()
                need(expected == latest and old != latest, 'Restore checkpoint mismatch')
        seen.add(name)
    need(CASES <= seen, f'Missing real V111 cases: {sorted(CASES - seen)}')
    # Check misplaced evidence after checking mandatory markers, so an absent
    # result in its owning test is reported as missing rather than credited.
    for case in cases:
        name = case.get('name')
        for line in (case.findtext('system-out') or '').splitlines():
            owner = MARKER_OWNERS.get(line)
            if line.startswith('V111 COMBINED LOAD METRICS:'):
                owner = PERFORMANCE_CASE
            elif line.startswith(('V111 RESTORE ATTESTATION CHECKPOINT:', 'V111 TWO DB ')):
                owner = MAIN_CASE
            need(owner is None or owner == name, f'Misplaced V111 evidence: {name}')
    if complete:
        need(LEGACY_CASES <= seen, f'Missing historical migration cases: {sorted(LEGACY_CASES - seen)}')


def verify_full(directory: Path) -> int:
    """Require full standard Backend reports, not a successful selected test run."""
    verify(directory, complete=True)
    authority = runpy.run_path(str(Path(__file__).with_name('check-v110-authority-reports.py')))
    authority['verify'](directory)
    standard = runpy.run_path(str(Path(__file__).with_name('check-maven-reports.py')))
    allowed_skips = standard['STANDARD_SKIPS']
    total = 0
    skips = []
    for report in sorted(directory.glob('TEST-*.xml')):
        root = ElementTree.parse(report).getroot()
        cases = root.findall('testcase')
        need(root.tag == 'testsuite' and int(root.attrib['tests']) == len(cases),
             f'Full Backend suite count mismatch: {report.name}')
        for field in ('failures', 'errors'):
            need(int(root.attrib[field]) == 0, f'Full Backend suite {field}: {report.name}')
        observed_skips = 0
        for case in cases:
            key = (case.get('classname'), case.get('name'))
            need(all(key), f'Missing test identity: {report.name}')
            need(not any(case.find(tag) is not None for tag in FAILURE_TAGS),
                 f'Failed or flaky Backend test: {key}')
            if case.find('skipped') is not None:
                observed_skips += 1
                skips.append(key)
        need(int(root.attrib['skipped']) == observed_skips, f'Backend skip count mismatch: {report.name}')
        total += len(cases)
    need(total >= MIN_FULL_TESTS, f'Full Backend test count {total} below {MIN_FULL_TESTS}')
    need(set(skips) == allowed_skips and len(skips) == len(allowed_skips),
         'Full Backend skip inventory mismatch')
    return total


if __name__ == '__main__':
    try:
        if len(sys.argv) not in (2, 3) or (len(sys.argv) == 3 and sys.argv[2] != '--full'):
            raise ValueError('Expected one Surefire report directory and optional --full')
        reports_dir = Path(sys.argv[1])
        if len(sys.argv) == 3:
            passed = verify_full(reports_dir)
            print(f'V111 FULL BACKEND REPORTS PASS: {passed} tests; six reviewed skips; V110 and V111 complete')
        else:
            verify(reports_dir)
    except (OSError, ValueError, KeyError, ElementTree.ParseError) as exc:
        print(f'V111 INVENTORY REPORTS BLOCKED: {exc}', file=sys.stderr)
        raise SystemExit(1)
    print(f'V111 INVENTORY BACKEND PASS: {len(CASES)} real PostgreSQL cases')
