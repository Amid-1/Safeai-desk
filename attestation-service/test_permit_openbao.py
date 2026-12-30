#!/usr/bin/env python3
# SafeAI-Desk/attestation-service/test_permit_openbao.py
"""Disposable OpenBao boundary acceptance. Never connects to an existing KMS or DB."""
from __future__ import annotations

import argparse
import base64
import concurrent.futures
from dataclasses import dataclass
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import select
import shutil
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid
from typing import Mapping, Sequence

from lab_migrations import BOOTSTRAP, FILES, migration_sql, loopback_port

HERE = Path(__file__).resolve().parent
REPO = HERE.parent
# Docker Hub multi-platform index, 2.7.3, both amd64 and arm64.
IMAGE = 'openbao/openbao:2.7.3@sha256:ba4b133eb9586630024e71a617e66f37f29cc3534cdd46a6233e098ceded8dc9'
KEY = 'lab-permit-boundary'
PEERS = ('lab-identity', 'lab-manifest', 'lab-decision', 'lab-permit')
POLICY = 'safeai-permit-boundary-probe'
CORE_KEY = 'lab-issuer-core'
MESSAGE_KEY = 'lab-message-permit'
MESSAGE_POLICY = 'safeai-message-permit-probe'
MESSAGE_OFFLINE = 'MESSAGE PERMIT LAB OFFLINE PASS: real Ed25519; fail-closed local replay ledger; no released PERMIT'
MESSAGE_LIVE = 'MESSAGE PERMIT LAB LIVE PASS: isolated OpenBao key; signed envelope; local replay barrier; no released PERMIT'
CORE_POLICY = 'safeai-issuer-core-probe'
FULL_POLICY = 'safeai-full-revalidation-probe'
PG_IMAGE = 'pgvector/pgvector:0.8.7-pg16-trixie@sha256:9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a'
PG_DB = 'safeai_attestation_lab'
PG_ROLE = 'safeai_permit_reserver'
WRITER = 'safeai_permit_outcome_writer'
VERIFIER = 'safeai_permit_outcome_verifier'
RECONCILER = 'safeai_permit_reconciler'
HALTS = {'crash': 74, 'crash-start': 75, 'crash-signed': 76}
OUTCOME_OFFLINE = 'SIGNING OUTCOME OFFLINE PASS: 10 checks; simulated journal; no released PERMIT'
HARDENING_OFFLINE = 'SIGNING JOURNAL HARDENING OFFLINE PASS: 8 checks; mocked JDBC boundaries; no PERMIT'
VERIFICATION_OFFLINE = 'SIGNING JOURNAL VERIFICATION OFFLINE PASS: 4 checks; real Ed25519; post-commit confirmation; no PERMIT'
HARDENING_LIVE = 'SIGNING JOURNAL HARDENING LIVE PASS: verifier role; composite FK; commit visibility; bounded discovery; ACL drift; lock timeout; PostgreSQL crash recovery; no PERMIT'
OUTCOME_MARKERS = (
    'SIGNING OUTCOME ACL PASS: distinct writer and reconciler; no raw mutation',
    'SIGNING OUTCOME INITIAL PASS: 5 reservations; 3 starts; 2 verified; 3 unknown',
    'SIGNING OUTCOME CASE PASS: post-sign rejection; denied persisted',
    'SIGNING OUTCOME CASE PASS: JVM halt 75 after start; no KMS call',
    'SIGNING OUTCOME CASE PASS: JVM halt 76 after KMS; no terminal before reconciliation',
    'SIGNING OUTCOME CASE PASS: start acknowledgement loss; no KMS call',
    'SIGNING OUTCOME CASE PASS: terminal acknowledgement loss; verified observation only',
    'SIGNING OUTCOME RECONCILIATION PASS: expired incomplete; concurrent writer/reconciler; one terminal; late verified denied',
    'SIGNING OUTCOME RESTORE PASS: exact reservation and outcome ledgers; no replay',
    'OPENBAO SIGNING OUTCOME LIVE PASS: 10 reservations; 110 refs; 8 starts; 3 verified; 1 denied; 6 unknown; 6 KMS calls; no released PERMIT',
)
DURABLE_OFFLINE_MARKER = 'DURABLE ISSUER OFFLINE PASS: 7 checks; simulated journal; no released PERMIT'
DURABLE_MARKERS = (
    'DURABLE ISSUER ACL PASS: dedicated reserver; no raw journal mutation',
    'DURABLE ISSUER CASE PASS: success and fresh JVM replay; 1 reservation; 11 refs; one KMS call',
    'DURABLE ISSUER CASE PASS: concurrent collision; 1 reservation; 11 refs; one KMS call',
    'DURABLE ISSUER CASE PASS: JVM halt 74 after commit; fresh JVM replay; zero KMS calls',
    'DURABLE ISSUER CASE PASS: lost successful KMS response; fresh JVM replay; one KMS call',
    'DURABLE ISSUER CASE PASS: injected post-commit acknowledgement loss; fresh JVM replay; zero KMS calls',
    'DURABLE ISSUER RESTORE PASS: latest custom dump; exact reservation ledger; replay denied',
    'OPENBAO DURABLE RESERVATION LIVE PASS: 5 reservations; 55 refs; 3 KMS calls; no released PERMIT',
)
CORE_OFFLINE_MARKER = 'ISSUER CORE OFFLINE PASS: 18 checks; actual core; simulated sources and journal; no released PERMIT'
CORE_ACL_MARKER = 'OPENBAO ISSUER CORE ACL PASS: 11 denied operations; separate key and token'
CORE_JAVA_MARKER = 'ISSUER CORE LIVE JAVA PASS: isolated key; canonical test envelope verified; no released PERMIT'
CORE_LIVE_MARKER = 'OPENBAO ISSUER CORE LIVE PASS: actual issuer; verified envelope only; simulated reservation; no released PERMIT'
OFFLINE_MARKER = 'PERMIT BOUNDARY OFFLINE PASS: 19 checks; no PERMIT'
JAVA_MARKER = 'PERMIT BOUNDARY LIVE JAVA PASS: dedicated lab key; strict bundle; no PERMIT'
LIVE_MARKER = 'OPENBAO PERMIT BOUNDARY LIVE PASS: pinned image; scoped one-use token; ACL denied; no PERMIT'
# Fixed path only; no batch input, alternate algorithm or caller-chosen signing key.
# Version is also checked in the key metadata and the returned signature.
POLICY_TEXT = '''path "transit/sign/lab-permit-boundary" {
  capabilities = ["update"]
  required_parameters = ["input", "key_version"]
  allowed_parameters = {
    "input" = []
    "key_version" = ["1"]
  }
}
'''


def require(ok: object, message: str) -> None:
    if not ok:
        raise RuntimeError(message)


def unique_object(items: list[tuple[str, object]]) -> dict[str, object]:
    out: dict[str, object] = {}
    for key, value in items:
        require(key not in out, 'Duplicate JSON field')
        out[key] = value
    return out


@dataclass(frozen=True, slots=True)
class ReservationRow:
    permit_id: str
    digest: str
    reserved_at: str
    deadline: str


@dataclass(frozen=True, slots=True)
class UsedRefRow:
    ref: str
    permit_id: str


@dataclass(frozen=True, slots=True)
class SigningStartRow:
    permit_id: str
    reservation_digest: str
    request_nonce: str
    request_digest: str
    started_at: str


@dataclass(frozen=True, slots=True)
class SigningOutcomeRow:
    permit_id: str
    outcome: str
    reason: str
    observed_at: str
    signature_digest: str | None
    recorded_by: str
    request_digest: str | None


@dataclass(frozen=True, slots=True)
class SigningLedger:
    reservations: tuple[ReservationRow, ...]
    used_refs: tuple[UsedRefRow, ...]
    signing_starts: tuple[SigningStartRow, ...]
    signing_outcomes: tuple[SigningOutcomeRow, ...]


def checked_json_object(value: object, message: str) -> dict[str, object]:
    if not isinstance(value, dict):
        raise RuntimeError(message)
    result: dict[str, object] = {}
    for key, item in value.items():
        if not isinstance(key, str):
            raise RuntimeError(message)
        result[key] = item
    return result


def checked_json_text(value: object, message: str) -> str:
    if not isinstance(value, str):
        raise RuntimeError(message)
    return value


def checked_json_array(value: object, message: str) -> tuple[object, ...]:
    if not isinstance(value, list):
        raise RuntimeError(message)
    return tuple(value)


def checked_ledger_row(value: object, table: str, fields: tuple[str, ...]) -> dict[str, object]:
    message = 'Invalid signing ledger row shape: ' + table
    row = checked_json_object(value, message)
    if set(row) != set(fields):
        raise RuntimeError(message)
    return row


def ledger_text(row: dict[str, object], key: str, table: str) -> str:
    return checked_json_text(row[key], 'Invalid signing ledger field type: ' + table)


def ledger_nullable_text(row: dict[str, object], key: str, table: str) -> str | None:
    value = row[key]
    if value is None:
        return None
    return checked_json_text(value, 'Invalid signing ledger field type: ' + table)


def parse_reservation(value: object) -> ReservationRow:
    table = 'reservations'
    row = checked_ledger_row(value, table, ('permit_id', 'digest', 'reserved_at', 'deadline'))
    return ReservationRow(ledger_text(row, 'permit_id', table), ledger_text(row, 'digest', table),
                          ledger_text(row, 'reserved_at', table), ledger_text(row, 'deadline', table))


def parse_used_ref(value: object) -> UsedRefRow:
    table = 'used_refs'
    row = checked_ledger_row(value, table, ('ref', 'permit_id'))
    return UsedRefRow(ledger_text(row, 'ref', table), ledger_text(row, 'permit_id', table))


def parse_signing_start(value: object) -> SigningStartRow:
    table = 'signing_starts'
    row = checked_ledger_row(value, table, ('permit_id', 'reservation_digest', 'request_nonce',
                                             'request_digest', 'started_at'))
    return SigningStartRow(ledger_text(row, 'permit_id', table), ledger_text(row, 'reservation_digest', table),
                           ledger_text(row, 'request_nonce', table), ledger_text(row, 'request_digest', table),
                           ledger_text(row, 'started_at', table))


def parse_signing_outcome(value: object) -> SigningOutcomeRow:
    table = 'signing_outcomes'
    row = checked_ledger_row(value, table, ('permit_id', 'outcome', 'reason', 'observed_at',
                                             'signature_digest', 'recorded_by', 'request_digest'))
    return SigningOutcomeRow(ledger_text(row, 'permit_id', table), ledger_text(row, 'outcome', table),
                             ledger_text(row, 'reason', table), ledger_text(row, 'observed_at', table),
                             ledger_nullable_text(row, 'signature_digest', table),
                             ledger_text(row, 'recorded_by', table),
                             ledger_nullable_text(row, 'request_digest', table))


def parse_signing_ledger(text: str) -> SigningLedger:
    """Validate the exact V3/V5 JSON projection and construct immutable typed records."""
    value: object = json.loads(text, object_pairs_hook=unique_object)
    data = checked_json_object(value, 'Invalid signing ledger shape')
    if set(data) != {'reservations', 'used_refs', 'signing_starts', 'signing_outcomes'}:
        raise RuntimeError('Invalid signing ledger shape')
    return SigningLedger(
        reservations=tuple(parse_reservation(item) for item in
                           checked_json_array(data['reservations'], 'Invalid signing ledger rows: reservations')),
        used_refs=tuple(parse_used_ref(item) for item in
                        checked_json_array(data['used_refs'], 'Invalid signing ledger rows: used_refs')),
        signing_starts=tuple(parse_signing_start(item) for item in
                             checked_json_array(data['signing_starts'], 'Invalid signing ledger rows: signing_starts')),
        signing_outcomes=tuple(parse_signing_outcome(item) for item in
                               checked_json_array(data['signing_outcomes'], 'Invalid signing ledger rows: signing_outcomes')),
    )


