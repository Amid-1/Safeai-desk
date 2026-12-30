#!/usr/bin/env python3
# SafeAI-Desk/attestation-service/test_inventory_v111_e2e.py
"""Run a disposable second PostgreSQL and separate Java VM against the Backend IT fixture.

Only limited Backend source credentials reach the Attestation JVM; the full
coordinator also receives disposable journal-role credentials. Only the isolated
worker receives the scoped KMS token from this launcher. Trust is root-signed by a separate publisher JVM; step-up events are synthetic.
"""
import argparse
from contextlib import ExitStack
from functools import partial
import os
import json
import hashlib
from pathlib import Path
import re
import secrets
import select
import subprocess
import time
import uuid

from lab_migrations import BOOTSTRAP, DB, HERE, MIGRATOR, HISTORY_SQL, require_reviewed_history, flyway, loopback_port
from test_permit_openbao import (IMAGE as BAO_IMAGE, KEY as BOUNDARY_KEY, FULL_POLICY, POLICY_TEXT,
                                 docker, request, create_key, scoped_token, verify_token_lookup)

IMAGE = ('pgvector/pgvector:0.8.7-pg16-trixie@sha256:'
         '9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a')
ISSUER = 'http://localhost:18881/realms/safeai-erasure-lab'
FULL_KEY = 'lab-full-revalidation'
FULL_CASES = (
    (10, 'full-success', 'VERIFIED', 'VERIFIED_TEST_ENVELOPE', 1),
    (11, 'full-pre-sign-denied', 'UNKNOWN', 'SIGNING_RESULT_UNKNOWN', 0),
    (12, 'full-post-sign-denied', 'DENIED', 'POST_SIGN_REJECTED', 1),
)
JOURNAL_ROLES = {
    'safeai_permit_reserver': 'SAFEAI_FULL_RESERVER',
    'safeai_permit_outcome_writer': 'SAFEAI_FULL_WRITER',
    'safeai_permit_outcome_verifier': 'SAFEAI_FULL_VERIFIER',
}


def require_local_docker() -> None:
    if os.environ.get('DOCKER_HOST') or os.environ.get('DOCKER_CONTEXT'):
        raise RuntimeError('Use the local Docker context')
    contexts = json.loads(docker('context', 'inspect').stdout)
    if len(contexts) != 1 or not contexts[0]['Endpoints']['docker']['Host'].startswith('unix://'):
        raise RuntimeError('Local Unix-socket Docker context required')


def stage_signer(classes: Path, target: Path) -> None:
    target.mkdir(mode=0o755)
    current = target
    for part in ('ru', 'safeai', 'attestation'):
        current.chmod(0o755)
        current = current / part
        current.mkdir()
    current.chmod(0o755)
    for name in ('LabIsolatedTransit', 'LabEd25519', 'StrictJson'):
        dest = current / (name + '.class')
        dest.write_bytes((classes / dest.relative_to(target)).read_bytes())
        dest.chmod(0o444)


def read_exact(child: subprocess.Popen[bytes], size: int, deadline: float) -> bytes:
    stream = child.stdout
    if stream is None or not 1 <= size <= 96000:
        raise RuntimeError('Invalid signer frame')
    data = bytearray()
    while len(data) < size:
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not select.select([stream], [], [], remaining)[0]:
            raise RuntimeError('Signer frame timed out')
        chunk = os.read(stream.fileno(), size - len(data))
        if not chunk:
            raise RuntimeError('Signer frame truncated')
        data.extend(chunk)
    return bytes(data)


def stop_child(child: subprocess.Popen[bytes]) -> None:
    if child.poll() is None:
        child.kill()
    child.wait(timeout=5)


def verify_isolation(info: dict, network: str, classes: Path, image_id: str) -> None:
    host = info['HostConfig']
    mounts = info['Mounts']
    if (info['Image'] != image_id or not info['State']['Running']
            or info['Config']['User'] != '10002:10002' or host['Privileged']
            or not host['ReadonlyRootfs'] or host['CapAdd'] or host['CapDrop'] != ['ALL']
            or not any(option in ('no-new-privileges', 'no-new-privileges=true')
                       for option in host['SecurityOpt'])
            or host['PidMode'] == 'host' or host['IpcMode'] != 'none'
            or host['LogConfig']['Type'] != 'none' or host['PortBindings']
            or set(info['NetworkSettings']['Networks']) != {network}
            or len(mounts) != 1 or mounts[0]['Type'] != 'bind' or mounts[0]['RW']
            or mounts[0]['Destination'] != '/worker'
            or mounts[0]['Source'] not in {prefix + str(classes.resolve()) for prefix in
                                           ('', '/host_mnt', '/run/desktop/mnt/host')}):
        raise RuntimeError('Unexpected signer container boundary')


