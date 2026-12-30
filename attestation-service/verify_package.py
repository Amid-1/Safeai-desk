#!/usr/bin/env python3
# SafeAI-Desk/attestation-service/verify_package.py
"""Fail closed on packaging drift; no network, secrets, or database operations."""
import argparse
from pathlib import Path
import re
import subprocess
import zipfile

HERE = Path(__file__).resolve().parent
PACKAGE = 'ru/safeai/attestation/'
CONTRACTS = (
    'ru/safeai/gateway/erasure/ChatExecutionPermitVerifier',
    'ru/safeai/gateway/erasure/ChatExecutionAuthorityReader',
    'ru/safeai/gateway/erasure/ChatExecutionFrozenManifest',
    'ru/safeai/gateway/erasure/ChatExecutionTrustStore',
    'ru/safeai/gateway/chat/service/ChatErasureLimits',
)


def require(ok: bool, message: str) -> None:
    if not ok:
        raise RuntimeError(message)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java', default='java')
    args = parser.parse_args()
    target = HERE / 'target'
    for contract_name in CONTRACTS:
        rel = Path(contract_name + '.java')
        source = HERE.parent / 'backend/src/main/java' / rel
        copied = target / 'generated-sources/contracts' / rel
        require(source.read_bytes() == copied.read_bytes(), 'Backend contract drift: ' + contract_name)
    jar = target / 'safeai-attestation-lab.jar'
    libraries = sorted(p.name for p in (target / 'lib').glob('*.jar'))
    require('postgresql-42.7.15.jar' in libraries, 'Reviewed JDBC driver missing')
    require(all(re.fullmatch(r'(postgresql-42\.7\.15|checker-qual-[0-9.]+)\.jar', n)
                for n in libraries), 'Unexpected runtime dependency: ' + str(libraries))
    with zipfile.ZipFile(jar) as archive:
        entries = archive.namelist()
        require(len(entries) == len(set(entries)), 'Duplicate jar entry')
        for contract_name in CONTRACTS:
            require(contract_name + '.class' in entries, 'Missing contract: ' + contract_name)
        require(PACKAGE + 'AttestationLabMain.class' in entries, 'Missing entry point')
        require(PACKAGE + 'JdbcInventorySource.class' in entries, 'Missing independent inventory adapter')
        require(PACKAGE + 'IndependentTrustReader.class' in entries, 'Missing independent trust reader')
        require(PACKAGE + 'LabSourceEvidenceV3.class' in entries, 'Missing V3 diagnostic boundary')
        require(PACKAGE + 'LabCryptographicEvidenceV3.class' in entries, 'Missing V3 cryptographic lab verifier')
        require(PACKAGE + 'LabSourceAdmissionContract.class' in entries, 'Missing diagnostic admission contract')
        require(PACKAGE + 'JdbcCommittedReceiptReader.class' in entries, 'Missing independent receipt adapter')
        require(PACKAGE + 'JdbcMfaEventReader.class' in entries, 'Missing independent MFA event adapter')
        for name in ('LabCanonicalMfaPolicy', 'LabCanonicalMfaSession', 'LabCanonicalMfaAdmission'):
            require(PACKAGE + name + '.class' in entries, 'Missing diagnostic MFA component: ' + name)
        require(PACKAGE + 'LabIndependentAdmission.class' in entries, 'Missing independent admission')
        require(PACKAGE + 'LabTrustedSemanticEvidence.class' in entries, 'Missing trusted semantic evidence verifier')
        require(PACKAGE + 'LabSigningRevalidation.class' in entries, 'Missing signing revalidation gate')
        require(PACKAGE + 'LabExternalTrustWitness.class' in entries, 'Missing external witness verifier')
        require(all(n.startswith(PACKAGE) or any(
            n == c + '.class' or n.startswith(c + '$') for c in CONTRACTS)
            for n in entries if n.endswith('.class')), 'Unexpected executable class')
        require(not any(('Test' in n.rsplit('/', 1)[-1] or 'JdbcIT' in n.rsplit('/', 1)[-1]
                         or 'JdbcMfaEventReaderIT' in n.rsplit('/', 1)[-1]
                         or 'LabLiveWitnessIT' in n.rsplit('/', 1)[-1]
                         or 'LabWitnessRestoreIT' in n.rsplit('/', 1)[-1]
                         or 'LabPersistentWitness' in n.rsplit('/', 1)[-1]
                         or 'LabIsolatedTransit' in n.rsplit('/', 1)[-1]
                         or 'LabFullLiveSigningIT' in n.rsplit('/', 1)[-1]
                         or 'LabCanonical' in n.rsplit('/', 1)[-1] and 'Fixture' in n.rsplit('/', 1)[-1]
                         or n.startswith(PACKAGE + 'LabCanonicalAdmission')
                         or n.startswith(PACKAGE + 'LabDurableTrustFloor')
                         or n.startswith(PACKAGE + 'LabMessagePermit')
                         or 'LabTrustFixture' in n.rsplit('/', 1)[-1]
                         or 'LabEvidenceSignerFixture' in n.rsplit('/', 1)[-1])
                        for n in entries if n.endswith('.class')),
                'Test class leaked into runtime')
        manifest = archive.read('META-INF/MANIFEST.MF').decode('utf-8').replace('\r\n ', '')
        require('Main-Class: ru.safeai.attestation.AttestationLabMain' in manifest, 'Wrong entry point')
        require('lib/postgresql-42.7.15.jar' in manifest, 'Missing driver manifest classpath')
    cases: tuple[tuple[list[str], int, str], ...] = (
        (['--help'], 0, 'no evidence or permit'),
        (['production'], 2, 'DENIED:'),
    )
    for argv, exit_code, marker in cases:
        result = subprocess.run([args.java, '-jar', str(jar), *argv], stdin=subprocess.DEVNULL,
                                capture_output=True, text=True, timeout=15)
        require(result.returncode == exit_code and marker in result.stdout + result.stderr,
                'Unexpected CLI behavior: ' + str(argv))
    print('ATTESTATION PACKAGE PASS: contract bytes, runtime boundary, help and fail-closed CLI')


if __name__ == '__main__':
    main()