def reservation_order(row: ReservationRow) -> tuple[datetime, str]:
    return datetime.fromisoformat(row.deadline), row.permit_id


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def request(port: int, path: str, token: str | None = None, data: Mapping[str, object] | None = None,
            expected: int | tuple[int, ...] = 200, method: str | None = None) -> dict[str, object]:
    require(isinstance(port, int) and 1 <= port <= 65535, 'Invalid lab port')
    require(path.startswith('/v1/') and not any(c in path for c in '?\\#%'), 'Invalid lab path')
    headers = {'Accept': 'application/json'}
    if token is not None:
        require(re.fullmatch(r'[A-Za-z0-9._-]{8,1024}', token), 'Invalid ephemeral token')
        headers['X-Vault-Token'] = token
    body = None
    if data is not None:
        headers['Content-Type'] = 'application/json'
        body = json.dumps(dict(data), separators=(',', ':')).encode('ascii')
    statuses = expected if isinstance(expected, tuple) else (expected,)
    try:
        with OPENER.open(urllib.request.Request('http://127.0.0.1:' + str(port) + path,
                                                body, headers, method=method), timeout=5) as response:
            require(response.status in statuses, 'Unexpected HTTP status: ' + str(response.status))
            raw = response.read(65537)
            require(len(raw) <= 65536, 'Response too large')
            if not raw:
                return {}
            payload: object = json.loads(raw, object_pairs_hook=unique_object)
            return checked_json_object(payload, 'Expected JSON object from disposable KMS')
    except urllib.error.HTTPError as error:
        if error.code in statuses:
            return {}
        raise RuntimeError('Unexpected HTTP status: ' + str(error.code) + ' at ' + path) from None


def docker(*args: str, env: dict[str, str] | None = None, timeout: int = 60,
           required: bool = True) -> subprocess.CompletedProcess[str]:
    result = subprocess.run(['docker', *args], env=env, capture_output=True, text=True, timeout=timeout)
    if required:
        require(result.returncode == 0, 'Docker operation failed: ' + args[0])
    return result


def java_env() -> dict[str, str]:
    return {k: os.environ[k] for k in ('PATH', 'JAVA_HOME', 'LANG', 'LC_ALL', 'TMPDIR', 'SystemRoot') if k in os.environ}


def compile_tests(classes):
    erasure = REPO / 'backend/src/main/java/ru/safeai/gateway/erasure'
    test = HERE / 'src/test/java/ru/safeai/attestation'
    suites = ('IdentityBindingServiceTest', 'StepUpLabTest', 'LabCandidateHandoffTest', 'LabPersistentIntentTest',
              'LabSourceEvidenceV3Test', 'LabIndependentInventoryTest', 'IndependentTrustReaderTest', 'LabTrustFixture',
              'LabEvidenceSignerFixture', 'LabTrustedContextTest', 'LabCryptographicEvidenceV3Test',
              'AttestationHardeningChecks', 'LabPermitOpenBaoBoundaryTest', 'LabPersistentWitness',
              'LabCanonicalAdmission', 'LabDurableTrustFloor', 'LabDurableTrustFloorTest', 'LabCanonicalAdmissionFixture', 'LabCanonicalMfaFixture', 'LabCanonicalMfaTest',
              'LabCanonicalMfaJdbcFixture', 'LabCanonicalMfaJdbcIT')
    sources = [erasure / (name + '.java') for name in ('ChatExecutionPermitVerifier', 'ChatExecutionAuthorityReader',
                                                      'ChatExecutionFrozenManifest', 'ChatExecutionTrustStore',
                                                      'MessageExecutionPermitVerifier')]
    sources.append(erasure.parent / 'chat/service/ChatErasureLimits.java')
    sources.extend(sorted((HERE / 'src/main/java/ru/safeai/attestation').glob('*.java')))
    sources.extend(test / (name + '.java') for name in suites)
    subprocess.run(['javac', '--release', '21', '-Xlint:all', '-Werror', '-d', str(classes),
                    *map(str, sources)], check=True, timeout=120, env=java_env())


def compile_issuer(classes, build):
    # No projection or stub in acceptance. Compile the actual reviewed Java sources with the
    # existing Backend Maven wrapper in a disposable tree; never start the application.
    backend = REPO / 'backend'
    build.mkdir()
    for relative in ('pom.xml', 'mvnw', '.mvn/wrapper/maven-wrapper.properties'):
        target = build / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(backend / relative, target)
    shutil.copytree(backend / 'src/main/java', build / 'src/main/java')
    deps = build / 'dependencies.txt'
    env = java_env()
    if 'HOME' in os.environ:
        env['HOME'] = os.environ['HOME']
    result = subprocess.run(['bash', 'mvnw', '--batch-mode', '--no-transfer-progress', 'compile',
                             'org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath',
                             '-DincludeScope=runtime', '-Dmdep.outputFile=' + str(deps)], cwd=build,
                            capture_output=True, text=True, timeout=600, env=env)
    require(result.returncode == 0 and deps.is_file(), 'Disposable Backend Maven compile failed; check Maven dependency access')
    dependency_path = deps.read_text(encoding='utf-8').strip()
    require(bool(dependency_path) and all(Path(p).is_file() for p in dependency_path.split(os.pathsep)),
            'Missing compiled dependency classpath')
    source = build / 'target/classes/ru/safeai/gateway/erasure'
    target = classes / 'ru/safeai/gateway/erasure'
    # Only the actual core and required Spring-associated record containers, not the application JAR.
    names = ('ChatExecutionPermitIssuer', 'ChatExecutionIndependentEvidence', 'ChatExecutionSourceEvidence',
             'ChatExecutionAuthorityAttestor', 'ChatExecutionAssessment', 'ChatExecutionInventoryReader',
             'ChatExecutionPermitJournalLab')
    for name in names:
        require((source / (name + '.class')).is_file(), 'Missing compiled issuer contract: ' + name)
        for path in source.glob(name + '*.class'):
            if path.name == name + '.class' or path.name.startswith(name + '$'):
                shutil.copy2(path, target / path.name)
    cp = os.pathsep.join((str(classes), dependency_path))
    compile_path = os.pathsep.join((str(classes), str(build / 'target/classes'), dependency_path))
    root = HERE / 'lab/issuer-core'
    subprocess.run(['javac', '--release', '21', '-Xlint:all', '-Werror', '-proc:none', '-cp', compile_path, '-d', str(classes),
                    str(root / 'ru/safeai/attestation/LabIssuerCoreTransit.java'),
                    str(root / 'ru/safeai/attestation/LabMessagePermitJournal.java'),
                    str(root / 'ru/safeai/attestation/LabMessagePermitIssuer.java'),
                    str(root / 'ru/safeai/attestation/LabMessagePermitTransit.java'),
                    str(root / 'ru/safeai/attestation/LabMessagePermitIssuerTest.java'),
                    str(root / 'ru/safeai/attestation/LabMessagePermitPostgres.java'),
                    str(root / 'ru/safeai/attestation/LabMessagePermitPostgresTest.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabPermitIssuerCoreProbe.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabPermitDurableJournalProbe.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabSigningOutcomeJournal.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabSigningJournalHardeningTest.java'),
                    str(root / 'ru/safeai/attestation/LabCanonicalWitnessPublisher.java'),
                    str(root / 'ru/safeai/attestation/LabCanonicalWitnessPublisherTest.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabConfirmedPermitLifecycle.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabConfirmedIssuerTest.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabCanonicalSigningFrame.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabCanonicalBridgeTest.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabCanonicalIdentitySource.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabCanonicalIdentitySourceTest.java'),
                    str(root / 'ru/safeai/attestation/LabCanonicalBrowserEvidence.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabCanonicalAttempt.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabCanonicalAttemptTest.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabCanonicalProcessTest.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabCanonicalProcessTransit.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabCanonicalIdentityJdbcProbe.java')],
                   check=True, timeout=120, env=java_env())
    return cp


def issuer_java(classpath, args, marker, token=None):
    result = subprocess.run(['java', '-Dsun.net.http.retryPost=false', '-cp', classpath, 'ru.safeai.gateway.erasure.LabPermitIssuerCoreProbe', *args],
                            input=token or '', text=True, capture_output=True, env=java_env(), timeout=25)
    require(result.returncode == 0, 'Issuer core JVM failed (no signature, envelope or token printed)')
    require(result.stdout.splitlines().count(marker) == 1 and not result.stderr, 'Invalid issuer core report')
    print(result.stdout, end='')


def java(classes, args, marker, token=None):
    # No inherited DB/KMS credentials, Java options or root token. Scoped token via stdin only.
    env = java_env()
    result = subprocess.run(['java', '-cp', str(classes), 'ru.safeai.attestation.LabPermitOpenBaoBoundaryTest', *args],
                            input=token or '', text=True, capture_output=True, env=env, timeout=25)
    require(result.returncode == 0, 'Permit probe JVM failed (no secrets or process output printed)')
    require(result.stdout.splitlines().count(marker) == 1, 'Missing or duplicate permit probe marker')
    require(not result.stderr, 'Unexpected JVM stderr')
    print(result.stdout, end='')


def create_key(port: int, root: str, name: str) -> str:
    request(port, '/v1/transit/keys/' + name, root,
            {'type': 'ed25519', 'exportable': False, 'allow_plaintext_backup': False, 'derived': False},
            expected=(200, 204))
    info = checked_json_object(request(port, '/v1/transit/keys/' + name, root).get('data'),
                               'Expected Transit key data object')
    require(info['type'] == 'ed25519' and info['exportable'] is False
            and info['allow_plaintext_backup'] is False and info['derived'] is False
            and info['deletion_allowed'] is False and info['latest_version'] == 1,
            'Unexpected Transit key configuration')
    keys = checked_json_object(info.get('keys'), 'Expected Transit key versions')
    version_one = checked_json_object(keys.get('1'), 'Expected Transit version one')
    pin = checked_json_text(version_one.get('public_key'), 'Expected Ed25519 public key')
    raw = base64.b64decode(pin, validate=True)
    require(len(raw) == 32 and base64.b64encode(raw).decode('ascii') == pin, 'Invalid Ed25519 public key')
    return pin


def checked_token_integer(value: object, message: str) -> int:
    if not isinstance(value, int) or isinstance(value, bool):
        raise RuntimeError(message)
    return value


def checked_token_policies(value: object, message: str) -> set[str]:
    return {checked_json_text(item, message) for item in checked_json_array(value, message)}


def verify_token_lookup(response: Mapping[str, object], uses: int, policy: str) -> None:
    """Check a real lookup object without treating arbitrary JSON as a mapping."""
    message = 'Unexpected token use count or policy'
    info = checked_json_object(response.get('data'), message)
    require(checked_token_integer(info.get('num_uses'), message) == uses
            and checked_token_policies(info.get('policies'), message) == {policy}, message)


def scoped_token(port: int, root: str, uses: int, policy: str = POLICY) -> str:
    require(policy in (POLICY, CORE_POLICY, FULL_POLICY, MESSAGE_POLICY), 'Unknown disposable policy')
    response = request(port, '/v1/auth/token/create', root, {
        'policies': [policy], 'no_default_policy': True, 'ttl': '2m', 'explicit_max_ttl': '2m',
        'renewable': False, 'num_uses': uses, 'type': 'service',
    })
    message = 'Unsafe scoped token'
    auth = checked_json_object(response.get('auth'), message)
    token = checked_json_text(auth.get('client_token'), message)
    require(token != root and re.fullmatch(r'[A-Za-z0-9._-]{8,1024}', token) is not None
            and checked_token_policies(auth.get('policies'), message) == {policy}
            and auth.get('renewable') is False
            and 0 < checked_token_integer(auth.get('lease_duration'), message) <= 120, message)
    verify_token_lookup(request(port, '/v1/auth/token/lookup', root, {'token': token}), uses, policy)
    return token


def assert_acl(port, root):
    token = scoped_token(port, root, 0)  # Separate negative-test token, revoked before the live one-use probe.
    message = {'input': base64.b64encode(b'SAFEAI_LAB_ACL_DENIAL_PROBE').decode('ascii'), 'key_version': '1'}
    try:
        for peer in PEERS:
            request(port, '/v1/transit/sign/' + peer, token, message, expected=403)
        for suffix, data, method in (
            ('keys/' + KEY, None, 'GET'), ('keys/' + KEY, None, 'DELETE'),
            ('keys/' + KEY + '/rotate', {}, None), ('keys/' + KEY + '/config', {'exportable': True}, None),
            ('export/signing-key/' + KEY, None, 'GET'), ('backup/' + KEY, None, 'GET'),
            ('sign/' + KEY + '/sha2-256', message, None),
        ):
            request(port, '/v1/transit/' + suffix, token, data, expected=403, method=method)
        request(port, '/v1/auth/token/create', token, {}, expected=403)
        request(port, '/v1/sys/mounts/transit', token, None, expected=403, method='DELETE')
        request(port, '/v1/transit/sign/' + KEY, token, {'input': message['input']}, expected=403)
        request(port, '/v1/transit/sign/' + KEY, token, {**message, 'key_version': '2'}, expected=403)
        request(port, '/v1/transit/sign/' + KEY, token, {**message, 'prehashed': True}, expected=403)
        request(port, '/v1/transit/sign/' + KEY, token, {'batch_input': [message], 'key_version': '1'}, expected=403)
        print('OPENBAO ACL PASS: 17 denied operations; no key export, rotation, cross-purpose sign or token creation')
    finally:
        request(port, '/v1/auth/token/revoke', root, {'token': token}, expected=204)


