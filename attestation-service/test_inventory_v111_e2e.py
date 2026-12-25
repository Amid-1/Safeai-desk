#!/usr/bin/env python3
# SafeAI-Desk/attestation-service/test_inventory_v111_e2e.py
"""Run a disposable second PostgreSQL and separate Java VM against the Backend IT fixture.

Only the fixture's two limited source credentials reach the Attestation JVM.
Trust is root-signed by a separate disposable publisher JVM; step-up JWT events are synthetic.
"""
import argparse
from contextlib import ExitStack
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time
import uuid

from lab_migrations import BOOTSTRAP, DB, HERE, MIGRATOR, HISTORY_SQL, require_reviewed_history, flyway, loopback_port

IMAGE = ('pgvector/pgvector:0.8.7-pg16-trixie@sha256:'
         '9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a')
ISSUER = 'http://localhost:18881/realms/safeai-erasure-lab'
# PostgreSQL aclexplode rejects zero-dimensional empty ACL arrays (22023).
# NULL means no entries here; nonempty ACLs, including grant options, are unchanged.
ACL_EXPLODE = 'aclexplode(CASE WHEN cardinality(acl) > 0 THEN acl ELSE NULL::aclitem[] END)'


def ident(n):
    return str(uuid.UUID(int=n))


def stop_signer(process):
    if process.poll() is None:
        process.kill()
    process.communicate(timeout=10)


def start_signers(java, classes, directory, env, stack):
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


def main():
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
    secret_values = [*source_credentials.values(), *passwords.values(), migrator_password, admin_password]

    def raw(role, sql, transaction=False, *, database=DB, denial=None):
        cmd = ['docker', 'exec', '-i', container, 'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-U', role, '-d', database, '-v', 'VERBOSITY=verbose']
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

    def fingerprint(database=DB):
        parts = ','.join("(SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text), '[]'::jsonb) FROM "
                         + table + ' t)' for table in checkpoint_tables)
        digest = raw('postgres', "SET TIME ZONE 'UTC'; SELECT encode(sha256(convert_to(jsonb_build_array("
                     + parts + ")::text,'UTF8')),'hex');", database=database)
        if not re.fullmatch(r'[0-9a-f]{64}', digest):
            raise RuntimeError('Invalid lab checkpoint digest')
        return digest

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

    def acl_fingerprint(database=DB):
        digest = raw('postgres', acl_fingerprint_sql, database=database)
        if not re.fullmatch(r'[0-9a-f]{64}', digest):
            raise RuntimeError('Invalid restored object ACL checkpoint')
        return digest

    def verify_acl_normalization(expected):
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

    def docker_exec(*command_args, expected_failure=False):
        archive_result = subprocess.run(['docker', 'exec', container, *command_args], capture_output=True, text=True, timeout=90)
        if expected_failure:
            if archive_result.returncode == 0 or archive_result.returncode == 124 or not re.search(r'pg_restore:', archive_result.stderr):
                raise RuntimeError('Expected archive restore rejection')
        elif archive_result.returncode:
            raise RuntimeError('Disposable archive command failed: '+archive_result.stderr)
        return archive_result.stdout

    def dump(generation):
        if generation not in ('old', 'latest'):
            raise ValueError('Unexpected fixture generation')
        docker_exec('sh', '-c', 'umask 077; exec "$@"', 'dump', 'pg_dump', '--no-password',
                    '--format=custom', '--lock-wait-timeout=5s', '-U', 'postgres', '-d', DB,
                    '-f', '/tmp/safeai-attestation-'+generation+'.dump')

    def restore(generation, expected, expected_object_acl=None, *, corrupt=False):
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
            raw('postgres', f'GRANT CONNECT ON DATABASE {target} TO safeai_idbind_reader,safeai_intent_lab,safeai_stepup_lab,safeai_receipt_reader;')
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
            for role in passwords:
                if raw('postgres', f"SELECT NOT has_database_privilege('{role}',current_database(),'CREATE,TEMP') AND has_database_privilege('{role}',current_database(),'CONNECT');", database=target) != 't':
                    raise RuntimeError('Restored database role isolation failed')
                raw(role, 'SELECT * FROM persistent_intent_lab.receipts;', database=target, denial='42501')
                raw(role, 'UPDATE persistent_intent_lab.receipts SET consumed_at=consumed_at;', database=target, denial='42501')
                raw(role, 'CREATE TEMP TABLE forbidden(id int);', database=target, denial='42501')
                raw(role, 'SET ROLE safeai_idbind_owner;', database=target, denial='42501')
            raw('safeai_intent_lab', 'SELECT * FROM persistent_intent_lab.consume(NULL,NULL,NULL,NULL,NULL);', database=target, denial='42501')
            if raw('postgres', "SELECT (SELECT count(*) FROM permit_issuance_lab.reservations),"
                   "(SELECT count(*) FROM permit_issuance_lab.signing_starts),"
                   "(SELECT count(*) FROM permit_issuance_lab.signing_outcomes);", database=target) != '0|0|0':
                raise RuntimeError('Unexpected PERMIT reservation')
            return fingerprint(target)
        finally:
            raw('postgres', f'DROP DATABASE {target} WITH (FORCE);')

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
        with tempfile.TemporaryDirectory(prefix='safeai-v111-classes-') as classes, ExitStack() as signer_stack:
            sources=[erasure/'ChatExecutionPermitVerifier.java',erasure/'ChatExecutionAuthorityReader.java',erasure/'ChatExecutionFrozenManifest.java',erasure/'ChatExecutionTrustStore.java',
                     erasure.parent/'chat/service/ChatErasureLimits.java',*sorted((HERE/'src/main/java/ru/safeai/attestation').glob('*.java')),
                     HERE/'src/test/java/ru/safeai/attestation/LabInventoryV111JdbcIT.java',
                     HERE/'src/test/java/ru/safeai/attestation/LabTrustFixture.java',
                     HERE/'src/test/java/ru/safeai/attestation/LabEvidenceSignerFixture.java']
            subprocess.run([str(args.java_home/'bin/javac'),'--release','21','-Xlint:all','-Werror','-d',classes,*map(str,sources)],
                           env=env,check=True,capture_output=True,timeout=90)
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
            def run_phase(phase, expected_exit=0):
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
            lines.append(run_phase('hold'))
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
        if raw('postgres', "SELECT (SELECT count(*) FROM permit_issuance_lab.reservations),"
               "(SELECT count(*) FROM permit_issuance_lab.used_refs);") != '0|0':
            raise RuntimeError('Diagnostic integration must not reserve any PERMIT identifiers')
        latest_checkpoint = fingerprint()
        expected_acl = acl_fingerprint()
        verify_acl_normalization(expected_acl)
        if latest_checkpoint == old_checkpoint:
            raise RuntimeError('Consumption failed to advance fixture checkpoint')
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
        print('V111 RESTORE ATTESTATION CORRUPTION PASS: truncated archive rejected; no restored history',flush=True)
        print('V111 RESTORE ATTESTATION V7 HISTORY PASS: source, old and latest; exact reviewed versions V1-V7',flush=True)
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
