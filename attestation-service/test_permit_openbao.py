#!/usr/bin/env python3
"""Disposable OpenBao boundary acceptance. Never connects to an existing KMS or DB."""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid

from lab_migrations import BOOTSTRAP, migration_sql, loopback_port

HERE = Path(__file__).resolve().parent
REPO = HERE.parent
# Docker Hub multi-platform index, 2.7.3, both amd64 and arm64.
IMAGE = 'openbao/openbao:2.7.3@sha256:ba4b133eb9586630024e71a617e66f37f29cc3534cdd46a6233e098ceded8dc9'
KEY = 'lab-permit-boundary'
PEERS = ('lab-identity', 'lab-manifest', 'lab-decision', 'lab-permit')
POLICY = 'safeai-permit-boundary-probe'
CORE_KEY = 'lab-issuer-core'
CORE_POLICY = 'safeai-issuer-core-probe'
PG_IMAGE = 'pgvector/pgvector:0.8.7-pg16-trixie@sha256:9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a'
PG_DB = 'safeai_attestation_lab'
PG_ROLE = 'safeai_permit_reserver'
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


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def unique_object(items):
    out = {}
    for key, value in items:
        require(key not in out, 'Duplicate JSON field')
        out[key] = value
    return out


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def request(port, path, token=None, data=None, expected=200, method=None):
    require(isinstance(port, int) and 1 <= port <= 65535, 'Invalid lab port')
    require(path.startswith('/v1/') and not any(c in path for c in '?\\#%'), 'Invalid lab path')
    headers = {'Accept': 'application/json'}
    if token is not None:
        require(re.fullmatch(r'[A-Za-z0-9._-]{8,1024}', token), 'Invalid ephemeral token')
        headers['X-Vault-Token'] = token
    body = None
    if data is not None:
        headers['Content-Type'] = 'application/json'
        body = json.dumps(data, separators=(',', ':')).encode('ascii')
    statuses = expected if isinstance(expected, tuple) else (expected,)
    try:
        with OPENER.open(urllib.request.Request('http://127.0.0.1:' + str(port) + path,
                                                body, headers, method=method), timeout=5) as response:
            require(response.status in statuses, 'Unexpected HTTP status: ' + str(response.status))
            raw = response.read(65537)
            require(len(raw) <= 65536, 'Response too large')
            return json.loads(raw, object_pairs_hook=unique_object) if raw else {}
    except urllib.error.HTTPError as error:
        if error.code in statuses:
            return {}
        raise RuntimeError('Unexpected HTTP status: ' + str(error.code) + ' at ' + path) from None


def docker(*args, env=None, timeout=60, required=True):
    result = subprocess.run(['docker', *args], env=env, capture_output=True, text=True, timeout=timeout)
    if required:
        require(result.returncode == 0, 'Docker operation failed: ' + args[0])
    return result


def java_env():
    return {k: os.environ[k] for k in ('PATH', 'JAVA_HOME', 'LANG', 'LC_ALL', 'TMPDIR', 'SystemRoot') if k in os.environ}


def compile_tests(classes):
    erasure = REPO / 'backend/src/main/java/ru/safeai/gateway/erasure'
    test = HERE / 'src/test/java/ru/safeai/attestation'
    suites = ('IdentityBindingServiceTest', 'StepUpLabTest', 'LabCandidateHandoffTest', 'LabPersistentIntentTest',
              'LabSourceEvidenceV3Test', 'LabIndependentInventoryTest', 'IndependentTrustReaderTest', 'LabTrustFixture',
              'LabEvidenceSignerFixture', 'LabTrustedContextTest', 'LabCryptographicEvidenceV3Test',
              'AttestationHardeningChecks', 'LabPermitOpenBaoBoundaryTest')
    sources = [erasure / (name + '.java') for name in ('ChatExecutionPermitVerifier', 'ChatExecutionAuthorityReader',
                                                      'ChatExecutionFrozenManifest', 'ChatExecutionTrustStore')]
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
                    str(root / 'ru/safeai/gateway/erasure/LabPermitIssuerCoreProbe.java'),
                    str(root / 'ru/safeai/gateway/erasure/LabPermitDurableJournalProbe.java')],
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