def assert_core_acl(port, root):
    message = {'input': base64.b64encode(b'SAFEAI_LAB_ISSUER_ACL_DENIAL').decode('ascii'), 'key_version': '1'}
    token = scoped_token(port, root, 0, CORE_POLICY)
    try:
        for peer in (*PEERS, KEY):
            request(port, '/v1/transit/sign/' + peer, token, message, expected=403)
        request(port, '/v1/transit/export/signing-key/' + CORE_KEY, token, expected=403, method='GET')
        request(port, '/v1/transit/keys/' + CORE_KEY + '/rotate', token, {}, expected=403)
        request(port, '/v1/transit/sign/' + CORE_KEY, token, {**message, 'key_version': '2'}, expected=403)
        request(port, '/v1/transit/sign/' + CORE_KEY, token, {**message, 'prehashed': True}, expected=403)
        request(port, '/v1/auth/token/create', token, {}, expected=403)
    finally:
        request(port, '/v1/auth/token/revoke', root, {'token': token}, expected=204)
    boundary = scoped_token(port, root, 0)
    try:
        request(port, '/v1/transit/sign/' + CORE_KEY, boundary, message, expected=403)
    finally:
        request(port, '/v1/auth/token/revoke', root, {'token': boundary}, expected=204)
    print(CORE_ACL_MARKER)



def durable_java(classpath: str, mode: str, bao_port: int, pin: str, db_port: int, event: uuid.UUID,
                 password: str, writer_password: str, verifier_password: str, tokens: Sequence[str]
                 ) -> tuple[str | None, str | None, tuple[str, str | None] | None]:
    result = subprocess.run(['java', '-Dsun.net.http.retryPost=false', '-cp', classpath,
                             'ru.safeai.gateway.erasure.LabPermitDurableJournalProbe', mode, str(bao_port),
                             pin, str(db_port), str(event)], input='\n'.join((password, writer_password, verifier_password, *tokens)),
                            text=True, capture_output=True, env=java_env(), timeout=45)
    return signing_report(mode, result.returncode, result.stdout, result.stderr)


def durable_report(mode: str, code: int, stdout: str, stderr: str) -> str | None:
    require(not stderr and code == HALTS.get(mode, 0), 'Durable issuer JVM failed: ' + mode)
    lines = stdout.splitlines()
    marker = ('DURABLE ISSUER JVM RACE: one winner; one SQLSTATE 23505; one KMS call' if mode == 'race'
              else 'DURABLE ISSUER JVM PASS: ' + mode)
    if mode not in HALTS:
        require(bool(lines) and lines.pop() == marker, 'Missing durable JVM marker')
    if mode == 'replay':
        require(not lines, 'Replay must not report a new reservation')
        return None
    require(len(lines) == 1, 'Expected exactly one reservation fingerprint')
    match = re.fullmatch(r'DURABLE RESERVATION SHA256: ([0-9a-f]{64})', lines[0])
    if match is None:
        raise RuntimeError('Invalid reservation fingerprint')
    return match.group(1)


def expected_signing(mode: str) -> tuple[bool, str | None]:
    start = mode not in ('crash', 'ambiguous', 'replay')
    terminal = {'success': 'VERIFIED', 'race': 'VERIFIED', 'lost': 'UNKNOWN',
                'denied': 'DENIED', 'finish-ambiguous': 'VERIFIED'}.get(mode)
    return start, terminal


def signing_report(mode: str, code: int, stdout: str, stderr: str
                   ) -> tuple[str | None, str | None, tuple[str, str | None] | None]:
    lines = stdout.splitlines()
    start, terminal = expected_signing(mode)
    first = None
    last = None
    if start:
        match = re.fullmatch(r'SIGNING START SHA256: ([0-9a-f]{64})', lines.pop(0) if lines else '')
        if match is None:
            raise RuntimeError('Missing exact signing start fingerprint')
        first = match.group(1)
    if terminal:
        match = re.fullmatch(r'SIGNING TERMINAL: (VERIFIED|DENIED|UNKNOWN):([0-9a-f]{64}|-)', lines.pop(0) if lines else '')
        if match is None or match.group(1) != terminal or (match.group(2) != '-') != (terminal == 'VERIFIED'):
            raise RuntimeError('Missing or invalid signing terminal fingerprint')
        last = (match.group(1), None if match.group(2) == '-' else match.group(2))
    return durable_report(mode, code, '\n'.join(lines), stderr), first, last


def check_signing_rows(before: Sequence[SigningStartRow | SigningOutcomeRow],
                       after: Sequence[SigningStartRow | SigningOutcomeRow],
                       permit: str, expect: bool, table: str) -> None:
    old: dict[str, SigningStartRow | SigningOutcomeRow] = {row.permit_id: row for row in before}
    actual: dict[str, SigningStartRow | SigningOutcomeRow] = {row.permit_id: row for row in after}
    require(len(old) == len(before) and len(actual) == len(after) and
            set(actual) == set(old) | ({permit} if expect else set()) and all(actual.get(k) == v for k, v in old.items()),
            'Unexpected signing ledger delta: ' + table)


def signing_delta(before: SigningLedger, after: SigningLedger, permit: str, mode: str,
                  start_fingerprint: str | None, terminal: tuple[str, str | None] | None) -> None:
    starts: dict[str, SigningStartRow] = {r.permit_id: r for r in after.signing_starts}
    outcomes: dict[str, SigningOutcomeRow] = {r.permit_id: r for r in after.signing_outcomes}
    expect_start, expect_terminal = expected_signing(mode)
    check_signing_rows(before.signing_starts, after.signing_starts, permit, expect_start, 'signing_starts')
    check_signing_rows(before.signing_outcomes, after.signing_outcomes, permit,
                       expect_terminal is not None, 'signing_outcomes')
    if not expect_start:
        require(start_fingerprint is None, 'Unexpected start fingerprint')
        if expect_terminal is not None:
            raise RuntimeError('Terminal outcome requires a matched signing start and reservation')
        require(terminal is None, 'Unexpected terminal fingerprint')
        return
    start_row = starts.get(permit)
    if start_row is None:
        raise RuntimeError('Expected a signing start for the permit')
    reservations = [r for r in after.reservations if r.permit_id == permit]
    if len(reservations) != 1:
        raise RuntimeError('Expected exactly one reservation for signing start')
    reservation = reservations[0]
    content = '\n'.join((permit, start_row.reservation_digest, start_row.request_nonce, start_row.request_digest))
    require(start_row.reservation_digest == reservation.digest and start_row.request_nonce != permit
            and any(r.ref == start_row.request_nonce and r.permit_id == permit for r in after.used_refs)
            and re.fullmatch(r'[0-9a-f]{64}', start_row.request_digest) is not None
            and hashlib.sha256(content.encode('ascii')).hexdigest() == start_fingerprint
            and datetime.fromisoformat(reservation.reserved_at) <= datetime.fromisoformat(start_row.started_at)
                < datetime.fromisoformat(reservation.deadline), 'Observed start differs from JVM request')
    if expect_terminal is None:
        require(terminal is None, 'Unexpected terminal fingerprint')
        return
    outcome_row = outcomes.get(permit)
    if outcome_row is None:
        raise RuntimeError('Expected terminal outcome for the permit')
    reason = {'VERIFIED': 'VERIFIED_TEST_ENVELOPE', 'DENIED': 'POST_SIGN_REJECTED', 'UNKNOWN': 'SIGNING_RESULT_UNKNOWN'}[expect_terminal]
    require(terminal == (outcome_row.outcome, outcome_row.signature_digest) and outcome_row.outcome == expect_terminal
            and outcome_row.reason == reason and outcome_row.recorded_by == (VERIFIER if expect_terminal == 'VERIFIED' else WRITER)
            and outcome_row.request_digest == start_row.request_digest
            and datetime.fromisoformat(outcome_row.observed_at) >= datetime.fromisoformat(start_row.started_at)
            and (expect_terminal != 'VERIFIED' or datetime.fromisoformat(outcome_row.observed_at) < datetime.fromisoformat(reservation.deadline)),
            'Observed terminal differs from JVM result')


def journal_delta(before: SigningLedger, after: SigningLedger, event: uuid.UUID | str,
                  expected_fingerprint: str | None) -> str:
    """Independent observer: one and only one complete new reservation, prior rows untouched."""
    old: dict[str, ReservationRow] = {r.permit_id: r for r in before.reservations}
    new: dict[str, ReservationRow] = {r.permit_id: r for r in after.reservations}
    old_refs: dict[str, str] = {r.ref: r.permit_id for r in before.used_refs}
    new_refs: dict[str, str] = {r.ref: r.permit_id for r in after.used_refs}
    require(len(old) == len(before.reservations) and len(new) == len(after.reservations)
            and len(old_refs) == len(before.used_refs) and len(new_refs) == len(after.used_refs)
            and len(new) == len(old) + 1 and len(new_refs) == len(old_refs) + 11
            and all(new.get(k) == v for k, v in old.items())
            and all(new_refs.get(k) == v for k, v in old_refs.items()), 'Unexpected journal delta')
    added = set(new) - set(old)
    require(len(added) == 1, 'Expected one new permit id')
    permit = added.pop()
    reservation = new.get(permit)
    if reservation is None:
        raise RuntimeError('Missing new reservation row')
    refs = {k for k, v in new_refs.items() if v == permit}
    require(len(refs) == 11 and refs.isdisjoint(old_refs) and permit in refs and str(event) in refs
            and re.fullmatch(r'[0-9a-f]{64}', reservation.digest) is not None, 'Incomplete reservation ledger')
    content = '\n'.join((permit, reservation.digest, *sorted(refs)))
    require(hashlib.sha256(content.encode('ascii')).hexdigest() == expected_fingerprint,
            'Observed journal differs from JVM reservation')
    return permit


