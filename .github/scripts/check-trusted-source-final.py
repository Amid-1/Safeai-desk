#!/usr/bin/env python3
"""Final *laboratory* gate. Reviewed bytes and report checks, not authorization."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys
from typing import Optional

MANIFEST = '.github/trusted-source-v3-lab.sha256.json'
DIRECTORIES = (
    'infra/message-authority',
    'attestation-service/lab/message-live',
    'attestation-service/src', 'attestation-service/sql', 'attestation-service/lab/issuer-core',
    'backend/src/main/resources/db/migration', 'backend/src/main/resources/db/acl',
    'backend/src/main/java/ru/safeai/gateway/erasure',
    'backend/src/test/java/ru/safeai/gateway/erasure',
)
FILES = (
    'infra/identity-lab/lab.py', 'infra/identity-lab/compose.yml', 'infra/identity-lab/realm.json',
    'infra/identity-lab/bao.hcl', 'infra/identity-lab/message_live.py', 'infra/identity-lab/message_transit.py',
    'infra/identity-lab/message_policy.py', 'infra/identity-lab/message_policy_test.py',
    'infra/identity-lab/message_transit_test.py', '.github/scripts/test_message_live.py',
    'attestation-service/run.sh', 'attestation-service/maven.sh', 'attestation-service/pom.xml',
    'attestation-service/Dockerfile', 'attestation-service/Dockerfile.dockerignore',
    'attestation-service/verify_package.py', 'attestation-service/test_inventory_v111_e2e.py',
    'attestation-service/test_postgres.py', 'attestation-service/lab_migrations.py',
    'attestation-service/test_permit_openbao.py', 'backend/mvnw', 'backend/.mvn/wrapper/maven-wrapper.properties',
    'attestation-service/stepup_live_lab.py', 'backend/pom.xml',
    'backend/src/main/java/ru/safeai/gateway/chat/service/ChatErasureLimits.java',
    'backend/src/main/java/ru/safeai/gateway/common/db/DatabaseMigrationMain.java',
    'backend/src/main/java/ru/safeai/gateway/common/db/RuntimeAclPolicy.java',
    'backend/src/test/resources/erasure-pending/message-worker.sql',
    'backend/src/test/resources/erasure-pending/message-resource-source.sql',
    'backend/src/test/resources/erasure-pending/message-identity-source.sql',
    'backend/src/test/resources/erasure-pending/message-review-source.sql',
    'backend/src/test/resources/erasure-pending/message-unified-worker.sql',
    '.github/scripts/check-message-unified-reports.py', '.github/scripts/test_message_unified_reports.py',
    '.github/scripts/run-message-unified-acceptance.sh', '.github/scripts/run-message-authority-acceptance.sh',
    '.github/scripts/run-message-worker-acceptance.sh',
    '.github/scripts/run-message-api-acceptance.sh',
    'frontend/src/test/messageWire.contract.ts', 'frontend/src/test/vitest.message-wire.config.ts',
    'backend/src/main/java/ru/safeai/gateway/chat/controller/MessageErasureController.java',
    'backend/src/main/java/ru/safeai/gateway/chat/service/MessageErasureInventory.java',
    'backend/src/main/java/ru/safeai/gateway/chat/service/MessageErasureRequests.java',
    'backend/src/main/java/ru/safeai/gateway/chat/repository/ChatTurnMutexRepository.java',
    'backend/src/test/java/ru/safeai/gateway/chat/service/MessageErasureAccessTest.java',
    'backend/src/test/java/ru/safeai/gateway/chat/service/MessageErasureHttpIT.java',
    'backend/src/test/java/ru/safeai/gateway/chat/service/MessageErasureInventoryIT.java',
    'frontend/src/features/chat/controller/ChatConversationMessages.tsx',
    'frontend/src/features/chat/controller/MessageErasure.tsx',
    'frontend/src/features/chat/controller/MessageErasure.css',
    'frontend/src/features/chat/controller/MessageErasure.test.tsx',
    'frontend/src/features/chat/api/messageErasure.ts',
    'frontend/src/features/chat/api/messageErasure.test.ts',
    'frontend/src/features/chat/ui/ChatMessageViews.tsx',
    'frontend/e2e/tests/message-erasure.spec.cjs',
    'frontend/package.json',
    'frontend/package-lock.json',
    '.github/scripts/check-message-resource-reports.py', '.github/scripts/test_message_resource_source.py',
    'backend/src/test/java/ru/safeai/gateway/common/db/DatabaseMigrationMainTest.java',
    'backend/src/test/java/ru/safeai/gateway/common/db/RuntimeAclPolicyTest.java',
    'backend/src/test/java/ru/safeai/gateway/migration/FlywaySequentialUpgradeIT.java',
    'backend/src/test/java/ru/safeai/gateway/testsupport/PostgresTestMigrationBootstrap.java',
    '.github/scripts/test_message_erasure_v113.py',
    'infra/scripts/apply-local-runtime-acl.sh',
    'infra/scripts/check-local-execution-authority-preflight.sh',
    'backend/src/test/java/ru/safeai/gateway/common/db/ChatExecutionV106MigrationIT.java',
    'backend/src/test/java/ru/safeai/gateway/chat/integration/ChatContentErasureV86IntegrationTest.java',
    'backend/src/test/java/ru/safeai/gateway/chat/integration/ChatErasureBatchBoundaryV86IntegrationTest.java',
    'backend/src/test/java/ru/safeai/gateway/chat/integration/ChatErasureOperatorV86IntegrationTest.java',
    '.github/scripts/check-attestation-reports.py', '.github/scripts/check-v111-inventory-reports.py',
    '.github/scripts/check-v110-authority-reports.py', '.github/scripts/check-maven-reports.py',
    '.github/scripts/check-backend-test-discovery.py', '.github/scripts/check-backend-coverage.py',
    '.github/scripts/check-flyway-migrations.py', '.github/scripts/test_attestation_ci.py',
    '.github/scripts/check-trusted-source-final.py', '.github/workflows/backend-ci.yml',
    '.github/workflows/attestation-security-ci.yml',
)


def require(ok: bool, message: str) -> None:
    if not ok:
        raise ValueError(message)


def safe_path(repo: Path, relative: str) -> Path:
    parts = Path(relative).parts
    require(bool(parts) and not Path(relative).is_absolute() and '..' not in parts,
            'Invalid reviewed path: ' + relative)
    path = repo
    for part in parts:
        path = path / part
        require(not path.is_symlink(), 'Symlink in reviewed path: ' + relative)
    return path


def source_hashes(repo: Path, directories=DIRECTORIES, files=FILES) -> dict[str, str]:
    paths = set(files)
    for relative in directories:
        directory = safe_path(repo, relative)
        require(directory.is_dir(), 'Missing reviewed directory: ' + relative)
        entries = list(directory.rglob('*'))
        require(bool(entries), 'Empty reviewed directory: ' + relative)
        for path in entries:
            name = path.relative_to(repo).as_posix()
            safe_path(repo, name)
            if not path.is_dir():
                paths.add(name)
    result = {}
    for relative in sorted(paths):
        path = safe_path(repo, relative)
        require(path.is_file(), 'Missing or nonregular reviewed file: ' + relative)
        result[relative] = hashlib.sha256(path.read_bytes()).hexdigest()
    return result


def verify_sources(repo: Path, directories=DIRECTORIES, files=FILES) -> int:
    expected = json.loads(safe_path(repo, MANIFEST).read_text(encoding='utf-8'),
                          object_pairs_hook=unique_object)
    actual = source_hashes(repo, directories, files)
    require(isinstance(expected, dict) and expected.get('schema') == 1
            and expected.get('scope') == 'LAB_ONLY_NO_PERMIT'
            and set(expected) == {'schema', 'scope', 'files'}, 'Invalid reviewed manifest')
    reviewed = expected['files']
    require(isinstance(reviewed, dict) and bool(reviewed), 'Missing reviewed files')
    require(set(reviewed) == set(actual),
            'Reviewed file inventory differs: ' + str(sorted(set(reviewed) ^ set(actual))))
    require(reviewed == actual,
            'Reviewed bytes differ: ' + str([p for p in actual if reviewed[p] != actual[p]]))
    return len(actual)


def unique_object(items):
    result = {}
    for key, value in items:
        require(key not in result, 'Duplicate reviewed manifest key: ' + key)
        result[key] = value
    return result


def commands(scope: str, java_log: Optional[Path], psql_log: Optional[Path],
             maven_log: Optional[Path]) -> list[list[str]]:
    require(scope in ('backend', 'attestation', 'full'), 'Invalid gate scope')
    result = []
    if scope in ('backend', 'full'):
        result.extend([
            ['.github/scripts/check-v111-inventory-reports.py', 'backend/target/surefire-reports', '--full'],
            ['.github/scripts/check-message-resource-reports.py', 'backend/target/surefire-reports'],
            ['.github/scripts/check-message-unified-reports.py', 'backend/target/surefire-reports'],
            ['.github/scripts/check-message-unified-reports.py', 'backend/target/surefire-reports', '--authority'],
            ['.github/scripts/check-message-unified-reports.py', 'backend/target/surefire-reports', '--worker'],
            ['.github/scripts/check-message-unified-reports.py', 'backend/target/surefire-reports', '--api'],
            ['.github/scripts/check-maven-reports.py', 'standard'],
            ['.github/scripts/check-backend-test-discovery.py'],
            ['.github/scripts/check-backend-coverage.py', '--check'],
        ])
    if scope in ('attestation', 'full'):
        if java_log is None or psql_log is None or maven_log is None:
            raise ValueError('All three Attestation logs are required')
        result.extend([
            ['.github/scripts/check-attestation-reports.py', '--java-log', str(java_log.resolve()),
             '--psql-log', str(psql_log.resolve()), '--maven-log', str(maven_log.resolve())],
            ['attestation-service/verify_package.py'],
        ])
    return result


PERMIT_MARKERS = (
    'PERMIT BOUNDARY OFFLINE PASS: 19 checks; no PERMIT',
    'ISSUER CORE OFFLINE PASS: 18 checks; actual core; simulated sources and journal; no released PERMIT',
    'DURABLE ISSUER OFFLINE PASS: 7 checks; simulated journal; no released PERMIT',
    'SIGNING OUTCOME OFFLINE PASS: 10 checks; simulated journal; no released PERMIT',
    'SIGNING JOURNAL HARDENING OFFLINE PASS: 8 checks; mocked JDBC boundaries; no PERMIT',
    'SIGNING JOURNAL VERIFICATION OFFLINE PASS: 4 checks; real Ed25519; post-commit confirmation; no PERMIT',
    'CONFIRMED ISSUER OFFLINE PASS: 27 checks; simulated sources and journal; no released PERMIT',
    'DURABLE TRUST FLOOR OFFLINE PASS: 23 checks; signed witness; fresh JVM; no released PERMIT',
    'CANONICAL BRIDGE OFFLINE PASS: 12 checks; simulated identity and DB; signed sources; no released PERMIT',
    'CANONICAL WITNESS PUBLICATION PASS: 35 checks; separate witness JVM, signed CAS and durable floor; simulated source observations; no PERMIT',
    'CANONICAL MFA ADMISSION PASS: 22 checks; signed RSA/Ed25519, simulated realm and event rows; no PERMIT',
    'CANONICAL IDENTITY SOURCE PASS: 14 checks; signed V2 source, simulated event rows and signer; no PERMIT',
    'CANONICAL ATTEMPT PASS: 9 scenarios including 8 concurrent callers; simulated MFA, KMS and journal; no released PERMIT',
    'CANONICAL PROCESS PASS: V2; separate JVM; simulated Transit; no released PERMIT',
    'MESSAGE PERMIT LAB OFFLINE PASS: real Ed25519; fail-closed local replay ledger; no released PERMIT',
    'MESSAGE JOURNAL OFFLINE PASS: exact source commitment; precision; distinct data sources; no PERMIT',
    'OPENBAO ACL PASS: 17 denied operations; no key export, rotation, cross-purpose sign or token creation',
    'PERMIT BOUNDARY LIVE JAVA PASS: dedicated lab key; strict bundle; no PERMIT',
    'OPENBAO ISSUER CORE ACL PASS: 11 denied operations; separate key and token',
    'ISSUER CORE LIVE JAVA PASS: isolated key; canonical test envelope verified; no released PERMIT',
    'CANONICAL TRANSIT LIVE PASS: V2; separate JVM; OpenBao; synthetic frame; no released PERMIT',
    'MESSAGE PERMIT LAB LIVE PASS: isolated OpenBao key; signed envelope; local replay barrier; no released PERMIT',
    'MESSAGE JOURNAL JDBC LIVE PASS: exact witness; real OpenBao; committed start; concurrent replay; revocation; acknowledgement loss; no PERMIT',
    'MESSAGE JOURNAL CRASH RESTORE PASS: two JVM halts; PostgreSQL crash; exact dump restore; cross-purpose replay denied; no PERMIT',
    'DURABLE ISSUER ACL PASS: dedicated reserver; no raw journal mutation',
    'DURABLE ISSUER CASE PASS: success and fresh JVM replay; 1 reservation; 11 refs; one KMS call',
    'DURABLE ISSUER CASE PASS: concurrent collision; 1 reservation; 11 refs; one KMS call',
    'DURABLE ISSUER CASE PASS: JVM halt 74 after commit; fresh JVM replay; zero KMS calls',
    'DURABLE ISSUER CASE PASS: lost successful KMS response; fresh JVM replay; one KMS call',
    'DURABLE ISSUER CASE PASS: injected post-commit acknowledgement loss; fresh JVM replay; zero KMS calls',
    'SIGNING OUTCOME ACL PASS: distinct writer and reconciler; no raw mutation',
    'SIGNING OUTCOME INITIAL PASS: 5 reservations; 3 starts; 2 verified; 3 unknown',
    'DURABLE ISSUER RESTORE PASS: latest custom dump; exact reservation ledger; replay denied',
    'OPENBAO DURABLE RESERVATION LIVE PASS: 5 reservations; 55 refs; 3 KMS calls; no released PERMIT',
    'SIGNING OUTCOME CASE PASS: post-sign rejection; denied persisted',
    'SIGNING OUTCOME CASE PASS: JVM halt 75 after start; no KMS call',
    'SIGNING OUTCOME CASE PASS: JVM halt 76 after KMS; no terminal before reconciliation',
    'SIGNING OUTCOME CASE PASS: start acknowledgement loss; no KMS call',
    'SIGNING OUTCOME CASE PASS: terminal acknowledgement loss; verified observation only',
    'SIGNING OUTCOME RECONCILIATION PASS: expired incomplete; concurrent writer/reconciler; one terminal; late verified denied',
    'SIGNING OUTCOME RESTORE PASS: exact reservation and outcome ledgers; no replay',
    'CANONICAL MFA ADMISSION JDBC LIVE PASS: actual V6/V8; exact pair; fresh read; wrong hold, pin and secret denied; no PERMIT',
    'CANONICAL IDENTITY JDBC LIVE PASS: actual V6/V8; signed identity; wrong secret and reader revocation denied; test IdP and keys; no PERMIT',
    'SIGNING JOURNAL HARDENING LIVE PASS: verifier role; composite FK; commit visibility; bounded discovery; ACL drift; lock timeout; PostgreSQL crash recovery; no PERMIT',
    'SIGNING JOURNAL V7 LIVE PASS: bounded confirmations; reserve ACL and key gate; exact restored functions and constraints; no PERMIT',
    'OPENBAO SIGNING OUTCOME LIVE PASS: 10 reservations; 110 refs; 8 starts; 3 verified; 1 denied; 6 unknown; 6 KMS calls; no released PERMIT',
    'OPENBAO PERMIT BOUNDARY LIVE PASS: pinned image; scoped one-use token; ACL denied; no PERMIT',
    'OPENBAO ISSUER CORE LIVE PASS: actual issuer; verified envelope only; simulated reservation; no released PERMIT',
)


def verify_permit_log(path: Optional[Path]) -> None:
    if path is None:
        raise ValueError('OpenBao boundary acceptance log is required')
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 65536,
            'Missing or invalid OpenBao boundary acceptance log')
    lines = path.read_text(encoding='utf-8').splitlines()
    require(not any('BLOCKED:' in line for line in lines), 'OpenBao boundary run blocked')
    for marker in PERMIT_MARKERS:
        require(lines.count(marker) == 1, 'Missing or duplicate OpenBao boundary marker: ' + marker)
    require([lines.index(marker) for marker in PERMIT_MARKERS] == sorted(lines.index(marker) for marker in PERMIT_MARKERS),
            'OpenBao boundary markers out of order')


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo', type=Path, default=Path('.'))
    parser.add_argument('--scope', choices=['backend', 'attestation', 'full'], required=True)
    parser.add_argument('--java-log', type=Path)
    parser.add_argument('--psql-log', type=Path)
    parser.add_argument('--maven-log', type=Path)
    parser.add_argument('--permit-log', type=Path)
    args = parser.parse_args()
    try:
        repo = args.repo.resolve(strict=True)
        checks = commands(args.scope, args.java_log, args.psql_log, args.maven_log)
        count = verify_sources(repo)
        if args.scope in ('attestation', 'full'):
            verify_permit_log(args.permit_log)
        for command in checks:
            subprocess.run([sys.executable, *command], cwd=repo, check=True)
        print(f'TRUSTED SOURCE FINAL {args.scope.upper()} LAB PASS: {count} reviewed files; no PERMIT; Production HOLD')
        return 0
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        print(f'TRUSTED SOURCE FINAL BLOCKED: {exc}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