def create_key(port, root, name):
    request(port, '/v1/transit/keys/' + name, root,
            {'type': 'ed25519', 'exportable': False, 'allow_plaintext_backup': False, 'derived': False},
            expected=(200, 204))
    info = request(port, '/v1/transit/keys/' + name, root)['data']
    require(info['type'] == 'ed25519' and info['exportable'] is False
            and info['allow_plaintext_backup'] is False and info['derived'] is False
            and info['deletion_allowed'] is False and info['latest_version'] == 1,
            'Unexpected Transit key configuration')
    pin = info['keys']['1']['public_key']
    raw = base64.b64decode(pin, validate=True)
    require(len(raw) == 32 and base64.b64encode(raw).decode('ascii') == pin, 'Invalid Ed25519 public key')
    return pin


def scoped_token(port, root, uses, policy=POLICY):
    require(policy in (POLICY, CORE_POLICY), 'Unknown disposable policy')
    auth = request(port, '/v1/auth/token/create', root, {
        'policies': [policy], 'no_default_policy': True, 'ttl': '2m', 'explicit_max_ttl': '2m',
        'renewable': False, 'num_uses': uses, 'type': 'service',
    })['auth']
    token = auth['client_token']
    require(token != root and set(auth['policies']) == {policy} and auth['renewable'] is False
            and 0 < auth['lease_duration'] <= 120, 'Unsafe scoped token')
    info = request(port, '/v1/auth/token/lookup', root, {'token': token})['data']
    require(info['num_uses'] == uses and set(info['policies']) == {policy}, 'Unexpected token use count or policy')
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



def durable_java(classpath, mode, bao_port, pin, db_port, event, password, tokens):
    result = subprocess.run(['java', '-Dsun.net.http.retryPost=false', '-cp', classpath,
                             'ru.safeai.gateway.erasure.LabPermitDurableJournalProbe', mode, str(bao_port),
                             pin, str(db_port), str(event)], input='\n'.join((password, *tokens)),
                            text=True, capture_output=True, env=java_env(), timeout=45)
    return durable_report(mode, result.returncode, result.stdout, result.stderr)


def durable_report(mode, code, stdout, stderr):
    require(not stderr and code == (74 if mode == 'crash' else 0), 'Durable issuer JVM failed: ' + mode)
    lines = stdout.splitlines()
    marker = ('DURABLE ISSUER JVM RACE: one winner; one SQLSTATE 23505; one KMS call' if mode == 'race'
              else 'DURABLE ISSUER JVM PASS: ' + mode)
    if mode != 'crash':
        require(bool(lines) and lines.pop() == marker, 'Missing durable JVM marker')
    if mode == 'replay':
        require(not lines, 'Replay must not report a new reservation')
        return None
    require(len(lines) == 1, 'Expected exactly one reservation fingerprint')
    match = re.fullmatch(r'DURABLE RESERVATION SHA256: ([0-9a-f]{64})', lines[0])
    require(match is not None, 'Invalid reservation fingerprint')
    return match[1]


def journal_delta(before, after, event, expected_fingerprint):
    """Independent observer: one and only one complete new reservation, prior rows untouched."""
    old = {r['permit_id']: r for r in before['reservations']}
    new = {r['permit_id']: r for r in after['reservations']}
    old_refs = {r['ref']: r['permit_id'] for r in before['used_refs']}
    new_refs = {r['ref']: r['permit_id'] for r in after['used_refs']}
    require(len(old) == len(before['reservations']) and len(new) == len(after['reservations'])
            and len(old_refs) == len(before['used_refs']) and len(new_refs) == len(after['used_refs'])
            and len(new) == len(old) + 1 and len(new_refs) == len(old_refs) + 11
            and all(new.get(k) == v for k, v in old.items())
            and all(new_refs.get(k) == v for k, v in old_refs.items()), 'Unexpected journal delta')
    added = set(new) - set(old)
    require(len(added) == 1, 'Expected one new permit id')
    permit = added.pop()
    refs = {k for k, v in new_refs.items() if v == permit}
    require(len(refs) == 11 and refs.isdisjoint(old_refs) and permit in refs and str(event) in refs
            and re.fullmatch(r'[0-9a-f]{64}', new[permit]['digest']) is not None, 'Incomplete reservation ledger')
    content = '\n'.join((permit, new[permit]['digest'], *sorted(refs)))
    require(hashlib.sha256(content.encode('ascii')).hexdigest() == expected_fingerprint,
            'Observed journal differs from JVM reservation')
    return permit