def durable_live(classpath, bao_port, root, pin):
    """Only a new disposable PG16 container; V1–V5 unchanged; current additive lab schema."""
    name = 'safeai-permit-journal-' + uuid.uuid4().hex
    network = name + '-net'
    password = secrets.token_urlsafe(32)
    writer_password = secrets.token_urlsafe(32)
    verifier_password = secrets.token_urlsafe(32)
    admin_password = secrets.token_urlsafe(32)
    migrator_password = secrets.token_urlsafe(32)

    def sql(statement: str, user: str = 'postgres', database: str = PG_DB, single: bool = False,
            denied: str | None = None) -> str:
        args = ['docker', 'exec', '-i', name, 'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1',
                '-v', 'VERBOSITY=verbose', '-U', user, '-d', database]
        if single:
            args.append('-1')
        proc = subprocess.run(args + ['-f', '-'], input=statement, text=True, capture_output=True, timeout=30)
        if denied:
            require(proc.returncode != 0 and denied + ':' in proc.stderr, 'Expected journal SQL denial ' + denied)
        else:
            state = re.search(r'ERROR:\s+([0-9A-Z]{5}):', proc.stderr)
            require(proc.returncode == 0, 'Disposable PostgreSQL operation failed'
                    + (' SQLSTATE ' + state.group(1) if state is not None else ''))
        return proc.stdout.strip()

    def ledger() -> SigningLedger:
        # A separate administrator connection observes actual committed rows, not JVM counters.
        text = sql("SELECT json_build_object('reservations', COALESCE((SELECT json_agg(r ORDER BY permit_id) "
                   "FROM permit_issuance_lab.reservations r),'[]'::json), 'used_refs', "
                   "COALESCE((SELECT json_agg(r ORDER BY ref) FROM permit_issuance_lab.used_refs r),'[]'::json),"
                   "'signing_starts',COALESCE((SELECT json_agg(r ORDER BY permit_id) FROM permit_issuance_lab.signing_starts r),'[]'::json),"
                   "'signing_outcomes',COALESCE((SELECT json_agg(r ORDER BY permit_id) FROM permit_issuance_lab.signing_outcomes r),'[]'::json));")
        data = parse_signing_ledger(text)
        rows = data.reservations
        ledger_refs = data.used_refs
        ids = {r.permit_id for r in rows}
        require(len(ids) == len(rows) and len({r.digest for r in rows}) == len(rows)
                and len({r.ref for r in ledger_refs}) == len(ledger_refs) == 11 * len(rows)
                and all(r.permit_id in ids for r in ledger_refs)
                and all(sum(r.permit_id == i for r in ledger_refs) == 11 for i in ids), 'Invalid durable ledger')
        return data

    def token_state(token):
        result = request(bao_port, '/v1/auth/token/lookup', root, {'token': token}, expected=(200, 400, 403))
        if not result:
            return 0
        verify_token_lookup(result, 1, CORE_POLICY)
        return 1

    def invoke(case_mode: str, case_event: uuid.UUID, expected_spent: int
               ) -> tuple[str | None, str | None, tuple[str, str | None] | None]:
        tokens = [scoped_token(bao_port, root, 1, CORE_POLICY) for _ in range(2 if case_mode == 'race' else 1)]
        case_fingerprint = durable_java(classpath, case_mode, bao_port, pin, db_port, case_event, password, writer_password, verifier_password, tokens)
        states = [token_state(token) for token in tokens]
        require(states.count(0) == expected_spent, 'Unexpected number of used OpenBao tokens: ' + case_mode)
        # Explicitly prove spent credentials cannot sign again. Never sign with an unused token.
        for token, state in zip(tokens, states):
            if state == 0:
                request(bao_port, '/v1/transit/sign/' + CORE_KEY, token,
                        {'input': base64.b64encode(b'SAFEAI_LAB_DURABLE_REPLAY_DENIED').decode('ascii'),
                         'key_version': '1'}, expected=403)
            else:
                request(bao_port, '/v1/auth/token/revoke', root, {'token': token}, expected=204)
        return case_fingerprint

    def replay(replayed_event: uuid.UUID, before: SigningLedger) -> None:
        require(invoke('replay', replayed_event, 0) == (None, None, None), 'Replay reported new journal state')
        require(ledger() == before, 'Replay changed the committed ledger')

    def canonical_mfa_jdbc():
        # These credentials belong only to this fresh disposable database.
        roles = {
            'safeai_idbind_reader': 'REGISTRY',
            'safeai_intent_lab': 'AUTHOR',
            'safeai_stepup_lab': 'WRITER',
            'safeai_receipt_reader': 'RECEIPT',
            'safeai_mfa_event_reader': 'READER',
        }
        credentials = {role: secrets.token_urlsafe(32) for role in roles}
        actor_roles = ('safeai_idbind_proposer', 'safeai_idbind_approver')
        def ident(n):
            return str(uuid.UUID(int=n))
        before = ledger()
        try:
            for role in actor_roles:
                sql(f'ALTER ROLE {role} LOGIN;')
            for role, secret in credentials.items():
                sql(f"ALTER ROLE {role} LOGIN PASSWORD '{secret}';")
            for number in (1, 2):
                sql(f"SELECT identity_binding.propose('{ident(number)}','http://localhost:18881/realms/safeai-erasure-lab',"
                    f"'{ident(100+number)}','{ident(201)}','{ident(300+number)}','{ident(400+number)}');", actor_roles[0])
                sql(f"SELECT identity_binding.approve('{ident(number)}','{ident(500+number)}');", actor_roles[1])
            env = java_env()
            env['SAFEAI_CANONICAL_MFA_URL'] = f'jdbc:postgresql://127.0.0.1:{db_port}/{PG_DB}'
            for role, variable in roles.items():
                env['SAFEAI_CANONICAL_MFA_' + variable] = credentials[role]
            # Exercise the standard Maven test-root fixture independently before the actual signer.
            # Both runs create unique disposable operation IDs; neither may reserve or release a permit.
            admission = subprocess.run(
                ['java', '-cp', classpath, 'ru.safeai.attestation.LabCanonicalMfaJdbcIT'],
                env=env, text=True, capture_output=True, timeout=40)
            admission_marker = ('CANONICAL MFA ADMISSION JDBC LIVE PASS: actual V6/V8; exact pair; '
                                'fresh read; wrong hold, pin and secret denied; no PERMIT')
            require(admission.returncode == 0 and admission.stdout.splitlines() == [admission_marker]
                    and not admission.stderr and ledger() == before,
                    'Independent canonical MFA JDBC admission failed')
            print(admission_marker, flush=True)
            command = ['java', '-cp', classpath, 'ru.safeai.gateway.erasure.LabCanonicalIdentityJdbcProbe']
            with subprocess.Popen(command, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, text=True) as child:
                try:
                    stream = child.stdout
                    if stream is None:
                        raise RuntimeError('Missing canonical MFA JDBC stdout')
                    ready = bool(select.select([stream], [], [], 40)[0])
                    line = stream.readline() if ready else ''
                    if line.strip() != 'CANONICAL MFA JDBC READY':
                        if child.poll() is None:
                            child.kill()
                        _, error = child.communicate(timeout=10)
                        stages = re.findall(r'MFA JDBC DIAGNOSTIC: ([A-Z_]+)(?:\r?\n|$)', error)
                        raise RuntimeError('Canonical MFA JDBC barrier failed: ' + (stages[-1] if stages else 'unclassified'))
                    fingerprint_sql = ("SELECT jsonb_build_array("
                                       "(SELECT jsonb_agg(t ORDER BY operation_id) FROM persistent_intent_lab.receipts t),"
                                       "(SELECT jsonb_agg(t ORDER BY operation_id) FROM step_up_lab.consumptions t),"
                                       "(SELECT jsonb_agg(t ORDER BY id) FROM step_up_lab.challenges t),"
                                       "(SELECT jsonb_agg(t ORDER BY id) FROM step_up_lab.events t));")
                    expected = sql(fingerprint_sql)
                    sql('ALTER ROLE safeai_mfa_event_reader NOLOGIN PASSWORD NULL;')
                    output, error = child.communicate(input='READER_DISABLED\n', timeout=10)
                    marker = ('CANONICAL IDENTITY JDBC LIVE PASS: actual V6/V8; signed identity; '
                              'wrong secret and reader revocation denied; test IdP and keys; no PERMIT')
                    require(child.returncode == 0 and output.strip() == marker and not error,
                            'Canonical MFA JDBC revocation failed')
                    require(sql(fingerprint_sql) == expected and ledger() == before,
                            'Canonical identity read or denial changed the admission or signing ledgers')
                    print(marker, flush=True)
                finally:
                    if child.poll() is None:
                        child.kill()
                        child.communicate(timeout=10)
        finally:
            for role in (*actor_roles, *roles):
                sql(f'ALTER ROLE {role} NOLOGIN PASSWORD NULL;')

    def acl_checks():
        require(sql("SELECT count(*) FROM pg_roles WHERE rolname='safeai_permit_reserver' AND rolcanlogin "
                    "AND NOT (rolsuper OR rolinherit OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls)")
                == '1', 'Unsafe reserver role')
        require(sql("SELECT count(*) FROM pg_auth_members m JOIN pg_roles r ON r.oid IN (m.roleid,m.member) "
                    "WHERE r.rolname='safeai_permit_reserver'") == '0', 'Unexpected role membership')
        for table in ('reservations', 'used_refs'):
            for stmt in ('SELECT * FROM ', 'DELETE FROM '):
                sql(stmt + 'permit_issuance_lab.' + table + ';', PG_ROLE, denied='42501')
            sql('INSERT INTO permit_issuance_lab.' + table + ' DEFAULT VALUES;', PG_ROLE, denied='42501')
        sql('TRUNCATE permit_issuance_lab.reservations,permit_issuance_lab.used_refs;', PG_ROLE, denied='42501')
        sql('SET ROLE safeai_idbind_owner; TRUNCATE permit_issuance_lab.reservations,permit_issuance_lab.used_refs,'
            'permit_issuance_lab.signing_starts,permit_issuance_lab.signing_outcomes;',
            denied='42501')
        sql('UPDATE permit_issuance_lab.reservations SET digest=digest;', PG_ROLE, denied='42501')
        sql('UPDATE permit_issuance_lab.used_refs SET ref=ref;', PG_ROLE, denied='42501')
        require(sql("SELECT count(*) FROM pg_trigger WHERE tgrelid IN "
                    "('permit_issuance_lab.reservations'::regclass,'permit_issuance_lab.used_refs'::regclass) "
                    "AND NOT tgisinternal AND tgenabled='A'") == '2', 'Append-only triggers missing')
        require(sql("SELECT has_function_privilege('safeai_permit_reserver',"
                    "'permit_issuance_lab.reserve(uuid,text,uuid[],timestamptz)','EXECUTE') AND NOT EXISTS "
                    "(SELECT FROM pg_roles WHERE rolname IN ('safeai_idbind_reader','safeai_idbind_proposer',"
                    "'safeai_idbind_approver','safeai_stepup_lab','safeai_intent_lab','safeai_attestation_migrator') "
                    "AND has_function_privilege(rolname,'permit_issuance_lab.reserve(uuid,text,uuid[],timestamptz)',"
                    "'EXECUTE'))") == 't', 'Unexpected reserve function ACL')

    def outcome_acl():
        for role in (WRITER, VERIFIER, RECONCILER):
            require(sql("SELECT count(*) FROM pg_roles r WHERE rolname='" + role + "' AND rolcanlogin AND NOT "
                        "(rolsuper OR rolinherit OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls) "
                        "AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid);") == '1', 'Unsafe outcome role')
            for table in ('signing_starts', 'signing_outcomes', 'reservations', 'used_refs'):
                for statement in ('SELECT * FROM ', 'DELETE FROM ', 'TRUNCATE '):
                    sql(statement + 'permit_issuance_lab.' + table + ';', role, denied='42501')
                sql('INSERT INTO permit_issuance_lab.' + table + ' DEFAULT VALUES;', role, denied='42501')
                sql('UPDATE permit_issuance_lab.' + table + ' SET permit_id=permit_id;', role, denied='42501')
            sql('SET ROLE safeai_idbind_owner;', role, denied='42501')
            sql('SELECT permit_issuance_lab.reserve(NULL,NULL,NULL,NULL);', role, denied='42501')
        for role in (PG_ROLE, RECONCILER, 'safeai_idbind_reader'):
            # Reader has NOLOGIN at this boundary; check its effective privileges without changing it.
            require(sql(f"SELECT NOT has_function_privilege('{role}','permit_issuance_lab.begin_signing(uuid,text,uuid,text)','EXECUTE') "
                        f"AND NOT has_function_privilege('{role}','permit_issuance_lab.finish_signing(uuid,text,uuid,text,text,text)','EXECUTE');")
                    == 't', 'Wrong outcome writer ACL')
        sql('SELECT permit_issuance_lab.begin_signing(NULL,NULL,NULL,NULL);', VERIFIER, denied='42501')
        sql("SELECT permit_issuance_lab.finish_signing(NULL,NULL,NULL,NULL,'VERIFIED',repeat('a',64));", WRITER, denied='42501')
        sql("SELECT permit_issuance_lab.finish_signing(NULL,NULL,NULL,NULL,'UNKNOWN',NULL);", VERIFIER, denied='42501')
        sql('SELECT permit_issuance_lab.confirm_verified_outcome(NULL,NULL,NULL,NULL,NULL);', WRITER, denied='42501')
        sql('SELECT permit_issuance_lab.confirm_signing_start(NULL,NULL,NULL,NULL);', VERIFIER, denied='42501')
        for role in (WRITER, VERIFIER, PG_ROLE):
            sql('SELECT * FROM permit_issuance_lab.find_expired_signing_attempts(1);', role, denied='42501')
        for role in (PG_ROLE, WRITER, VERIFIER, RECONCILER):
            sql('ALTER TABLE permit_issuance_lab.signing_starts DISABLE TRIGGER immutable_signing_starts;', role, denied='42501')
        for limit in ('0','101','NULL'):
            sql(f'SELECT * FROM permit_issuance_lab.find_expired_signing_attempts({limit});', RECONCILER, denied='23514')
        sql('SELECT permit_issuance_lab.reconcile_signing(NULL);', WRITER, denied='42501')
        sql('SELECT permit_issuance_lab.reconcile_signing(NULL);', PG_ROLE, denied='42501')
        sql('SELECT permit_issuance_lab.begin_signing(NULL,NULL,NULL,NULL);', RECONCILER, denied='42501')
        sql('SELECT permit_issuance_lab.finish_signing(NULL,NULL,NULL,NULL,NULL,NULL);', RECONCILER, denied='42501')
        for table in ('signing_starts', 'signing_outcomes'):
            sql('SET ROLE safeai_idbind_owner; UPDATE permit_issuance_lab.' + table + ' SET permit_id=permit_id;', denied='42501')
            sql('SET ROLE safeai_idbind_owner; DELETE FROM permit_issuance_lab.' + table + ';', denied='42501')
            sql('SET ROLE safeai_idbind_owner; TRUNCATE permit_issuance_lab.' + table
                + (',permit_issuance_lab.signing_outcomes' if table == 'signing_starts' else '') + ';', denied='42501')
        require(sql("SELECT count(*) FROM pg_trigger WHERE tgrelid IN "
                    "('permit_issuance_lab.signing_starts'::regclass,'permit_issuance_lab.signing_outcomes'::regclass) "
                    "AND NOT tgisinternal AND tgenabled='A'") == '2', 'Outcome append-only triggers missing')

    def expired():
        expiry_limit = time.monotonic() + 22
        while sql("SELECT count(*) FROM permit_issuance_lab.reservations r WHERE r.deadline>clock_timestamp() "
                  "AND NOT EXISTS (SELECT FROM permit_issuance_lab.signing_outcomes o WHERE o.permit_id=r.permit_id);") != '0':
            require(time.monotonic() < expiry_limit, 'Unfinished signing attempts did not expire')
            time.sleep(0.25)

    def reconcile_stmt(reconcile_id):
        return f"SELECT permit_issuance_lab.reconcile_signing('{reconcile_id}');"

    def finish_stmt(start_row: SigningStartRow, state: str, signature: str = 'NULL',
                    request_override: str | None = None) -> str:
        return (f"SELECT permit_issuance_lab.finish_signing('{start_row.permit_id}','{start_row.reservation_digest}',"
                f"'{start_row.request_nonce}','{request_override or start_row.request_digest}','{state}',{signature});")

    def reconcile_pending(before: SigningLedger, *, writer_race_id: str | None = None,
                          observer_race_id: str | None = None) -> SigningLedger:
        expired()
        complete: dict[str, SigningOutcomeRow] = {r.permit_id: r for r in before.signing_outcomes}
        started: dict[str, SigningStartRow] = {r.permit_id: r for r in before.signing_starts}
        missing = {r.permit_id for r in before.reservations} - set(complete)
        discovery = 'SELECT * FROM permit_issuance_lab.find_expired_signing_attempts(100);'
        found = sql(discovery, RECONCILER).splitlines()
        ordered_reservations: list[ReservationRow] = sorted(before.reservations, key=reservation_order)
        ordered = [r.permit_id for r in ordered_reservations if r.permit_id in missing]
        require(found == ordered and sql('SELECT * FROM permit_issuance_lab.find_expired_signing_attempts(1);', RECONCILER).splitlines() == ordered[:1],
                'Reconciler discovery must return only bounded, ordered unfinished IDs')
        for pending_permit in found:
            if pending_permit == writer_race_id:
                pending_start = started.get(pending_permit)
                if pending_start is None:
                    raise RuntimeError('Missing signing start for writer race')
                sql(finish_stmt(pending_start, 'VERIFIED', "'" + 'a' * 64 + "'"), WRITER, denied='42501')
                sql(finish_stmt(pending_start, 'VERIFIED', "'" + 'a' * 64 + "'"), VERIFIER, denied='23514')
                # Independent writer and reconciler compete for the same terminal row.
                barrier = threading.Barrier(2)
                def writer_attempt():
                    barrier.wait(timeout=5)
                    try:
                        return sql(finish_stmt(pending_start, 'UNKNOWN'), WRITER)
                    except RuntimeError as writer_failure:
                        require(str(writer_failure).endswith('SQLSTATE 23505'), 'Unexpected concurrent writer result')
                        return '23505'
                def observer_attempt():
                    barrier.wait(timeout=5)
                    return sql(reconcile_stmt(pending_permit), RECONCILER)
                with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                    writer = pool.submit(writer_attempt)
                    observer = pool.submit(observer_attempt)
                    result = (writer.result(), observer.result())
                require(result in (('t', 'f'), ('23505', 't')), 'Concurrent terminal write must have one winner')
                sql(finish_stmt(pending_start, 'UNKNOWN'), WRITER, denied='23505')
            elif pending_permit == observer_race_id:
                barrier = threading.Barrier(2)
                def reconcile_attempt(_):
                    barrier.wait(timeout=5)
                    return sql(reconcile_stmt(pending_permit), RECONCILER)
                with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                    attempts = list(pool.map(reconcile_attempt, range(2)))
                require(sorted(attempts) == ['f', 't'], 'Concurrent reconciliation must have one winner')
            else:
                require(sql(reconcile_stmt(pending_permit), RECONCILER) == 't', 'Expected one unknown outcome')
            require(sql(reconcile_stmt(pending_permit), RECONCILER) == 'f', 'Terminal outcome must be immutable')
        after = ledger()
        actual: dict[str, SigningOutcomeRow] = {r.permit_id: r for r in after.signing_outcomes}
        require(after.reservations == before.reservations and after.used_refs == before.used_refs
                and after.signing_starts == before.signing_starts
                and set(actual) == set(complete) | missing and all(actual.get(k) == v for k, v in complete.items()),
                'Reconciliation changed prior history')
        for pending_permit in missing:
            r = actual.get(pending_permit)
            if r is None:
                raise RuntimeError('Missing reconciled outcome')
            prior_start = started.get(pending_permit)
            reservation = next(x for x in before.reservations if x.permit_id == pending_permit)
            expected = (RECONCILER, 'EXPIRED_WITHOUT_OUTCOME' if prior_start is not None else 'EXPIRED_WITHOUT_START')
            actual_actor = (r.recorded_by, r.reason)
            require(r.outcome == 'UNKNOWN' and r.signature_digest is None
                    and (actual_actor == expected or pending_permit == writer_race_id and actual_actor == (WRITER, 'SIGNING_RESULT_UNKNOWN'))
                    and r.request_digest == (prior_start.request_digest if prior_start is not None else None)
                    and datetime.fromisoformat(r.observed_at) >= datetime.fromisoformat(reservation.deadline),
                    'Reconciliation falsely claimed a known result')
        require(not sql(discovery, RECONCILER), 'Terminal outcomes must not be rediscovered')
        return after

    def start_stmt(reservation: ReservationRow, nonce: str, digest: str) -> str:
        return f"SELECT permit_issuance_lab.begin_signing('{reservation.permit_id}','{reservation.digest}','{nonce}','{digest}');"

    def confirm_start(reservation: ReservationRow, nonce: str, digest: str) -> str:
        return f"SELECT permit_issuance_lab.confirm_signing_start('{reservation.permit_id}','{reservation.digest}','{nonce}','{digest}');"

    def wait_sleep(application):
        until = time.monotonic() + 5
        while sql("SELECT count(*) FROM pg_stat_activity WHERE application_name='" + application
                  + "' AND wait_event='PgSleep';") != '1':
            require(time.monotonic() < until, 'Expected independent transaction at visibility barrier')
            time.sleep(0.05)

    def rollback_visibility(before: SigningLedger, rollback_permit: str) -> None:
        reservation = next(r for r in before.reservations if r.permit_id == rollback_permit)
        nonce = next(r.ref for r in before.used_refs if r.permit_id == rollback_permit and r.ref != rollback_permit)
        digest = hashlib.sha256(b'isolated-rollback-fixture').hexdigest()
        confirm = confirm_start(reservation, nonce, digest)
        require(sql(confirm, WRITER) == 'f', 'Missing start must not confirm')
        require(rollback_permit not in sql('SELECT * FROM permit_issuance_lab.find_expired_signing_attempts(100);', RECONCILER).splitlines(),
                'Fresh reservation must not be discovered as expired')
        sql("SET ROLE safeai_idbind_owner; INSERT INTO permit_issuance_lab.signing_outcomes VALUES ('" + rollback_permit
            + "','VERIFIED','VERIFIED_TEST_ENVELOPE',clock_timestamp(),'" + 'a' * 64
            + "','" + VERIFIER + "','" + digest + "');", denied='23503')
        def writer():
            return sql("SET application_name='safeai-signing-rollback'; BEGIN; SET LOCAL synchronous_commit=off; "
                       + start_stmt(reservation, nonce, digest) + "SHOW synchronous_commit; "
                       "SET LOCAL synchronous_commit=off; SELECT pg_sleep(3); ROLLBACK;", WRITER)
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(writer)
            wait_sleep('safeai-signing-rollback')
            require(sql(confirm, WRITER) == 'f', 'Uncommitted start visible to fresh connection')
            require(pending.result().splitlines()[:2] == ['t', 'on'], 'Durable write did not set synchronous_commit')
        require(sql(confirm, WRITER) == 'f' and ledger() == before, 'Rolled-back start must never confirm')

    def hardening_catalog(before: SigningLedger) -> None:
        # Cross-reservation FK constraints must work even when a trusted owner bypasses API checks.
        started = {r.permit_id for r in before.signing_starts}
        empty = next(r for r in before.reservations if r.permit_id not in started)
        nonce = next(r.ref for r in before.used_refs if r.permit_id == empty.permit_id and r.ref != empty.permit_id)
        used_nonces = {r.request_nonce for r in before.signing_starts}
        foreign = next(r.ref for r in before.used_refs if r.permit_id != empty.permit_id and r.ref not in used_nonces)
        def direct(reservation_digest, reference):
            return "SET ROLE safeai_idbind_owner; INSERT INTO permit_issuance_lab.signing_starts VALUES ('" + "','".join(
                (empty.permit_id, reservation_digest, reference, 'b' * 64)) + "',clock_timestamp());"
        sql(direct(empty.digest, foreign), denied='23503')
        sql(direct('0' * 64, nonce), denied='23503')
        # ACL drift is rejected by V5 even when the unexpected grant is to an unrelated role.
        discovery = 'SELECT * FROM permit_issuance_lab.find_expired_signing_attempts(1);'
        drift = [
            ('GRANT SELECT ON permit_issuance_lab.signing_starts TO safeai_idbind_reader;',
             'REVOKE SELECT ON permit_issuance_lab.signing_starts FROM safeai_idbind_reader;'),
            ('GRANT SELECT(request_digest) ON permit_issuance_lab.signing_starts TO safeai_idbind_reader;',
             'REVOKE SELECT(request_digest) ON permit_issuance_lab.signing_starts FROM safeai_idbind_reader;'),
            ('GRANT EXECUTE ON FUNCTION permit_issuance_lab.confirm_signing_start(uuid,text,uuid,text) TO safeai_idbind_reader;',
             'REVOKE EXECUTE ON FUNCTION permit_issuance_lab.confirm_signing_start(uuid,text,uuid,text) FROM safeai_idbind_reader;'),
            ('ALTER DEFAULT PRIVILEGES FOR ROLE safeai_idbind_owner IN SCHEMA permit_issuance_lab GRANT SELECT ON TABLES TO safeai_idbind_reader;',
             'ALTER DEFAULT PRIVILEGES FOR ROLE safeai_idbind_owner IN SCHEMA permit_issuance_lab REVOKE SELECT ON TABLES FROM safeai_idbind_reader;'),
            ('ALTER TABLE permit_issuance_lab.signing_starts DISABLE TRIGGER immutable_signing_starts;',
             'ALTER TABLE permit_issuance_lab.signing_starts ENABLE ALWAYS TRIGGER immutable_signing_starts;'),
        ]
        for change, undo in drift:
            sql(change)
            try:
                sql(discovery, RECONCILER, denied='42501')
            finally:
                sql(undo)
        require(ledger() == before, 'Hardening mutation changed ledger')
        # On an expired reservation, competing row lock must fail within the function's bound.
        def locked():
            return sql("SET application_name='safeai-signing-lock'; BEGIN; SELECT permit_id FROM permit_issuance_lab.reservations "
                       "WHERE permit_id='" + empty.permit_id + "' FOR UPDATE; SELECT pg_sleep(4); ROLLBACK;")
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(locked)
            wait_sleep('safeai-signing-lock')
            sql(reconcile_stmt(empty.permit_id), RECONCILER, denied='55P03')
            pending.result()
        require(ledger() == before, 'Lock timeout altered ledger')
        # Even a genuinely committed and verified observation is never fresh after deadline.
        verified_outcome = next(o for o in before.signing_outcomes if o.outcome == 'VERIFIED')
        verified_start = next(x for x in before.signing_starts if x.permit_id == verified_outcome.permit_id)
        verified_signature = verified_outcome.signature_digest
        if verified_signature is None:
            raise RuntimeError('VERIFIED outcome lacks signature digest')
        confirmation = (f"SELECT permit_issuance_lab.confirm_verified_outcome('{verified_start.permit_id}',"
                        f"'{verified_start.reservation_digest}','{verified_start.request_nonce}',"
                        f"'{verified_start.request_digest}','{verified_signature}');")
        require(sql(confirmation, VERIFIER) == 'f', 'Expired VERIFIED observation must not confirm')

    def v7_catalog(before: SigningLedger) -> str:
        # Real catalog check and negative control in the same PG instance used by OpenBao.
        # No added reservation, signing start, outcome or KMS call.
        require(sql("SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace "
                    "WHERE n.nspname='permit_issuance_lab' AND p.proname IN ('confirm_signing_start','confirm_verified_outcome') "
                    "AND 'lock_timeout=2s'=ANY(p.proconfig) AND strpos(p.prosrc,'pg_current_xact_id_if_assigned()')>0 "
                    "AND strpos(p.prosrc,'finished<admitted_deadline')>0;") == '2', 'V7 confirmation functions not restored')
        sql('GRANT USAGE ON SCHEMA persistent_intent_lab TO '+WRITER+';')
        try:
            sql('SELECT permit_issuance_lab.reserve(NULL,NULL,NULL,NULL);', PG_ROLE, denied='42501')
        finally:
            sql('REVOKE USAGE ON SCHEMA persistent_intent_lab FROM '+WRITER+';')
        # The same foreign key name/type must not hide a changed deletion action.
        # The existing rows satisfy the reviewed key; no journal row is mutated.
        ddl = ('ALTER TABLE permit_issuance_lab.signing_starts DROP CONSTRAINT signing_start_nonce_binding_fk, '
               'ADD CONSTRAINT signing_start_nonce_binding_fk FOREIGN KEY (permit_id,request_nonce) '
               'REFERENCES permit_issuance_lab.used_refs(permit_id,ref)')
        sql(ddl+' ON DELETE CASCADE;', single=True)
        try:
            sql('SELECT permit_issuance_lab.reserve(NULL,NULL,NULL,NULL);', PG_ROLE, denied='42501')
        finally:
            sql(ddl+';', single=True)
        # After restoring the exact ACL and key, the invalid request reaches input validation.
        sql('SELECT permit_issuance_lab.reserve(NULL,NULL,NULL,NULL);', PG_ROLE, denied='23514')
        require(ledger()==before, 'V7 ACL negative control changed ledger')
        catalog_digest = sql("SELECT encode(sha256(convert_to(jsonb_build_array("
                          "(SELECT jsonb_agg(pg_get_functiondef(p.oid) ORDER BY p.proname) FROM pg_proc p "
                          "WHERE p.pronamespace='permit_issuance_lab'::regnamespace),"
                          "(SELECT jsonb_agg(jsonb_build_array(c.relname,k.conname,pg_get_constraintdef(k.oid)) "
                          "ORDER BY c.relname,k.conname) FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid "
                          "WHERE c.relnamespace='permit_issuance_lab'::regnamespace))::text,'UTF8')),'hex');")
        require(re.fullmatch(r'[0-9a-f]{64}',catalog_digest) is not None, 'Invalid V7 function and constraint fingerprint')
        return catalog_digest

    def restart_postgres(before: SigningLedger, restart_events: Sequence[uuid.UUID]) -> None:
        nonlocal db_port
        # Only the random disposable container owned by this invocation; no --rm so its data survives SIGKILL.
        require(docker('exec', name, 'sh', '-c', 'test "$(cat /proc/1/comm)" = postgres').returncode == 0,
                'Expected disposable postmaster PID 1')
        docker('kill', '--signal=KILL', name)
        docker('start', name)
        until = time.monotonic() + 90
        while docker('exec', name, 'sh', '-c', 'test "$(cat /proc/1/comm)" = postgres && '
                     'pg_isready -q -U postgres -d safeai_attestation_lab', required=False, timeout=5).returncode:
            require(time.monotonic() < until, 'Disposable PostgreSQL crash recovery timeout')
            time.sleep(0.5)
        db_port = loopback_port(name)
        require(ledger() == before, 'PostgreSQL crash recovery lost durable journal rows')
        acl_checks()
        outcome_acl()
        for restart_event in restart_events:
            replay(restart_event, before)

    def restore_latest(restored_ledger: SigningLedger, restored_events: Sequence[uuid.UUID]) -> None:
        dump = '/tmp/safeai-permit-journal.dump'
        docker('exec', name, 'pg_dump', '-U', 'postgres', '-Fc', '-f', dump, '-d', PG_DB, timeout=45)
        docker('exec', name, 'pg_restore', '--list', dump, timeout=30)
        sql('DROP DATABASE ' + PG_DB + ' WITH (FORCE);', database='postgres')
        sql('CREATE DATABASE ' + PG_DB + ';', database='postgres')
        sql('REVOKE ALL ON DATABASE ' + PG_DB + ' FROM PUBLIC; GRANT CONNECT ON DATABASE ' + PG_DB +
            ' TO safeai_idbind_proposer,safeai_idbind_approver,safeai_idbind_reader,safeai_stepup_lab,'
            'safeai_permit_reserver,safeai_intent_lab,safeai_receipt_reader,safeai_mfa_event_reader,safeai_attestation_migrator,' + WRITER + ',' + VERIFIER + ',' + RECONCILER + ';')
        docker('exec', name, 'pg_restore', '-U', 'postgres', '--exit-on-error', '--single-transaction',
               '-d', PG_DB, dump, timeout=60)
        for role in (PG_ROLE, WRITER, VERIFIER, RECONCILER):
            require(sql(f"SELECT NOT has_schema_privilege('{role}','public','CREATE') AND NOT "
                        f"has_database_privilege('{role}',current_database(),'CREATE,TEMP')") == 't', 'Restored DB privileges unsafe')
        acl_checks()
        outcome_acl()
        require(ledger() == restored_ledger, 'Restored journal differs')
        for restored_event in restored_events:
            replay(restored_event, restored_ledger)

    docker('pull', PG_IMAGE, timeout=300)
    docker('network', 'create', network)
    try:
        docker('run', '-d', '--name', name, '--network', network,
               '--publish', '127.0.0.1::5432', '-e', 'POSTGRES_DB=' + PG_DB, '-e', 'POSTGRES_PASSWORD',
               '-e', 'POSTGRES_HOST_AUTH_METHOD=scram-sha-256', '--log-driver', 'none', PG_IMAGE,
               env={**os.environ, 'POSTGRES_PASSWORD': admin_password}, timeout=90)
        deadline = time.monotonic() + 90
        while docker('exec', name, 'sh', '-c', 'test "$(cat /proc/1/comm)" = postgres && '
                     'pg_isready -q -U postgres -d safeai_attestation_lab', required=False, timeout=5).returncode:
            require(time.monotonic() < deadline, 'Disposable journal PostgreSQL not ready')
            time.sleep(0.5)
        require(160000 <= int(sql('SHOW server_version_num;')) < 170000, 'Expected PostgreSQL 16')
        require(sql("SELECT current_setting('fsync')='on' AND current_setting('full_page_writes')='on';")
                == 't', 'Durable storage settings required')
        db_port = loopback_port(name)
        sql(BOOTSTRAP.read_text(encoding='utf-8'), single=True)
        sql("ALTER ROLE safeai_attestation_migrator LOGIN PASSWORD '" + migrator_password + "';")
        try:
            for version in range(1, len(FILES) + 1):
                sql(migration_sql(version), 'safeai_attestation_migrator', single=True)
        finally:
            sql('ALTER ROLE safeai_attestation_migrator NOLOGIN PASSWORD NULL;')
        sql("ALTER ROLE " + PG_ROLE + " LOGIN PASSWORD '" + password + "';")
        sql("ALTER ROLE " + WRITER + " LOGIN PASSWORD '" + writer_password + "'; ALTER ROLE " + VERIFIER
            + " LOGIN PASSWORD '" + verifier_password + "'; ALTER ROLE " + RECONCILER + " LOGIN;")
        acl_checks()
        print(DURABLE_MARKERS[0])
        current = ledger()
        require(current == SigningLedger((), (), (), ()), 'Fresh journal must be empty')
        events = []
        for (mode, spent), case_marker in zip((('success', 1), ('race', 1), ('crash', 0),
                                               ('lost', 1), ('ambiguous', 0)), DURABLE_MARKERS[1:6], strict=True):
            event = uuid.uuid4()
            events.append(event)
            fingerprint, start_fingerprint, terminal = invoke(mode, event, spent)
            observed = ledger()
            permit_id = journal_delta(current, observed, event, fingerprint)
            signing_delta(current, observed, permit_id, mode, start_fingerprint, terminal)
            if mode == 'crash':
                rollback_visibility(observed, permit_id)
            # Exact original UUID set and digest also fail, not merely a fresh envelope with one common event.
            row = next(r for r in observed.reservations if r.permit_id == permit_id)
            refs = sorted(r.ref for r in observed.used_refs if r.permit_id == permit_id)
            require(all(str(uuid.UUID(r)) == r for r in refs) and str(uuid.UUID(permit_id)) == permit_id,
                    'Invalid observed UUID')
            ref_literals = ','.join("'" + ref + "'" for ref in refs)
            sql(f"SELECT permit_issuance_lab.reserve('{permit_id}','{row.digest}',ARRAY[{ref_literals}]::uuid[],"
                "clock_timestamp()+interval '10 seconds');", PG_ROLE, denied='23505')
            replay(event, observed)
            current = observed
            print(case_marker)
        require(len(current.reservations) == 5 and len(current.used_refs) == 55, 'Final journal count')
        outcome_acl()
        print(OUTCOME_MARKERS[0])
        current = reconcile_pending(current)
        require(len(current.signing_starts) == 3 and sorted(r.outcome for r in current.signing_outcomes)
                == ['UNKNOWN'] * 3 + ['VERIFIED'] * 2, 'Initial outcome totals')
        print(OUTCOME_MARKERS[1])
        # Exercise only latest restore. Anti-rollback of an earlier valid backup is a separate requirement.
        restore_latest(current, events)
        print(DURABLE_MARKERS[6])
        print(DURABLE_MARKERS[7])
        # The original five cases are preserved. Add five distinct signing-outcome cases.
        race_permit = None
        reconcile_race_permit = None
        for (mode, spent), case_marker in zip((('denied', 1), ('crash-start', 0), ('crash-signed', 1),
                                               ('begin-ambiguous', 0), ('finish-ambiguous', 1)), OUTCOME_MARKERS[2:7], strict=True):
            event = uuid.uuid4()
            events.append(event)
            fingerprint, start_fingerprint, terminal = invoke(mode, event, spent)
            observed = ledger()
            permit = journal_delta(current, observed, event, fingerprint)
            signing_delta(current, observed, permit, mode, start_fingerprint, terminal)
            if mode == 'crash-start':
                start = next(r for r in observed.signing_starts if r.permit_id == permit)
                sql(reconcile_stmt(permit), RECONCILER, denied='23514')
                sql(finish_stmt(start, 'UNKNOWN', request_override='0' * 64), WRITER, denied='23514')
                sql(f"SELECT permit_issuance_lab.begin_signing('{permit}','{'0' * 64}','{start.request_nonce}','{start.request_digest}');",
                    WRITER, denied='23514')
                sql(f"SELECT permit_issuance_lab.begin_signing('{permit}','{start.reservation_digest}',"
                    f"'{uuid.UUID(int=0)}','{start.request_digest}');", WRITER, denied='23514')
                sql(f"SELECT permit_issuance_lab.begin_signing('{permit}','{start.reservation_digest}','{start.request_nonce}','{start.request_digest}');",
                    WRITER, denied='23505')
            if mode == 'crash-signed':
                race_permit = permit
            if mode == 'begin-ambiguous':
                reconcile_race_permit = permit
            replay(event, observed)
            current = observed
            print(case_marker)
        require(race_permit is not None and reconcile_race_permit is not None, 'Missing concurrent terminal fixtures')
        current = reconcile_pending(current, writer_race_id=race_permit, observer_race_id=reconcile_race_permit)
        require(len(current.reservations) == 10 and len(current.used_refs) == 110 and len(current.signing_starts) == 8
                and sorted(r.outcome for r in current.signing_outcomes) == ['DENIED'] + ['UNKNOWN'] * 6 + ['VERIFIED'] * 3,
                'Final signing journal totals')
        print(OUTCOME_MARKERS[7])
        hardening_catalog(current)
        v7_fingerprint = v7_catalog(current)
        restart_postgres(current, events)
        restore_latest(current, events)
        require(v7_catalog(current)==v7_fingerprint, 'Restored V7 function or constraint definitions differ')
        print(OUTCOME_MARKERS[8])
        canonical_mfa_jdbc()
        print(HARDENING_LIVE)
        print('SIGNING JOURNAL V7 LIVE PASS: bounded confirmations; reserve ACL and key gate; exact restored functions and constraints; no PERMIT')
    finally:
        docker('rm', '-f', '-v', name, required=False)
        require(docker('container', 'inspect', name, required=False).returncode != 0, 'Disposable journal container remains')
        docker('network', 'rm', network)
    print(OUTCOME_MARKERS[9])


