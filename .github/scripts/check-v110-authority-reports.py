#!/usr/bin/env python3
"""Require the real V110 authority tests in Backend CI, with no skipped cases."""
from pathlib import Path
import sys
from xml.etree import ElementTree

CLASS = 'ru.safeai.gateway.erasure.ChatExecutionAssessmentIT'
CASES = frozenset({
    'v110IndependentJdbcSourceObservesAndRevocationIsImmediate',
    'v110AuthoritySourceHasOnlyFunctionPrivilegeAndRealIsolationCheck',
    'v110AuthoritySourceDeniesNewHold',
    'v110AuthoritySourceDeniesChangedResourceVersion',
    'v110AuthoritySourceDeniesChangedUserVersion',
    'v110AuthoritySourceDeniesChangedOrganizationVersion',
    'v110AuthoritySourceDeniesRevokedReviewer',
    'v110AuthoritySourceDeniesWithdrawnCase',
    'v110AuthoritySourceDeniesExpiredGrant',
})


def need(ok: bool, message: str) -> None:
    if not ok:
        raise ValueError(message)


def verify(directory: Path) -> None:
    root = ElementTree.parse(directory / f'TEST-{CLASS}.xml').getroot()
    need(root.tag == 'testsuite' and root.get('name') == CLASS, 'Invalid V110 suite')
    cases = root.findall('testcase')
    need(int(root.attrib['tests']) == len(cases), 'V110 test count mismatch')
    for field in ('failures', 'errors', 'skipped'):
        need(int(root.attrib[field]) == 0, f'V110 suite {field} not zero')
    seen: set[str] = set()
    for case in cases:
        name = case.get('name')
        if not name or case.get('classname') != CLASS or name in seen:
            raise ValueError('Invalid or duplicate V110 case')
        need(not any(case.find(t) is not None for t in ('failure', 'error', 'skipped', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError')), f'Failed, skipped or flaky case: {name}')
        seen.add(name)
    need(CASES <= seen, f'Missing real V110 cases: {sorted(CASES - seen)}')


if __name__ == '__main__':
    try:
        if len(sys.argv) != 2:
            raise ValueError('Expected one Surefire report directory')
        verify(Path(sys.argv[1]))
    except (OSError, ValueError, KeyError, ElementTree.ParseError) as exc:
        print(f'V110 AUTHORITY REPORTS BLOCKED: {exc}', file=sys.stderr)
        raise SystemExit(1)
    print(f'V110 AUTHORITY BACKEND PASS: {len(CASES)} real PostgreSQL cases')