def durable_live(classpath, bao_port, root, pin):
    """Only a new disposable PG16 container; the original V1–V4 DDL is applied unchanged."""
    name = 'safeai-permit-journal-' + uuid.uuid4().hex
    network = name + '-net'
    password = secrets.token_urlsafe(32)
    admin_password = secrets.token_urlsafe(32)
    migrator_password = secrets.token_urlsafe(32)

    def sql(statement, user='postgres', database=PG_DB, single=False, denied=None):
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
                    + (' SQLSTATE ' + state[1] if state else ''))
        return proc.stdout.strip()

    def ledger():
        # A separate administrator connection observes actual committed rows, not JVM counters.
        text = sql("SELECT json_build_object('reservations', COALESCE((SELECT json_agg(r ORDER BY permit_id) "
                   "FROM permit_issuance_lab.reservations r),'[]'::json), 'used_refs', "
                   "COALESCE((SELECT json_agg(r ORDER BY ref) FROM permit_issuance_lab.used_refs r),'[]'::json));")
        data = json.loads(text, object_pairs_hook=unique_object)
        rows = data['reservations']
        refs = data['used_refs']
        ids = {r['permit_id'] for r in rows}
        require(len(ids) == len(rows) and len({r['digest'] for r in rows}) == len(rows)
                and len({r['ref'] for r in refs}) == len(refs) == 11 * len(rows)
                and all(r['permit_id'] in ids for r in refs)
                and all(sum(r['permit_id'] == i for r in refs) == 11 for i in ids), 'Invalid durable ledger')
        return data

    def token_state(token):
        result = request(bao_port, '/v1/auth/token/lookup', root, {'token': token}, expected=(200, 400, 403))
        if not result:
            return 0
        data = result['data']
        require(data['num_uses'] == 1 and set(data['policies']) == {CORE_POLICY}, 'Unexpected scoped token state')
        return 1

    def invoke(mode, event, expected_spent):
        tokens = [scoped_token(bao_port, root, 1, CORE_POLICY) for _ in range(2 if mode == 'race' else 1)]
        fingerprint = durable_java(classpath, mode, bao_port, pin, db_port, event, password, tokens)
        states = [token_state(token) for token in tokens]
        require(states.count(0) == expected_spent, 'Unexpected number of used OpenBao tokens: ' + mode)
        # Explicitly prove spent credentials cannot sign again. Never sign with an unused token.
        for token, state in zip(tokens, states):
            if state == 0:
                request(bao_port, '/v1/transit/sign/' + CORE_KEY, token,
                        {'input': base64.b64encode(b'SAFEAI_LAB_DURABLE_REPLAY_DENIED').decode('ascii'),
                         'key_version': '1'}, expected=403)
            else:
                request(bao_port, '/v1/auth/token/revoke', root, {'token': token}, expected=204)
        return fingerprint

    def replay(event, before):
        require(invoke('replay', event, 0) is None, 'Replay reported reservation')
        require(ledger() == before, 'Replay changed the committed ledger')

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
        sql('SET ROLE safeai_idbind_owner; TRUNCATE permit_issuance_lab.reservations,permit_issuance_lab.used_refs;',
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

    docker('pull', PG_IMAGE, timeout=300)
    docker('network', 'create', network)
    try:
        docker('run', '--rm', '-d', '--name', name, '--network', network,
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
            for version in range(1, 5):
                sql(migration_sql(version), 'safeai_attestation_migrator', single=True)
        finally:
            sql('ALTER ROLE safeai_attestation_migrator NOLOGIN PASSWORD NULL;')
        sql("ALTER ROLE " + PG_ROLE + " LOGIN PASSWORD '" + password + "';")
        acl_checks()
        print(DURABLE_MARKERS[0])
        current = ledger()
        require(current == {'reservations': [], 'used_refs': []}, 'Fresh journal must be empty')
        events = []
        for index, (mode, spent) in enumerate((('success', 1), ('race', 1), ('crash', 0),
                                               ('lost', 1), ('ambiguous', 0)), 1):
            event = uuid.uuid4()
            events.append(event)
            fingerprint = invoke(mode, event, spent)
            observed = ledger()
            permit_id = journal_delta(current, observed, event, fingerprint)
            # Exact original UUID set and digest also fail, not merely a fresh envelope with one common event.
            row = next(r for r in observed['reservations'] if r['permit_id'] == permit_id)
            refs = sorted(r['ref'] for r in observed['used_refs'] if r['permit_id'] == permit_id)
            require(all(str(uuid.UUID(r)) == r for r in refs) and str(uuid.UUID(permit_id)) == permit_id,
                    'Invalid observed UUID')
            sql("SELECT permit_issuance_lab.reserve('" + permit_id + "','" + row['digest'] + "',ARRAY["
                + ','.join("'" + ref + "'" for ref in refs) + "]::uuid[],clock_timestamp()+interval '10 seconds');",
                PG_ROLE, denied='23505')
            replay(event, observed)
            current = observed
            print(DURABLE_MARKERS[index])
        require(len(current['reservations']) == 5 and len(current['used_refs']) == 55, 'Final journal count')
        # Exercise only latest restore. Anti-rollback of an earlier valid backup is a separate requirement.
        dump = '/tmp/safeai-permit-journal.dump'
        docker('exec', name, 'pg_dump', '-U', 'postgres', '-Fc', '-f', dump, '-d', PG_DB, timeout=45)
        docker('exec', name, 'pg_restore', '--list', dump, timeout=30)
        # Entire container and DB were created above by this invocation. Roles remain in this disposable cluster.
        sql('DROP DATABASE ' + PG_DB + ' WITH (FORCE);', database='postgres')
        sql('CREATE DATABASE ' + PG_DB + ';', database='postgres')
        sql('REVOKE ALL ON DATABASE ' + PG_DB + ' FROM PUBLIC; GRANT CONNECT ON DATABASE ' + PG_DB +
            ' TO safeai_idbind_proposer,safeai_idbind_approver,safeai_idbind_reader,safeai_stepup_lab,'
            'safeai_permit_reserver,safeai_intent_lab,safeai_attestation_migrator;')
        # Restore object owners, grants and triggers; do not use --no-owner or --no-acl.
        docker('exec', name, 'pg_restore', '-U', 'postgres', '--exit-on-error', '--single-transaction',
               '-d', PG_DB, dump, timeout=60)
        # public schema ACL is not guaranteed by all pg_dump versions for the default public schema.
        # Check it; never repair a mismatch to make replay tests pass.
        require(sql("SELECT NOT has_schema_privilege('safeai_permit_reserver','public','CREATE') AND NOT "
                    "has_database_privilege('safeai_permit_reserver',current_database(),'CREATE,TEMP')") == 't',
                'Restored DB privileges unsafe')
        acl_checks()
        require(ledger() == current, 'Restored journal differs')
        for event in events:
            replay(event, current)
        print(DURABLE_MARKERS[6])
    finally:
        docker('rm', '-f', name, required=False)
        require(docker('container', 'inspect', name, required=False).returncode != 0, 'Disposable journal container remains')
        docker('network', 'rm', network)
    print(DURABLE_MARKERS[7])

def live(classes, core_classpath):
    # Never use a remote Docker context or an existing Bao service.
    require(not os.environ.get('DOCKER_HOST') and not os.environ.get('DOCKER_CONTEXT'), 'Use the local Docker context')
    context = json.loads(docker('context', 'inspect').stdout)
    require(len(context) == 1 and context[0]['Endpoints']['docker']['Host'].startswith('unix://'),
            'Local Unix-socket Docker context required')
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
        pins = {key: create_key(port, root, key) for key in (*PEERS, KEY, CORE_KEY)}
        require(len(set(pins.values())) == len(pins), 'Keys must be distinct')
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
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix='safeai-permit-boundary-') as tmp:
        classes = Path(tmp) / 'classes'
        classes.mkdir()
        compile_tests(classes)
        java(classes, ['offline'], OFFLINE_MARKER)
        core_classpath = compile_issuer(classes, Path(tmp) / 'backend-build')
        issuer_java(core_classpath, ['offline'], CORE_OFFLINE_MARKER)
        result = subprocess.run(['java', '-cp', core_classpath,
                                 'ru.safeai.gateway.erasure.LabPermitDurableJournalProbe', 'offline'],
                                text=True, capture_output=True, env=java_env(), timeout=45)
        require(result.returncode == 0 and result.stdout.splitlines() == [DURABLE_OFFLINE_MARKER]
                and not result.stderr, 'Durable issuer offline checks failed')
        print(DURABLE_OFFLINE_MARKER)
        if args.live:
            live(classes, core_classpath)


if __name__ == '__main__':
    try:
        main()
    except Exception as exc:
        # Do not print subprocess command lines, token-bearing data or response bodies.
        print('OPENBAO PERMIT BOUNDARY BLOCKED: ' + (str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__))
        raise SystemExit(1) from None