def require_local_docker_context(text: str) -> None:
    message = 'Local Unix-socket Docker context required'
    value: object = json.loads(text, object_pairs_hook=unique_object)
    contexts = checked_json_array(value, message)
    if len(contexts) != 1:
        raise RuntimeError(message)
    context = checked_json_object(contexts[0], message)
    endpoints = checked_json_object(context.get('Endpoints'), message)
    docker_endpoint = checked_json_object(endpoints.get('docker'), message)
    host = checked_json_text(docker_endpoint.get('Host'), message)
    require(host.startswith('unix://'), message)


def message_permit_live(classpath, port, root, pin):
    request(port, '/v1/sys/policies/acl/' + MESSAGE_POLICY, root,
            {'policy': POLICY_TEXT.replace(KEY, MESSAGE_KEY)}, expected=204)
    message = {'input': base64.b64encode(b'SAFEAI_MESSAGE_LAB_ACL_DENIAL').decode('ascii'), 'key_version': '1'}
    probe = scoped_token(port, root, 0, MESSAGE_POLICY)
    try:
        # Deliberately separate from the real one-shot token.
        for peer in (*PEERS, KEY, CORE_KEY):
            request(port, '/v1/transit/sign/' + peer, probe, message, expected=403)
        request(port, '/v1/transit/export/signing-key/' + MESSAGE_KEY, probe, expected=403, method='GET')
        request(port, '/v1/transit/keys/' + MESSAGE_KEY + '/rotate', probe, {}, expected=403)
        request(port, '/v1/transit/sign/' + MESSAGE_KEY, probe, {**message, 'key_version': '2'}, expected=403)
        request(port, '/v1/transit/sign/' + MESSAGE_KEY, probe, {**message, 'prehashed': True}, expected=403)
        request(port, '/v1/transit/sign/' + MESSAGE_KEY, probe, {'batch_input': [message], 'key_version': '1'}, expected=403)
        request(port, '/v1/auth/token/create', probe, {}, expected=403)
    finally:
        request(port, '/v1/auth/token/revoke', root, {'token': probe}, expected=204)
    # The existing full-chat key policy must not reach the message key either.
    core_probe = scoped_token(port, root, 1, CORE_POLICY)
    request(port, '/v1/transit/sign/' + MESSAGE_KEY, core_probe, message, expected=403)
    token = scoped_token(port, root, 1, MESSAGE_POLICY)
    result = subprocess.run(['java', '-Dsun.net.http.retryPost=false', '-cp', classpath,
                             'ru.safeai.attestation.LabMessagePermitIssuerTest', 'live', str(port), pin],
                            input=token, text=True, capture_output=True, env=java_env(), timeout=25)
    require(result.returncode == 0 and result.stdout.splitlines() == [MESSAGE_LIVE] and not result.stderr,
            'Message permit lab Transit failed')
    request(port, '/v1/transit/sign/' + MESSAGE_KEY, token, message, expected=403)
    print(MESSAGE_LIVE)


