#!/usr/bin/env python3
"""Run a disposable second PostgreSQL and separate Java VM against the Backend IT fixture.

Only the fixture's two limited source credentials reach the Attestation JVM.
Trust and step-up JWT events are synthetic; database observations and receipts are real.
"""
import argparse
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time
import uuid

from lab_migrations import BOOTSTRAP, DB, HERE, MIGRATOR, flyway, loopback_port

IMAGE = ('pgvector/pgvector:0.8.7-pg16-trixie@sha256:'
         '9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a')
ISSUER = 'http://localhost:18881/realms/safeai-erasure-lab'


def ident(n):
    return str(uuid.UUID(int=n))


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
    passwords = {role: secrets.token_urlsafe(32) for role in ('safeai_idbind_reader', 'safeai_intent_lab', 'safeai_stepup_lab')}
    secret_values = [*source_credentials.values(), *passwords.values(), migrator_password, admin_password]

    def raw(role, sql, transaction=False):
        cmd = ['docker', 'exec', '-i', container, 'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-U', role, '-d', DB]
        if transaction:
            cmd.append('-1')
        result = subprocess.run(cmd+['-f', '-'], input=sql, text=True, capture_output=True, timeout=30)
        if result.returncode:
            raise RuntimeError('Disposable SQL failed: '+result.stderr)
        return result.stdout.strip()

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
            result = subprocess.run(['docker','exec',container,'sh','-c',
                'test "$(cat /proc/1/comm)" = postgres && pg_isready -q -h 127.0.0.1 -U postgres -d safeai_attestation_lab'],
                capture_output=True, timeout=5)
            if not result.returncode:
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
            if raw('postgres', 'SELECT count(*) FROM attestation_history.flyway_schema_history WHERE success AND version IS NOT NULL;') != '4':
                raise RuntimeError('Incomplete Attestation history')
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
                   SAFEAI_V111_VERIFIER_PASSWORD=passwords['safeai_stepup_lab'])
        repo=HERE.parent
        erasure=repo/'backend/src/main/java/ru/safeai/gateway/erasure'
        with tempfile.TemporaryDirectory(prefix='safeai-v111-classes-') as classes:
            sources=[erasure/'ChatExecutionPermitVerifier.java',erasure/'ChatExecutionAuthorityReader.java',erasure/'ChatExecutionFrozenManifest.java',
                     erasure.parent/'chat/service/ChatErasureLimits.java',*sorted((HERE/'src/main/java/ru/safeai/attestation').glob('*.java')),
                     HERE/'src/test/java/ru/safeai/attestation/LabInventoryV111JdbcIT.java']
            subprocess.run([str(args.java_home/'bin/javac'),'--release','21','-Xlint:all','-Werror','-d',classes,*map(str,sources)],
                           env=env,check=True,capture_output=True,timeout=90)
            result=subprocess.run([str(args.java_home/'bin/java'),'-cp',os.pathsep.join((classes,str(driver))),
                                   'ru.safeai.attestation.LabInventoryV111JdbcIT',str(fixture)],
                                  env=env,stdin=subprocess.DEVNULL,capture_output=True,text=True,timeout=90)
            if result.returncode:
                raise RuntimeError('Two-database Java acceptance failed: '+result.stderr)
            lines=result.stdout.strip().splitlines()
            if len(lines)!=4:
                raise RuntimeError('Missing two-database case results')
            for index,(mode,count) in enumerate((('valid',1),('wrong-manifest',0),('login-denied',0),('post-consumption-hold',1))):
                m=re.fullmatch(r'V111 TWO DB CASE PASS: '+mode+r' ([0-9a-f]{64})',lines[index])
                if not m:
                    raise RuntimeError('Unexpected case marker: '+mode)
                base=50000+100*index
                op, permit, oe, ae=(ident(base+n) for n in range(4))
                # Privileged test observer only. No mutation or replay from this connection.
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
        print('V111 TWO DB ACCEPTANCE PASS: 4 cases; synthetic Trust and step-up events; no PERMIT',flush=True)
    except Exception as exc:
        message=str(exc)
        for value in secret_values:
            message=message.replace(value,'[REDACTED]')
        raise SystemExit(message) from None
    finally:
        subprocess.run(['docker','rm','-f',container],capture_output=True,timeout=20)


if __name__=='__main__':
    main()