def start_worker(stack: ExitStack, network: str, classes: Path, image_id: str,
                 kms_name: str) -> subprocess.Popen[bytes]:
    name = 'safeai-sign-' + uuid.uuid4().hex
    # Bind the Docker command before registering a zero-argument cleanup.
    stack.callback(partial(docker, 'rm', '-f', name, required=False))
    worker = subprocess.Popen([
        'docker', 'run', '--name', name, '--pull', 'never', '--network', network,
        '--read-only', '--user', '10002:10002', '--cap-drop', 'ALL', '--ipc', 'none',
        '--security-opt', 'no-new-privileges', '--log-driver', 'none', '--pids-limit', '64',
        '--memory', '256m', '--ulimit', 'core=0:0', '--mount',
        f'type=bind,src={classes.resolve()},dst=/worker,readonly',
        '--entrypoint', '/opt/java/openjdk/bin/java', '-i', image_id,
        '-XX:-UsePerfData', '-XX:ActiveProcessorCount=2', '-Xmx64m',
        '--limit-modules=java.base,jdk.crypto.ec', '-Dsun.net.http.retryPost=false',
        '-cp', '/worker', 'ru.safeai.attestation.LabIsolatedTransit'],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
    stack.callback(stop_child, worker)
    if read_exact(worker, 6, time.monotonic() + 30) != b'READY\n':
        raise RuntimeError('Isolated worker startup denied')
    verify_isolation(json.loads(docker('inspect', name).stdout)[0], network, classes, image_id)
    net = json.loads(docker('network', 'inspect', network).stdout)[0]
    if not net['Internal'] or {item['Name'] for item in net['Containers'].values()} != {name, kms_name}:
        raise RuntimeError('Unexpected signer network peers')
    return worker


def worker_frame(pin: str, token: str, payload: bytes) -> bytes:
    if (not re.fullmatch(r'[A-Za-z0-9+/]{43}=', pin)
            or not re.fullmatch(r'[A-Za-z0-9._-]{8,1024}', token) or not 1 <= len(payload) <= 96000):
        raise RuntimeError('Invalid lab exchange')
    return (len(pin).to_bytes(2, 'big') + pin.encode('ascii')
            + len(token).to_bytes(2, 'big') + token.encode('ascii') + payload)


def send_frame(child: subprocess.Popen[bytes], data: bytes) -> None:
    stream = child.stdin
    if stream is None or len(data) > 1024 or stream.write(data) != len(data):
        raise RuntimeError('Live witness pipe failed')
    stream.flush()


def signing_scope(manifest: str, kms_pin: str) -> str:
    if not re.fullmatch('[0-9a-f]{64}', manifest) or not re.fullmatch(r'[A-Za-z0-9+/]{43}=', kms_pin):
        raise RuntimeError('Invalid witness scope')
    return hashlib.sha256(f'SAFEAI_LAB_SIGNING_SCOPE_V1\n{manifest}\n{kms_pin}'.encode('ascii')).hexdigest()


def publish_live(java: Path, classes: str, directory: Path, scope: str, intent: str) -> bytes:
    if not re.fullmatch('[0-9a-f]{64}', intent):
        raise RuntimeError('Missing unique committed intent before consumption')
    result = subprocess.run([str(java), '-cp', classes, 'ru.safeai.attestation.LabWitnessRestoreIT',
                             'publish-live', str(directory), scope, intent],
                            env={}, capture_output=True, stdin=subprocess.DEVNULL, timeout=15)
    if result.returncode or not re.fullmatch(rb'[0-9a-f]{88} [0-9a-f]{88} [0-9a-f]{64}\n', result.stdout):
        raise RuntimeError('Live anchor publication failed')
    return result.stdout[:-1]


def challenge_live(java: Path, classes: str, directory: Path, anchor: bytes, child: subprocess.Popen[bytes],
                   stage: int, seen: set[bytes], limit: float) -> None:
    frame = read_exact(child, 49, limit)
    if frame[0] != stage or frame[17:] in seen:
        raise RuntimeError('Unexpected witness stage or reused challenge')
    seen.add(frame[17:])
    publisher, witness, _ = anchor.decode('ascii').split()
    answer = subprocess.run([str(java), '-cp', classes, 'ru.safeai.attestation.LabPersistentWitness',
                             'read', str(directory / 'witness-state'), str(uuid.UUID(bytes=frame[1:17])),
                             publisher, witness, str(directory / 'witness.pk8')],
                            env={}, input=frame[1:], capture_output=True, timeout=5)
    if answer.returncode or not 1 <= len(answer.stdout) <= 512:
        raise RuntimeError('Persistent witness refused challenge')
    send_frame(child, len(answer.stdout).to_bytes(2, 'big') + answer.stdout)


def start_full_kms(stack: ExitStack, secret_values: list[str]) -> tuple[int, str, str, str, str]:
    # Same reviewed image, separate key and policy; root remains in this launcher.
    docker('pull', BAO_IMAGE, timeout=300)
    name = 'safeai-full-revalidation-' + uuid.uuid4().hex
    network = name + '-net'
    root = secrets.token_urlsafe(48)
    secret_values.append(root)
    docker('network', 'create', network)
    stack.callback(partial(docker, 'network', 'rm', network))
    stack.callback(partial(docker, 'rm', '-f', name, required=False))
    docker('run', '--rm', '-d', '--name', name, '--network', network, '--pull', 'never',
           '--publish', '127.0.0.1::8200', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
           '--log-driver', 'none', '-e', 'BAO_DEV_ROOT_TOKEN_ID', '-e', 'SKIP_SETCAP=true',
           BAO_IMAGE, 'server', '-dev', '-dev-no-store-token', '-dev-listen-address=0.0.0.0:8200',
           env=dict(os.environ, BAO_DEV_ROOT_TOKEN_ID=root))
    address = docker('port', name, '8200/tcp').stdout.strip()
    if not re.fullmatch(r'127\.0\.0\.1:[1-9][0-9]{0,4}', address):
        raise RuntimeError('Unexpected disposable KMS port')
    port = int(address.split(':')[1])
    deadline = time.monotonic() + 45
    while True:
        try:
            health = request(port, '/v1/sys/health')
            if health['initialized'] is True and health['sealed'] is False and health['version'] == '2.7.3':
                break
        except (OSError, RuntimeError):
            pass
        if time.monotonic() >= deadline:
            raise RuntimeError('Disposable KMS not ready')
        time.sleep(0.25)
    request(port, '/v1/sys/mounts/transit', root, {'type': 'transit'}, expected=204)
    pin = create_key(port, root, FULL_KEY)
    request(port, '/v1/sys/policies/acl/' + FULL_POLICY, root,
            {'policy': POLICY_TEXT.replace(BOUNDARY_KEY, FULL_KEY)}, expected=204)
    internal = name + '-sign'
    docker('network', 'create', '--internal', internal)
    stack.callback(partial(docker, 'network', 'rm', internal, required=False))
    docker('network', 'connect', '--alias', 'lab-transit', internal, name)
    stack.callback(partial(docker, 'network', 'disconnect', internal, name, required=False))
    return port, root, pin, internal, name

# PostgreSQL aclexplode rejects zero-dimensional empty ACL arrays (22023).
# NULL means no entries here; nonempty ACLs, including grant options, are unchanged.
ACL_EXPLODE = 'aclexplode(CASE WHEN cardinality(acl) > 0 THEN acl ELSE NULL::aclitem[] END)'


def ident(n: int) -> str:
    return str(uuid.UUID(int=n))


def stop_signer(process: subprocess.Popen[str]) -> None:
    if process.poll() is None:
        process.kill()
    process.communicate(timeout=10)


def start_signers(java: Path, classes: str, directory: Path, env: dict[str, str],
                  stack: ExitStack) -> list[tuple[str, subprocess.Popen[str]]]:
    roles = ('IDENTITY', 'MANIFEST', 'INDEPENDENT_DECISION')
    processes = []
    for role in roles:
        process = subprocess.Popen([str(java), '-cp', classes, 'ru.safeai.attestation.LabEvidenceSignerFixture',
                                    str(directory), role], env=env, stdin=subprocess.DEVNULL,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        stack.callback(stop_signer, process)
        processes.append(process)
    deadline = time.monotonic() + 15
    while not all((directory / ('evidence-' + role) / 'public.hex').is_file() for role in roles):
        if any(process.poll() is not None for process in processes) or time.monotonic() >= deadline:
            raise RuntimeError('Isolated lab signer startup failed')
        time.sleep(0.02)
    return list(zip(roles, processes, strict=True))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('fixture', type=Path)
    parser.add_argument('driver', type=Path)
    parser.add_argument('java_home', type=Path)
    args = parser.parse_args()
    fixture = args.fixture.resolve(strict=True)
    driver = args.driver.resolve(strict=True)
    if driver.name != 'postgresql-42.7.15.jar':
        raise RuntimeError('Reviewed JDBC driver required')
    if not fixture.parent.name.startswith('safeai-v111-e2e-') or fixture.name != 'fixture.properties':
        raise RuntimeError('Expected disposable Backend test fixture')
    properties = dict(line.split('=', 1) for line in fixture.read_text(encoding='ascii').splitlines()
                      if line and not line.startswith('#'))
    org, owner, approver = (str(uuid.UUID(properties[key])) for key in ('org', 'owner', 'approver'))
    backend = properties['backendUrl'].replace('\\:', ':')
    if not re.fullmatch(r'jdbc:postgresql://127\.0\.0\.1:[1-9][0-9]{0,4}/safeai_v106_disposable', backend):
        raise RuntimeError('Expected explicit loopback Backend disposable database')
    source_credentials = {key: os.environ[key] for key in ('SAFEAI_V111_AUTHORITY_PASSWORD', 'SAFEAI_V111_INVENTORY_PASSWORD')}
    if len(set(source_credentials.values())) != 2 or any(not re.fullmatch(r'[0-9a-f-]{36}', v) for v in source_credentials.values()):
        raise RuntimeError('Distinct disposable Backend credentials required')
    container = 'safeai-idbind-it-' + uuid.uuid4().hex[:12]
    migrator_password, admin_password = (secrets.token_urlsafe(32) for _ in range(2))
    passwords = {role: secrets.token_urlsafe(32) for role in ('safeai_idbind_reader', 'safeai_intent_lab', 'safeai_stepup_lab', 'safeai_receipt_reader')}
    journal_passwords = {role: secrets.token_urlsafe(32) for role in JOURNAL_ROLES}
    secret_values = [*source_credentials.values(), *passwords.values(), *journal_passwords.values(),
                     migrator_password, admin_password]

    def raw(sql_role: str, sql: str, transaction: bool = False, *, database: str = DB,
            denial: str | None = None) -> str:
        cmd = ['docker', 'exec', '-i', container, 'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-U', sql_role, '-d', database, '-v', 'VERBOSITY=verbose']
        if transaction:
            cmd.append('-1')
        sql_result = subprocess.run(cmd+['-f', '-'], input=sql, text=True, capture_output=True, timeout=30)
        if denial is not None:
            if sql_result.returncode == 0 or denial not in sql_result.stderr:
                raise RuntimeError('Expected disposable SQL denial: '+denial)
            return ''
        if sql_result.returncode:
            raise RuntimeError('Disposable SQL failed: '+sql_result.stderr)
        return sql_result.stdout.strip()

    # All backup/restore commands address only the generated lab container.
    # Full archives retain object owners and ACL; database grants are recreated
    # explicitly since pg_dump without --create does not preserve database ACLs.
    checkpoint_tables = (
        'attestation_history.flyway_schema_history', 'identity_binding.registry_state',
        'identity_binding.audit_refs', 'identity_binding.proposals', 'identity_binding.bindings',
        'identity_binding.revocations', 'step_up_lab.challenges', 'step_up_lab.events',
        'step_up_lab.consumptions', 'persistent_intent_lab.intents', 'persistent_intent_lab.receipts',
        'permit_issuance_lab.reservations', 'permit_issuance_lab.used_refs',
        'permit_issuance_lab.signing_starts', 'permit_issuance_lab.signing_outcomes',
    )

    def fingerprint(database: str = DB, *, journal_only: bool = False) -> str:
        tables = checkpoint_tables[-4:] if journal_only else checkpoint_tables
        parts = ','.join("(SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text), '[]'::jsonb) FROM "
                         + table + ' t)' for table in tables)
        checkpoint_digest = raw('postgres', "SET TIME ZONE 'UTC'; SELECT encode(sha256(convert_to(jsonb_build_array("
                     + parts + ")::text,'UTF8')),'hex');", database=database)
        if not re.fullmatch(r'[0-9a-f]{64}', checkpoint_digest):
            raise RuntimeError('Invalid lab checkpoint digest')
        return checkpoint_digest

    # Compare effective object ACL entries, owners, definitions and enabled
    # trigger modes. Keep the query identical for normal and rollback probes.
    acl_fingerprint_sql = f"""SET search_path=pg_catalog;
            WITH objects AS (
                SELECT 'schema' AS kind,n.nspname AS name,pg_get_userbyid(n.nspowner) AS owner,
                    ''::text AS definition,coalesce(n.nspacl,acldefault('n',n.nspowner)) AS acl
                FROM pg_namespace n WHERE n.nspname IN ('public','identity_binding','step_up_lab',
                    'permit_issuance_lab','persistent_intent_lab','attestation_history')
                UNION ALL
                SELECT 'table',n.nspname||'.'||c.relname,pg_get_userbyid(c.relowner),'',
                    coalesce(c.relacl,acldefault('r',c.relowner))
                FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                WHERE n.nspname IN ('identity_binding','step_up_lab','permit_issuance_lab','persistent_intent_lab','attestation_history')
                    AND c.relkind IN ('r','p','v','m','f')
                UNION ALL
                SELECT 'function',n.nspname||'.'||p.proname||'('||pg_get_function_identity_arguments(p.oid)||')',
                    pg_get_userbyid(p.proowner),pg_get_functiondef(p.oid),coalesce(p.proacl,acldefault('f',p.proowner))
                FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
                WHERE n.nspname IN ('identity_binding','step_up_lab','permit_issuance_lab','persistent_intent_lab') AND p.prokind='f'
                UNION ALL
                SELECT 'trigger',n.nspname||'.'||c.relname||':'||t.tgname,pg_get_userbyid(c.relowner),
                    pg_get_triggerdef(t.oid,false)||'|'||t.tgenabled::text,NULL::aclitem[]
                FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid JOIN pg_namespace n ON n.oid=c.relnamespace
                WHERE n.nspname IN ('identity_binding','step_up_lab','permit_issuance_lab','persistent_intent_lab') AND NOT t.tgisinternal
            ), canonical AS (
                SELECT kind,name,owner,definition,coalesce((SELECT jsonb_agg(jsonb_build_array(
                    CASE WHEN x.grantee=0 THEN 'PUBLIC' ELSE pg_get_userbyid(x.grantee) END,
                    pg_get_userbyid(x.grantor),x.privilege_type,x.is_grantable)
                    ORDER BY x.grantee,x.grantor,x.privilege_type,x.is_grantable) FROM {ACL_EXPLODE} x),'[]'::jsonb) AS grants
                FROM objects
            ) SELECT encode(sha256(convert_to(jsonb_agg(to_jsonb(c) ORDER BY kind,name)::text,'UTF8')),'hex') FROM canonical c;
            """

    def acl_fingerprint(database: str = DB) -> str:
        object_acl_digest = raw('postgres', acl_fingerprint_sql, database=database)
        if not re.fullmatch(r'[0-9a-f]{64}', object_acl_digest):
            raise RuntimeError('Invalid restored object ACL checkpoint')
        return object_acl_digest

    def verify_acl_normalization(expected: str) -> None:
        # Real PostgreSQL regression: cover the original empty array failure,
        # NULL, and a nonempty ACL with an actual grant option. Never turn a
        # nonempty ACL into an empty one or ignore a failed SQL statement.
        acl_cases = raw('postgres', f"""SET search_path=pg_catalog;
            WITH samples(label,acl) AS (VALUES
                ('empty', ARRAY[]::aclitem[]),
                ('null', NULL::aclitem[]),
                ('populated', ARRAY[makeaclitem('safeai_idbind_reader'::regrole,
                    'safeai_idbind_owner'::regrole,'USAGE',true)])
            ) SELECT label,count(x.grantee),coalesce(bool_and(
                x.grantee='safeai_idbind_reader'::regrole
                AND x.grantor='safeai_idbind_owner'::regrole
                AND x.privilege_type='USAGE' AND x.is_grantable),true)
            FROM samples LEFT JOIN LATERAL {ACL_EXPLODE} x ON true
            GROUP BY label ORDER BY label;""")
        if acl_cases != 'empty|0|t\nnull|0|t\npopulated|1|t':
            raise RuntimeError('ACL normalization lost or introduced entries')
        # Prove the same full fingerprint still detects real ACL drift.
        # The grant exists only inside this disposable observer transaction;
        # other connections cannot see it, and ROLLBACK restores the baseline.
        probe = "SELECT NOT has_schema_privilege('safeai_idbind_reader','persistent_intent_lab','USAGE');"
        if raw('postgres', probe) != 't':
            raise RuntimeError('Expected isolated ACL mutation fixture')
        grant_probe = "BEGIN; GRANT USAGE ON SCHEMA persistent_intent_lab TO safeai_idbind_reader WITH GRANT OPTION;"
        changed = raw('postgres', '\n'.join((grant_probe, acl_fingerprint_sql, "ROLLBACK;")))
        if not re.fullmatch(r'[0-9a-f]{64}', changed) or changed == expected:
            raise RuntimeError('Object ACL fingerprint failed to detect grant mutation')
        if raw('postgres', probe) != 't' or acl_fingerprint() != expected:
            raise RuntimeError('Object ACL mutation rollback mismatch')
        print('V111 RESTORE ACL NORMALIZATION PASS: null and empty ACL; explicit grant option; rollback mutation',flush=True)

    def docker_exec(*command_args: str, expected_failure: bool = False) -> str:
        archive_result = subprocess.run(['docker', 'exec', container, *command_args], capture_output=True, text=True, timeout=90)
        if expected_failure:
            if archive_result.returncode == 0 or archive_result.returncode == 124 or not re.search(r'pg_restore:', archive_result.stderr):
                raise RuntimeError('Expected archive restore rejection')
        elif archive_result.returncode:
            raise RuntimeError('Disposable archive command failed: '+archive_result.stderr)
        return archive_result.stdout

    def verify_journal_totals(database: str = DB, populated: bool = True) -> None:
        journal_counts = raw('postgres', """SELECT
            (SELECT count(*) FROM permit_issuance_lab.reservations),
            (SELECT count(*) FROM permit_issuance_lab.used_refs),
            (SELECT count(*) FROM permit_issuance_lab.signing_starts),
            (SELECT count(*) FROM permit_issuance_lab.signing_outcomes WHERE outcome='VERIFIED'),
            (SELECT count(*) FROM permit_issuance_lab.signing_outcomes WHERE outcome='UNKNOWN'),
            (SELECT count(*) FROM permit_issuance_lab.signing_outcomes WHERE outcome='DENIED');""", database=database)
        if journal_counts != ('3|33|3|1|1|1' if populated else '0|0|0|0|0|0'):
            raise RuntimeError('Unexpected full diagnostic journal totals')

    def reconcile_full(case_index: int, case_mode: str, expected_outcome: str,
                       expected_reason: str, case_output: str) -> None:
        # The child can report digests only. Check independently committed data,
        # exact receipt/event correlation and all eleven reference IDs.
        match = re.fullmatch(r'FULL LIVE RESULT: ' + case_mode + r'\|([0-9a-f]{64})\|([0-9a-f]{64})'
                             r'\|([0-9a-f-]{36})\|([0-9a-f]{64})\|([0-9a-f]{64}|-)'
                             r'\|([0-9a-f]{64})\|' + expected_outcome, case_output)
        if not match:
            raise RuntimeError('Missing exact lab journal result: ' + case_mode)
        intent, reservation, nonce, request_digest, signature, ref_digest = match.groups()
        nonce = str(uuid.UUID(nonce))
        if reservation != hashlib.sha256(
                ('SAFEAI_LAB_FULL_LIVE_RESERVATION_V1:' + request_digest).encode('ascii')).hexdigest():
            raise RuntimeError('Reservation digest does not bind exact KMS request')
        if (signature != '-') != (expected_outcome == 'VERIFIED'):
            raise RuntimeError('Unexpected diagnostic signature digest')
        reference_base = 50000 + 100 * case_index
        operation_id, permit_id, owner_event, approver_event, identity_ref, decision_ref, manifest_ref = (
            ident(reference_base+n) for n in range(7))
        signature_predicate = (f"o.signature_digest='{signature}'" if signature != '-'
                               else 'o.signature_digest IS NULL')
        recorder = ('safeai_permit_outcome_verifier' if expected_outcome == 'VERIFIED' else 'safeai_permit_outcome_writer')
        row = raw('postgres', f"""BEGIN READ ONLY;
            SELECT count(*) FROM persistent_intent_lab.receipts pr
            JOIN persistent_intent_lab.intents i USING(operation_id)
            JOIN step_up_lab.consumptions c USING(operation_id)
            JOIN permit_issuance_lab.reservations r ON r.permit_id=i.permit_id
            JOIN permit_issuance_lab.signing_starts s ON s.permit_id=r.permit_id
            JOIN permit_issuance_lab.signing_outcomes o ON o.permit_id=r.permit_id
            WHERE i.operation_id='{operation_id}' AND r.permit_id='{permit_id}' AND i.digest='{intent}'
                AND pr.owner_event='{owner_event}' AND pr.approver_event='{approver_event}'
                AND pr.owner_event=c.owner_event AND pr.approver_event=c.approver_event
                AND pr.consumed_at=c.consumed_at AND pr.consumed_at<=r.reserved_at
                AND r.deadline<=pr.consumed_at+interval '15 seconds'
                AND r.digest='{reservation}' AND s.reservation_digest=r.digest
                AND s.request_nonce='{nonce}' AND s.request_digest='{request_digest}'
                AND o.request_digest=s.request_digest AND o.outcome='{expected_outcome}'
                AND o.reason='{expected_reason}' AND o.recorded_by='{recorder}' AND {signature_predicate}
                AND r.reserved_at<=s.started_at AND s.started_at<r.deadline
                AND s.started_at<=o.observed_at AND (o.outcome<>'VERIFIED' OR o.observed_at<r.deadline);
            SELECT count(*),count(*) FILTER(WHERE ref IN ('{operation_id}','{permit_id}','{owner_event}',
                '{approver_event}','{identity_ref}','{decision_ref}','{manifest_ref}','{nonce}')),
                encode(sha256(convert_to(string_agg(ref::text,chr(10) ORDER BY ref::text COLLATE "C"),'UTF8')),'hex')
            FROM permit_issuance_lab.used_refs WHERE permit_id='{permit_id}';
            COMMIT;""")
        if row != '1\n11|8|' + ref_digest:
            raise RuntimeError('Committed full diagnostic journal mismatch: ' + case_mode)

    def dump(generation: str) -> None:
        if generation not in ('old', 'latest'):
            raise ValueError('Unexpected fixture generation')
        docker_exec('sh', '-c', 'umask 077; exec "$@"', 'dump', 'pg_dump', '--no-password',
                    '--format=custom', '--lock-wait-timeout=5s', '-U', 'postgres', '-d', DB,
                    '-f', '/tmp/safeai-attestation-'+generation+'.dump')

    def restore(generation: str, expected: str | None, expected_object_acl: str | None = None,
                *, corrupt: bool = False) -> str | None:
        if generation not in ('old', 'latest', 'bad') or corrupt != (generation == 'bad'):
            raise ValueError('Unexpected restore generation')
        target = 'safeai_attestation_restore_'+generation
        raw('postgres', f'CREATE DATABASE {target} TEMPLATE template0;')
        try:
            raw('postgres', f'REVOKE ALL ON DATABASE {target} FROM PUBLIC;')
            docker_exec('pg_restore', '--no-password', '--exit-on-error', '--single-transaction',
                        '-U', 'postgres', '-d', target, '/tmp/safeai-attestation-'+generation+'.dump',
                        expected_failure=corrupt)
            if corrupt:
                if raw('postgres', "SELECT to_regclass('attestation_history.flyway_schema_history') IS NULL;", database=target) != 't':
                    raise RuntimeError('Failed archive left a migrated database')
                return None
            raw('postgres', f'GRANT CONNECT ON DATABASE {target} TO safeai_idbind_reader,safeai_intent_lab,safeai_stepup_lab,safeai_receipt_reader,safeai_mfa_event_reader;')
            if fingerprint(target) != expected:
                raise RuntimeError('Restored Attestation checkpoint mismatch: '+generation)
            if acl_fingerprint(target) != expected_object_acl:
                raise RuntimeError('Restored Attestation object ACL or definition drift: '+generation)
            raw('postgres', f'GRANT CONNECT ON DATABASE {target} TO {MIGRATOR};')
            raw('postgres', f"ALTER ROLE {MIGRATOR} LOGIN PASSWORD '{migrator_password}';")
            try:
                flyway(container, migrator_password, 'validate', restore_database=target)
            finally:
                raw('postgres', f'ALTER ROLE {MIGRATOR} NOLOGIN PASSWORD NULL;')
            require_reviewed_history(raw('postgres', HISTORY_SQL, database=target))
            # Exact same intent and step-up event IDs, but only the latest has a receipt.
            restored_operation_id, restored_permit_id, restored_owner_event, restored_approver_event = (ident(50000+n) for n in range(4))
            state = raw('postgres', f"""SELECT
                (SELECT count(*) FROM persistent_intent_lab.intents WHERE operation_id='{restored_operation_id}' AND permit_id='{restored_permit_id}'),
                (SELECT count(*) FROM step_up_lab.events WHERE id IN ('{restored_owner_event}','{restored_approver_event}')),
                (SELECT count(*) FROM step_up_lab.consumptions WHERE operation_id='{restored_operation_id}'),
                (SELECT count(*) FROM persistent_intent_lab.receipts r JOIN step_up_lab.consumptions c USING(operation_id)
                 WHERE r.operation_id='{restored_operation_id}' AND r.owner_event='{restored_owner_event}' AND r.approver_event='{restored_approver_event}'
                 AND r.owner_event=c.owner_event AND r.approver_event=c.approver_event AND r.consumed_at=c.consumed_at);""", database=target)
            if state != ('1|2|0|0' if generation == 'old' else '1|2|1|1'):
                raise RuntimeError('Restored consumption evidence mismatch: '+generation)
            for restored_role in passwords:
                if raw('postgres', f"SELECT NOT has_database_privilege('{restored_role}',current_database(),'CREATE,TEMP') AND has_database_privilege('{restored_role}',current_database(),'CONNECT');", database=target) != 't':
                    raise RuntimeError('Restored database role isolation failed')
                raw(restored_role, 'SELECT * FROM persistent_intent_lab.receipts;', database=target, denial='42501')
                raw(restored_role, 'UPDATE persistent_intent_lab.receipts SET consumed_at=consumed_at;', database=target, denial='42501')
                raw(restored_role, 'CREATE TEMP TABLE forbidden(id int);', database=target, denial='42501')
                raw(restored_role, 'SET ROLE safeai_idbind_owner;', database=target, denial='42501')
            raw('safeai_intent_lab', 'SELECT * FROM persistent_intent_lab.consume(NULL,NULL,NULL,NULL,NULL);', database=target, denial='42501')
            verify_journal_totals(target, generation == 'latest')
            return fingerprint(target)
        finally:
            raw('postgres', f'DROP DATABASE {target} WITH (FORCE);')

    require_local_docker()
    try:
        subprocess.run(['docker','pull',IMAGE], check=True, capture_output=True, timeout=120)
        image = subprocess.check_output(['docker','image','inspect','--format','{{.Id}}',IMAGE], text=True, timeout=10).strip()
        if not re.fullmatch(r'sha256:[0-9a-f]{64}',image):
            raise RuntimeError('Expected reviewed local image ID')
        subprocess.run(['docker','run','--rm','-d','--pull','never','--name',container,
                        '-p','127.0.0.1::5432','-e','POSTGRES_DB='+DB,'-e','POSTGRES_PASSWORD',
                        '-e','POSTGRES_HOST_AUTH_METHOD=scram-sha-256',image],
                       env=dict(os.environ, POSTGRES_PASSWORD=admin_password), check=True, capture_output=True, timeout=45)
        for _ in range(90):
            readiness_result = subprocess.run(['docker','exec',container,'sh','-c',
                'test "$(cat /proc/1/comm)" = postgres && pg_isready -q -h 127.0.0.1 -U postgres -d safeai_attestation_lab'],
                capture_output=True, timeout=5)
            if not readiness_result.returncode:
                break
            time.sleep(1)
        else:
            raise RuntimeError('Disposable Attestation database not ready')
        if not 160000 <= int(raw('postgres','SHOW server_version_num;')) < 170000:
            raise RuntimeError('Expected PostgreSQL 16')
        raw('postgres', BOOTSTRAP.read_text(encoding='utf-8'), True)
        raw('postgres', f"ALTER ROLE {MIGRATOR} LOGIN PASSWORD '{migrator_password}';")
        try:
            flyway(container,migrator_password,'migrate')
            flyway(container,migrator_password,'validate')
            require_reviewed_history(raw('postgres', HISTORY_SQL))
        finally:
            raw('postgres',f'ALTER ROLE {MIGRATOR} NOLOGIN PASSWORD NULL;')
        raw('postgres','ALTER ROLE safeai_idbind_proposer LOGIN; ALTER ROLE safeai_idbind_approver LOGIN;')
        for i, subject, user, propose_ref, approve_ref, epoch in ((410,411,owner,412,413,1),(420,421,approver,422,423,2)):
            proposed=raw('safeai_idbind_proposer',f"SELECT identity_binding.propose('{ident(i)}','{ISSUER}','{ident(subject)}','{org}','{user}','{ident(propose_ref)}');")
            approved=raw('safeai_idbind_approver',f"SELECT identity_binding.approve('{ident(i)}','{ident(approve_ref)}');")
            if proposed!=str(epoch-1) or approved!=str(epoch):
                raise RuntimeError('Unexpected identity registry epoch')
        raw('postgres','ALTER ROLE safeai_idbind_proposer NOLOGIN; ALTER ROLE safeai_idbind_approver NOLOGIN;')
        for role,password in passwords.items():
            raw('postgres',f"ALTER ROLE {role} LOGIN PASSWORD '{password}';")
        env = {key: os.environ[key] for key in ('PATH','HOME','JAVA_HOME','LANG','LC_ALL','TMPDIR','SYSTEMROOT') if key in os.environ}
        env.update(source_credentials, SAFEAI_V111_ATTESTATION_URL=f'jdbc:postgresql://127.0.0.1:{loopback_port(container)}/{DB}',
                   SAFEAI_V111_READER_PASSWORD=passwords['safeai_idbind_reader'],SAFEAI_V111_AUTHOR_PASSWORD=passwords['safeai_intent_lab'],
                   SAFEAI_V111_VERIFIER_PASSWORD=passwords['safeai_stepup_lab'],
                   SAFEAI_V111_RECEIPT_PASSWORD=passwords['safeai_receipt_reader'])
        repo=HERE.parent
        erasure=repo/'backend/src/main/java/ru/safeai/gateway/erasure'
        # Backend owns fixture cleanup after both restore probes have exited.
        classes = str(fixture.parent / 'witness-classes')
        Path(classes).mkdir(mode=0o700)
        with ExitStack() as signer_stack:
            sources=[erasure/'ChatExecutionPermitVerifier.java',erasure/'ChatExecutionAuthorityReader.java',erasure/'ChatExecutionFrozenManifest.java',erasure/'ChatExecutionTrustStore.java',
                     erasure.parent/'chat/service/ChatErasureLimits.java',*sorted((HERE/'src/main/java/ru/safeai/attestation').glob('*.java')),
                     HERE/'src/test/java/ru/safeai/attestation/LabInventoryV111JdbcIT.java',
                     HERE/'src/test/java/ru/safeai/attestation/LabFullLiveSigningIT.java',
                     HERE/'src/test/java/ru/safeai/attestation/LabIsolatedTransit.java',
                     HERE/'src/test/java/ru/safeai/attestation/LabPersistentWitness.java',
                     HERE/'src/test/java/ru/safeai/attestation/LabWitnessRestoreIT.java',
                     HERE/'src/test/java/ru/safeai/attestation/LabLiveWitnessIT.java',
                     HERE/'src/test/java/ru/safeai/attestation/LabTrustFixture.java',
                     HERE/'src/test/java/ru/safeai/attestation/LabEvidenceSignerFixture.java']
            subprocess.run([str(args.java_home/'bin/javac'),'--release','21','-Xlint:all','-Werror','-d',classes,*map(str,sources)],
                           env=env,check=True,capture_output=True,timeout=90)
            # Regression for the exact JSON request admitted by the scoped
            # Transit policy; local HTTP fixture only, no KMS call or journal write.
            wire = subprocess.run([str(args.java_home/'bin/java'), '-Dsun.net.http.retryPost=false',
                                   '-cp', classes, 'ru.safeai.attestation.LabFullLiveSigningIT'],
                                  env={key: value for key, value in env.items() if not key.startswith('SAFEAI_')},
                                  stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=15)
            if (wire.returncode != 0 or wire.stderr or wire.stdout.splitlines() != [
                    'FULL LIVE TRANSIT WIRE PASS: exact string key_version; HTTP denial; no PERMIT']):
                raise RuntimeError('Full live Transit wire regression failed')
            # Publisher receives no Backend or Attestation credentials. It writes
            # only public test snapshots, pins and the root public configuration.
            publisher_env = {key: value for key, value in env.items() if not key.startswith('SAFEAI_')}
            signers = start_signers(args.java_home/'bin/java', classes, fixture.parent, publisher_env, signer_stack)
            subprocess.run([str(args.java_home/'bin/java'), '-cp', classes,
                            'ru.safeai.attestation.LabTrustFixture', str(fixture.parent), '--external-lab-signers'],
                           env=publisher_env, check=True, capture_output=True, timeout=30)
            # The child pauses before its first consumption. Snapshot actual registered
            # intent and both events, not an empty database or fabricated ledger.
            old_checkpoint = None
            admission_checkpoint = None
            admission_checked = False
            with subprocess.Popen([str(args.java_home/'bin/java'),'-cp',os.pathsep.join((classes,str(driver))),
                                   'ru.safeai.attestation.LabInventoryV111JdbcIT',str(fixture),'normal'],
                                  env=env,stdin=subprocess.DEVNULL,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True) as child:
                deadline = time.monotonic()+120
                try:
                    while True:
                        if old_checkpoint is None and (fixture.parent/'backup-ready').is_file():
                            old_checkpoint = fingerprint()
                            dump('old')
                            if fingerprint() != old_checkpoint:
                                raise RuntimeError('Attestation changed during pre-consumption backup')
                            (fixture.parent/'backup-done').touch(exist_ok=False)
                        if admission_checkpoint is None and (fixture.parent/'admission-before').is_file():
                            if old_checkpoint is None:
                                raise RuntimeError('Missing pre-consumption checkpoint')
                            admission_checkpoint = fingerprint()
                            if raw('postgres', 'SELECT count(*) FROM persistent_intent_lab.receipts;') != '1':
                                raise RuntimeError('Admission did not start after the first commit')
                            (fixture.parent/'admission-start').touch(exist_ok=False)
                        if not admission_checked and (fixture.parent/'admission-after').is_file():
                            if admission_checkpoint is None or fingerprint() != admission_checkpoint:
                                raise RuntimeError('Independent admission or semantic evidence changed Attestation ledgers')
                            admission_checked = True
                            (fixture.parent/'admission-checked').touch(exist_ok=False)
                        remaining = deadline-time.monotonic()
                        if remaining <= 0:
                            raise RuntimeError('Two-database Java acceptance timed out')
                        try:
                            stdout, stderr = child.communicate(timeout=remaining if admission_checked else min(0.2, remaining))
                            break
                        except subprocess.TimeoutExpired:
                            continue
                finally:
                    if child.poll() is None:
                        child.kill()
                        child.communicate(timeout=10)
                if child.returncode:
                    raise RuntimeError('Two-database Java acceptance failed: '+stderr)
            if old_checkpoint is None:
                raise RuntimeError('Pre-consumption backup handshake missing')
            lines=stdout.strip().splitlines()
            admission_marker = ('V111 TWO DB ADMISSION PASS: committed V6 receipt; V110 authority; V111 manifest; '
                                'wrong credentials denied; unchanged ledgers; no PERMIT')
            if not admission_checked or lines.count(admission_marker) != 1:
                raise RuntimeError('Missing independent admission reconciliation')
            lines.remove(admission_marker)
            print(admission_marker, flush=True)
            crypto_marker = 'V111 TWO DB CRYPTO EVIDENCE PASS: 3 isolated signer JVMs; strict receipt binding; tamper denied; no PERMIT'
            if lines.count(crypto_marker) != 1:
                raise RuntimeError('Missing or duplicated cryptographic evidence result')
            lines.remove(crypto_marker)
            semantic_marker = ('V111 TWO DB SEMANTIC EVIDENCE PASS: exact signed commitments; independent V6 V110 V111 '
                               'and pinned trust; tamper and wrong credential denied; unchanged ledgers; no PERMIT')
            if lines.count(semantic_marker) != 1:
                raise RuntimeError('Missing or duplicated semantic evidence result')
            lines.remove(semantic_marker)
            revalidation_marker = ('V111 TWO DB REVALIDATION PASS: four fresh checkpoints; lab diagnostic signature; '
                                   'unchanged ledgers; no PERMIT')
            if lines.count(revalidation_marker) != 1:
                raise RuntimeError('Missing or duplicated signing revalidation result')
            lines.remove(revalidation_marker)
            for role, process in signers:
                output, error = process.communicate(timeout=5)
                if process.returncode != 0 or output or error:
                    raise RuntimeError('Isolated signer failed: '+role)
                channel = fixture.parent / ('evidence-' + role)
                if {p.name for p in channel.iterdir()} != {'public.hex', 'request.bin', 'signature.hex'}:
                    raise RuntimeError('Unexpected isolated signer files: '+role)
            if (fixture.parent/'evidence-PERMIT').exists():
                raise RuntimeError('PERMIT signer must not exist')
            print(crypto_marker, flush=True)
            print(semantic_marker, flush=True)
            print(revalidation_marker, flush=True)
            def run_phase(phase: str, expected_exit: int = 0) -> str:
                phase_result = subprocess.run([str(args.java_home/'bin/java'),'-cp',os.pathsep.join((classes,str(driver))),
                    'ru.safeai.attestation.LabInventoryV111JdbcIT',str(fixture),phase], env=env,
                    stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=45)
                if phase_result.returncode != expected_exit:
                    raise RuntimeError('Unexpected exit in '+phase+': '+phase_result.stderr)
                return phase_result.stdout.strip()

            crashed = run_phase('crash', 73)
            crash = re.fullmatch(r'V111 CRASH AFTER COMMIT: ([0-9a-f]{64})', crashed)
            if not crash:
                raise RuntimeError('Missing exact crash boundary')
            op, permit, oe, ae = (ident(50800+n) for n in range(4))
            # Independently prove the receipt is durable before launching the new JVM.
            durable = raw('postgres', f"""SELECT count(*) FROM persistent_intent_lab.receipts r
                JOIN persistent_intent_lab.intents i USING(operation_id)
                JOIN step_up_lab.consumptions c USING(operation_id)
                WHERE r.operation_id='{op}' AND i.permit_id='{permit}' AND i.digest='{crash[1]}'
                    AND r.owner_event='{oe}' AND r.approver_event='{ae}'
                    AND r.owner_event=c.owner_event AND r.approver_event=c.approver_event
                    AND r.consumed_at=c.consumed_at;""")
            if durable != '1':
                raise RuntimeError('Crash did not leave a committed receipt')
            before_recovery = fingerprint()
            recovered = run_phase('recover')
            if recovered != 'V111 TWO DB CASE PASS: crash-recovery '+crash[1] or fingerprint() != before_recovery:
                raise RuntimeError('Restart changed ledger or did not deny exact replay')
            print('V111 TWO DB CRASH RECOVERY PASS: JVM halt 73 after commit; separate restart; SQLSTATE 23505; exact ledger unchanged',flush=True)
            lines.append(recovered)
            # Preserve the old no-write gate, then run three fresh consumed
            # candidates through real KMS and the durable journal before hold.
            verify_journal_totals(populated=False)
            with ExitStack() as full_stack:
                signer_classes = fixture.parent / 'isolated-classes'
                stage_signer(Path(classes), signer_classes)
                runtime = re.findall(r'^FROM (eclipse-temurin:21[^ ]*-jre-noble@sha256:[0-9a-f]{64}) AS runtime$',
                                     (HERE / 'Dockerfile').read_text(encoding='utf-8'), re.M)
                if len(runtime) != 1:
                    raise RuntimeError('Expected one pinned Attestation JRE')
                docker('pull', runtime[0], timeout=300)
                image_id = docker('image', 'inspect', '--format', '{{.Id}}', runtime[0]).stdout.strip()
                if not re.fullmatch(r'sha256:[a-f0-9]{64}', image_id):
                    raise RuntimeError('Missing local runtime image ID')
                bao_port, root, public_pin, network, kms_name = start_full_kms(full_stack, secret_values)
                for role, password in journal_passwords.items():
                    raw('postgres', f"ALTER ROLE {role} LOGIN PASSWORD '{password}';")
                full_env = dict(env, SAFEAI_FULL_KMS_PIN=public_pin,
                                **{variable: journal_passwords[role] for role, variable in JOURNAL_ROLES.items()})
                seen_challenges: set[bytes] = set()
                java = args.java_home / 'bin/java'
                for full_index, full_mode, outcome, reason, calls in FULL_CASES:
                    case_dir = fixture.parent / full_mode
                    case_dir.mkdir(mode=0o700)
                    case_fixture = case_dir / fixture.name
                    case_fixture.write_bytes(fixture.read_bytes())
                    with ExitStack() as case_stack:
                        worker = start_worker(case_stack, network, signer_classes, image_id, kms_name) if calls else None
                        case_signers = start_signers(args.java_home/'bin/java', classes, case_dir, publisher_env, case_stack)
                        subprocess.run([str(args.java_home/'bin/java'), '-cp', classes,
                                        'ru.safeai.attestation.LabTrustFixture', str(case_dir), '--external-lab-signers'],
                                       env=publisher_env, check=True, capture_output=True, timeout=30)
                        token = scoped_token(bao_port, root, 1, FULL_POLICY)
                        secret_values.append(token)
                        child = subprocess.Popen([str(args.java_home/'bin/java'), '-cp',
                            os.pathsep.join((classes, str(driver))), 'ru.safeai.attestation.LabInventoryV111JdbcIT',
                            str(case_fixture), full_mode], env=full_env, stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
                        case_stack.callback(stop_child, child)
                        limit = time.monotonic() + 45
                        if read_exact(child, 1, limit) != bytes(1):
                            raise RuntimeError('Expected pre-consumption witness request')
                        operation, permit = (ident(50000 + 100 * full_index + n) for n in range(2))
                        live_intent = raw('postgres', f'''BEGIN READ ONLY;
                            SELECT digest FROM persistent_intent_lab.intents i
                            WHERE i.operation_id='{operation}' AND i.permit_id='{permit}'
                              AND NOT EXISTS (SELECT FROM persistent_intent_lab.receipts pr
                                              WHERE pr.operation_id=i.operation_id);
                            COMMIT;''')
                        scope = signing_scope(properties['liveManifest' + str(full_index)], public_pin)
                        anchor = publish_live(java, classes, case_dir, scope, live_intent)
                        send_frame(child, anchor)
                        for stage in (1, 2):
                            challenge_live(java, classes, case_dir, anchor, child, stage, seen_challenges, limit)
                        if worker is not None:
                            try:
                                size = int.from_bytes(read_exact(child, 4, limit), 'big')
                                payload = read_exact(child, size, limit)
                                digest = hashlib.sha256(payload).hexdigest()
                                reservation_hash = hashlib.sha256(
                                    ('SAFEAI_LAB_FULL_LIVE_RESERVATION_V1:' + digest).encode('ascii')).hexdigest()
                                expected_id = ident(50000 + 100 * full_index + 1)
                                observed = raw('postgres', f"""BEGIN READ ONLY;
                                    SELECT count(*) FROM permit_issuance_lab.signing_starts s
                                    JOIN permit_issuance_lab.reservations r USING(permit_id)
                                    WHERE s.permit_id='{expected_id}' AND s.request_digest='{digest}'
                                      AND s.reservation_digest=r.digest AND r.digest='{reservation_hash}'
                                      AND s.started_at<r.deadline AND clock_timestamp()<r.deadline
                                      AND NOT EXISTS (SELECT FROM permit_issuance_lab.signing_outcomes o
                                                      WHERE o.permit_id=s.permit_id);
                                    COMMIT;""")
                                if observed != '1':
                                    raise RuntimeError('Missing exact active committed start')
                                response, _ = worker.communicate(worker_frame(public_pin, token, payload), timeout=10)
                                if worker.returncode or not re.fullmatch(rb'vault:v1:[A-Za-z0-9+/]{86}==', response):
                                    raise RuntimeError('Isolated lab worker failed')
                                send_frame(child, response)
                                challenge_live(java, classes, case_dir, anchor, child, 3, seen_challenges, limit)
                                if full_mode == 'full-success':
                                    challenge_live(java, classes, case_dir, anchor, child, 4, seen_challenges, limit)
                            except Exception:
                                # Deliver EOF so an already started attempt can record UNKNOWN. Never retry.
                                child.communicate(timeout=10)
                                raise
                        case_stdout, case_stderr = child.communicate(timeout=30)
                        if child.returncode or case_stderr:
                            raise RuntimeError('Full live coordinator failed: ' + full_mode)
                        for purpose, signer in case_signers:
                            signer_out, signer_err = signer.communicate(timeout=5)
                            if signer.returncode or signer_out or signer_err:
                                raise RuntimeError('Full live independent signer failed: ' + purpose)
                            channel = case_dir / ('evidence-' + purpose)
                            if {item.name for item in channel.iterdir()} != {'public.hex', 'request.bin', 'signature.hex'}:
                                raise RuntimeError('Unexpected full live signer files')
                        if (case_dir/'evidence-PERMIT').exists():
                            raise RuntimeError('PERMIT signer must not exist')
                        reconcile_full(full_index, full_mode, outcome, reason, case_stdout.decode('ascii').strip())
                        # Root observation does not consume a scoped use. No KMS call
                        # is attempted to demonstrate the negative pre-sign result.
                        if calls == 0:
                            lookup = request(bao_port, '/v1/auth/token/lookup', root, {'token': token})
                            verify_token_lookup(lookup, 1, FULL_POLICY)
                            request(bao_port, '/v1/auth/token/revoke', root, {'token': token}, expected=204)
                        else:
                            request(bao_port, '/v1/auth/token/lookup', root, {'token': token}, expected=(400,403))
                        print(f'V111 TWO DB FULL LIVE CASE PASS: {full_mode}; {outcome}; {calls} KMS calls; no PERMIT',
                              flush=True)
                if len(seen_challenges) != 9:
                    raise RuntimeError('Incomplete witness trace')
                verify_journal_totals()
                for role in journal_passwords:
                    raw('postgres', f'ALTER ROLE {role} NOLOGIN PASSWORD NULL;')
            print('V111 TWO DB FINAL WITNESS PASS: 3 pre-consumption anchors; 9 fresh challenges; '
                  '4/2/3 checkpoints; no PERMIT', flush=True)
            print('V111 TWO DB SIGNER ISOLATION PASS: 2 disposable workers; 2 committed starts matched; '
                  'no JDBC; no PERMIT', flush=True)
            print('V111 TWO DB FULL LIVE PASS: 3 exact receipts; 3 reservations; 33 refs; 3 starts; '
                  '1 verified; 1 unknown; 1 denied; 2 KMS calls; no PERMIT', flush=True)
            journal_checkpoint = fingerprint(journal_only=True)
            lines.append(run_phase('hold'))
            if fingerprint(journal_only=True) != journal_checkpoint:
                raise RuntimeError('Read-only hold rejection changed the signing journal')
            cases = ((0,'valid',1),(1,'wrong-manifest',0),(2,'login-denied',0),
                     (4,'trust-invalid-signature',0),(5,'trust-stale-snapshot',0),
                     (6,'trust-pre-consumption-rotation',0),(7,'trust-post-consumption-rotation',1),
                     (9,'concurrent-replay',1),(8,'crash-recovery',1),(3,'post-consumption-hold',1))
            if len(lines)!=len(cases):
                raise RuntimeError('Missing two-database case results')
            for line,(index,mode,count) in zip(lines,cases,strict=True):
                m=re.fullmatch(r'V111 TWO DB CASE PASS: '+mode+r' ([0-9a-f]{64})',line)
                if not m:
                    raise RuntimeError('Unexpected case marker: '+mode)
                base=50000+100*index
                op, permit, oe, ae=(ident(base+n) for n in range(4))
                # Privileged test observer only. Denied cases must also have a real
                # registered intent and two events; an absent fixture is not a pass.
                registered=raw('postgres',f"""BEGIN READ ONLY;
                    SELECT (SELECT count(*) FROM persistent_intent_lab.intents WHERE operation_id='{op}'
                        AND permit_id='{permit}' AND digest='{m[1]}'),
                        (SELECT count(*) FROM step_up_lab.events e JOIN step_up_lab.challenges c USING(id)
                        WHERE c.operation_id='{op}' AND c.context_digest='{m[1]}'
                        AND ((e.id='{oe}' AND c.actor='OWNER') OR (e.id='{ae}' AND c.actor='APPROVER')));
                    COMMIT;""")
                if registered != '1|2':
                    raise RuntimeError('Missing registered intent or events: '+mode)
                counts=raw('postgres',f"""BEGIN READ ONLY;
                    SELECT (SELECT count(*) FROM step_up_lab.consumptions WHERE operation_id='{op}'),
                        (SELECT count(*) FROM persistent_intent_lab.receipts WHERE operation_id='{op}'),
                        (SELECT count(*) FROM persistent_intent_lab.receipts r JOIN persistent_intent_lab.intents i USING(operation_id)
                        JOIN step_up_lab.consumptions c USING(operation_id) WHERE r.operation_id='{op}' AND i.permit_id='{permit}'
                        AND i.digest='{m[1]}' AND r.owner_event='{oe}' AND r.approver_event='{ae}'
                        AND r.owner_event=c.owner_event AND r.approver_event=c.approver_event AND r.consumed_at=c.consumed_at);
                    COMMIT;""")
                if counts != '|'.join([str(count)]*3):
                    raise RuntimeError('Receipt reconciliation failed: '+mode)
                print('V111 TWO DB RECONCILIATION PASS: '+mode+' '+counts,flush=True)
        verify_journal_totals()
        latest_checkpoint = fingerprint()
        expected_acl = acl_fingerprint()
        verify_acl_normalization(expected_acl)
        if latest_checkpoint == old_checkpoint:
            raise RuntimeError('Consumption failed to advance fixture checkpoint')
        # Only original source measurements may be published. Never seed from restored data.
        with (fixture.parent / 'witness-source').open('x', encoding='ascii') as source_file:
            source_file.write(f'{old_checkpoint}\n{latest_checkpoint}\n')
        (fixture.parent / 'witness-ready').touch(exist_ok=False)
        witness_deadline = time.monotonic() + 90
        while not (fixture.parent / 'witness-published').is_file():
            if time.monotonic() >= witness_deadline:
                raise RuntimeError('Missing pre-restore witness publication')
            time.sleep(0.05)
        if fingerprint() != latest_checkpoint or acl_fingerprint() != expected_acl:
            raise RuntimeError('Attestation drift during witness publication')
        dump('latest')
        restored_old = restore('old', old_checkpoint, expected_acl)
        restored_latest = restore('latest', latest_checkpoint, expected_acl)
        if restored_old is None or restored_latest is None:
            raise RuntimeError('Missing successful restore checkpoint')
        docker_exec('sh', '-c', 'umask 077; head -c 64 /tmp/safeai-attestation-latest.dump > /tmp/safeai-attestation-bad.dump')
        restore('bad', None, corrupt=True)
        if fingerprint() != latest_checkpoint or acl_fingerprint() != expected_acl:
            raise RuntimeError('Source Attestation changed during restores')
        print('V111 RESTORE ATTESTATION PASS: pre-consumption intent and events; latest receipt and consumption preserved; role isolation; no PERMIT',flush=True)
        print('V111 RESTORE FULL LIVE JOURNAL PASS: old empty; latest exact reservations, refs, starts and outcomes; no PERMIT',flush=True)
        print('V111 RESTORE ATTESTATION CORRUPTION PASS: truncated archive rejected; no restored history',flush=True)
        print('V111 RESTORE ATTESTATION V8 HISTORY PASS: source, old and latest; exact reviewed versions V1-V8',flush=True)
        print('V111 RESTORE ATTESTATION CHECKPOINT: expected='+latest_checkpoint+' old='+restored_old+' latest='+restored_latest,flush=True)
        print('V111 TWO DB ACCEPTANCE PASS: 10 cases; signed Trust with external lab pin; synthetic step-up events; no PERMIT',flush=True)
    except Exception as exc:
        message=str(exc)
        for value in secret_values:
            message=message.replace(value,'[REDACTED]')
        raise SystemExit(message) from None
    finally:
        subprocess.run(['docker','rm','-f',container],capture_output=True,timeout=20)


if __name__=='__main__':
    main()