MESSAGE_JOURNAL_DB = 'safeai_message_permit_lab'
MESSAGE_JOURNAL_ROLES = (
    'safeai_message_source_publisher', 'safeai_message_source_reader', 'safeai_message_reserver',
    'safeai_message_outcome_writer', 'safeai_message_outcome_verifier', 'safeai_message_journal_reader',
)
MESSAGE_JOURNAL_MARKERS = (
    'MESSAGE JOURNAL JDBC LIVE PASS: exact witness; real OpenBao; committed start; concurrent replay; revocation; acknowledgement loss; no PERMIT',
    'MESSAGE JOURNAL CRASH RESTORE PASS: two JVM halts; PostgreSQL crash; exact dump restore; cross-purpose replay denied; no PERMIT',
)


def message_journal_live(classpath, bao_port, root, pin):
    """Dedicated PG16 cluster, no Backend or existing Attestation DB/roles/volumes."""
    name = 'safeai-message-journal-' + uuid.uuid4().hex
    network = name + '-net'
    passwords = [secrets.token_urlsafe(32) for _ in MESSAGE_JOURNAL_ROLES]
    admin = secrets.token_urlsafe(32)
    publisher, source_reader, reserver, writer, verifier, reader = MESSAGE_JOURNAL_ROLES
    message = {'input': base64.b64encode(b'SAFEAI_MESSAGE_JOURNAL_REPLAY').decode('ascii'), 'key_version': '1'}

    def sql(statement, role='postgres', db=MESSAGE_JOURNAL_DB, single=False, denied=None):
        require(db in (MESSAGE_JOURNAL_DB, 'postgres'), 'Unexpected message journal database')
        args = ['docker', 'exec', '-i', name, 'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1',
                '-v', 'VERBOSITY=verbose', '-U', role, '-d', db]
        if single:
            args.append('-1')
        result = subprocess.run(args + ['-f', '-'], input=statement, text=True, capture_output=True, timeout=30)
        if denied:
            require(result.returncode != 0 and denied + ':' in result.stderr, 'Expected message journal SQL denial ' + denied)
        else:
            state = re.search(r'ERROR:\s+([0-9A-Z]{5}):', result.stderr)
            require(result.returncode == 0, 'Message journal SQL failed' + (' SQLSTATE ' + state[1] if state else ''))
        return result.stdout.strip()

    def ready():
        until = time.monotonic() + 90
        while docker('exec', name, 'sh', '-c', 'test "$(cat /proc/1/comm)" = postgres && '
                     'pg_isready -q -U postgres -d safeai_message_permit_lab', required=False, timeout=5).returncode:
            require(time.monotonic() < until, 'Message journal PostgreSQL not ready')
            time.sleep(0.5)

    def invoke(mode, code, marker=None):
        token = scoped_token(bao_port, root, 1, MESSAGE_POLICY)
        result = subprocess.run(['java', '-Dsun.net.http.retryPost=false', '-cp', classpath,
                                 'ru.safeai.attestation.LabMessagePermitPostgresTest', mode,
                                 str(loopback_port(name)), str(bao_port), pin],
                                input='\n'.join((*passwords, token)), text=True, capture_output=True,
                                env=java_env(), timeout=90)
        require(result.returncode == code and not result.stderr
                and result.stdout.splitlines() == ([marker] if marker else []),
                'Message journal JVM failed: ' + mode)
        if mode == 'crash-before':
            verify_token_lookup(request(bao_port, '/v1/auth/token/lookup', root, {'token': token}), 1, MESSAGE_POLICY)
            request(bao_port, '/v1/auth/token/revoke', root, {'token': token}, expected=204)
        request(bao_port, '/v1/transit/sign/' + MESSAGE_KEY, token, message, expected=403)
        if marker:
            print(marker)

    def ledger_digest():
        # Canonical ordered full row commitments across crash and actual pg_dump/restore.
        return sql("""SET timezone='UTC';
            SELECT encode(sha256(convert_to(jsonb_build_array(
              (SELECT jsonb_agg(to_jsonb(s) ORDER BY operation_id) FROM message_permit_lab.sources s),
              (SELECT jsonb_agg(to_jsonb(r) ORDER BY operation_id) FROM message_permit_lab.revocations r),
              (SELECT jsonb_agg(to_jsonb(a) ORDER BY permit_id) FROM message_permit_lab.starts a),
              (SELECT jsonb_agg(to_jsonb(u) ORDER BY ref) FROM message_permit_lab.used_refs u),
              (SELECT jsonb_agg(to_jsonb(o) ORDER BY permit_id) FROM message_permit_lab.outcomes o)
            )::text,'UTF8')),'hex');""")

    def counts(expected):
        actual = sql("""SELECT concat_ws(',',
            (SELECT count(*) FROM message_permit_lab.sources),
            (SELECT count(*) FROM message_permit_lab.revocations),
            (SELECT count(*) FROM message_permit_lab.starts),
            (SELECT count(*) FROM message_permit_lab.used_refs),
            (SELECT count(*) FROM message_permit_lab.outcomes WHERE outcome='VERIFIED'),
            (SELECT count(*) FROM message_permit_lab.outcomes WHERE outcome='UNKNOWN'),
            (SELECT count(*) FROM message_permit_lab.outcomes));""")
        require(actual == expected, 'Unexpected committed message journal counts')
        require(sql("""SELECT NOT EXISTS (SELECT FROM message_permit_lab.starts a WHERE
          (SELECT array_agg(u.ref ORDER BY u.ref) FROM message_permit_lab.used_refs u WHERE u.permit_id=a.permit_id)
          IS DISTINCT FROM (SELECT array_agg(x ORDER BY x) FROM unnest(a.refs) x));""") == 't',
                'Message journal reference binding differs')

    zero = "ARRAY[]::uuid[],'invalid','invalid'"
    deny_arg = "'00000000-0000-0000-0000-000000000001','invalid'"
    try:
        docker('pull', PG_IMAGE, timeout=300)
        # Same loopback-only publication as the already accepted PG journal harness.
        docker('network', 'create', network)
        docker('run', '-d', '--name', name, '--pull', 'never', '--network', network, '--publish', '127.0.0.1::5432',
               '-e', 'POSTGRES_DB=' + MESSAGE_JOURNAL_DB, '-e', 'POSTGRES_PASSWORD',
               '-e', 'POSTGRES_HOST_AUTH_METHOD=scram-sha-256', '--log-driver', 'none', PG_IMAGE,
               env={**os.environ, 'POSTGRES_PASSWORD': admin}, timeout=90)
        ready()
        require(160000 <= int(sql('SHOW server_version_num;')) < 170000, 'Expected PG16 message journal')
        sql((HERE / 'sql/message-permit-lab/0001__isolated_message_journal.sql').read_text(encoding='utf-8'), single=True)
        for actor_name, password in zip(MESSAGE_JOURNAL_ROLES, passwords, strict=True):
            sql("ALTER ROLE " + actor_name + " LOGIN PASSWORD '" + password + "';")
        # No actor may read or mutate raw rows, change DDL or cross a purpose boundary.
        for actor_name in MESSAGE_JOURNAL_ROLES:
            sql('SELECT * FROM message_permit_lab.starts;', actor_name, denied='42501')
            # Probe DELETE without reading columns or selecting any rows.
            sql('DELETE FROM message_permit_lab.used_refs WHERE FALSE;', actor_name, denied='42501')
            sql('CREATE TABLE message_permit_lab.illegal(id int);', actor_name, denied='42501')
        sql('SELECT message_permit_lab.reserve_start(' + zero + ');', publisher, denied='42501')
        sql("SELECT message_permit_lab.check_source(NULL,NULL,NULL,NULL);", source_reader, denied='42501')
        sql('SELECT message_permit_lab.finish_start(' + deny_arg + ",'VERIFIED','" + '1'*64 + "');", writer, denied='42501')
        sql('SELECT message_permit_lab.finish_start(' + deny_arg + ",'UNKNOWN',NULL);", verifier, denied='42501')
        sql("SET synchronous_commit=off; SELECT message_permit_lab.reserve_start(" + zero + ");", reserver, denied='42501')
        # Catalog drift must fail before even processing an invalid reservation.
        sql('GRANT SELECT ON message_permit_lab.starts TO ' + reserver + ';')
        sql('SELECT message_permit_lab.reserve_start(' + zero + ');', reserver, denied='42501')
        sql('REVOKE SELECT ON message_permit_lab.starts FROM ' + reserver + ';')
        sql('ALTER TABLE message_permit_lab.starts DISABLE TRIGGER immutable;')
        sql('SELECT message_permit_lab.reserve_start(' + zero + ');', reserver, denied='42501')
        sql('ALTER TABLE message_permit_lab.starts ENABLE ALWAYS TRIGGER immutable;')
        require(sql('SELECT message_permit_lab.reserve_start(' + zero + ');', reserver) == 'f',
                'Valid ACL must reach input validation')
        invoke('live', 0, MESSAGE_JOURNAL_MARKERS[0])
        counts('9,2,6,42,3,2,5')
        invoke('crash-before', 74)
        invoke('crash-after', 76)
        counts('11,2,8,56,3,2,5')
        fingerprint = ledger_digest()
        require(re.fullmatch(r'[0-9a-f]{64}', fingerprint) is not None, 'Invalid ledger digest')
        # SIGKILL actual PostgreSQL; committed rows and burned references must survive WAL recovery.
        docker('kill', '--signal=KILL', name)
        docker('start', name)
        ready()
        require(ledger_digest() == fingerprint, 'Journal drift after PostgreSQL crash')
        counts('11,2,8,56,3,2,5')
        # Custom dump plus actual restore. Rename the disposable database, never drop or touch other DBs.
        docker('exec', name, 'pg_dump', '-U', 'postgres', '-Fc', '--create', '-d', MESSAGE_JOURNAL_DB,
               '-f', '/tmp/message-journal.dump', timeout=60)
        sql('ALTER DATABASE safeai_message_permit_lab RENAME TO safeai_message_permit_old;', db='postgres')
        docker('exec', name, 'pg_restore', '-U', 'postgres', '--create', '--exit-on-error', '-d', 'postgres',
               '/tmp/message-journal.dump', timeout=60)
        require(ledger_digest() == fingerprint, 'Restored ledger differs')
        counts('11,2,8,56,3,2,5')
        sql('SELECT * FROM message_permit_lab.starts;', reader, denied='42501')
        require(sql('SELECT message_permit_lab.reserve_start(' + zero + ');', reserver) == 'f',
                'Restored ACL invalid')
        # Use a *fresh, unexpired* witness and one already burnt ref from a different purpose.
        # This proves replay denial is due to the unique ledger, not the original attempt expiry.
        used = sql('SELECT ref FROM message_permit_lab.used_refs ORDER BY ref LIMIT 1;')
        require(str(uuid.UUID(used)) == used, 'Invalid restored ref')
        ids = [str(uuid.uuid4()) for _ in range(7)]
        ids[-1] = used
        digest = hashlib.sha256(b'SAFEAI_MESSAGE_RESTORE_FIXTURE').hexdigest()
        require(sql(f"SELECT message_permit_lab.publish_source('{ids[1]}','{ids[0]}','{digest}',clock_timestamp()+interval '60 seconds');",
                    publisher) == 't', 'Fresh witness failed')
        refs = 'ARRAY[' + ','.join("'" + value + "'::uuid" for value in ids) + ']'
        require(sql(f"SELECT message_permit_lab.reserve_start({refs},'{digest}','{digest}');", reserver) == 'f',
                'Restored reference was reusable')
        counts('12,2,8,56,3,2,5')
        print(MESSAGE_JOURNAL_MARKERS[1])
    finally:
        docker('rm', '-f', '-v', name, required=False)
        require(docker('container', 'inspect', name, required=False).returncode != 0, 'Message journal container remains')
        docker('network', 'rm', network)


