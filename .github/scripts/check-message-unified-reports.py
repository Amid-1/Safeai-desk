#!/usr/bin/env python3
"""Require the complete R3b independent source and worker test matrix."""
from pathlib import Path
import sys
from xml.etree import ElementTree

PACKAGE = 'ru.safeai.gateway.erasure.'
REVIEW = PACKAGE + 'MessageReviewReaderIT'
COMBINED = 'workerCombinesIndependentMessageObservations'
MARKER = 'MESSAGE UNIFIED JDBC PASS'
EXPECTED = {
    PACKAGE + 'MessageIdentityAuthorityTest': {'verifiesExactSignedPairAndFreshConsumption'},
    PACKAGE + 'MessageIdentitySourceIT': {'committedMfaPairRejectsReplayAclDriftAndRevocation'},
    PACKAGE + 'MessageReviewReaderTest': {'matchesOnlyFreshExactResourceAndEpochs', 'rejectsUnboundOrStaleGrant'},
    REVIEW: {'messageReviewRequiresCurrentAuthorityAndNoLegalHold', COMBINED},
    PACKAGE + 'MessageTrustGuardTest': {'enforcesSignedHeadsRotationReplayAndRecovery(Path)'},
    PACKAGE + 'MessageExecutionWorkerTest': {
        'enforcesIndependentInputs', 'rollbackAndRotationBurnAttempt', 'uncertainCommitOnlyReconciles',
    },
}
RECOVERY = PACKAGE + 'MessageWitnessRecoveryIT'
RECOVERED = 'reconcilesExactReceiptAcrossRevocationOverMutualTls'
AUTHORITY_MARKER = 'MESSAGE AUTHORITY JDBC MTLS RECOVERY PASS'
AUTHORITY = {
    PACKAGE + 'MessageAuthorityPolicyTest': {
        'pinsIndependentSignersAndExactJournalHeads', 'rejectsStaleSkippedOrMisdirectedApprovals',
        'enforcesRevocationBeforeRotationAndRetiresKeys', 'verifiesRootOwnershipAndSnapshotWindow',
    },
    PACKAGE + 'MessageAuthorityLedgerIT': {
        'restartPreservesBurnAndConfirmation', 'concurrentReservationsAndPartialCollision',
        'rejectsRollbackForkAndWrongDeployment', 'requiresProvisioningAndNarrowPrivileges',
    },
    RECOVERY: {
        RECOVERED, 'partialPublishBlocksUntilExactReadbackAndRejectsRestoredWitness',
        'rejectsUnseededCorruptOrOverprivilegedHistoryAndUnstableSigning',
    },
}
BAD = frozenset({'failure', 'error', 'skipped', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError'})


def verify_reports(directory: Path, *, authority: bool = False) -> int:
    expected, suite, method, marker, prefix = (
        (AUTHORITY, RECOVERY, RECOVERED, AUTHORITY_MARKER, 'MESSAGE AUTHORITY JDBC')
        if authority else (EXPECTED, REVIEW, COMBINED, MARKER, 'MESSAGE UNIFIED JDBC')
    )
    if directory.is_symlink() or not directory.is_dir():
        raise ValueError('Missing or invalid Surefire directory')
    total = 0
    for cls, required in expected.items():
        path = directory / f'TEST-{cls}.xml'
        if path.is_symlink() or not path.is_file() or path.stat().st_size > 16 * 1024 * 1024:
            raise ValueError(f'Missing or invalid report for {cls}')
        xml = path.read_bytes()
        if b'<!DOCTYPE' in xml or b'\x00' in xml:
            raise ValueError(f'Unsupported XML in {cls}')
        root = ElementTree.fromstring(xml)
        if (root.tag != 'testsuite' or root.get('name') != cls or root.get('tests') != str(len(required))
                or any(root.get(key) != '0' for key in ('failures', 'errors', 'skipped'))
                or any(node.tag in BAD for node in root.iter())):
            raise ValueError(f'Unclean or incomplete suite {cls}')
        cases = root.findall('testcase')
        if (len(cases) != len(required) or len(cases) != len(root.findall('.//testcase'))
                or {case.get('name') for case in cases} != required
                or any(case.get('classname') != cls for case in cases)):
            raise ValueError(f'Missing, duplicate or unexpected cases in {cls}')
        owner = next((case for case in cases if cls == suite and case.get('name') == method), None)
        outputs = owner.findall('system-out') if owner is not None else []
        if cls == suite and len(outputs) != 1:
            raise ValueError('Missing or duplicate combined JDBC output')
        for node in root.iter('system-out'):
            markers = [line for line in (node.text or '').splitlines() if line.startswith(prefix)]
            if markers != ([marker] if node in outputs else []):
                raise ValueError(f'Invalid or misplaced combined JDBC evidence in {cls}')
        total += len(cases)
    return total


if __name__ == '__main__':
    try:
        authority_mode = sys.argv[2:] == ['--authority']
        if len(sys.argv) != 2 and not authority_mode:
            raise ValueError('Expected one Surefire report directory')
        count = verify_reports(Path(sys.argv[1]), authority=authority_mode)
    except ValueError as failure:
        print(f'MESSAGE UNIFIED REPORTS BLOCKED: {failure}', file=sys.stderr)
        sys.exit(1)
    except (OSError, ElementTree.ParseError):
        print('MESSAGE UNIFIED REPORTS BLOCKED: unreadable or malformed XML', file=sys.stderr)
        sys.exit(1)
    if authority_mode:
        print(f'MESSAGE AUTHORITY REPORTS PASS: {len(AUTHORITY)} suites, {count} cases, JDBC and mutual TLS')
    else:
        print(f'MESSAGE UNIFIED REPORTS PASS: {len(EXPECTED)} suites, {count} cases, combined JDBC lab')
