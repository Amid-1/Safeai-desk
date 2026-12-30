#!/usr/bin/env python3
# SafeAI-Desk/attestation-service/test_postgres.py
"""Disposable actual PostgreSQL ACL/state tests. No host ports or main DB access."""
import argparse
import concurrent.futures
import hashlib
import json
import pathlib
import re
import os
import secrets
import select
import shutil
import tempfile
import struct
import subprocess
import time
import uuid
from typing import Callable, TypedDict

from lab_migrations import (BOOTSTRAP, FILES, HISTORY_SQL, MIGRATIONS, MIGRATOR, flyway,
                            migration_sql, loopback_port, local_postgres_image_id, require_reviewed_history)

ISSUER = 'http://localhost:18881/realms/safeai-erasure-lab'
P = 'safeai_idbind_proposer'
A = 'safeai_idbind_approver'
R = 'safeai_idbind_reader'
DB = 'safeai_attestation_lab'
LAB_CONTEXT_DIGEST = 'a' * 64


class IntentFixture(TypedDict):
    op: int
    permit: int
    epoch: int
    created: int
    expires: int
    context: bytes
    intent: bytes
    digest: str
    owner_binding: int


def ident(n: int) -> str:
    return str(uuid.UUID(int=n))


def sql_text(value: str) -> str:
    return value.replace("'", "''")


def q(value: str) -> str:
    return "'" + sql_text(value) + "'"


def signing_start_sql(permit: str, reservation_digest: str, nonce: str, request_digest: str) -> str:
    return ("SELECT permit_issuance_lab.begin_signing("
            f"'{sql_text(permit)}','{sql_text(reservation_digest)}','{sql_text(nonce)}','{sql_text(request_digest)}');")


def confirm_start_sql(permit: str, reservation_digest: str, nonce: str, request_digest: str) -> str:
    return ("SELECT permit_issuance_lab.confirm_signing_start("
            f"'{sql_text(permit)}','{sql_text(reservation_digest)}','{sql_text(nonce)}','{sql_text(request_digest)}');")


def finish_verified_sql(permit: str, reservation_digest: str, nonce: str, request_digest: str, signature: str) -> str:
    return ("SELECT permit_issuance_lab.finish_signing("
            f"'{sql_text(permit)}','{sql_text(reservation_digest)}','{sql_text(nonce)}','{sql_text(request_digest)}','VERIFIED','{sql_text(signature)}');")


def confirm_verified_sql(permit: str, reservation_digest: str, nonce: str, request_digest: str, signature: str) -> str:
    return ("SELECT permit_issuance_lab.confirm_verified_outcome("
            f"'{sql_text(permit)}','{sql_text(reservation_digest)}','{sql_text(nonce)}','{sql_text(request_digest)}','{sql_text(signature)}');")


def sql_batch(*statements: str) -> str:
    return ' '.join(statements)


def rollback_probe_sql(*statements: str) -> str:
    return sql_batch('BEGIN;', *statements, 'ROLLBACK;')


def propose(i: int, sub: int, org: int, user: int, ref: int, issuer: str = ISSUER) -> str:
    return (f"SELECT identity_binding.propose('{sql_text(ident(i))}','{sql_text(issuer)}','{sql_text(ident(sub))}',"
            f"'{sql_text(ident(org))}','{sql_text(ident(user))}','{sql_text(ident(ref))}');")


def approve(i: int, ref: int) -> str:
    return f"SELECT identity_binding.approve('{sql_text(ident(i))}','{sql_text(ident(ref))}');"


def revoke(i: int, ref: int) -> str:
    return f"SELECT identity_binding.revoke('{sql_text(ident(i))}','{sql_text(ident(ref))}');"


def pair(i: int, j: int) -> str:
    return f"SELECT count(*) FROM identity_binding.read_pair('{sql_text(ident(i))}','{sql_text(ident(j))}');"


def digest(n: int) -> str:
    return format(n, '064x')


def start(i: int, op: int, challenge_actor: str, nonce: int, epoch: int = 5, ctx: str = LAB_CONTEXT_DIGEST) -> str:
    return (f"SELECT step_up_lab.start_challenge('{sql_text(ident(i))}','{sql_text(ident(op))}','{sql_text(ctx)}',"
            f"'{sql_text(ident(4))}','{sql_text(ident(2))}','{sql_text(challenge_actor)}','{sql_text(digest(nonce))}',{epoch});")


def event(i: int, sub: int, nonce: int, token: int, auth: str = "date_trunc('second',clock_timestamp())") -> str:
    return (f"SELECT step_up_lab.record_event('{sql_text(ident(i))}','{sql_text(ident(sub))}',"
            f"'{sql_text(digest(nonce))}','{sql_text(digest(token))}',{auth});")


def consume(op: int, owner: int, approver: int, ctx: str = LAB_CONTEXT_DIGEST) -> str:
    return f"SELECT registry_epoch FROM step_up_lab.consume_pair('{sql_text(ident(op))}','{sql_text(ctx)}','{sql_text(ident(owner))}','{sql_text(ident(approver))}');"


def register(register_fixture: IntentFixture, *, op: int | None = None, permit: int | None = None,
             digest_override: str | None = None, context_override: bytes | None = None, intent: bytes | None = None,
             epoch: int | None = None, expires: int | None = None) -> str:
    x: IntentFixture = register_fixture.copy()
    if op is not None:
        x['op'] = op
    if permit is not None:
        x['permit'] = permit
    if digest_override is not None:
        x['digest'] = digest_override
    if context_override is not None:
        x['context'] = context_override
    if intent is not None:
        x['intent'] = intent
    if epoch is not None:
        x['epoch'] = epoch
    if expires is not None:
        x['expires'] = expires
    return (f"SELECT persistent_intent_lab.register_intent('{sql_text(ident(x['op']))}','{sql_text(ident(x['permit']))}',"
            f"'{sql_text(x['digest'])}',decode('{x['intent'].hex()}','hex'),decode('{x['context'].hex()}','hex'),"
            f"'{ident(x['owner_binding'])}','{ident(2)}',{x['epoch']},to_timestamp({x['created']}),to_timestamp({x['expires']}));")


def start_intent(challenge_fixture: IntentFixture, event_id: int, stepup_actor: str, nonce: int, ctx: str | None = None) -> str:
    return (f"SELECT step_up_lab.start_challenge('{sql_text(ident(event_id))}','{sql_text(ident(challenge_fixture['op']))}',"
            f"'{sql_text(ctx or challenge_fixture['digest'])}','{sql_text(ident(challenge_fixture['owner_binding']))}',"
            f"'{sql_text(ident(2))}','{sql_text(stepup_actor)}','{sql_text(digest(nonce))}',{challenge_fixture['epoch']});")


def consume_intent(consume_fixture: IntentFixture, owner_event: int, approver_event: int, *,
                   permit: int | None = None, consume_digest_override: str | None = None) -> str:
    x: IntentFixture = consume_fixture.copy()
    if permit is not None:
        x['permit'] = permit
    if consume_digest_override is not None:
        x['digest'] = consume_digest_override
    return (f"SELECT registry_epoch FROM persistent_intent_lab.consume('{sql_text(ident(x['op']))}','{sql_text(ident(x['permit']))}','{sql_text(x['digest'])}',"
            f"'{sql_text(ident(owner_event))}','{sql_text(ident(approver_event))}');")


def receipt_read(receipt_fixture: IntentFixture, receipt_owner_event: int, receipt_approver_event: int, *, op: int | None = None,
                 permit: int | None = None, receipt_digest_override: str | None = None) -> str:
    x: IntentFixture = receipt_fixture.copy()
    if op is not None:
        x['op'] = op
    if permit is not None:
        x['permit'] = permit
    if receipt_digest_override is not None:
        x['digest'] = receipt_digest_override
    return (f"SELECT count(*) FROM persistent_intent_lab.read_committed_receipt('{sql_text(ident(x['op']))}','{sql_text(ident(x['permit']))}','{sql_text(x['digest'])}',"
            f"'{sql_text(ident(receipt_owner_event))}','{sql_text(ident(receipt_approver_event))}');")


def read_only(read_sql: str) -> str:
    return sql_batch('SET default_transaction_read_only=on;', read_sql)


def mfa_query(mfa_fixture: IntentFixture, mfa_owner_event: int, mfa_approver_event: int, digest_override: str | None = None,
              op_override: int | None = None) -> str:
    return (f"SELECT count(*) FROM persistent_intent_lab.read_committed_mfa_events('{sql_text(ident(mfa_fixture['op'] if op_override is None else op_override))}',"
            f"'{sql_text(mfa_fixture['digest'] if digest_override is None else digest_override)}',"
            f"'{sql_text(ident(mfa_owner_event))}','{sql_text(ident(mfa_approver_event))}');")


def mfa_input_matrix_sql(cases: list[tuple[str, list[str | None], int]]) -> str:
    """One typed SQL statement, including the live positive control and NULL inputs."""
    rows = []
    for label, values, expected in cases:
        operation, intent_digest, owner, approver = values
        rows.append({'label': label, 'operation_id': operation, 'digest': intent_digest,
                     'owner_event': owner, 'approver_event': approver, 'expected': expected})
    payload = sql_text(json.dumps(rows, ensure_ascii=True, separators=(',', ':')))
    statement = f"""WITH inputs AS (SELECT * FROM jsonb_to_recordset('{payload}'::jsonb) AS
        i(label text,operation_id uuid,digest text,owner_event uuid,approver_event uuid,expected integer))
        SELECT label||':'||(SELECT count(*) FROM persistent_intent_lab.read_committed_mfa_events(i.operation_id,i.digest,i.owner_event,i.approver_event))
        FROM inputs i ORDER BY label COLLATE "C";"""
    return ' '.join(line.strip() for line in statement.splitlines())


def require_local_ide_docker() -> None:
    if os.environ.get('DOCKER_HOST') or os.environ.get('DOCKER_CONTEXT'):
        raise RuntimeError('Use the local Docker context for the IDE schema')
    host = subprocess.check_output(
        ['docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}'],
        text=True, timeout=10).strip()
    if not re.fullmatch(r'unix://[^\r\n]+', host):
        raise RuntimeError('Local Unix-socket Docker context required for the IDE schema')


def validate_ide_schema_path(destination: pathlib.Path) -> None:
    if destination.exists() or destination.is_symlink():
        raise FileExistsError('IDE schema output already exists; choose a fresh path')
    if destination.suffix.lower() != '.sql' or re.match(r'^[VU][0-9].*__|^R__', destination.name):
        raise ValueError('Use a non-migration .sql filename for the IDE schema')
    # Never place the snapshot anywhere under any db/migration directory.
    resolved = destination.resolve()
    if any(part == 'migration' and index > 0 and resolved.parts[index - 1] == 'db'
           for index, part in enumerate(resolved.parts)):
        raise ValueError('IDE schema must not be stored in a Flyway migration directory')


def ide_schema_ddl(dump: str) -> str:
    """Remove only matching pg_dump psql envelope commands, if present."""
    lines = dump.splitlines(keepends=True)
    commands = [(index, re.fullmatch(r'\\(restrict|unrestrict) ([A-Za-z0-9]+)', line.rstrip('\r\n')))
                for index, line in enumerate(lines) if line.startswith(('\\restrict ', '\\unrestrict '))]
    if not commands:
        return dump
    if len(commands) != 2:
        raise RuntimeError('Unexpected pg_dump psql wrapper')
    (first_index, first), (last_index, last) = commands
    if (first is None or last is None or first.group(1) != 'restrict' or last.group(1) != 'unrestrict'
            or first.group(2) != last.group(2)
            or any(line.strip() and not line.startswith('--') for line in lines[:first_index])
            or any(line.strip() and not line.startswith('--') for line in lines[last_index + 1:])):
        raise RuntimeError('Unexpected pg_dump psql wrapper')
    return ''.join(line for index, line in enumerate(lines) if index not in (first_index, last_index))


def export_ide_schema(container: str, destination: pathlib.Path) -> None:
    """Export only DDL from this disposable lab after successful Flyway validation."""
    if not re.fullmatch(r'safeai-idbind-it-[0-9a-f]{12}', container):
        raise ValueError('Expected disposable Attestation test container')
    validate_ide_schema_path(destination)
    schemas = ('attestation_history', 'identity_binding', 'step_up_lab',
               'permit_issuance_lab', 'persistent_intent_lab')
    command = ['docker', 'exec', container, 'pg_dump', '--no-password', '-U', 'postgres',
               '-d', DB, '--schema-only', '--strict-names', '--no-owner', '--no-privileges', '--no-comments',
               '--no-security-labels', '--encoding=UTF8', *(f'--schema={schema}' for schema in schemas)]
    result = subprocess.run(command, capture_output=True, text=True, encoding='utf-8', timeout=60)
    if result.returncode or 'CREATE TABLE attestation_history.flyway_schema_history (' not in result.stdout:
        raise RuntimeError('Disposable IDE schema export failed; no file written')
    ddl = ide_schema_ddl(result.stdout)
    # Exclusive creation; this is a virtual DDL source, never a Flyway migration or restore input.
    with destination.open('x', encoding='utf-8') as output:
        output.write('-- SafeAI Attestation V1-V8: IDE-only schema snapshot, not a migration.\n')
        output.write(ddl)


def migrate_and_export_ide_schema(container: str, password: str, destination: pathlib.Path,
                                  admin: Callable[[str], str]) -> None:
    """Fresh, already bootstrapped disposable database only; never run acceptance here."""
    admin(f"ALTER ROLE {MIGRATOR} LOGIN PASSWORD '{password}';")
    try:
        flyway(container, password, 'migrate', target=len(FILES))
        flyway(container, password, 'validate')
        require_reviewed_history(admin(HISTORY_SQL))
    finally:
        admin(f'ALTER ROLE {MIGRATOR} NOLOGIN PASSWORD NULL;')
    export_ide_schema(container, destination)


