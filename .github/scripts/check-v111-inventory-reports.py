#!/usr/bin/env python3
"""Require the real V111 inventory tests in Backend CI, with no skipped cases."""
from pathlib import Path
import re
import sys
from xml.etree import ElementTree as ET

CLASS = 'ru.safeai.gateway.common.db.ChatExecutionV106MigrationIT'
MAIN_CASE = 'v111ProvisioningUpgradeAndInventoryIsolation'
BOUNDARY_CASE = 'v111MessageBoundariesAndMutation'
RETRIEVAL_CASE = 'v111HistoricalRetrievalBoundaries'
CONCURRENCY_CASE = 'v111ConcurrentObservationsAndDrift'
CASES = frozenset({MAIN_CASE, BOUNDARY_CASE, RETRIEVAL_CASE, CONCURRENCY_CASE})
CONCURRENCY_MARKERS = (
    'V111 CONCURRENCY POLICY PASS: uncommitted hidden; committed visible in READ COMMITTED; stale isolation rejected',
    'V111 CONCURRENCY AUTHORITY PASS: revocation commit; inventory asymmetry; new grant generation',
    'V111 CONCURRENCY HOLD PASS: rollback invisible; commit denies both; two-person release changes epoch',
    'V111 CONCURRENCY LOCK PASS: source lock timeout; same connection recovered; exactly one deadlock victim',
    'V111 CONCURRENCY INVENTORY PASS: archived write denied; restore and rearchive invalidate old scope; no permit or deletion',
    'V111 CONCURRENCY PASS: 5 parallel batches of 4 clients; policy, authority, hold, timeout, deadlock and inventory drift',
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
    'V111 TWO DB ACCEPTANCE PASS: 4 cases; synthetic Trust and step-up events; no PERMIT',
    'V111 RESTORE BACKEND PASS: old and latest dumps; exact history and evidence; source ACL; revoked grant and hold',
    'V111 RESTORE CORRUPTION PASS: truncated Backend archive rejected; no restored history',
    'V111 RESTORE PAIR PASS: latest pair matches external lab checkpoint; three stale combinations and missing evidence blocked',
    'V111 RESTORE ATTESTATION PASS: pre-consumption intent and events; latest receipt and consumption preserved; role isolation; no PERMIT',
    'V111 RESTORE ATTESTATION CORRUPTION PASS: truncated archive rejected; no restored history',
    'V111 RESTORE ACL NORMALIZATION PASS: null and empty ACL; explicit grant option; rollback mutation',
)

def need(ok: bool, message: str) -> None:
    if not ok:
        raise ValueError(message)


def verify(directory: Path) -> None:
    root = ET.parse(directory / f'TEST-{CLASS}.xml').getroot()
    need(root.tag == 'testsuite' and root.get('name') == CLASS, 'Invalid V111 suite')
    cases = root.findall('testcase')
    need(int(root.attrib['tests']) == len(cases), 'V111 test count mismatch')
    for field in ('failures', 'errors', 'skipped'):
        need(int(root.attrib[field]) == 0, f'V111 suite {field} not zero')
    seen = set()
    for case in cases:
        name = case.get('name')
        need(case.get('classname') == CLASS and name not in seen, 'Invalid or duplicate V111 case')
        need(not any(case.find(t) is not None for t in ('failure', 'error', 'skipped', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError')), f'Failed, skipped or flaky case: {name}')
        if name in CASES:
            output = (case.findtext('system-out') or '').splitlines()
            for marker in {MAIN_CASE: MARKERS, BOUNDARY_CASE: (BOUNDARY_MARKER,),
                           RETRIEVAL_CASE: (RETRIEVAL_MARKER, RETRIEVAL_PERFORMANCE_MARKER),
                           CONCURRENCY_CASE: CONCURRENCY_MARKERS}[name]:
                need(output.count(marker) == 1, f'Missing or duplicate V111 result: {marker}')
            if name == MAIN_CASE:
                checkpoints = [line for line in output if line.startswith('V111 RESTORE ATTESTATION CHECKPOINT:')]
                need(len(checkpoints) == 1, 'Missing or duplicate restore checkpoint')
                checkpoint = re.fullmatch(r'V111 RESTORE ATTESTATION CHECKPOINT: expected=([0-9a-f]{64}) old=([0-9a-f]{64}) latest=([0-9a-f]{64})', checkpoints[0])
                need(checkpoint is not None, 'Malformed restore checkpoint')
                expected, old, latest = checkpoint.groups()
                need(expected == latest and old != latest, 'Restore checkpoint mismatch')
        seen.add(name)
    need(CASES <= seen, f'Missing real V111 cases: {sorted(CASES - seen)}')


if __name__ == '__main__':
    try:
        if len(sys.argv) != 2:
            raise ValueError('Expected one Surefire report directory')
        verify(Path(sys.argv[1]))
    except (OSError, ValueError, KeyError, ET.ParseError) as exc:
        print(f'V111 INVENTORY REPORTS BLOCKED: {exc}', file=sys.stderr)
        raise SystemExit(1)
    print(f'V111 INVENTORY BACKEND PASS: {len(CASES)} real PostgreSQL cases')