def live(classes, core_classpath, *, message_only=False):
    # Never use a remote Docker context or an existing Bao service.
    require(not os.environ.get('DOCKER_HOST') and not os.environ.get('DOCKER_CONTEXT'), 'Use the local Docker context')
    require_local_docker_context(docker('context', 'inspect').stdout)
    docker('pull', IMAGE, timeout=300)
    root = secrets.token_urlsafe(48)
    env = {**os.environ, 'BAO_DEV_ROOT_TOKEN_ID': root}
    name = 'safeai-permit-boundary-' + uuid.uuid4().hex
    network = name + '-net'
    docker('network', 'create', network)
    try:
        docker('run', '--rm', '-d', '--name', name, '--network', network,
               '--publish', '127.0.0.1::8200', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
               '--log-driver', 'none', '-e', 'BAO_DEV_ROOT_TOKEN_ID', '-e', 'SKIP_SETCAP=true',
               IMAGE, 'server', '-dev', '-dev-no-store-token', '-dev-listen-address=0.0.0.0:8200', env=env)
        port_text = docker('port', name, '8200/tcp').stdout.strip()
        require(re.fullmatch(r'127\.0\.0\.1:[1-9][0-9]{0,4}', port_text), 'Unexpected Docker port mapping')
        port = int(port_text.split(':')[1])
        deadline = time.monotonic() + 45
        while True:
            try:
                health = request(port, '/v1/sys/health')
                require(health['initialized'] is True and health['sealed'] is False
                        and health['version'] == '2.7.3', 'Unexpected disposable OpenBao version or state')
                break
            except (OSError, RuntimeError):
                if time.monotonic() >= deadline:
                    raise RuntimeError('Disposable OpenBao did not become ready') from None
                time.sleep(0.25)
        request(port, '/v1/sys/mounts/transit', root, {'type': 'transit'}, expected=204)
        pins = {key: create_key(port, root, key) for key in (*PEERS, KEY, CORE_KEY, MESSAGE_KEY)}
        require(len(set(pins.values())) == len(pins), 'Keys must be distinct')
        if message_only:
            request(port, '/v1/sys/policies/acl/' + CORE_POLICY, root,
                    {'policy': POLICY_TEXT.replace(KEY, CORE_KEY)}, expected=204)
            message_permit_live(core_classpath, port, root, pins[MESSAGE_KEY])
            message_journal_live(core_classpath, port, root, pins[MESSAGE_KEY])
            return  # Targeted output cannot satisfy the full CI report gate.
        request(port, '/v1/sys/policies/acl/' + POLICY, root, {'policy': POLICY_TEXT}, expected=204)
        assert_acl(port, root)
        token = scoped_token(port, root, 1)
        java(classes, ['live', str(port), pins[KEY]], JAVA_MARKER, token)
        # The KMS, not just Java, must deny a second use of the one-shot credential.
        request(port, '/v1/transit/sign/' + KEY, token,
                {'input': base64.b64encode(b'SAFEAI_LAB_REPLAY_DENIAL').decode('ascii'), 'key_version': '1'}, expected=403)
        request(port, '/v1/sys/policies/acl/' + CORE_POLICY, root,
                {'policy': POLICY_TEXT.replace(KEY, CORE_KEY)}, expected=204)
        assert_core_acl(port, root)
        core_token = scoped_token(port, root, 1, CORE_POLICY)
        issuer_java(core_classpath, ['live', str(port), pins[CORE_KEY]], CORE_JAVA_MARKER, core_token)
        request(port, '/v1/transit/sign/' + CORE_KEY, core_token,
                {'input': base64.b64encode(b'SAFEAI_LAB_CORE_REPLAY_DENIAL').decode('ascii'), 'key_version': '1'}, expected=403)
        process_token = scoped_token(port, root, 1, CORE_POLICY)
        process_marker = "CANONICAL TRANSIT LIVE PASS: V2; separate JVM; OpenBao; synthetic frame; no released PERMIT"
        result = subprocess.run(['java', '-cp', core_classpath, 'ru.safeai.gateway.erasure.LabCanonicalProcessTest',
                                 str(port), pins[CORE_KEY]], input=process_token, text=True, capture_output=True,
                                env=java_env(), timeout=25)
        require(result.returncode == 0 and result.stdout.splitlines() == [process_marker] and not result.stderr,
                'Canonical V2 Transit process failed')
        request(port, '/v1/transit/sign/' + CORE_KEY, process_token,
                {'input': base64.b64encode(b'SAFEAI_LAB_CORE_REPLAY_DENIAL').decode('ascii'), 'key_version': '1'}, expected=403)
        print(process_marker)
        message_permit_live(core_classpath, port, root, pins[MESSAGE_KEY])
        message_journal_live(core_classpath, port, root, pins[MESSAGE_KEY])
        durable_live(core_classpath, port, root, pins[CORE_KEY])
    finally:
        # Random unique names; no production volume or existing lab network is touched.
        docker('rm', '-f', name, required=False)
        require(docker('container', 'inspect', name, required=False).returncode != 0, 'Disposable container remains')
        docker('network', 'rm', network)
    print(LIVE_MARKER)
    print(CORE_LIVE_MARKER)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--offline', action='store_true')
    mode.add_argument('--live', action='store_true')
    mode.add_argument('--message-journal-live', action='store_true')
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix='safeai-permit-boundary-') as tmp:
        classes = Path(tmp) / 'classes'
        classes.mkdir()
        compile_tests(classes)
        if args.message_journal_live:
            core_classpath = compile_issuer(classes, Path(tmp) / 'backend-build')
            marker = 'MESSAGE JOURNAL OFFLINE PASS: exact source commitment; precision; distinct data sources; no PERMIT'
            result = subprocess.run(['java', '-cp', core_classpath, 'ru.safeai.attestation.LabMessagePermitPostgresTest'],
                                    text=True, capture_output=True, env=java_env(), timeout=45)
            require(result.returncode == 0 and result.stdout.splitlines() == [marker] and not result.stderr,
                    'Message journal offline checks failed')
            print(marker)
            live(classes, core_classpath, message_only=True)
            return
        java(classes, ['offline'], OFFLINE_MARKER)
        core_classpath = compile_issuer(classes, Path(tmp) / 'backend-build')
        issuer_java(core_classpath, ['offline'], CORE_OFFLINE_MARKER)
        result = subprocess.run(['java', '-cp', core_classpath,
                                 'ru.safeai.gateway.erasure.LabPermitDurableJournalProbe', 'offline'],
                                text=True, capture_output=True, env=java_env(), timeout=45)
        require(result.returncode == 0 and result.stdout.splitlines() == [DURABLE_OFFLINE_MARKER]
                and not result.stderr, 'Durable issuer offline checks failed')
        print(DURABLE_OFFLINE_MARKER)
        result = subprocess.run(['java', '-cp', core_classpath,
                                 'ru.safeai.gateway.erasure.LabPermitDurableJournalProbe', 'outcome-offline'],
                                text=True, capture_output=True, env=java_env(), timeout=45)
        require(result.returncode == 0 and result.stdout.splitlines() == [OUTCOME_OFFLINE]
                and not result.stderr, 'Signing outcome offline checks failed')
        print(OUTCOME_OFFLINE)
        result = subprocess.run(['java', '-cp', core_classpath,
                                 'ru.safeai.gateway.erasure.LabSigningJournalHardeningTest'],
                                text=True, capture_output=True, env=java_env(), timeout=45)
        require(result.returncode == 0 and result.stdout.splitlines().count(HARDENING_OFFLINE) == 1
                and result.stdout.splitlines()[-1:] == [VERIFICATION_OFFLINE]
                and not result.stderr, 'Signing journal transaction hardening checks failed')
        print(HARDENING_OFFLINE)
        print(VERIFICATION_OFFLINE)
        for suite, marker in (
            ('ru.safeai.gateway.erasure.LabConfirmedIssuerTest',
             'CONFIRMED ISSUER OFFLINE PASS: 27 checks; simulated sources and journal; no released PERMIT'),
            ('ru.safeai.attestation.LabDurableTrustFloorTest',
             'DURABLE TRUST FLOOR OFFLINE PASS: 23 checks; signed witness; fresh JVM; no released PERMIT'),
            ('ru.safeai.gateway.erasure.LabCanonicalBridgeTest',
             'CANONICAL BRIDGE OFFLINE PASS: 12 checks; simulated identity and DB; signed sources; no released PERMIT'),
            ('ru.safeai.attestation.LabCanonicalWitnessPublisherTest',
             'CANONICAL WITNESS PUBLICATION PASS: 35 checks; separate witness JVM, signed CAS and durable floor; simulated source observations; no PERMIT'),
            ('ru.safeai.attestation.LabCanonicalMfaTest',
             'CANONICAL MFA ADMISSION PASS: 22 checks; signed RSA/Ed25519, simulated realm and event rows; no PERMIT'),
            ('ru.safeai.gateway.erasure.LabCanonicalIdentitySourceTest',
             'CANONICAL IDENTITY SOURCE PASS: 14 checks; signed V2 source, simulated event rows and signer; no PERMIT'),
            ('ru.safeai.gateway.erasure.LabCanonicalAttemptTest',
             'CANONICAL ATTEMPT PASS: 9 scenarios including 8 concurrent callers; simulated MFA, KMS and journal; no released PERMIT'),
            ('ru.safeai.gateway.erasure.LabCanonicalProcessTest',
             'CANONICAL PROCESS PASS: V2; separate JVM; simulated Transit; no released PERMIT'),
            ('ru.safeai.attestation.LabMessagePermitIssuerTest', MESSAGE_OFFLINE),
            ('ru.safeai.attestation.LabMessagePermitPostgresTest',
             'MESSAGE JOURNAL OFFLINE PASS: exact source commitment; precision; distinct data sources; no PERMIT'),
        ):
            timeout = 120 if suite in (
                'ru.safeai.attestation.LabCanonicalWitnessPublisherTest',
                'ru.safeai.attestation.LabCanonicalMfaTest',
                'ru.safeai.gateway.erasure.LabCanonicalIdentitySourceTest',
            ) else 45
            result = subprocess.run(['java', '-cp', core_classpath, suite],
                                    text=True, capture_output=True, env=java_env(), timeout=timeout)
            require(result.returncode == 0 and result.stdout.splitlines() == [marker]
                    and not result.stderr, 'Confirmed canonical issuer offline checks failed: ' + suite)
            print(marker)
        if args.live:
            live(classes, core_classpath)


if __name__ == '__main__':
    try:
        main()
    except Exception as exc:
        # Do not print subprocess command lines, token-bearing data or response bodies.
        print('OPENBAO PERMIT BOUNDARY BLOCKED: ' + (str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__))
        raise SystemExit(1) from None