def receipt_barrier(child: subprocess.Popen[str], expected: str) -> None:
    """Fail closed on a missing marker; retain only fixed diagnostic codes from the child."""
    stdout = child.stdout
    if stdout is None:
        raise AssertionError('Missing receipt test stdout')
    ready = bool(select.select([stdout], [], [], 25)[0])
    line = stdout.readline() if ready else ''
    if ready and line.strip() == expected:
        return
    reason = 'timeout' if not ready else 'unexpected output' if line else 'child EOF'
    if child.poll() is None:
        child.kill()
    _, error = child.communicate(timeout=10)
    # Never include arbitrary driver exception text, URLs, credential values or row data.
    safe = re.findall(r'RECEIPT JDBC DIAGNOSTIC: ([A-Z_]+ [A-Z0-9_]+)(?:\r?\n|$)', error)
    detail = ', '.join(safe[-4:]) if safe else 'no classified child denial'
    raise AssertionError(f'Committed receipt JDBC barrier failed: {expected}; '
                         f'{reason}; child exit={child.returncode}; diagnostic={detail}')


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        '--image',
        default='pgvector/pgvector:0.8.7-pg16-trixie@sha256:'
                '9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a',
    )
    parser.add_argument('--flyway', action='store_true', help='Run real Flyway migrations via a disposable SCRAM loopback port')
    parser.add_argument('--jdbc-v3', action='store_true', help='Mandatory Maven V3 JDBC suite; requires --flyway and built test classes')
    parser.add_argument('--java', default='java')
    schema_options = parser.add_mutually_exclusive_group()
    schema_options.add_argument('--ide-schema', type=pathlib.Path, help='Export schema-only DDL after successful --flyway checks')
    schema_options.add_argument('--ide-schema-only', type=pathlib.Path,
                                help='Migrate and validate a fresh disposable database, export only DDL, then remove it')
    opts = parser.parse_args()
    if opts.jdbc_v3 and not opts.flyway:
        parser.error('--jdbc-v3 requires --flyway')
    schema_destination = opts.ide_schema_only if opts.ide_schema_only is not None else opts.ide_schema
    if schema_destination is not None:
        if not opts.flyway:
            parser.error('IDE schema export requires --flyway')
        if opts.ide_schema_only is not None and opts.jdbc_v3:
            parser.error('--ide-schema-only cannot replace the JDBC V3 suite')
        try:
            validate_ide_schema_path(schema_destination)
        except (ValueError, FileExistsError) as invalid_path:
            parser.error(str(invalid_path))
        require_local_ide_docker()
    # Both JDBC suites use the same Maven output paths. Define them once,
    # independent of the optional earlier suite's execution branch.
    target = pathlib.Path(__file__).resolve().parent / 'target'
    classpath = os.pathsep.join(str(p) for p in (target/'test-classes', target/'classes', target/'lib/*'))
    image = local_postgres_image_id(opts.image)
    container = 'safeai-idbind-it-' + uuid.uuid4().hex[:12]
    count = 0
    migrator_password = secrets.token_urlsafe(32)
    admin_password = secrets.token_urlsafe(32)
    migration_checks = 0

    def raw(user: str, sql: str, single_transaction: bool = False) -> subprocess.CompletedProcess[str]:
        cmd = ['docker', 'exec', '-i', container, 'psql', '-X', '-qAt', '-v',
               'ON_ERROR_STOP=1', '-v', 'VERBOSITY=verbose', '-U', user, '-d', DB]
        if single_transaction:
            cmd.append('-1')
        return subprocess.run(cmd + ['-f', '-'], input=sql, text=True,
                              capture_output=True, timeout=30)

    def ok(user: str, sql: str, expected_output: str | None = None, case_label: str | None = None) -> str:
        nonlocal count
        proc = raw(user, sql)
        if proc.returncode or (expected_output is not None and proc.stdout.strip() != expected_output):
            raise AssertionError(f'{case_label or sql}: {proc.stdout} {proc.stderr}')
        count += 1
        print('PASS ' + (case_label or sql), flush=True)
        return proc.stdout.strip()

    def deny(user: str, sql: str, state: str, denial_label: str) -> None:
        nonlocal count
        proc = raw(user, sql)
        if not proc.returncode or f'{state}:' not in proc.stderr:
            raise AssertionError(f'{denial_label}: expected SQLSTATE {state}, got {proc.stdout} {proc.stderr}')
        count += 1
        print('PASS DENIED ' + denial_label, flush=True)


    try:
        # Trust is confined to a disposable container with no network and no published port.
        # Never copy this launch configuration to a real registry or existing PostgreSQL.
        launch = ['docker', 'run', '--rm', '-d', '--pull', 'never', '--name', container,
                  '-e', 'POSTGRES_DB=' + DB]
        if opts.flyway:
            launch += ['-p', '127.0.0.1::5432', '-e', 'POSTGRES_PASSWORD',
                       '-e', 'POSTGRES_HOST_AUTH_METHOD=scram-sha-256']
        else:
            launch += ['--network', 'none', '-e', 'POSTGRES_HOST_AUTH_METHOD=trust']
        subprocess.run(launch + [image], env=dict(os.environ, POSTGRES_PASSWORD=admin_password),
                       check=True, capture_output=True, timeout=45)
        for _ in range(90):
            # Wait for final postmaster (not the temporary initialization server).
            ready = subprocess.run(['docker', 'exec', container, 'sh', '-c',
                                    'test "$(cat /proc/1/comm)" = postgres && '
                                    'pg_isready -q -U postgres -d safeai_attestation_lab'],
                                   capture_output=True, timeout=5)
            if ready.returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError('Disposable PostgreSQL did not become ready')
        version = raw('postgres', 'SHOW server_version_num;')
        if version.returncode or not 160000 <= int(version.stdout.strip()) < 170000:
            raise RuntimeError('Expected PostgreSQL 16')
        bootstrap_result = raw('postgres', BOOTSTRAP.read_text(encoding='utf-8'), True)
        if bootstrap_result.returncode:
            raise AssertionError(bootstrap_result.stderr)

        def admin(admin_sql: str) -> str:
            admin_result = raw('postgres', admin_sql)
            if admin_result.returncode:
                raise RuntimeError('Disposable migration administration failed')
            return admin_result.stdout.strip()

        def check_migration(condition: bool, migration_label: str) -> None:
            nonlocal migration_checks
            if not condition:
                raise AssertionError(migration_label)
            migration_checks += 1
            print('PASS MIGRATION ' + migration_label, flush=True)

        def apply_version(migration_version: int) -> None:
            # Existing no-network suite exercises the exact same versioned DDL by psql.
            # Maven verify exercises Flyway itself with its real history/checksums.
            admin(f"ALTER ROLE {MIGRATOR} LOGIN PASSWORD '{migrator_password}';")
            try:
                if opts.flyway:
                    flyway(container, migrator_password, 'migrate', target=migration_version)
                    check_migration(admin("SELECT count(*) FROM attestation_history.flyway_schema_history "
                                          "WHERE success AND version IS NOT NULL;") == str(migration_version),
                                    f'Flyway history through V{migration_version}')
                else:
                    migration_result = raw(MIGRATOR, migration_sql(migration_version), True)
                    if migration_result.returncode:
                        raise AssertionError(f'V{migration_version} migration failed: ' + migration_result.stderr)
            finally:
                admin(f'ALTER ROLE {MIGRATOR} NOLOGIN PASSWORD NULL;')

        check_migration(admin("SELECT count(*) FROM pg_roles WHERE rolname IN ("
                              "'safeai_idbind_owner','safeai_idbind_proposer','safeai_idbind_approver',"
                              "'safeai_idbind_reader','safeai_stepup_lab','safeai_permit_reserver',"
                              "'safeai_intent_lab','safeai_attestation_migrator','safeai_permit_outcome_writer','safeai_permit_outcome_verifier','safeai_permit_reconciler','safeai_receipt_reader','safeai_mfa_event_reader') AND NOT rolcanlogin;") == '13',
                        'all thirteen bootstrap roles initially NOLOGIN')
        if opts.ide_schema_only is not None:
            # Separate IDE helper, not a substitute for the full acceptance suite.
            migrate_and_export_ide_schema(container, migrator_password, opts.ide_schema_only, admin)
            print('IDE SCHEMA EXPORT PASS: schema only; disposable Flyway V1-V8; no acceptance tests', flush=True)
            return
        # The original bootstrap superuser is no longer an allowed migration actor.
        result = raw('postgres', migration_sql(1), True)
        check_migration(result.returncode != 0 and 'UNSAFE_ATTESTATION_MIGRATION_TARGET' in result.stderr,
                        'direct superuser migration denied')
        admin(f'ALTER ROLE {MIGRATOR} LOGIN INHERIT;')
        try:
            result = raw(MIGRATOR, migration_sql(1), True)
            check_migration(result.returncode != 0 and 'UNSAFE_ATTESTATION_MIGRATION_TARGET' in result.stderr,
                            'migration role drift denied')
            admin(f'ALTER ROLE {MIGRATOR} NOINHERIT;')
            result = raw(MIGRATOR, migration_sql(1), False)
            check_migration(result.returncode != 0 and 'EXPECTED_TRANSACTIONAL_OWNER_ROLE' in result.stderr,
                            'nontransactional DDL denied before creating tables')
        finally:
            admin(f'ALTER ROLE {MIGRATOR} NOLOGIN PASSWORD NULL;')
        apply_version(1)
        ok('postgres', "SELECT count(*) FROM pg_roles WHERE rolname LIKE 'safeai_idbind_%' AND NOT rolcanlogin;",
           '4', 'all four roles initially NOLOGIN')
        ok('postgres', f'ALTER ROLE {P} LOGIN; ALTER ROLE {A} LOGIN; ALTER ROLE {R} LOGIN;', '',
           'enable disposable test actors only')
        ok(P, propose(1, 101, 201, 301, 401), '0', 'propose first binding')
        ok(R, pair(1, 2), '0', 'proposal alone is not active')
        deny(P, approve(1, 402), '42501', 'proposer cannot approve')
        deny(R, approve(1, 402), '42501', 'reader cannot approve')
        deny(A, propose(2, 102, 201, 302, 403), '42501', 'approver cannot propose')
        deny(R, 'SELECT * FROM identity_binding.bindings;', '42501', 'reader cannot read raw table')
        deny(P, 'SELECT * FROM identity_binding.proposals;', '42501', 'proposer cannot read raw proposals')
        # Deliberately unqualified UPDATE: the test must prove bulk mutation is denied.
        # Intentional whole-table denial probe; rollback and SQLSTATE are checked.
        # noinspection SqlWithoutWhere
        deny(A, rollback_probe_sql('UPDATE identity_binding.bindings SET enrolled_epoch=99;'), '42501', 'approver cannot mutate history')
        deny(R, 'CREATE TEMP TABLE forbidden(id int);', '42501', 'reader has no TEMP')
        deny(R, 'CREATE TABLE identity_binding.forbidden(id int);', '42501', 'reader has no CREATE')
        deny(R, 'CREATE TABLE public.forbidden(id int);', '42501', 'reader has no public CREATE')
        ok(A, f"SELECT subject FROM identity_binding.inspect_proposal({q(ident(1))});", ident(101), 'second operator inspects immutable proposal')
        deny(A, approve(1, 401), '23505', 'same audit reference cannot approve')
        ok(A, approve(1, 402), '1', 'approve first binding')
        deny(A, approve(1, 403), '23514', 'replay approval')
        deny(P, propose(2, 101, 201, 302, 403), '23514', 'subject collision')
        deny(P, propose(2, 102, 201, 301, 403), '23514', 'active actor collision')
        deny(P, propose(2, 102, 202, 301, 403), '23514', 'cross-tenant actor reassignment')
        deny(P, propose(2, 102, 201, 302, 403, ISSUER+'/'), '23514', 'wrong issuer')
        ok(P, propose(2, 102, 201, 302, 403), '1', 'propose approver binding')
        ok(A, approve(2, 404), '2', 'approve second binding')
        ok(R, pair(1, 2), '2', 'both active in same snapshot')
        ok(R, pair(1, 1), '0', 'same binding cannot form a pair')
        ok(R, f"SELECT count(DISTINCT registry_epoch) FROM identity_binding.read_pair({q(ident(1))},{q(ident(2))});",
           '1', 'one registry epoch per observation')
        deny(R, revoke(1, 405), '42501', 'reader cannot revoke')
        ok(P, propose(3, 103, 201, 303, 405), '2', 'pending proposal before revocation')
        ok(A, revoke(1, 406), '3', 'independent immediate revoke')
        ok(R, pair(1, 2), '1', 'revoked binding absent')
        deny(A, approve(3, 407), '23514', 'pending proposal invalidated by epoch change')
        deny(P, propose(4, 101, 201, 301, 407), '23514', 'old subject permanently retired')
        deny(P, propose(4, 104, 202, 301, 407), '23514', 'revoked actor cannot transfer tenant')
        ok(P, propose(4, 104, 201, 301, 407), '3', 'rebind with fresh subject and id')
        ok(A, approve(4, 408), '4', 'approve replacement')
        ok(R, pair(1, 2), '1', 'old reference cannot resurrect')
        ok(R, pair(4, 2), '2', 'new pair active')
        deny(P, revoke(1, 409), '23514', 'duplicate revoke')
        deny(P, propose(5, 105, 201, 305, 408), '23505', 'audit ref globally unique')
        ok(P, propose(5, 105, 201, 305, 409), '4', 'first competing proposal')
        ok(P, propose(6, 106, 201, 305, 410), '4', 'second competing proposal')
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda i: raw(A, approve(i, 410+i)), [5, 6]))
        if sum(p.returncode == 0 and p.stdout.strip() == '5' for p in results) != 1 or \
                sum(p.returncode != 0 and '23514:' in p.stderr for p in results) != 1:
            raise AssertionError('concurrent approval did not serialize: ' + str(results))
        count += 1
        print('PASS concurrent approval: exactly one winner', flush=True)
        ok('postgres', 'SELECT epoch FROM identity_binding.registry_state;', '5', 'epoch increments only on committed events')
        ok('postgres', 'SELECT count(*) FROM identity_binding.bindings;', '4', 'history preserved')
        ok('postgres', 'SELECT count(*) FROM identity_binding.revocations;', '1', 'revocation preserved')
        # Deliberate bulk DELETE under the owner role: append-only trigger must reject it.
        # Intentional whole-table denial probe; rollback and SQLSTATE are checked.
        # noinspection SqlWithoutWhere
        deny('postgres', rollback_probe_sql('SET ROLE safeai_idbind_owner;', 'DELETE FROM identity_binding.bindings;'), '42501', 'append-only trigger')
        ok('postgres', f'ALTER ROLE {R} INHERIT;', '', 'simulate role drift')
        deny(R, pair(4, 2), '42501', 'unsafe reader role rejected')
        ok('postgres', f'ALTER ROLE {R} NOINHERIT;', '', 'restore test role')
        ok(R, pair(4, 2), '2', 'reader recovered after role repair')
        ok(P, rollback_probe_sql("SET LOCAL synchronous_commit=off;", propose(99,199,201,399,599),
           "SHOW synchronous_commit;"), '5\non', 'proposal forces synchronous commit')
        ok('postgres', "SELECT count(*) FROM identity_binding.proposals WHERE id='" + ident(99) + "';",
           '0', 'proposal rollback leaves no row')
        # Intentional whole-table denial probe; rollback and SQLSTATE are checked.
        # noinspection SqlWithoutWhere
        deny('postgres', rollback_probe_sql('SET LOCAL session_replication_role=replica;', 'SET ROLE safeai_idbind_owner;',
             'DELETE FROM identity_binding.bindings;'), '42501', 'identity history protected in replica mode')
        ok('postgres', "SELECT count(*) FROM pg_trigger WHERE tgrelid IN ("
           "'identity_binding.proposals'::regclass,'identity_binding.bindings'::regclass,"
           "'identity_binding.revocations'::regclass,'identity_binding.audit_refs'::regclass) "
           "AND NOT tgisinternal AND tgenabled='A';", '4', 'all identity immutable triggers ALWAYS')
        print(f'IDENTITY BINDING POSTGRES PASS: {count} checks; disposable DB only', flush=True)
        baseline_count = count
        apply_version(2)
        stepup_role = 'safeai_stepup_lab'
        context = LAB_CONTEXT_DIGEST


        ok('postgres', f"SELECT rolcanlogin FROM pg_roles WHERE rolname='{stepup_role}';", 'f', 'step-up role NOLOGIN')
        ok('postgres', f'ALTER ROLE {stepup_role} LOGIN;', '', 'enable disposable step-up role')
        deny(R, start(601,701,'OWNER',801), '42501', 'binding reader cannot create challenge')
        deny(stepup_role, 'SELECT * FROM identity_binding.bindings;', '42501', 'step-up cannot read raw bindings')
        deny(stepup_role, 'SELECT * FROM step_up_lab.events;', '42501', 'step-up cannot read raw events')
        deny(stepup_role, propose(9,109,201,309,499), '42501', 'step-up cannot enroll actors')
        deny(stepup_role, start(602,701,'APPROVER',802), '23514', 'approver cannot start before owner')
        deny(stepup_role, start(601,701,'OWNER',801,4), '23514', 'stale registry epoch rejected')
        ok(stepup_role, rollback_probe_sql("SET LOCAL synchronous_commit=off;",
           f"SELECT step_up_lab.start_challenge('{ident(699)}','{ident(799)}','{context}',"
           f"'{ident(4)}','{ident(2)}','OWNER','{digest(899)}',5) IS NOT NULL;",
           "SHOW synchronous_commit;"), 't\non', 'step-up start forces synchronous commit')
        ok('postgres', f'GRANT CREATE ON SCHEMA step_up_lab TO {R};', '', 'simulate cross-schema CREATE drift')
        deny(R, pair(4,2), '42501', 'reader denied on foreign lab schema CREATE drift')
        ok('postgres', f'REVOKE CREATE ON SCHEMA step_up_lab FROM {R};', '', 'restore cross-schema permissions')
        ok(stepup_role, start(601,701,'OWNER',801), case_label='owner challenge committed')
        deny(stepup_role, start(603,701,'OWNER',803), '23505', 'duplicate owner challenge')
        deny(stepup_role, start(603,703,'OWNER',801), '23505', 'nonce reuse')
        deny(stepup_role, start(602,701,'APPROVER',802), '23514', 'owner challenge without auth is insufficient')
        deny(stepup_role, event(601,102,801,901), '23514', 'wrong subject')
        deny(stepup_role, event(601,104,802,901), '23514', 'wrong nonce')
        deny(stepup_role, event(601,104,801,901,"clock_timestamp()-interval '10 minutes'"), '23514', 'stale auth')
        deny(stepup_role, event(601,104,801,901,"clock_timestamp()+interval '10 minutes'"), '23514', 'future auth')
        deny(stepup_role, event(601,104,801,901,"date_trunc('second',clock_timestamp())-interval '0.5 seconds'"),
             '23514', 'fractional OIDC authentication rejected')
        ok(stepup_role, rollback_probe_sql("SET LOCAL synchronous_commit=off;", event(601,104,801,901),
           "SHOW synchronous_commit;"), 'on', 'step-up record forces synchronous commit')
        ok(stepup_role, event(601,104,801,901), '', 'owner event committed')
        deny(stepup_role, event(601,104,801,902), '23505', 'event replay')
        deny(stepup_role, start(602,701,'APPROVER',802,ctx='b'*64), '23514', 'context substitution')
        ok(stepup_role, start(602,701,'APPROVER',802), case_label='approver challenge committed')
        deny(stepup_role, event(602,102,802,901), '23505', 'same token digest cannot form two events')
        ok(stepup_role, event(602,102,802,902), '', 'approver event committed')
        deny(stepup_role, consume(701,602,601), '23514', 'swapped event roles')
        deny(stepup_role, consume(701,601,602,'b'*64), '23514', 'wrong consumption context')
        deny(R, consume(701,601,602), '42501', 'reader cannot consume')
        ok(stepup_role, rollback_probe_sql("SET LOCAL synchronous_commit=off;", consume(701,601,602),
           "SHOW synchronous_commit;"), '5\non', 'legacy consume forces synchronous commit')
        deny('postgres', rollback_probe_sql('SET LOCAL session_replication_role=replica;', 'SET ROLE safeai_idbind_owner;',
             'TRUNCATE step_up_lab.events,step_up_lab.consumptions;'), '42501', 'step-up history protected in replica mode')
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            outcomes = list(pool.map(lambda _: raw(stepup_role, consume(701,601,602)), range(2)))
        if sum(p.returncode == 0 and p.stdout.strip() == '5' for p in outcomes) != 1 or \
                sum(p.returncode != 0 and '23505:' in p.stderr for p in outcomes) != 1:
            raise AssertionError('Concurrent consumption failed')
        count += 1
        print('PASS concurrent consumption: exactly one winner', flush=True)
        deny(stepup_role, consume(701,601,602), '23505', 'consumption replay')
        ok('postgres','SELECT count(*) FROM step_up_lab.consumptions;', '1', 'durable consumption')
        # Intentional whole-table denial probe; rollback and SQLSTATE are checked.
        # noinspection SqlWithoutWhere
        deny('postgres', rollback_probe_sql('SET ROLE safeai_idbind_owner;', 'DELETE FROM step_up_lab.events;'), '42501', 'append-only events')
        # A disposable admin fixture simulates an expired immutable challenge without sleeping.
        ok('postgres', "INSERT INTO step_up_lab.challenges VALUES ("
           f"'{sql_text(ident(606))}','{sql_text(ident(706))}','{sql_text(context)}','{sql_text(ident(4))}','{sql_text(ident(2))}','OWNER','{sql_text(digest(806))}',"
           "5,statement_timestamp()-interval '121 seconds',statement_timestamp()-interval '1 second');",
           '', 'expired challenge fixture')
        deny(stepup_role, event(606,104,806,906), '23514', 'expired challenge denied')
        # Intentional whole-table denial probe; rollback and SQLSTATE are checked.
        # noinspection SqlWithoutWhere
        deny(stepup_role, rollback_probe_sql('DELETE FROM step_up_lab.consumptions;'), '42501', 'step-up cannot delete consumption')
        ok(stepup_role, start(604,704,'OWNER',804), case_label='second operation challenge')
        ok(stepup_role, event(604,104,804,904), '', 'second operation owner event')
        ok(stepup_role, start(605,704,'APPROVER',805), case_label='second operation approver challenge')
        ok(stepup_role, event(605,102,805,905), '', 'second operation approver event')
        ok(A, revoke(4,499), '6', 'revoke while events exist')
        deny(stepup_role, consume(704,604,605), '23514', 'revocation invalidates unconsumed pair')
        ok('postgres',f'ALTER ROLE {stepup_role} INHERIT;', '', 'simulate step-up role drift')
        deny(stepup_role, consume(701,601,602), '42501', 'unsafe step-up role denied')
        ok('postgres', f'ALTER ROLE {stepup_role} NOLOGIN NOINHERIT;', '', 'disable disposable actor')
        print(f'STEP-UP POSTGRES PASS: {count-baseline_count} checks; disposable DB only', flush=True)
        baseline_count = count
        apply_version(3)
        issuer_role = 'safeai_permit_reserver'
        ok('postgres', f"SELECT NOT rolcanlogin FROM pg_roles WHERE rolname='{issuer_role}';", 't', 'issuer role NOLOGIN')
        ok('postgres', f'ALTER ROLE {issuer_role} LOGIN;', '', 'enable disposable issuer only')

        def reserve(first: int, refs: list[int] | None = None,
                    deadline: str = "clock_timestamp()+interval '10 seconds'", digest_n: int | None = None) -> str:
            refs = list(range(first, first+11)) if refs is None else refs
            arr = 'ARRAY[' + ','.join(q(ident(x)) for x in refs) + ']::uuid[]'
            return f"SELECT permit_issuance_lab.reserve('{ident(first)}','{digest(digest_n or first)}',{arr},{deadline});"

        deny(R, reserve(1001), '42501', 'reader cannot reserve permit')
        ok('postgres', f'ALTER ROLE {stepup_role} LOGIN;', '', 'enable step-up for ACL test')
        deny(stepup_role, reserve(1001), '42501', 'step-up cannot reserve permit')
        ok('postgres', f'ALTER ROLE {stepup_role} NOLOGIN;', '', 'restore step-up NOLOGIN')
        deny(issuer_role, 'SELECT * FROM permit_issuance_lab.reservations;', '42501', 'no raw reservation read')
        deny(issuer_role, 'SELECT * FROM identity_binding.bindings;', '42501', 'no raw binding read')
        deny(issuer_role, propose(1001,1002,1003,1004,1005), '42501', 'issuer cannot enroll actors')
        deny(issuer_role, reserve(1001, list(range(1001,1011))), '23514', 'wrong reference count')
        deny(issuer_role, reserve(1001, [1001]*11), '23514', 'duplicate reference within reservation')
        deny(issuer_role, reserve(1001, [0]+list(range(1001,1011))), '23514', 'nil reference denied')
        deny(issuer_role, reserve(1001, list(range(1011,1022))), '23514', 'missing permit id denied')
        deny(issuer_role, reserve(1001, deadline="clock_timestamp()-interval '1 second'"), '23514', 'expired reservation')
        deny(issuer_role, reserve(1001, deadline="clock_timestamp()+interval '16 seconds'"), '23514', 'overlong reservation')
        ok(issuer_role, rollback_probe_sql("SET LOCAL synchronous_commit=off;", reserve(9001),
           "SHOW synchronous_commit;"), 't\non', 'journal forces synchronous commit in transaction')
        ok('postgres', 'SELECT count(*) FROM permit_issuance_lab.reservations;', '0', 'explicit rollback releases uncommitted rows')
        ok(issuer_role, reserve(1001), 't', 'first reservation committed')
        deny(issuer_role, reserve(1001), '23505', 'same permit replay denied')
        deny(issuer_role, reserve(2001, [2001]+list(range(1002,1012))), '23505', 'cross-permit reference replay denied')
        deny(issuer_role, reserve(3001, digest_n=1001), '23505', 'duplicate canonical digest denied')
        ok('postgres', 'SELECT count(*) FROM permit_issuance_lab.reservations;', '1', 'failed reservations rolled back')
        ok('postgres', 'SELECT count(*) FROM permit_issuance_lab.used_refs;', '11', 'no partial references')
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            attempts = list(pool.map(lambda first: raw(issuer_role, reserve(first, [first,4000]+list(range(first+1,first+10)))),
                                     (4001,5001)))
        if sum(p.returncode == 0 and p.stdout.strip() == 't' for p in attempts) != 1 or \
                sum(p.returncode != 0 and '23505:' in p.stderr for p in attempts) != 1:
            raise AssertionError('Concurrent reservation failed')
        count += 1
        print('PASS concurrent reservation: exactly one winner', flush=True)
        ok('postgres', 'SELECT count(*) FROM permit_issuance_lab.used_refs;', '22', 'concurrent loser no partial references')
        # Intentional whole-table denial probe; rollback and SQLSTATE are checked.
        # noinspection SqlWithoutWhere
        deny(issuer_role, rollback_probe_sql('DELETE FROM permit_issuance_lab.reservations;'), '42501', 'issuer cannot release reservation')
        deny('postgres', rollback_probe_sql('SET ROLE safeai_idbind_owner;', 'TRUNCATE permit_issuance_lab.used_refs;'), '42501', 'append-only refs')
        ok('postgres',f'ALTER ROLE {issuer_role} INHERIT;', '', 'simulate unsafe issuer role')
        deny(issuer_role,reserve(6001),'42501','unsafe issuer role denied')
        ok('postgres',f'ALTER ROLE {issuer_role} NOINHERIT NOLOGIN;', '', 'disable disposable issuer')
        print(f'PERMIT JOURNAL POSTGRES PASS: {count-baseline_count} checks; disposable DB only', flush=True)
        baseline_count = count
        apply_version(4)
        intent_role = 'safeai_intent_lab'
        ok('postgres', f"SELECT NOT rolcanlogin FROM pg_roles WHERE rolname='{intent_role}';", 't', 'intent author NOLOGIN')
        ok('postgres', f'ALTER ROLE {intent_role} LOGIN; ALTER ROLE {stepup_role} LOGIN;', '', 'enable disposable intent and verifier roles')
        ok(P, propose(10,110,201,301,1500), '6', 'fresh owner for persistent intent')
        ok(A, approve(10,1501), '7', 'approve fresh owner')

        def utf(text_value: str) -> bytes:
            encoded = text_value.encode('ascii')
            return struct.pack('>H', len(encoded)) + encoded

        def ts(epoch_seconds: int) -> bytes:
            return struct.pack('>qi', epoch_seconds, 0)

        def fixture(op: int, permit: int, epoch: int = 7, age: int = 0, lifetime: int = 300,
                    owner: tuple[int, int, int, int] = (10,110,7,301)) -> IntentFixture:
            clock_result = raw('postgres', "SELECT extract(epoch FROM date_trunc('second',clock_timestamp()))::bigint;")
            if clock_result.returncode:
                raise AssertionError(clock_result.stderr)
            created = int(clock_result.stdout.strip()) - age
            expires = created + lifetime
            context_bytes = (utf('SAFEAI_LAB_SYNTHETIC_OPERATION_V1') + utf(ident(op)) + struct.pack('>qq', epoch, 1)
                + b''.join(utf(ident(n)) for n in (1901,201,301,1902,1903,302,1904,1905,1906))
                + struct.pack('>10q', *range(1,11)) + utf('a'*64) + utf('b'*64))
            for binding, subject, enrolled, user in (owner,(2,102,2,302)):
                context_bytes += (utf(ident(binding)) + utf(ISSUER) + utf(ident(subject)) + struct.pack('>q',enrolled)
                                  + utf(ident(201)) + utf(ident(user)))
            intent_bytes = (utf('SAFEAI_LAB_PREAUTH_INTENT_V1') + utf(hashlib.sha256(context_bytes).hexdigest())
                + utf(ident(permit)) + utf(ident(1910)) + struct.pack('>q',1) + utf(ident(1911))
                + struct.pack('>q',1) + utf('c'*64) + ts(created) + ts(expires) + ts(created+600))
            return IntentFixture(op=op, permit=permit, epoch=epoch, created=created, expires=expires,
                                 context=context_bytes, intent=intent_bytes,
                                 digest=hashlib.sha256(intent_bytes).hexdigest(), owner_binding=owner[0])


        # Re-hash both objects to prove that checking hashes alone is insufficient.
        def with_context(context_fixture: IntentFixture, replacement_context: bytes) -> IntentFixture:
            replacement = hashlib.sha256(replacement_context).hexdigest().encode('ascii')
            previous = hashlib.sha256(context_fixture['context']).hexdigest().encode('ascii')
            rewritten = context_fixture['intent'].replace(previous, replacement, 1)
            if rewritten == context_fixture['intent']:
                raise AssertionError('fixture context digest was not changed')
            updated: IntentFixture = context_fixture.copy()
            updated['context'] = replacement_context
            updated['intent'] = rewritten
            updated['digest'] = hashlib.sha256(rewritten).hexdigest()
            return updated

        def changed_actor(actor_fixture: IntentFixture, original_actor: int, replacement_actor: int) -> IntentFixture:
            # Replace the last matching UUID in the actor records (not Binding metadata).
            actor_offset = actor_fixture['context'].rfind(utf(ident(original_actor)))
            if actor_offset < 0:
                raise AssertionError('missing actor fixture field')
            actor_context = actor_fixture['context'][:actor_offset] + utf(ident(replacement_actor)) + actor_fixture['context'][actor_offset+38:]
            return with_context(actor_fixture, actor_context)

        intent_fixture = fixture(1600,1700)
        for before, after, label in ((110,111,'owner subject'),(10,11,'owner binding ID'),
                                     (102,103,'approver subject'),(302,303,'approver user')):
            deny(intent_role, register(changed_actor(intent_fixture,before,after)), '23514',
                 'rehashed context with forged '+label+' denied')
        for before, after, label in ((201,202,'Binding organization'),(301,303,'Binding owner'),
                                     (302,303,'Binding approver')):
            altered = intent_fixture['context'].replace(utf(ident(before)),utf(ident(after)),1)
            deny(intent_role, register(with_context(intent_fixture,altered)), '23514',
                 'rehashed context with forged '+label+' denied')
        deny(intent_role, register(with_context(intent_fixture,intent_fixture['context']+b'x')), '23514',
             'rehashed context trailing byte denied')
        extended = intent_fixture['intent'] + b'x'
        deny(intent_role, register(intent_fixture,intent=extended,digest_override=hashlib.sha256(extended).hexdigest()),
             '23514', 'rehashed intent trailing byte denied')
        ok('postgres','SELECT count(*) FROM persistent_intent_lab.intents;', '0', 'forged contexts left no rows')
        intent_fixture = fixture(1600,1700)
        deny(stepup_role, register(intent_fixture), '42501', 'verifier cannot register intent')
        deny(intent_role, consume_intent(intent_fixture,1800,1801), '42501', 'intent author cannot consume')
        deny(intent_role, 'SELECT * FROM persistent_intent_lab.intents;', '42501', 'author cannot read raw intents')
        deny(stepup_role, 'SELECT * FROM persistent_intent_lab.receipts;', '42501', 'verifier cannot read raw receipts')
        deny(stepup_role, consume_intent(intent_fixture,1800,1801), '23514', 'unregistered intent denied')
        deny(intent_role, register(intent_fixture, digest_override='0'*64), '23514', 'wrong canonical hash denied')
        deny(intent_role, register(intent_fixture, context_override=b'altered'), '23514', 'context bytes not bound to intent denied')
        deny(intent_role, register(intent_fixture, permit=1701), '23514', 'permit substitution denied')
        deny(intent_role, register(intent_fixture, op=1601), '23514', 'operation substitution denied')
        deny(intent_role, register(intent_fixture, epoch=6), '23514', 'stale epoch denied')
        deny(intent_role, register(intent_fixture, expires=intent_fixture['expires']-1), '23514', 'expiry substitution denied')
        deny(intent_role, register(fixture(1602,1702,age=20)), '23514', 'late registration denied')
        deny(intent_role, register(fixture(1603,1703,lifetime=301)), '23514', 'overlong intent denied')
        intent_fixture = fixture(1600,1700)
        ok(intent_role, rollback_probe_sql("SET LOCAL synchronous_commit=off;", register(intent_fixture),
           "SHOW synchronous_commit;"),
           't\non', 'registration forces synchronous commit')
        ok('postgres','SELECT count(*) FROM persistent_intent_lab.intents;', '0', 'rollback leaves no intent')
        intent_fixture = fixture(1600,1700)
        ok(intent_role, register(intent_fixture), 't', 'persistent intent committed')
        deny(intent_role, register(intent_fixture), '23505', 'duplicate registration denied')
        deny(intent_role, register(fixture(1604,1600)), '23505', 'cross-type reference replay denied')
        ok(stepup_role, start_intent(intent_fixture,1800,'OWNER',1850), case_label='persistent owner challenge')
        ok(stepup_role, event(1800,110,1850,1860), '', 'persistent owner event')
        ok(stepup_role, start_intent(intent_fixture,1801,'APPROVER',1851), case_label='persistent approver challenge')
        ok(stepup_role, event(1801,102,1851,1861), '', 'persistent approver event')
        deny(stepup_role, consume_intent(intent_fixture,1800,1801,permit=1701), '23514', 'wrong permit denied at consume')
        deny(stepup_role, consume_intent(intent_fixture,1800,1801,consume_digest_override='e'*64), '23514', 'wrong digest denied at consume')
        deny(stepup_role, consume_intent(intent_fixture,1801,1800), '23514', 'swapped events denied')
        ok(stepup_role, rollback_probe_sql("SET LOCAL synchronous_commit=off;", consume_intent(intent_fixture,1800,1801),
           "SHOW synchronous_commit;"), '7\non', 'consumption forces synchronous commit')
        ok('postgres', f"SELECT count(*) FROM step_up_lab.consumptions WHERE operation_id='{ident(1600)}';",
           '0', 'rollback leaves no consumed events')
        ok('postgres', 'SELECT count(*) FROM persistent_intent_lab.receipts;', '0', 'rollback leaves no receipt')
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            attempts = list(pool.map(lambda _: raw(stepup_role, consume_intent(intent_fixture,1800,1801)), range(2)))
        if sum(p.returncode == 0 and p.stdout.strip() == '7' for p in attempts) != 1 or \
                sum(p.returncode != 0 and '23505:' in p.stderr for p in attempts) != 1:
            raise AssertionError('Concurrent persistent consumption failed: ' + str(attempts))
        count += 1
        print('PASS persistent consumption: exactly one winner', flush=True)
        ok('postgres', "SELECT count(*) FROM persistent_intent_lab.receipts r JOIN step_up_lab.consumptions c"
           " ON c.operation_id=r.operation_id AND c.owner_event=r.owner_event AND c.approver_event=r.approver_event;",
           '1', 'receipt and consumption commit together')
        deny(stepup_role, consume_intent(intent_fixture,1800,1801), '23505', 'receipt replay denied')
        deny('postgres', rollback_probe_sql('SET ROLE safeai_idbind_owner;', 'TRUNCATE persistent_intent_lab.receipts;'), '42501', 'immutable receipt')
        # Even a no-op bulk UPDATE must be rejected by the immutable-history guard.
        # Intentional whole-table denial probe; rollback and SQLSTATE are checked.
        # noinspection SqlWithoutWhere
        deny('postgres', rollback_probe_sql('SET ROLE safeai_idbind_owner;', 'UPDATE persistent_intent_lab.intents SET digest=digest;'), '42501', 'immutable intent')
        late = fixture(1610,1710)
        ok(stepup_role, start_intent(late,1810,'OWNER',1870), case_label='legacy challenge before registration')
        deny(intent_role, register(late), '23514', 'cannot register after challenge')
        legacy = fixture(1611,1711)
        ok(intent_role, register(legacy),'t','register intent for legacy bypass test')
        ok(stepup_role, start_intent(legacy,1811,'OWNER',1871), case_label='legacy owner challenge')
        ok(stepup_role, event(1811,110,1871,1881),'','legacy owner event')
        ok(stepup_role, start_intent(legacy,1812,'APPROVER',1872), case_label='legacy approver challenge')
        ok(stepup_role, event(1812,102,1872,1882),'','legacy approver event')
        ok(stepup_role, consume(1611,1811,1812,legacy['digest']),'7','legacy consumption burns events')
        deny(stepup_role, consume_intent(legacy,1811,1812),'23505','legacy consumption cannot mint persistent receipt')
        ok('postgres','SELECT count(*) FROM persistent_intent_lab.receipts;','1','legacy path created no receipt')
        expired = fixture(1612,1712,age=30,lifetime=10)
        ok('postgres', "INSERT INTO persistent_intent_lab.intents VALUES ("
           f"'{ident(expired['op'])}','{ident(expired['permit'])}','{expired['digest']}',"
           f"decode('{expired['intent'].hex()}','hex'),decode('{expired['context'].hex()}','hex'),"
           f"'{ident(10)}','{ident(2)}',7,to_timestamp({expired['created']}),"
           f"to_timestamp({expired['created']+1}),to_timestamp({expired['expires']}));", '', 'expired intent fixture')
        deny(stepup_role,consume_intent(expired,1800,1801),'23514','expired intent denied')
        if opts.jdbc_v3:
            # Real pgJDBC and real registry. Only this disposable runner creates the
            # synthetic authority/manifest fixture. The privileged observer is test-only.
            driver = target / 'lib/postgresql-42.7.15.jar'
            harness = target / 'test-classes/ru/safeai/attestation/LabSourceEvidenceV3JdbcIT.class'
            if not driver.is_file() or not harness.is_file():
                raise RuntimeError('Missing reviewed JDBC driver or V3 test classes')
            passwords = {role: secrets.token_urlsafe(32) for role in (R, intent_role, stepup_role)}
            env = dict(os.environ, SAFEAI_V3_IT_URL=f'jdbc:postgresql://127.0.0.1:{loopback_port(container)}/{DB}',
                       SAFEAI_V3_IT_READER=passwords[R], SAFEAI_V3_IT_AUTHOR=passwords[intent_role],
                       SAFEAI_V3_IT_VERIFIER=passwords[stepup_role])
            def java_case(java_mode: str, java_fixture: IntentFixture, owner_event: int, approver_event: int) -> None:
                java_result = subprocess.run([opts.java, '-cp', classpath, 'ru.safeai.attestation.LabSourceEvidenceV3JdbcIT',
                                         java_mode, str(java_fixture['op']), str(java_fixture['permit']), str(java_fixture['created']),
                                         str(owner_event), str(approver_event)], env=env, stdin=subprocess.DEVNULL,
                                        capture_output=True, text=True, timeout=60)
                if java_mode == 'crash-after-close':
                    if java_result.returncode != 73 or java_result.stdout.strip():
                        raise AssertionError('Disposable V3 JVM did not terminate at the injected close boundary')
                    return
                if java_result.returncode:
                    # Never print the process environment or credentials.
                    detail = java_result.stderr
                    for secret_value in passwords.values():
                        detail = detail.replace(secret_value, '[REDACTED]')
                    raise AssertionError(f'V3 JDBC case {java_mode} failed: {detail}')
                java_expected = 'REGISTERED ' + java_fixture['digest'] if java_mode == 'register' else 'JDBC V3 CASE PASS: ' + java_mode
                if java_result.stdout.strip() != java_expected:
                    raise AssertionError('Unexpected V3 JDBC result: '+java_mode)
            def seed(seed_role: str, sql: str, seed_expected: str | None = None) -> None:
                seed_result = raw(seed_role, sql)
                if seed_result.returncode or (seed_expected is not None and seed_result.stdout.strip()!=seed_expected):
                    raise AssertionError('V3 disposable fixture failed: '+seed_result.stderr)
            def observe(observed_fixture: IntentFixture, owner_event: int, approver_event: int) -> str:
                # Read-only reconciliation after all application threads/processes ended.
                # Absence here is a test assertion, NOT permission to retry in production.
                op = ident(observed_fixture['op'])
                owner = ident(owner_event)
                approver = ident(approver_event)
                return admin(f"BEGIN READ ONLY; SELECT (SELECT count(*) FROM step_up_lab.consumptions WHERE operation_id='{sql_text(op)}'),"
                             f"(SELECT count(*) FROM persistent_intent_lab.receipts WHERE operation_id='{sql_text(op)}'),"
                             "(SELECT count(*) FROM persistent_intent_lab.receipts r JOIN persistent_intent_lab.intents i USING(operation_id) "
                             f"JOIN step_up_lab.consumptions c USING(operation_id) WHERE r.operation_id='{sql_text(op)}'"
                             f" AND i.permit_id='{sql_text(ident(observed_fixture['permit']))}' AND i.digest='{sql_text(observed_fixture['digest'])}'"
                             f" AND r.owner_event='{sql_text(owner)}' AND r.approver_event='{sql_text(approver)}'"
                             " AND r.owner_event=c.owner_event AND r.approver_event=c.approver_event AND r.consumed_at=c.consumed_at); COMMIT;")
            try:
                for role, password in passwords.items():
                    admin(f"ALTER ROLE {role} LOGIN PASSWORD '{password}';")
                cases = [('valid','1|1|1'),('race2','1|1|1'),('race10','1|1|1'),
                         ('close-fault','1|1|1'),('unavailable','0|0|0'),('nonautocommit','0|0|0'),
                         ('drift','1|1|1'),('swapped','0|0|0'),('legacy','1|0|0'),('rollback','1|1|1'),
                         ('crash-after-close','1|1|1'),('login-denied','0|0|0')]
                for index,(mode,expected) in enumerate(cases):
                    base = 20000+index*20
                    f = fixture(base,base+1)
                    oe,ae = base+2,base+3
                    java_case('register',f,oe,ae)
                    seed(stepup_role,start_intent(f,oe,'OWNER',base+4))
                    seed(stepup_role,event(oe,110,base+4,base+5),'')
                    seed(stepup_role,start_intent(f,ae,'APPROVER',base+6))
                    seed(stepup_role,event(ae,102,base+6,base+7),'')
                    if observe(f,oe,ae) != '0|0|0':
                        raise AssertionError('V3 fixture already consumed')
                    if mode == 'legacy':
                        seed(stepup_role,consume(base,oe,ae,f['digest']),'7')
                    if mode == 'rollback':
                        seed(stepup_role,rollback_probe_sql(consume_intent(f,oe,ae)),'7')
                        if observe(f,oe,ae) != '0|0|0':
                            raise AssertionError('V3 rollback left a partial row')
                    if mode == 'login-denied':
                        admin(f'ALTER ROLE {stepup_role} NOLOGIN;')
                        try:
                            java_case(mode,f,oe,ae)
                        finally:
                            admin(f'ALTER ROLE {stepup_role} LOGIN;')
                    else:
                        java_case(mode,f,oe,ae)
                    if observe(f,oe,ae) != expected:
                        raise AssertionError('V3 reconciliation mismatch: '+mode)
                    if mode == 'crash-after-close':
                        # A separate JVM may only demonstrate rejection of replay.
                        # This is a negative test, never an automatic runtime retry.
                        java_case('replay-only',f,oe,ae)
                        if observe(f,oe,ae) != expected:
                            raise AssertionError('V3 crash replay altered durable state')
                    print('PASS V3 JDBC '+mode+': durable state '+expected,flush=True)
                print('SOURCE EVIDENCE V3 JDBC POSTGRES PASS: 12 checks; disposable DB only',flush=True)
            finally:
                # Clear generated secrets; the surrounding runner destroys the container.
                # Preserve existing test actor login state for the original remaining tests.
                for role in passwords:
                    admin(f'ALTER ROLE {role} PASSWORD NULL;')
        stale = fixture(1620,1720)
        ok(intent_role,register(stale),'t','register before revocation')
        ok(stepup_role,start_intent(stale,1820,'OWNER',1890),case_label='owner before revocation')
        ok(stepup_role,event(1820,110,1890,1895),'','owner event before revocation')
        ok(stepup_role,start_intent(stale,1821,'APPROVER',1891),case_label='approver before revocation')
        ok(stepup_role,event(1821,102,1891,1896),'','approver event before revocation')
        ok(A,revoke(10,1502),'8','revoke persistent owner')
        deny(stepup_role,consume_intent(stale,1820,1821),'23514','revocation denies persistent receipt')
        ok('postgres',f'ALTER ROLE {intent_role} INHERIT;','', 'simulate author drift')
        deny(intent_role,register(fixture(1630,1730)),'42501','unsafe author denied')
        ok('postgres',f'ALTER ROLE {intent_role} NOINHERIT NOLOGIN; ALTER ROLE {stepup_role} NOLOGIN;','', 'disable disposable roles')
        print(f'PERSISTENT INTENT POSTGRES PASS: {count-baseline_count} checks; disposable DB only', flush=True)
        prior = admin("SELECT jsonb_build_array((SELECT jsonb_agg(r ORDER BY permit_id) FROM permit_issuance_lab.reservations r),"
                      "(SELECT jsonb_agg(r ORDER BY ref) FROM permit_issuance_lab.used_refs r));")
        rejected = raw('postgres', migration_sql(5), True)
        check_migration(rejected.returncode != 0 and 'UNSAFE_ATTESTATION_MIGRATION_TARGET' in rejected.stderr,
                        'V5 direct superuser migration denied')
        admin(f"ALTER ROLE {MIGRATOR} LOGIN; ALTER ROLE safeai_permit_outcome_writer LOGIN;")
        try:
            rejected = raw(MIGRATOR, migration_sql(5), True)
            check_migration(rejected.returncode != 0 and 'UNSAFE_ATTESTATION_MIGRATION_TARGET' in rejected.stderr,
                            'V5 rejects pre-enabled outcome role')
        finally:
            admin(f"ALTER ROLE {MIGRATOR} NOLOGIN; ALTER ROLE safeai_permit_outcome_writer NOLOGIN;")
        # V5 must fail closed on unexpected existing ACL/default ACL and roll back all its DDL.
        for grant_sql, revoke_sql, message in (
                ('ALTER DEFAULT PRIVILEGES FOR ROLE safeai_idbind_owner IN SCHEMA permit_issuance_lab GRANT SELECT ON TABLES TO safeai_idbind_reader;',
                 'ALTER DEFAULT PRIVILEGES FOR ROLE safeai_idbind_owner IN SCHEMA permit_issuance_lab REVOKE SELECT ON TABLES FROM safeai_idbind_reader;',
                 'UNSAFE_SIGNING_DEFAULT_ACL'),
                ('GRANT SELECT ON permit_issuance_lab.reservations TO safeai_idbind_reader;',
                 'REVOKE SELECT ON permit_issuance_lab.reservations FROM safeai_idbind_reader;',
                 'UNSAFE_SIGNING_JOURNAL_ACL')):
            admin(grant_sql)
            admin(f'ALTER ROLE {MIGRATOR} LOGIN;')
            try:
                rejected = raw(MIGRATOR, migration_sql(5), True)
                check_migration(rejected.returncode != 0 and message in rejected.stderr
                    and admin("SELECT to_regclass('permit_issuance_lab.signing_starts') IS NULL AND NOT EXISTS "
                              "(SELECT 1 FROM pg_constraint WHERE conname='reservations_permit_digest_uq');") == 't',
                    'V5 ACL drift denied atomically: ' + message)
            finally:
                admin(f'ALTER ROLE {MIGRATOR} NOLOGIN;')
                admin(revoke_sql)
        apply_version(5)
        check_migration(prior == admin("SELECT jsonb_build_array((SELECT jsonb_agg(r ORDER BY permit_id) FROM permit_issuance_lab.reservations r),"
                                       "(SELECT jsonb_agg(r ORDER BY ref) FROM permit_issuance_lab.used_refs r));"),
                        'V5 preserves historical reservations and references')
        check_migration(admin("SELECT (SELECT count(*) FROM permit_issuance_lab.signing_starts)=0 AND "
                              "(SELECT count(*) FROM permit_issuance_lab.signing_outcomes)=0;") == 't',
                        'V5 never fabricates historical outcomes')
        check_migration(admin("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
                              "WHERE n.nspname IN ('identity_binding','step_up_lab','permit_issuance_lab',"
                              "'persistent_intent_lab') AND c.relkind='r' "
                              "AND pg_get_userbyid(c.relowner)='safeai_idbind_owner';") == '14',
                        'all 14 tables owned by NOLOGIN schema owner')
        check_migration(admin("SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid "
                              "JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname IN "
                              "('identity_binding','step_up_lab','permit_issuance_lab','persistent_intent_lab') "
                              "AND NOT t.tgisinternal AND t.tgenabled='A';") == '13',
                        'all thirteen immutable triggers ALWAYS')
        # Runtime roles cannot SET ROLE to the owner or access Flyway history.
        result = raw(R, 'SET ROLE safeai_idbind_owner;')
        check_migration(result.returncode != 0 and '42501:' in result.stderr, 'reader cannot become owner')
        check_migration(admin("SELECT NOT has_schema_privilege('safeai_idbind_reader','attestation_history','USAGE') "
                              "AND NOT has_schema_privilege('safeai_stepup_lab','attestation_history','CREATE');") == 't',
                        'runtime has no migration history access')
        if opts.flyway:
            # Simulate the real existing V5 cluster, where the fresh V6 bootstrap role
            # was never created. Never rerun bootstrap; use the narrow V5 upgrade script.
            upgrade = (BOOTSTRAP.parent / 'upgrade-v5-receipt-reader.sql').read_text(encoding='utf-8')
            rejected = raw('postgres', upgrade, True)
            check_migration(rejected.returncode != 0 and 'UNSAFE_V5_RECEIPT_READER_UPGRADE' in rejected.stderr,
                            'V5 reader upgrade refuses existing role')
            admin('REVOKE CONNECT ON DATABASE safeai_attestation_lab FROM safeai_receipt_reader; DROP ROLE safeai_receipt_reader;')
            admin(f'ALTER ROLE {MIGRATOR} LOGIN;')
            try:
                rejected = raw(MIGRATOR, upgrade, True)
                check_migration(rejected.returncode != 0 and 'UNSAFE_V5_RECEIPT_READER_UPGRADE' in rejected.stderr,
                                'V5 reader upgrade denies unprivileged migrator')
            finally:
                admin(f'ALTER ROLE {MIGRATOR} NOLOGIN;')
            result = raw('postgres', upgrade, True)
            check_migration(result.returncode == 0 and admin("SELECT count(*) FROM pg_roles r WHERE rolname='safeai_receipt_reader' "
                "AND NOT (rolcanlogin OR rolinherit OR rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls) "
                "AND NOT EXISTS (SELECT 1 FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid) "
                "AND has_database_privilege(r.oid,current_database(),'CONNECT') "
                "AND NOT has_database_privilege(r.oid,current_database(),'CREATE,TEMP') "
                "AND NOT EXISTS (SELECT 1 FROM pg_namespace n WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema' "
                "AND has_schema_privilege(r.oid,n.oid,'USAGE,CREATE'));") == '1',
                            'V5 reader upgrade provisions only NOLOGIN CONNECT role')
        # 3d.2a: a separate role can observe only an exact committed receipt.
        receipt_role = 'safeai_receipt_reader'
        receipt_fn = 'persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid)'
        receipt_base = count
        ok('postgres', f"SELECT NOT rolcanlogin FROM pg_roles WHERE rolname='{receipt_role}';", 't', 'receipt reader initially NOLOGIN')
        rejected = raw('postgres', migration_sql(6), True)
        if rejected.returncode == 0 or 'UNSAFE_ATTESTATION_MIGRATION_TARGET' not in rejected.stderr:
            raise AssertionError('V6 accepted direct superuser migration')
        count += 1
        print('PASS DENIED V6 direct superuser migration denied', flush=True)
        admin(f'ALTER ROLE {MIGRATOR} LOGIN; ALTER ROLE {receipt_role} LOGIN;')
        try:
            rejected = raw(MIGRATOR, migration_sql(6), True)
            if rejected.returncode == 0 or 'UNSAFE_ATTESTATION_MIGRATION_TARGET' not in rejected.stderr:
                raise AssertionError('V6 accepted pre-enabled reader')
            count += 1
            print('PASS DENIED V6 pre-enabled reader', flush=True)
        finally:
            admin(f'ALTER ROLE {MIGRATOR} NOLOGIN; ALTER ROLE {receipt_role} NOLOGIN;')
        admin(f'GRANT SELECT ON persistent_intent_lab.receipts TO {receipt_role}; ALTER ROLE {MIGRATOR} LOGIN;')
        try:
            rejected = raw(MIGRATOR, migration_sql(6), True)
            if (rejected.returncode == 0 or 'UNSAFE_RECEIPT_READER_ACL' not in rejected.stderr
                    or admin(f"SELECT to_regprocedure('{receipt_fn}') IS NULL;") != 't'):
                raise AssertionError('V6 accepted reader ACL drift or left partial DDL')
            count += 1
            print('PASS DENIED V6 pre-existing direct table grant', flush=True)
        finally:
            admin(f'ALTER ROLE {MIGRATOR} NOLOGIN; REVOKE SELECT ON persistent_intent_lab.receipts FROM {receipt_role};')
        # Kind-sensitive ACL checks must ignore indexes, inspect real sequences,
        # and deny sequence grants even without USAGE on the sequence's schema.
        admin('CREATE SEQUENCE public.safeai_acl_kind_probe;')
        admin(f'GRANT USAGE ON SEQUENCE public.safeai_acl_kind_probe TO {receipt_role}; ALTER ROLE {MIGRATOR} LOGIN;')
        try:
            rejected = raw(MIGRATOR, migration_sql(6), True)
            if (rejected.returncode == 0 or 'UNSAFE_RECEIPT_READER_ACL' not in rejected.stderr
                    or admin(f"SELECT to_regprocedure('{receipt_fn}') IS NULL;") != 't'):
                raise AssertionError('V6 accepted sequence ACL drift or left partial DDL: '+rejected.stderr)
            count += 1
            print('PASS DENIED V6 pre-existing sequence grant', flush=True)
        finally:
            admin(f'ALTER ROLE {MIGRATOR} NOLOGIN; REVOKE USAGE ON SEQUENCE public.safeai_acl_kind_probe FROM {receipt_role};')
        admin(f'ALTER ROLE {MIGRATOR} LOGIN;')
        try:
            rejected = raw(MIGRATOR, migration_sql(6))
            if (rejected.returncode == 0 or 'EXPECTED_TRANSACTIONAL_OWNER_ROLE' not in rejected.stderr
                    or admin(f"SELECT to_regprocedure('{receipt_fn}') IS NULL;") != 't'):
                raise AssertionError('V6 accepted nontransactional DDL or left partial DDL')
            count += 1
            print('PASS DENIED V6 nontransactional DDL', flush=True)
            admin('ALTER DEFAULT PRIVILEGES FOR ROLE safeai_idbind_owner IN SCHEMA persistent_intent_lab '
                  'GRANT EXECUTE ON FUNCTIONS TO safeai_idbind_reader;')
            try:
                rejected = raw(MIGRATOR, migration_sql(6), True)
                if (rejected.returncode == 0 or 'UNSAFE_RECEIPT_DEFAULT_ACL' not in rejected.stderr
                        or admin(f"SELECT to_regprocedure('{receipt_fn}') IS NULL;") != 't'):
                    raise AssertionError('V6 accepted default ACL drift or left partial DDL')
                count += 1
                print('PASS DENIED V6 default ACL drift rolls back', flush=True)
            finally:
                admin('ALTER DEFAULT PRIVILEGES FOR ROLE safeai_idbind_owner IN SCHEMA persistent_intent_lab '
                      'REVOKE EXECUTE ON FUNCTIONS FROM safeai_idbind_reader;')
        finally:
            admin(f'ALTER ROLE {MIGRATOR} NOLOGIN;')
        before_receipts = admin("SELECT coalesce(jsonb_agg(r ORDER BY operation_id),'[]'::jsonb) FROM persistent_intent_lab.receipts r;")
        apply_version(6)
        ok('postgres', "SELECT coalesce(jsonb_agg(r ORDER BY operation_id),'[]'::jsonb) FROM persistent_intent_lab.receipts r;", before_receipts, 'V6 preserves historical receipts')
        ok('postgres', f"SELECT NOT EXISTS (SELECT 1 FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a WHERE p.oid='{receipt_fn}'::regprocedure AND a.grantee=0);", 't', 'receipt function not PUBLIC')
        ok('postgres', f'ALTER ROLE {receipt_role} LOGIN; ALTER ROLE {intent_role} LOGIN; ALTER ROLE {stepup_role} LOGIN;', '', 'enable disposable receipt test actors')
        deny(receipt_role, 'SELECT * FROM persistent_intent_lab.receipts;', '42501', 'reader cannot read raw receipts')
        deny(receipt_role, 'SELECT * FROM persistent_intent_lab.intents;', '42501', 'reader cannot read raw intents')
        deny(receipt_role, 'SELECT * FROM step_up_lab.events;', '42501', 'reader cannot read raw events')
        deny(receipt_role, 'SELECT * FROM identity_binding.bindings;', '42501', 'reader cannot read raw bindings')
        deny(receipt_role, 'CREATE TEMP TABLE forbidden(id int);', '42501', 'receipt reader no TEMP')
        deny(receipt_role, 'CREATE TABLE persistent_intent_lab.forbidden(id int);', '42501', 'receipt reader no CREATE')
        deny(receipt_role, 'SET ROLE safeai_idbind_owner;', '42501', 'receipt reader cannot become owner')
        deny(receipt_role, register(intent_fixture), '42501', 'reader cannot register')
        deny(receipt_role, consume_intent(intent_fixture,1800,1801), '42501', 'reader cannot consume')
        deny(intent_role, read_only(receipt_read(intent_fixture,1800,1801)), '42501', 'author cannot independently read')
        deny(stepup_role, read_only(receipt_read(intent_fixture,1800,1801)), '42501', 'step-up cannot independently read')
        deny(receipt_role, receipt_read(intent_fixture,1800,1801), '42501', 'read-write transaction denied')
        deny(receipt_role, sql_batch('BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;', receipt_read(intent_fixture,1800,1801)), '42501', 'stale transaction isolation denied')
        deny(receipt_role, sql_batch('BEGIN ISOLATION LEVEL SERIALIZABLE READ ONLY;', receipt_read(intent_fixture,1800,1801)), '42501', 'serializable transaction denied')
        ok(receipt_role, read_only(receipt_read(intent_fixture,1800,1801)), '0', 'old epoch and revoked binding denied')
        ok('postgres', f'GRANT SELECT ON persistent_intent_lab.receipts TO {receipt_role};', '', 'simulate receipt table ACL drift')
        deny(receipt_role, read_only(receipt_read(intent_fixture,1800,1801)), '42501', 'reader raw ACL drift denied')
        ok('postgres', f'REVOKE SELECT ON persistent_intent_lab.receipts FROM {receipt_role};', '', 'restore receipt ACL')
        admin(f'GRANT USAGE ON SEQUENCE public.safeai_acl_kind_probe TO {receipt_role};')
        try:
            deny(receipt_role, read_only(receipt_read(intent_fixture,1800,1801)), '42501', 'reader sequence ACL drift denied')
        finally:
            admin(f'REVOKE USAGE ON SEQUENCE public.safeai_acl_kind_probe FROM {receipt_role};')
        ok(receipt_role, read_only(receipt_read(intent_fixture,1800,1801)), '0', 'reader recovers with clean sequence ACL and indexes present')
        ok('postgres', f'ALTER ROLE {receipt_role} INHERIT;', '', 'simulate receipt role drift')
        deny(receipt_role, read_only(receipt_read(intent_fixture,1800,1801)), '42501', 'reader role drift denied')
        ok('postgres', f'ALTER ROLE {receipt_role} NOINHERIT;', '', 'restore receipt role')
        # Privileged test-only ACL changes; every mutation is reversed even on failure.
        for grant, revoke_sql, label in (
                (f'GRANT SELECT(operation_id) ON persistent_intent_lab.receipts TO {receipt_role};',
                 f'REVOKE SELECT(operation_id) ON persistent_intent_lab.receipts FROM {receipt_role};', 'column ACL drift'),
                (f'GRANT USAGE ON SCHEMA public TO {receipt_role};',
                 f'REVOKE USAGE ON SCHEMA public FROM {receipt_role};', 'foreign schema ACL drift'),
                (f'GRANT USAGE ON SCHEMA persistent_intent_lab TO {receipt_role} WITH GRANT OPTION;',
                 f'REVOKE GRANT OPTION FOR USAGE ON SCHEMA persistent_intent_lab FROM {receipt_role};', 'schema delegation drift'),
                (f'GRANT EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) TO {receipt_role} WITH GRANT OPTION;',
                 f'REVOKE GRANT OPTION FOR EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) FROM {receipt_role};', 'function delegation drift'),
                (f'GRANT EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) TO {intent_role};',
                 f'REVOKE EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) FROM {intent_role};', 'unexpected function grantee'),
                ('GRANT EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) TO PUBLIC;',
                 'REVOKE EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) FROM PUBLIC;', 'PUBLIC function drift')):
            admin(grant)
            try:
                deny(receipt_role, read_only(receipt_read(intent_fixture,1800,1801)), '42501', label+' denied')
            finally:
                admin(revoke_sql)

        ok(P, propose(11,111,201,301,1503), '8', 'fresh owner for receipt reader')
        ok(A, approve(11,1504), '9', 'approve receipt reader owner')
        def fresh_receipt(op: int, permit: int, fresh_owner_event: int, fresh_approver_event: int, nonce_seed: int, *, legacy_only: bool = False,
                          consume_now: bool = True, epoch: int = 9) -> IntentFixture:
            fresh_fixture = fixture(op,permit,epoch=epoch,owner=(11,111,9,301))
            # Setup must succeed; not counted as separate acceptance checks.
            for receipt_actor, sql in ((intent_role,register(fresh_fixture)), (stepup_role,start_intent(fresh_fixture,fresh_owner_event,'OWNER',nonce_seed)),
                               (stepup_role,event(fresh_owner_event,111,nonce_seed,nonce_seed+1)), (stepup_role,start_intent(fresh_fixture,fresh_approver_event,'APPROVER',nonce_seed+2)),
                               (stepup_role,event(fresh_approver_event,102,nonce_seed+2,nonce_seed+3))):
                fresh_result = raw(receipt_actor,sql)
                if fresh_result.returncode:
                    raise AssertionError('Receipt fixture failed: '+fresh_result.stderr)
            if consume_now:
                consume_sql = consume(op,fresh_owner_event,fresh_approver_event,fresh_fixture['digest']) if legacy_only else consume_intent(fresh_fixture,fresh_owner_event,fresh_approver_event)
                fresh_result = raw(stepup_role,consume_sql)
                if fresh_result.returncode or fresh_result.stdout.strip()!=str(epoch):
                    raise AssertionError('Receipt fixture consumption failed: '+fresh_result.stderr)
            return fresh_fixture
        legacy_read = fresh_receipt(21000,21001,21002,21003,21100,legacy_only=True)
        ok(receipt_role, read_only(receipt_read(legacy_read,21002,21003)), '0', 'legacy consumption not a receipt')
        fresh = fresh_receipt(22000,22001,22002,22003,22100,consume_now=False)
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003)), '0', 'unconsumed events not a receipt')
        # A separate transaction holds a real uncommitted receipt. The reader must
        # see no row while the writer is alive, not merely after rollback.
        # No production database, no triggers disabled, no mock transaction.
        writer_sql = rollback_probe_sql(consume_intent(fresh,22002,22003), 'SELECT pg_sleep(10);')
        sleeping = ("SELECT count(*) FROM pg_stat_activity WHERE usename="+q(stepup_role)
                    +" AND wait_event_type='Timeout' AND wait_event='PgSleep';")
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            writer = pool.submit(raw,stepup_role,writer_sql)
            stop = time.monotonic()+8
            while admin(sleeping) != '1':
                if writer.done() or time.monotonic()>=stop:
                    raise AssertionError('Writer did not reach uncommitted receipt barrier')
                time.sleep(0.1)
            ok(receipt_role, read_only(receipt_read(fresh,22002,22003)), '0', 'uncommitted receipt invisible to independent reader')
            if admin(sleeping) != '1':
                raise AssertionError('Writer left barrier before visibility assertion completed')
            rolled_back = writer.result(timeout=30)
            if rolled_back.returncode:
                raise AssertionError('Uncommitted receipt fixture failed: '+rolled_back.stderr)
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003)), '0', 'independent read remains empty after writer rollback')

        ok(stepup_role, rollback_probe_sql(consume_intent(fresh,22002,22003)), '9', 'rollback receipt fixture')
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003)), '0', 'rolled back receipt invisible')
        ok(stepup_role, consume_intent(fresh,22002,22003), '9', 'commit receipt fixture')
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003)), '1', 'exact committed receipt visible')
        exact = receipt_read(fresh,22002,22003).replace('count(*)',
            f"canonical_intent=decode('{fresh['intent'].hex()}','hex') AND canonical_context=decode('{fresh['context'].hex()}','hex') "
            f"AND intent_digest='{fresh['digest']}' AND operation_id='{ident(22000)}' AND permit_id='{ident(22001)}' "
            f"AND owner_event='{ident(22002)}' AND approver_event='{ident(22003)}' "
            f"AND owner_binding='{ident(11)}' AND approver_binding='{ident(2)}' "
            f"AND owner_issuer={q(ISSUER)} AND approver_issuer={q(ISSUER)} AND owner_subject='{ident(111)}' AND approver_subject='{ident(102)}' "
            f"AND owner_organization='{ident(201)}' AND approver_organization='{ident(201)}' "
            f"AND owner_user='{ident(301)}' AND approver_user='{ident(302)}' AND owner_enrolled_epoch=9 AND approver_enrolled_epoch=2 "
            f"AND created_at=to_timestamp({fresh['created']}) AND expires_at=to_timestamp({fresh['expires']}) "
            "AND registry_epoch=9 AND created_at<=owner_authenticated_at AND owner_authenticated_at<=approver_authenticated_at "
            "AND approver_authenticated_at<=consumed_at AND consumed_at<=observed_at AND observed_at<source_deadline "
            "AND source_deadline=least(expires_at,consumed_at+interval '15 seconds')")
        ok(receipt_role, read_only(exact), 't', 'receipt canonical bytes actors epoch and deadline exact')
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003,permit=22004)), '0', 'permit substitution denied')
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003,op=22004)), '0', 'operation substitution denied')
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003,receipt_digest_override='e'*64)), '0', 'digest substitution denied')
        ok(receipt_role, read_only(receipt_read(fresh,22003,22002)), '0', 'event substitution denied')
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003,op=0)), '0', 'nil operation denied')
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003,receipt_digest_override='A'*64)), '0', 'noncanonical digest denied')
        ok(receipt_role, read_only(receipt_read(fresh,22002,22002)), '0', 'duplicate event denied')
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003).replace(q(fresh['digest']),'NULL')), '0', 'null digest denied')

        fingerprint = admin("SELECT jsonb_build_array((SELECT jsonb_agg(r ORDER BY operation_id) FROM persistent_intent_lab.receipts r),(SELECT jsonb_agg(c ORDER BY operation_id) FROM step_up_lab.consumptions c));")
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003)), '1', 'repeat observation does not consume')
        ok('postgres', "SELECT jsonb_build_array((SELECT jsonb_agg(r ORDER BY operation_id) FROM persistent_intent_lab.receipts r),(SELECT jsonb_agg(c ORDER BY operation_id) FROM step_up_lab.consumptions c));", fingerprint, 'repeat observation leaves ledger unchanged')
        time.sleep(15.1)
        ok(receipt_role, read_only(receipt_read(fresh,22002,22003)), '0', 'expired receipt denied without epoch change')
        epoch_receipt = fresh_receipt(22500,22501,22502,22503,22600)
        ok(receipt_role, read_only(receipt_read(epoch_receipt,22502,22503)), '1', 'fresh receipt before unrelated registry change')
        ok(P, propose(12,112,201,999999,1506), '9', 'propose unrelated binding')
        ok(A, approve(12,1507), '10', 'unrelated enrollment advances epoch')
        ok(receipt_role, read_only(receipt_read(epoch_receipt,22502,22503)), '0', 'old epoch denied even though both bindings remain active')
        ok('postgres', f"SELECT clock_timestamp()<r.consumed_at+interval '15 seconds' AND NOT EXISTS "
           f"(SELECT 1 FROM identity_binding.revocations WHERE binding_id IN ('{ident(11)}','{ident(2)}')) "
           f"FROM persistent_intent_lab.receipts r WHERE r.operation_id='{ident(22500)}';", 't', 'epoch denial isolated from revocation and expiry')
        revocable = fresh_receipt(23000,23001,23002,23003,23100,epoch=10)
        ok(receipt_role, read_only(receipt_read(revocable,23002,23003)), '1', 'fresh receipt before revocation')
        # Use a new statement after revocation while the same receipt is still fresh.
        ok(A,revoke(11,1505),'11','revoke receipt owner')
        ok(receipt_role, read_only(receipt_read(revocable,23002,23003)), '0', 'revoked receipt denied')
        ok('postgres', f"SELECT clock_timestamp()<consumed_at+interval '15 seconds' FROM persistent_intent_lab.receipts WHERE operation_id='{ident(23000)}';", 't', 'revocation tested before receipt deadline')
        admin('ALTER FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) RESET lock_timeout;')
        try:
            deny(receipt_role, read_only(receipt_read(revocable,23002,23003)), '42501', 'receipt reader missing lock bound denied')
        finally:
            admin("ALTER FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) SET lock_timeout='2s';")
        ok('postgres', f"SELECT 'lock_timeout=2s'=ANY(proconfig) FROM pg_proc WHERE oid='{receipt_fn}'::regprocedure;", 't', 'receipt reader lock bound restored')
        ok('postgres', f'ALTER ROLE {receipt_role} NOLOGIN; ALTER ROLE {intent_role} NOLOGIN; ALTER ROLE {stepup_role} NOLOGIN;', '', 'disable disposable receipt actors')
        print(f'PERSISTENT RECEIPT READER POSTGRES PASS: {count-receipt_base} checks; disposable DB only', flush=True)
        # V7 is additive: test the V5 -> V6 -> V7 upgrade, never rewrite the V5 file.
        signing_base = count
        writer_role = 'safeai_permit_outcome_writer'
        verifier_role = 'safeai_permit_outcome_verifier'
        reconciler_role = 'safeai_permit_reconciler'
        signing_roles = (issuer_role, writer_role, verifier_role, reconciler_role)
        confirm_fn = 'permit_issuance_lab.confirm_signing_start(uuid,text,uuid,text)'
        ledger_query = ("SELECT jsonb_build_array((SELECT jsonb_agg(r ORDER BY permit_id) FROM permit_issuance_lab.reservations r),"
                        "(SELECT jsonb_agg(r ORDER BY ref) FROM permit_issuance_lab.used_refs r),"
                        "(SELECT jsonb_agg(r ORDER BY permit_id) FROM permit_issuance_lab.signing_starts r),"
                        "(SELECT jsonb_agg(r ORDER BY permit_id) FROM permit_issuance_lab.signing_outcomes r));")
        previous_ledger = admin(ledger_query)
        previous_function = admin(f"SELECT md5(pg_get_functiondef('{confirm_fn}'::regprocedure));")
        rejected = raw('postgres', migration_sql(7), True)
        if rejected.returncode == 0 or 'UNSAFE_ATTESTATION_MIGRATION_TARGET' not in rejected.stderr:
            raise AssertionError('V7 accepted direct superuser migration')
        count += 1
        print('PASS DENIED V7 direct superuser migration', flush=True)
        admin(f'ALTER ROLE {MIGRATOR} LOGIN; ALTER ROLE {writer_role} LOGIN;')
        try:
            rejected = raw(MIGRATOR, migration_sql(7), True)
            if rejected.returncode == 0 or 'UNSAFE_ATTESTATION_MIGRATION_TARGET' not in rejected.stderr:
                raise AssertionError('V7 accepted enabled writer')
            count += 1
            print('PASS DENIED V7 enabled runtime writer', flush=True)
        finally:
            admin(f'ALTER ROLE {writer_role} NOLOGIN; ALTER ROLE {MIGRATOR} NOLOGIN;')
        admin(f'ALTER ROLE {writer_role} LOGIN;')
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            active = pool.submit(raw,writer_role,"SET application_name='safeai-v7-upgrade-open'; SELECT pg_sleep(6);")
            stop = time.monotonic()+4
            while admin("SELECT count(*) FROM pg_stat_activity WHERE application_name='safeai-v7-upgrade-open' AND wait_event='PgSleep';")!='1':
                if active.done() or time.monotonic()>=stop:
                    raise AssertionError('Expected open writer session before V7')
                time.sleep(0.05)
            admin(f'ALTER ROLE {writer_role} NOLOGIN; ALTER ROLE {MIGRATOR} LOGIN;')
            try:
                rejected = raw(MIGRATOR, migration_sql(7), True)
                if rejected.returncode == 0 or 'UNSAFE_ATTESTATION_MIGRATION_TARGET' not in rejected.stderr or active.done():
                    raise AssertionError('V7 did not reject a still-open NOLOGIN writer session')
                count += 1
                print('PASS DENIED V7 open NOLOGIN writer session', flush=True)
            finally:
                admin(f'ALTER ROLE {MIGRATOR} NOLOGIN;')
            if active.result(timeout=10).returncode:
                raise AssertionError('Open writer fixture failed')
        admin(f'ALTER ROLE {MIGRATOR} LOGIN;')
        try:
            rejected = raw(MIGRATOR, migration_sql(7))
            if rejected.returncode == 0 or 'EXPECTED_TRANSACTIONAL_OWNER_ROLE' not in rejected.stderr:
                raise AssertionError('V7 accepted nontransactional DDL')
            count += 1
            print('PASS DENIED V7 nontransactional DDL', flush=True)
            admin('GRANT SELECT ON permit_issuance_lab.signing_starts TO safeai_idbind_reader;')
            try:
                rejected = raw(MIGRATOR, migration_sql(7), True)
                if rejected.returncode == 0 or 'UNSAFE_SIGNING_JOURNAL_ACL' not in rejected.stderr:
                    raise AssertionError('V7 accepted pre-existing journal ACL drift')
                count += 1
                print('PASS DENIED V7 pre-existing journal ACL drift', flush=True)
            finally:
                admin('REVOKE SELECT ON permit_issuance_lab.signing_starts FROM safeai_idbind_reader;')
        finally:
            admin(f'ALTER ROLE {MIGRATOR} NOLOGIN;')
        ok('postgres', f"SELECT md5(pg_get_functiondef('{confirm_fn}'::regprocedure));", previous_function,
           'rejected V7 migrations preserved old function')
        ok('postgres', ledger_query, previous_ledger, 'rejected V7 migrations preserved ledger')
        apply_version(7)
        ok('postgres', ledger_query, previous_ledger, 'V7 preserves all historical journal rows')
        ok('postgres', f"SELECT md5(pg_get_functiondef('{confirm_fn}'::regprocedure))<>'{previous_function}';", 't',
           'V7 replaced confirmation function')
        ok('postgres', ' '.join(f'ALTER ROLE {r} LOGIN;' for r in signing_roles), '', 'enable disposable V7 actors')
        # All new entry checks fail closed even before any reservation can be written.
        admin('GRANT SELECT ON permit_issuance_lab.signing_starts TO safeai_idbind_reader;')
        try:
            deny(issuer_role, reserve(30000), '42501', 'reserve denies drift anywhere in signing journal')
        finally:
            admin('REVOKE SELECT ON permit_issuance_lab.signing_starts FROM safeai_idbind_reader;')
        admin('ALTER FUNCTION permit_issuance_lab.confirm_signing_start(uuid,text,uuid,text) RESET lock_timeout;')
        try:
            deny(writer_role, 'SELECT permit_issuance_lab.confirm_signing_start(NULL,NULL,NULL,NULL);',
                 '42501', 'confirmation rejects missing lock bound')
            deny(issuer_role, reserve(30000), '42501', 'reserve rejects another function configuration drift')
        finally:
            admin("ALTER FUNCTION permit_issuance_lab.confirm_signing_start(uuid,text,uuid,text) SET lock_timeout='2s';")
        for grant, undo, label in (
                (f'GRANT USAGE ON SCHEMA persistent_intent_lab TO {writer_role};',
                 f'REVOKE USAGE ON SCHEMA persistent_intent_lab FROM {writer_role};','foreign schema access'),
                (f'GRANT SELECT(operation_id) ON persistent_intent_lab.receipts TO {verifier_role};',
                 f'REVOKE SELECT(operation_id) ON persistent_intent_lab.receipts FROM {verifier_role};','foreign column access'),
                (f'GRANT EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) TO {reconciler_role};',
                 f'REVOKE EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) FROM {reconciler_role};','foreign function access')):
            admin(grant)
            try:
                deny(issuer_role, reserve(30000), '42501', 'reserve denies signing role '+label)
            finally:
                admin(undo)
        admin(f'GRANT USAGE ON SEQUENCE public.safeai_acl_kind_probe TO {writer_role};')
        try:
            deny(issuer_role, reserve(30000), '42501', 'reserve denies signing role sequence ACL drift')
        finally:
            admin(f'REVOKE USAGE ON SEQUENCE public.safeai_acl_kind_probe FROM {writer_role};')
            admin('DROP SEQUENCE public.safeai_acl_kind_probe;')
        # Names/types alone did not detect a replaced key. No signing rows exist
        # at this point; only the real disposable migration/test DB is mutated.
        reviewed_nonce_key = (
            'ALTER TABLE permit_issuance_lab.signing_starts DROP CONSTRAINT signing_start_nonce_binding_fk, '
            'ADD CONSTRAINT signing_start_nonce_binding_fk FOREIGN KEY (permit_id,request_nonce) '
            'REFERENCES permit_issuance_lab.used_refs(permit_id,ref);')
        for altered_sql, reviewed_sql, label in (
                ('ALTER TABLE permit_issuance_lab.signing_starts DROP CONSTRAINT signing_start_nonce_binding_fk, '
                 'ADD CONSTRAINT signing_start_nonce_binding_fk FOREIGN KEY (request_nonce,permit_id) '
                 'REFERENCES permit_issuance_lab.used_refs(permit_id,ref);',
                 reviewed_nonce_key, 'same-name foreign key with different local columns'),
                ('ALTER TABLE permit_issuance_lab.signing_starts DROP CONSTRAINT signing_start_nonce_binding_fk, '
                 'ADD CONSTRAINT signing_start_nonce_binding_fk FOREIGN KEY (permit_id,request_nonce) '
                 'REFERENCES permit_issuance_lab.used_refs(permit_id,ref) ON DELETE CASCADE;',
                 reviewed_nonce_key, 'same-name foreign key with cascading deletion'),
                ('ALTER TABLE permit_issuance_lab.signing_starts DROP CONSTRAINT signing_start_nonce_binding_fk, '
                 'ADD CONSTRAINT signing_start_nonce_binding_fk FOREIGN KEY (permit_id,request_nonce) '
                 'REFERENCES permit_issuance_lab.used_refs(permit_id,ref) DEFERRABLE INITIALLY DEFERRED;',
                 reviewed_nonce_key, 'same-name deferred foreign key'),
                ('ALTER TABLE permit_issuance_lab.signing_starts DROP CONSTRAINT signing_starts_request_nonce_key, '
                 'ADD CONSTRAINT signing_starts_request_nonce_key UNIQUE (started_at);',
                 'ALTER TABLE permit_issuance_lab.signing_starts DROP CONSTRAINT signing_starts_request_nonce_key, '
                 'ADD CONSTRAINT signing_starts_request_nonce_key UNIQUE (request_nonce);',
                 'same-name unique key on wrong column')):
            admin(altered_sql)
            try:
                deny(issuer_role, reserve(30000), '42501', 'reserve denies '+label)
            finally:
                admin(reviewed_sql)
        # Disable just one INTERNAL FK trigger, leaving all four public
        # append-only triggers untouched. An administrator may do this during
        # maintenance; ordinary signing roles cannot.
        trigger = admin("SELECT format('%I',t.tgname) FROM pg_trigger t JOIN pg_constraint k ON k.oid=t.tgconstraint "
                        "WHERE k.conrelid='permit_issuance_lab.signing_starts'::regclass "
                        "AND k.conname='signing_start_nonce_binding_fk' AND t.tgisinternal "
                        "AND t.tgrelid=k.conrelid ORDER BY t.tgname LIMIT 1;")
        if not trigger or '\n' in trigger:
            raise AssertionError('Expected one internal FK trigger fixture')
        admin(f'ALTER TABLE permit_issuance_lab.signing_starts DISABLE TRIGGER {trigger};')
        try:
            deny(issuer_role, reserve(30000), '42501', 'reserve denies disabled internal foreign-key trigger')
        finally:
            admin(f'ALTER TABLE permit_issuance_lab.signing_starts ENABLE TRIGGER {trigger};')
        deny(issuer_role, 'SELECT permit_issuance_lab.reserve(NULL,NULL,NULL,NULL);', '23514',
             'restored exact key catalog reaches request validation')
        ok('postgres', ledger_query, previous_ledger, 'drift denials leave all journal rows unchanged')

        def crossing_deadline(first: int, verified: bool) -> None:
            # This is an isolated SQL-role fixture, NOT a cryptographic signing event.
            # Verify fresh success, then hold a relation lock until AFTER the same deadline.
            # Observe the actual lock wait before expiry so a simple expired-at-entry test
            # cannot pass in place of the race regression.
            permit, nonce, reservation_digest, request_digest, signature = (
                ident(first), ident(first+1), digest(first), digest(first+2), digest(first+3))
            ok(issuer_role, reserve(first, deadline="clock_timestamp()+interval '10 seconds'"), 't',
               'bounded reservation fixture for '+str(verified))
            start_sql = signing_start_sql(permit, reservation_digest, nonce, request_digest)
            confirmed_start_sql = confirm_start_sql(permit, reservation_digest, nonce, request_digest)
            if not verified:
                ok(writer_role, rollback_probe_sql(start_sql, confirmed_start_sql), 't\nf',
                   'same transaction cannot confirm its own uncommitted start')
            ok(writer_role, start_sql, 't', 'committed start fixture')
            if verified:
                finish_sql = finish_verified_sql(permit, reservation_digest, nonce, request_digest, signature)
                confirm = confirm_verified_sql(permit, reservation_digest, nonce, request_digest, signature)
                ok(verifier_role, rollback_probe_sql(finish_sql, confirm), 't\nf',
                   'same transaction cannot confirm its own uncommitted outcome')
                ok(verifier_role, finish_sql, 't', 'committed verified SQL fixture (no signature released)')
                ok(writer_role, confirmed_start_sql, 'f',
                   'terminal outcome cannot reconfirm a signing start')
                confirmation_role = verifier_role
            else:
                confirmation_role = writer_role
                confirm = confirmed_start_sql
            ok(confirmation_role, confirm, 't', 'fresh exact confirmation '+str(verified))
            deadline = admin(f"SELECT deadline FROM permit_issuance_lab.reservations WHERE permit_id='{permit}';")
            dt = q(deadline)+'::timestamptz'
            lock_app = f'safeai-v7-lock-{first}'
            read_app = f'safeai-v7-read-{first}'
            lock = (f"SET application_name={q(lock_app)}; BEGIN; LOCK TABLE permit_issuance_lab.signing_starts IN ACCESS EXCLUSIVE MODE; "
                    f"SELECT pg_sleep(greatest(0,extract(epoch FROM {dt}-clock_timestamp())+0.25)); ROLLBACK;")
            def wait_barrier(app: str, event_type: str, wait_event: str | None = None, barrier_deadline: float | None = None) -> None:
                barrier_sql = (f"SELECT count(*) FROM pg_stat_activity WHERE application_name={q(app)} "
                             f"AND wait_event_type={q(event_type)}" + (f" AND wait_event={q(wait_event)}" if wait_event else '')+';')
                until = time.monotonic()+3 if barrier_deadline is None else barrier_deadline
                while admin(barrier_sql)!='1':
                    if time.monotonic()>=until:
                        raise AssertionError('Expected live SQL wait barrier: '+app)
                    time.sleep(0.03)
            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as deadline_pool:
                locked = deadline_pool.submit(raw,'postgres',lock)
                wait_barrier(lock_app,'Timeout','PgSleep')
                # 1.35s lead + 0.25s post-deadline is below the 2s lock bound.
                admin(f"SELECT pg_sleep(greatest(0,extract(epoch FROM {dt}-clock_timestamp())-1.35));")
                reading = deadline_pool.submit(raw,confirmation_role,f'SET application_name={q(read_app)}; '+confirm)
                wait_barrier(read_app,'Lock',barrier_deadline=time.monotonic()+1.1)
                if admin(f'SELECT clock_timestamp()<{dt};')!='t':
                    raise AssertionError('Confirmation was not observed waiting before deadline')
                deadline_result = reading.result(timeout=10)
                released = locked.result(timeout=15)
                if released.returncode or deadline_result.returncode or deadline_result.stdout.strip()!='f':
                    raise AssertionError('V7 stale confirmation was not denied: '+deadline_result.stdout+deadline_result.stderr+released.stderr)
                if admin(f'SELECT clock_timestamp()>={dt};')!='t':
                    raise AssertionError('Lock fixture did not cross deadline')
                nonlocal count
                count += 1
                print('PASS confirmation crossed live relation lock deadline '+str(verified), flush=True)
            ok(confirmation_role, confirm, 'f', 'expired confirmation denied '+str(verified))

        crossing_deadline(31000, False)
        crossing_deadline(32000, True)
        ok('postgres', ' '.join(f'ALTER ROLE {r} NOLOGIN;' for r in signing_roles), '', 'disable disposable V7 actors')
        print(f'SIGNING CONFIRMATION HARDENING POSTGRES PASS: {count-signing_base} checks; disposable DB only', flush=True)
        if opts.jdbc_v3:
            # 3d.2b: actual pgJDBC against the fully migrated disposable V1–V7 DB.
            # The Java child owns the only consume attempt; the parent independently
            # inspects its committed ledger and revokes identity before the deadline.
            receipt_harness = target / 'test-classes/ru/safeai/attestation/LabCommittedReceiptJdbcIT.class'
            if not receipt_harness.is_file():
                raise RuntimeError('Missing committed receipt JDBC test classes')
            read_passwords = {role: secrets.token_urlsafe(32) for role in (R,intent_role,stepup_role,receipt_role)}
            env_receipt = dict(os.environ,
                SAFEAI_RECEIPT_IT_URL=f'jdbc:postgresql://127.0.0.1:{loopback_port(container)}/{DB}',
                SAFEAI_RECEIPT_IT_REGISTRY=read_passwords[R],
                SAFEAI_RECEIPT_IT_AUTHOR=read_passwords[intent_role],
                SAFEAI_RECEIPT_IT_VERIFIER=read_passwords[stepup_role],
                SAFEAI_RECEIPT_IT_READER=read_passwords[receipt_role])
            def receipt_seed(receipt_seed_role: str, receipt_seed_sql: str, receipt_expected: str | None = None) -> None:
                receipt_result = raw(receipt_seed_role, receipt_seed_sql)
                if receipt_result.returncode or (receipt_expected is not None and receipt_result.stdout.strip()!=receipt_expected):
                    raise AssertionError('Committed receipt JDBC fixture failed')
            def receipt_ledger() -> str:
                op = q(ident(33000))
                return admin("SELECT jsonb_build_array("
                    f"(SELECT jsonb_agg(r) FROM persistent_intent_lab.receipts r WHERE operation_id={op}),"
                    f"(SELECT jsonb_agg(c) FROM step_up_lab.consumptions c WHERE operation_id={op}));")
            full_receipt_ledger = ("SELECT jsonb_build_array("
                "(SELECT jsonb_agg(r ORDER BY operation_id) FROM persistent_intent_lab.receipts r),"
                "(SELECT jsonb_agg(c ORDER BY operation_id) FROM step_up_lab.consumptions c));")
            try:
                for role, password in read_passwords.items():
                    admin(f"ALTER ROLE {role} LOGIN PASSWORD '{password}';")
                receipt_seed(P, propose(13,113,201,301,33010), '11')
                receipt_seed(A, approve(13,33011), '12')
                f = fixture(33000,33001,epoch=12,owner=(13,113,12,301))
                for actor, statement, expected in (
                    (intent_role,register(f),'t'),
                    (stepup_role,start_intent(f,33002,'OWNER',33020),None),
                    (stepup_role,event(33002,113,33020,33021),''),
                    (stepup_role,start_intent(f,33003,'APPROVER',33022),None),
                    (stepup_role,event(33003,102,33022,33023),'')):
                    receipt_seed(actor,statement,expected)
                if receipt_ledger() != '[null, null]':
                    raise AssertionError('Fixture already consumed')
                signing_before = admin(ledger_query)
                command = [opts.java,'-cp',classpath,'ru.safeai.attestation.LabCommittedReceiptJdbcIT',str(f['created'])]
                with subprocess.Popen(command,env=env_receipt,stdin=subprocess.PIPE,stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE,text=True) as child:
                    try:
                        stdin = child.stdin
                        if stdin is None:
                            raise AssertionError('Missing receipt test stdin')
                        receipt_barrier(child,'RECEIPT JDBC COMMITTED')
                        fingerprint = admin(full_receipt_ledger)
                        exact = admin("SELECT count(*) FROM persistent_intent_lab.receipts r "
                            "JOIN step_up_lab.consumptions c USING(operation_id) "
                            "JOIN persistent_intent_lab.intents i USING(operation_id) "
                            f"WHERE r.operation_id={q(ident(33000))} AND i.permit_id={q(ident(33001))} "
                            f"AND i.digest={q(f['digest'])} AND r.owner_event={q(ident(33002))} "
                            f"AND r.approver_event={q(ident(33003))} AND r.owner_event=c.owner_event "
                            "AND r.approver_event=c.approver_event AND r.consumed_at=c.consumed_at "
                            "AND clock_timestamp()<r.consumed_at+interval '15 seconds';")
                        if exact != '1':
                            raise AssertionError('No exact live committed receipt')
                        stdin.write('READ\n')
                        stdin.flush()
                        receipt_barrier(child,'RECEIPT JDBC READY')
                        if admin(full_receipt_ledger)!=fingerprint or admin(ledger_query)!=signing_before:
                            raise AssertionError('Independent committed read modified durable ledgers')
                        receipt_seed(A,revoke(13,33012),'13')
                        output, error = child.communicate(input='REVOKED\n',timeout=10)
                        expected = 'COMMITTED RECEIPT JDBC LIVE CASE PASS: exact receipt; fresh read; wrong role denied; revoked identity denied'
                        if child.returncode or output.strip()!=expected:
                            for password in read_passwords.values():
                                error=error.replace(password,'[REDACTED]')
                            raise AssertionError('Committed receipt JDBC revocation test failed: '+error)
                        if admin(full_receipt_ledger)!=fingerprint or admin(ledger_query)!=signing_before:
                            raise AssertionError('Independent observation modified durable ledgers')
                        print(expected,flush=True)
                        print('COMMITTED RECEIPT JDBC POSTGRES PASS: V1-V7; unchanged ledgers; no PERMIT',flush=True)
                    finally:
                        if child.poll() is None:
                            child.kill()
                            child.communicate(timeout=10)
            finally:
                for role in read_passwords:
                    admin(f'ALTER ROLE {role} NOLOGIN PASSWORD NULL;')
        # V8 adds a separately provisioned read-only role; existing V6/V7 paths remain intact.
        mfa_base = count
        mfa_role = 'safeai_mfa_event_reader'
        mfa_fn = 'persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid)'
        upgrade = BOOTSTRAP.parent / 'upgrade-v7-mfa-event-reader.sql'
        ok('postgres', f"SELECT NOT rolcanlogin FROM pg_roles WHERE rolname='{mfa_role}';", 't',
           'MFA reader initially NOLOGIN')
        rejected = raw('postgres', migration_sql(8), True)
        if rejected.returncode == 0 or 'UNSAFE_ATTESTATION_MIGRATION_TARGET' not in rejected.stderr:
            raise AssertionError('V8 accepted direct superuser migration')
        count += 1
        print('PASS DENIED V8 direct superuser migration', flush=True)
        if opts.flyway:
            # Exercise the existing V7 administrative upgrade, not a second bootstrap.
            admin(f'REVOKE CONNECT ON DATABASE {DB} FROM {mfa_role}; DROP ROLE {mfa_role};')
            upgraded = raw('postgres', upgrade.read_text(encoding='utf-8'), True)
            if upgraded.returncode or admin(f"SELECT NOT rolcanlogin FROM pg_roles WHERE rolname='{mfa_role}';") != 't':
                raise AssertionError('V7 MFA reader upgrade failed')
            repeat = raw('postgres', upgrade.read_text(encoding='utf-8'), True)
            if repeat.returncode == 0 or 'UNSAFE_V7_MFA_EVENT_READER_UPGRADE' not in repeat.stderr:
                raise AssertionError('V7 upgrade unexpectedly repeatable')
            print('MFA V7 ROLE UPGRADE PASS: one-time NOLOGIN provisioning; exact V1-V7 history', flush=True)
        admin(f'ALTER ROLE {MIGRATOR} LOGIN; ALTER ROLE {mfa_role} LOGIN;')
        try:
            rejected = raw(MIGRATOR, migration_sql(8), True)
            if rejected.returncode == 0 or 'UNSAFE_ATTESTATION_MIGRATION_TARGET' not in rejected.stderr:
                raise AssertionError('V8 accepted enabled reader')
            count += 1
            admin(f'ALTER ROLE {mfa_role} NOLOGIN;')
            admin(f'GRANT SELECT ON persistent_intent_lab.receipts TO {mfa_role};')
            try:
                rejected = raw(MIGRATOR, migration_sql(8), True)
                if rejected.returncode == 0 or 'UNSAFE_MFA_EVENT_READER_ACL' not in rejected.stderr:
                    raise AssertionError('V8 accepted reader ACL drift')
                count += 1
            finally:
                admin(f'REVOKE SELECT ON persistent_intent_lab.receipts FROM {mfa_role};')
            rejected = raw(MIGRATOR, migration_sql(8))
            if rejected.returncode == 0 or 'EXPECTED_TRANSACTIONAL_OWNER_ROLE' not in rejected.stderr:
                raise AssertionError('V8 accepted nontransactional execution')
            count += 1
        finally:
            admin(f'ALTER ROLE {MIGRATOR} NOLOGIN; ALTER ROLE {mfa_role} NOLOGIN;')
        apply_version(8)
        mfa_password, writer_mfa_password = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        admin(f"ALTER ROLE {mfa_role} LOGIN PASSWORD '{mfa_password}'; ALTER ROLE {stepup_role} LOGIN PASSWORD '{writer_mfa_password}';"
              f' ALTER ROLE {intent_role} LOGIN; ALTER ROLE {receipt_role} LOGIN;')
        def mfa_seed(op: int, lifetime: int = 120) -> IntentFixture:
            mfa_seed_fixture = fixture(op,op+1,epoch=mfa_epoch,owner=(14,114,mfa_epoch,301),lifetime=lifetime)
            for mfa_seed_role, mfa_seed_sql in ((intent_role,register(mfa_seed_fixture)),
                (stepup_role,start_intent(mfa_seed_fixture,op+2,'OWNER',op+10)),
                (stepup_role,event(op+2,114,op+10,op+11)),
                (stepup_role,start_intent(mfa_seed_fixture,op+3,'APPROVER',op+12)),
                (stepup_role,event(op+3,102,op+12,op+13))):
                answer = raw(mfa_seed_role,mfa_seed_sql)
                if answer.returncode:
                    raise AssertionError('MFA V8 fixture failed: '+answer.stderr)
            return mfa_seed_fixture
        mfa_epoch = int(admin('SELECT epoch FROM identity_binding.registry_state;')) + 1
        ok(P,propose(14,114,201,301,34100),str(mfa_epoch-1),'propose V8 owner')
        ok(A,approve(14,34101),str(mfa_epoch),'approve V8 owner')
        sample = mfa_seed(34000)
        query = mfa_query(sample,34002,34003)
        deny(mfa_role, query, '42501', 'MFA reader requires read-only')
        deny(mfa_role, sql_batch('BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;', query), '42501', 'MFA reader rejects stale isolation')
        deny(mfa_role, 'SELECT * FROM step_up_lab.events;', '42501', 'MFA reader cannot read event table')
        deny(mfa_role, 'SELECT * FROM persistent_intent_lab.receipts;', '42501', 'MFA reader cannot read receipt table')
        deny(mfa_role, 'CREATE TEMP TABLE forbidden(id int);', '42501', 'MFA reader has no TEMP')
        deny(mfa_role, 'SET ROLE safeai_idbind_owner;', '42501', 'MFA reader cannot become owner')
        deny(mfa_role, read_only(receipt_read(sample,34002,34003)), '42501', 'MFA reader cannot call V6')
        deny(receipt_role, read_only(query), '42501', 'V6 reader cannot call V8')
        deny(stepup_role, read_only(query), '42501', 'writer cannot call V8')
        deny(mfa_role, consume_intent(sample,34002,34003), '42501', 'MFA reader cannot consume')
        ok(mfa_role,read_only(query),'0','unconsumed events denied')
        writer_sql = rollback_probe_sql(consume_intent(sample,34002,34003), 'SELECT pg_sleep(8);')
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            writer = pool.submit(raw,stepup_role,writer_sql)
            stop=time.monotonic()+6
            while admin(sleeping) != '1':
                if writer.done() or time.monotonic()>=stop:
                    raise AssertionError('MFA writer did not reach transaction barrier')
                time.sleep(0.1)
            ok(mfa_role,read_only(query),'0','uncommitted receipt invisible to V8')
            if admin(sleeping) != '1' or writer.result(timeout=30).returncode:
                raise AssertionError('MFA reader transaction barrier failed')
        ok(mfa_role,read_only(query),'0','rolled back receipt invisible to V8')
        legacy = mfa_seed(34200,lifetime=300)
        ok(stepup_role,consume_intent(legacy,34202,34203),str(mfa_epoch),'legacy intent committed')
        ok(mfa_role,read_only(mfa_query(legacy,34202,34203)),'0','legacy lifetime denied by V8')
        ok(stepup_role,consume_intent(sample,34002,34003),str(mfa_epoch),'commit strict intent')
        ok(mfa_role,read_only(query),'1','V8 exact committed pair')
        exact=query.replace('count(*)',
            f"owner_event='{ident(34002)}' AND approver_event='{ident(34003)}' "
            f"AND owner_subject='{ident(114)}' AND approver_subject='{ident(102)}' "
            f"AND owner_nonce_digest='{digest(34010)}' AND owner_token_digest='{digest(34011)}' "
            f"AND approver_nonce_digest='{digest(34012)}' AND approver_token_digest='{digest(34013)}' "
            f"AND intent_digest='{sample['digest']}' AND operation_id='{ident(34000)}' "
            "AND owner_authenticated_at<=approver_authenticated_at AND approver_authenticated_at<=consumed_at "
            "AND consumed_at<=observed_at AND observed_at<source_deadline "
            "AND source_deadline=least(intent_expires_at,consumed_at+interval '15 seconds')")
        ok(mfa_role,read_only(exact),'t','all V8 event fields match committed source')
        ok(receipt_role,read_only(receipt_read(sample,34002,34003)),'1','V6 remains operational with V8')
        ok(mfa_role,read_only(mfa_query(sample,34003,34002)),'0','swapped event IDs denied')
        ok(mfa_role,read_only(mfa_query(sample,34002,34002)),'0','duplicate event IDs denied')
        ok(mfa_role,read_only(mfa_query(sample,34002,34003,digest_override='f'*64)),'0','substituted intent digest denied')
        ok(mfa_role,read_only(mfa_query(sample,34002,34003,op_override=0)),'0','nil operation denied')
        # Check the exact projection surface. No raw JWT, key material, permit,
        # canonical bytes or signing data may be exposed by this function.
        expected_columns = ('p_operation,p_digest,p_owner_event,p_approver_event,operation_id,intent_digest,'
                            'owner_event,approver_event,owner_subject,approver_subject,owner_nonce_digest,'
                            'approver_nonce_digest,owner_token_digest,approver_token_digest,owner_authenticated_at,'
                            'approver_authenticated_at,consumed_at,intent_expires_at,observed_at,source_deadline')
        ok('postgres', f"SELECT array_to_string(proargnames,',') FROM pg_proc WHERE oid='{mfa_fn}'::regprocedure AND proretset;",
           expected_columns, 'V8 exact metadata-only function projection')
        # One statement, one MVCC snapshot and a positive control. A result of
        # zero for malformed inputs must not pass merely because the fixture expired.
        valid_args: list[str | None] = [ident(34000), sample['digest'], ident(34002), ident(34003)]
        input_cases: list[tuple[str, list[str | None], int]] = [('valid', valid_args, 1)]
        for position in range(4):
            values = valid_args.copy()
            values[position] = None
            input_cases.append((f'null_{position}', values, 0))
        for label, position, value in (
                ('nil_owner',2,ident(0)), ('nil_approver',3,ident(0)),
                ('unknown_operation',0,ident(999999)), ('unknown_owner',2,ident(999998)), ('unknown_approver',3,ident(999997)),
                ('uppercase_digest',1,'A'*64), ('empty_digest',1,''),
                ('short_digest',1,'a'*63), ('long_digest',1,'a'*65)):
            values = valid_args.copy()
            values[position] = value
            input_cases.append((label,values,0))
        malformed_sql = mfa_input_matrix_sql(input_cases)
        expected_rows = '\n'.join(f'{label}:{expected}' for label, _, expected in sorted(input_cases, key=lambda case: case[0]))
        ok(mfa_role,read_only(malformed_sql),expected_rows,'V8 malformed inputs with live positive control')
        for grant, undo, label in (
                (f'GRANT SELECT ON step_up_lab.events TO {mfa_role};',f'REVOKE SELECT ON step_up_lab.events FROM {mfa_role};','table'),
                (f'GRANT SELECT(id) ON step_up_lab.events TO {mfa_role};',f'REVOKE SELECT(id) ON step_up_lab.events FROM {mfa_role};','column'),
                (f'GRANT USAGE ON SCHEMA public TO {mfa_role};',f'REVOKE USAGE ON SCHEMA public FROM {mfa_role};','schema'),
                (f'GRANT EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) TO {mfa_role};',f'REVOKE EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) FROM {mfa_role};','other function'),
                ('GRANT EXECUTE ON FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) TO PUBLIC;','REVOKE EXECUTE ON FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) FROM PUBLIC;','public grant'),
                (f'GRANT EXECUTE ON FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) TO {mfa_role} WITH GRANT OPTION;',
                 f'REVOKE GRANT OPTION FOR EXECUTE ON FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) FROM {mfa_role};','delegation'),
                (f'GRANT CREATE ON SCHEMA persistent_intent_lab TO {mfa_role};',
                 f'REVOKE CREATE ON SCHEMA persistent_intent_lab FROM {mfa_role};','own-schema CREATE'),
                (f'GRANT USAGE ON SCHEMA persistent_intent_lab TO {mfa_role} WITH GRANT OPTION;',
                 f'REVOKE GRANT OPTION FOR USAGE ON SCHEMA persistent_intent_lab FROM {mfa_role};','schema delegation'),
                (f'GRANT CONNECT ON DATABASE {DB} TO {mfa_role} WITH GRANT OPTION;',
                 f'REVOKE GRANT OPTION FOR CONNECT ON DATABASE {DB} FROM {mfa_role};','database delegation'),
                (f'GRANT TEMP ON DATABASE {DB} TO {mfa_role};',
                 f'REVOKE TEMP ON DATABASE {DB} FROM {mfa_role};','database TEMP'),
                (f'GRANT CREATE ON DATABASE {DB} TO {mfa_role};',
                 f'REVOKE CREATE ON DATABASE {DB} FROM {mfa_role};','database CREATE'),
                (f'ALTER ROLE {mfa_role} INHERIT;',f'ALTER ROLE {mfa_role} NOINHERIT;','role inheritance'),
                (f'GRANT safeai_idbind_reader TO {mfa_role};',f'REVOKE safeai_idbind_reader FROM {mfa_role};','role membership'),
                ("ALTER FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) SET lock_timeout='3s';",
                 "ALTER FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) SET lock_timeout='2s';",'function timeout drift'),
                ('ALTER FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) VOLATILE;','ALTER FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) STABLE;','function volatility drift')):
            admin(grant)
            try:
                deny(mfa_role,read_only(query),'42501','V8 '+label+' ACL drift')
            finally:
                admin(undo)
        # A grant on any sequence in a non-system schema is forbidden as well.
        admin('CREATE SEQUENCE persistent_intent_lab.mfa_acl_probe;')
        try:
            admin(f'GRANT USAGE ON SEQUENCE persistent_intent_lab.mfa_acl_probe TO {mfa_role};')
            deny(mfa_role,read_only(query),'42501','V8 sequence ACL drift')
        finally:
            admin('DROP SEQUENCE persistent_intent_lab.mfa_acl_probe;')
        # Exercise the other arm of least(intent expiry, consumed + 15s) with
        # a real committed short-lived intent, not just a synthetic timestamp.
        short_mfa=mfa_seed(34500,lifetime=14)
        ok(stepup_role,consume_intent(short_mfa,34502,34503),str(mfa_epoch),'commit short V8 intent')
        short_query=mfa_query(short_mfa,34502,34503)
        short_exact=short_query.replace('count(*)',
            "count(*) FILTER(WHERE source_deadline=intent_expires_at AND intent_expires_at<consumed_at+interval '15 seconds')")
        ok(mfa_role,read_only(short_exact),'1','V8 deadline bounded by earlier intent expiry')
        # Unique new fixture for independent live JDBC and pre-deadline revocation.
        # Prior sample is used for expiry independently of revocation.
        time.sleep(15.1)
        ok(mfa_role,read_only(query),'0','V8 expiry denied with unchanged registry')
        ok(mfa_role,read_only(short_query),'0','V8 short intent expiry denied with unchanged registry')
        revocable_mfa=mfa_seed(34400)
        ok(stepup_role,consume_intent(revocable_mfa,34402,34403),str(mfa_epoch),'commit revocable V8 pair')
        revoke_query=mfa_query(revocable_mfa,34402,34403)
        ok(mfa_role,read_only(revoke_query),'1','V8 pair visible before revocation')
        ledger_mfa_sql = ("SELECT jsonb_build_array((SELECT jsonb_agg(t ORDER BY operation_id) FROM persistent_intent_lab.receipts t),"
                          "(SELECT jsonb_agg(t ORDER BY operation_id) FROM step_up_lab.consumptions t),"
                          "(SELECT jsonb_agg(t ORDER BY id) FROM step_up_lab.events t),"
                          "(SELECT jsonb_agg(t ORDER BY id) FROM step_up_lab.challenges t));")
        mfa_ledger=admin(ledger_mfa_sql)
        mfa_signing=admin(ledger_query)
        def revoke_with_visibility_barrier():
            # Keep the writer transaction open while a separate reader observes
            # the last committed version. No fixed sleeps or timing guesses.
            nonlocal count
            cmd=['docker','exec','-i',container,'psql','-X','-qAt','-v','ON_ERROR_STOP=1',
                 '-v','VERBOSITY=verbose','-U',A,'-d',DB,'-f','-']
            idle=("SELECT count(*) FROM pg_stat_activity WHERE usename="+q(A)
                  +" AND application_name='safeai-mfa-revoke-barrier' AND state='idle in transaction'"
                  +" AND query LIKE 'SELECT identity_binding.revoke(%';")
            with subprocess.Popen(cmd,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,
                                  text=True) as revocation_writer:
                try:
                    stream = revocation_writer.stdin
                    if stream is None:
                        raise AssertionError('Missing MFA revocation writer stdin')
                    revocation_command = "SET application_name='safeai-mfa-revoke-barrier';\nBEGIN;\n" + revoke(14,34420) + '\n'
                    if stream.write(revocation_command) != len(revocation_command):
                        raise AssertionError('Incomplete MFA revocation writer command')
                    stream.flush()
                    until=time.monotonic()+3
                    while admin(idle)!='1':
                        if revocation_writer.poll() is not None or time.monotonic()>=until:
                            raise AssertionError('MFA revocation writer did not reach transaction barrier')
                        time.sleep(0.05)
                    ok(mfa_role,read_only(revoke_query),'1','V8 sees only committed state during uncommitted revocation')
                    if admin(idle)!='1':
                        raise AssertionError('MFA revocation unexpectedly finished before commit')
                    revocation_output,revocation_error=revocation_writer.communicate(input='COMMIT;\n',timeout=5)
                    if revocation_writer.returncode or revocation_output.strip()!=str(mfa_epoch+1) or revocation_error:
                        raise AssertionError('MFA revocation commit failed')
                    count+=1
                    print('PASS revoke V8 owner before deadline',flush=True)
                    ok('postgres','SELECT epoch FROM identity_binding.registry_state;',str(mfa_epoch+1),
                       'V8 revocation epoch committed')
                finally:
                    if revocation_writer.poll() is None:
                        revocation_writer.kill()
                        revocation_writer.communicate(timeout=10)

        if opts.jdbc_v3:
            env_mfa=dict(os.environ, SAFEAI_MFA_IT_URL=f'jdbc:postgresql://127.0.0.1:{loopback_port(container)}/{DB}',
                         SAFEAI_MFA_IT_READER=mfa_password,SAFEAI_MFA_IT_WRITER=writer_mfa_password)
            command=[opts.java,'-cp',classpath,'ru.safeai.attestation.JdbcMfaEventReaderIT',
                     ident(34400),revocable_mfa['digest'],ident(34402),ident(34403),ident(114),ident(102),
                     digest(34410),digest(34411),digest(34412),digest(34413)]
            with subprocess.Popen(command,env=env_mfa,stdin=subprocess.PIPE,stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE,text=True) as child:
                try:
                    receipt_barrier(child,'MFA EVENT JDBC READY')
                    revoke_with_visibility_barrier()
                    output,error=child.communicate(input='REVOKED\n',timeout=10)
                    marker='MFA EVENT READER JDBC POSTGRES PASS: exact commitments; fresh reads; denied writer and revocation; no PERMIT'
                    if child.returncode or output.strip()!=marker or error:
                        raise AssertionError('V8 live JDBC failed (details withheld)')
                    print(marker,flush=True)
                finally:
                    if child.poll() is None:
                        child.kill()
                        child.communicate(timeout=10)
        else:
            revoke_with_visibility_barrier()
        ok(mfa_role,read_only(revoke_query),'0','V8 revoked identity denied')
        ok('postgres',f"SELECT clock_timestamp()<consumed_at+interval '15 seconds' FROM persistent_intent_lab.receipts WHERE operation_id='{ident(34400)}';",
           't','V8 denial before expiry')
        ok('postgres',ledger_mfa_sql,mfa_ledger,'V8 reads leave committed event ledger unchanged')
        ok('postgres',ledger_query,mfa_signing,'V8 reads leave signing journal unchanged')
        admin(f'ALTER ROLE {mfa_role} NOLOGIN PASSWORD NULL; ALTER ROLE {stepup_role} NOLOGIN PASSWORD NULL;'
              f' ALTER ROLE {intent_role} NOLOGIN; ALTER ROLE {receipt_role} NOLOGIN;')
        print(f'MFA EVENT READER POSTGRES PASS: {count-mfa_base} checks; disposable DB only',flush=True)

        if opts.flyway:
            admin(f"ALTER ROLE {MIGRATOR} LOGIN PASSWORD '{migrator_password}';")
            try:
                flyway(container, migrator_password, 'validate')
                check_migration(True, 'Flyway validate V1-V8')
                before = admin('SELECT version,checksum FROM attestation_history.flyway_schema_history '
                               'WHERE version IS NOT NULL ORDER BY installed_rank;')
                flyway(container, migrator_password, 'migrate')
                check_migration(before == admin('SELECT version,checksum FROM attestation_history.flyway_schema_history '
                                                'WHERE version IS NOT NULL ORDER BY installed_rank;'),
                                'repeated migrate is a no-op')
                flyway(container, migrator_password, 'clean', denial='disabled')
                check_migration(admin("SELECT to_regclass('identity_binding.bindings') IS NOT NULL;") == 't',
                                'Flyway clean denied and schema preserved')
                with tempfile.TemporaryDirectory(prefix='safeai-migration-negative-') as directory:
                    copy = pathlib.Path(directory)
                    for source in MIGRATIONS.glob('V*__*.sql'):
                        shutil.copyfile(source, copy / source.name)
                    changed = copy / 'V1__identity_binding.sql'
                    original = changed.read_bytes()
                    changed.write_bytes(original + b'\n-- deliberate checksum drift test\n')
                    flyway(container, migrator_password, 'validate', locations=copy, denial='checksum mismatch')
                    check_migration(True, 'Flyway checksum drift denied')
                    changed.write_bytes(original)
                    (copy / 'V9__rollback_probe.sql').write_text(
                        'SET LOCAL ROLE safeai_idbind_owner;\n'
                        'CREATE TABLE identity_binding.rollback_probe(id integer);\n'
                        "DO $$ BEGIN RAISE EXCEPTION 'SAFEAI_TEST_ROLLBACK'; END; $$;\n",
                        encoding='utf-8')
                    flyway(container, migrator_password, 'migrate', locations=copy, denial='SAFEAI_TEST_ROLLBACK')
                    check_migration(admin("SELECT to_regclass('identity_binding.rollback_probe') IS NULL "
                                          "AND NOT EXISTS (SELECT 1 FROM attestation_history.flyway_schema_history "
                                          "WHERE version='9');") == 't', 'failed V9 rolls back DDL and history')
                flyway(container, migrator_password, 'validate')
                check_migration(True, 'original migration history remains valid')
            finally:
                admin(f'ALTER ROLE {MIGRATOR} NOLOGIN PASSWORD NULL;')
        check_migration(admin(f"SELECT NOT rolcanlogin FROM pg_roles WHERE rolname='{MIGRATOR}';") == 't',
                        'migrator disabled after migration')
        print(f'ATTESTATION MIGRATION PASS: {migration_checks} checks; '
              + ('real Flyway' if opts.flyway else 'transactional psql, no network'), flush=True)
        if opts.ide_schema is not None:
            export_ide_schema(container, opts.ide_schema)
            print('IDE SCHEMA EXPORT PASS: schema only; disposable Flyway V1-V8', flush=True)
    finally:
        subprocess.run(['docker', 'rm', '-f', '-v', container], capture_output=True, timeout=30)


if __name__ == '__main__':
    main()
