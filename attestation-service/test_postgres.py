#!/usr/bin/env python3
"""Disposable actual PostgreSQL ACL/state tests. No host ports or main DB access."""
import argparse
import concurrent.futures
import hashlib
import pathlib
import os
import secrets
import shutil
import tempfile
import struct
import subprocess
import time
import uuid

from lab_migrations import BOOTSTRAP, MIGRATIONS, MIGRATOR, flyway, migration_sql, loopback_port

ISSUER = 'http://localhost:18881/realms/safeai-erasure-lab'
P = 'safeai_idbind_proposer'
A = 'safeai_idbind_approver'
R = 'safeai_idbind_reader'
DB = 'safeai_attestation_lab'


def ident(n):
    return str(uuid.UUID(int=n))


def q(value):
    return "'" + value.replace("'", "''") + "'"


def call(name, *args):
    return f"SELECT identity_binding.{name}({','.join(q(a) for a in args)});"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        '--image',
        default='pgvector/pgvector:0.8.7-pg16-trixie@sha256:'
                '9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a',
    )
    parser.add_argument('--flyway', action='store_true', help='Run real Flyway migrations via a disposable SCRAM loopback port')
    parser.add_argument('--jdbc-v3', action='store_true', help='Mandatory Maven V3 JDBC suite; requires --flyway and built test classes')
    parser.add_argument('--java', default='java')
    opts = parser.parse_args()
    if opts.jdbc_v3 and not opts.flyway:
        parser.error('--jdbc-v3 requires --flyway')
    image = subprocess.check_output(['docker', 'image', 'inspect', '--format', '{{.Id}}',
                                     opts.image], text=True).strip()
    if not image.startswith('sha256:') or len(image) != 71:
        raise RuntimeError('Expected a single existing local PostgreSQL image ID')
    container = 'safeai-idbind-it-' + uuid.uuid4().hex[:12]
    count = 0
    migrator_password = secrets.token_urlsafe(32)
    admin_password = secrets.token_urlsafe(32)
    migration_checks = 0

    def raw(user, sql, single_transaction=False):
        cmd = ['docker', 'exec', '-i', container, 'psql', '-X', '-qAt', '-v',
               'ON_ERROR_STOP=1', '-v', 'VERBOSITY=verbose', '-U', user, '-d', DB]
        if single_transaction:
            cmd.append('-1')
        return subprocess.run(cmd + ['-f', '-'], input=sql, text=True,
                              capture_output=True, timeout=30)

    def ok(user, sql, expected=None, label=None):
        nonlocal count
        proc = raw(user, sql)
        if proc.returncode or (expected is not None and proc.stdout.strip() != expected):
            raise AssertionError(f'{label or sql}: {proc.stdout} {proc.stderr}')
        count += 1
        print('PASS ' + (label or sql), flush=True)
        return proc.stdout.strip()

    def deny(user, sql, state, label):
        nonlocal count
        proc = raw(user, sql)
        if not proc.returncode or f'{state}:' not in proc.stderr:
            raise AssertionError(f'{label}: expected SQLSTATE {state}, got {proc.stdout} {proc.stderr}')
        count += 1
        print('PASS DENIED ' + label, flush=True)

    def propose(i, sub, org, user, ref, issuer=ISSUER):
        return call('propose', ident(i), issuer, ident(sub), ident(org), ident(user), ident(ref))

    def approve(i, ref):
        return call('approve', ident(i), ident(ref))

    def revoke(i, ref):
        return call('revoke', ident(i), ident(ref))

    def pair(i, j):
        return f"SELECT count(*) FROM identity_binding.read_pair({q(ident(i))},{q(ident(j))});"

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

        def admin(statement):
            result = raw('postgres', statement)
            if result.returncode:
                raise RuntimeError('Disposable migration administration failed')
            return result.stdout.strip()

        def check_migration(condition, label):
            nonlocal migration_checks
            if not condition:
                raise AssertionError(label)
            migration_checks += 1
            print('PASS MIGRATION ' + label, flush=True)

        def apply_version(version):
            # Existing no-network suite exercises the exact same versioned DDL by psql.
            # Maven verify exercises Flyway itself with its real history/checksums.
            admin(f"ALTER ROLE {MIGRATOR} LOGIN PASSWORD '{migrator_password}';")
            try:
                if opts.flyway:
                    flyway(container, migrator_password, 'migrate', target=version)
                    check_migration(admin("SELECT count(*) FROM attestation_history.flyway_schema_history "
                                          "WHERE success AND version IS NOT NULL;") == str(version),
                                    f'Flyway history through V{version}')
                else:
                    result = raw(MIGRATOR, migration_sql(version), True)
                    if result.returncode:
                        raise AssertionError(f'V{version} migration failed: ' + result.stderr)
            finally:
                admin(f'ALTER ROLE {MIGRATOR} NOLOGIN PASSWORD NULL;')

        check_migration(admin("SELECT count(*) FROM pg_roles WHERE rolname IN ("
                              "'safeai_idbind_owner','safeai_idbind_proposer','safeai_idbind_approver',"
                              "'safeai_idbind_reader','safeai_stepup_lab','safeai_permit_reserver',"
                              "'safeai_intent_lab','safeai_attestation_migrator','safeai_permit_outcome_writer','safeai_permit_outcome_verifier','safeai_permit_reconciler') AND NOT rolcanlogin;") == '11',
                        'all eleven bootstrap roles initially NOLOGIN')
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
        deny(A, 'UPDATE identity_binding.bindings SET enrolled_epoch=99;', '42501', 'approver cannot mutate history')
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
        deny('postgres', 'SET ROLE safeai_idbind_owner; DELETE FROM identity_binding.bindings;', '42501', 'append-only trigger')
        ok('postgres', f'ALTER ROLE {R} INHERIT;', '', 'simulate role drift')
        deny(R, pair(4, 2), '42501', 'unsafe reader role rejected')
        ok('postgres', f'ALTER ROLE {R} NOINHERIT;', '', 'restore test role')
        ok(R, pair(4, 2), '2', 'reader recovered after role repair')
        ok(P, "BEGIN; SET LOCAL synchronous_commit=off; " + propose(99,199,201,399,599)
           + " SHOW synchronous_commit; ROLLBACK;", '5\non', 'proposal forces synchronous commit')
        ok('postgres', "SELECT count(*) FROM identity_binding.proposals WHERE id='" + ident(99) + "';",
           '0', 'proposal rollback leaves no row')
        deny('postgres', 'SET session_replication_role=replica; SET ROLE safeai_idbind_owner; '
             'DELETE FROM identity_binding.bindings;', '42501', 'identity history protected in replica mode')
        ok('postgres', "SELECT count(*) FROM pg_trigger WHERE tgrelid IN ("
           "'identity_binding.proposals'::regclass,'identity_binding.bindings'::regclass,"
           "'identity_binding.revocations'::regclass,'identity_binding.audit_refs'::regclass) "
           "AND NOT tgisinternal AND tgenabled='A';", '4', 'all identity immutable triggers ALWAYS')
        print(f'IDENTITY BINDING POSTGRES PASS: {count} checks; disposable DB only', flush=True)
        baseline_count = count
        apply_version(2)
        stepup_role = 'safeai_stepup_lab'
        context = 'a' * 64

        def digest(n):
            return format(n, '064x')

        def start(i, op, actor, nonce, epoch=5, ctx=context):
            return ("SELECT step_up_lab.start_challenge(" + ','.join(q(v) for v in
                    (ident(i), ident(op), ctx, ident(4), ident(2), actor, digest(nonce)))
                    + f",{epoch});")

        def event(i, sub, nonce, token, auth="date_trunc('second',clock_timestamp())"):
            return ("SELECT step_up_lab.record_event(" + ','.join(q(v) for v in
                    (ident(i), ident(sub), digest(nonce), digest(token))) + f",{auth});")

        def consume(op, owner, approver, ctx=context):
            return ("SELECT registry_epoch FROM step_up_lab.consume_pair(" + ','.join(q(v) for v in
                    (ident(op),ctx,ident(owner),ident(approver))) + ");")

        ok('postgres', f"SELECT rolcanlogin FROM pg_roles WHERE rolname='{stepup_role}';", 'f', 'step-up role NOLOGIN')
        ok('postgres', f'ALTER ROLE {stepup_role} LOGIN;', '', 'enable disposable step-up role')
        deny(R, start(601,701,'OWNER',801), '42501', 'binding reader cannot create challenge')
        deny(stepup_role, 'SELECT * FROM identity_binding.bindings;', '42501', 'step-up cannot read raw bindings')
        deny(stepup_role, 'SELECT * FROM step_up_lab.events;', '42501', 'step-up cannot read raw events')
        deny(stepup_role, propose(9,109,201,309,499), '42501', 'step-up cannot enroll actors')
        deny(stepup_role, start(602,701,'APPROVER',802), '23514', 'approver cannot start before owner')
        deny(stepup_role, start(601,701,'OWNER',801,4), '23514', 'stale registry epoch rejected')
        ok(stepup_role, "BEGIN; SET LOCAL synchronous_commit=off; "
           "SELECT step_up_lab.start_challenge('" + ident(699) + "','" + ident(799) + "','" + context + "','"
           + ident(4) + "','" + ident(2) + "','OWNER','" + digest(899) + "',5) IS NOT NULL;"
           " SHOW synchronous_commit; ROLLBACK;", 't\non', 'step-up start forces synchronous commit')
        ok('postgres', f'GRANT CREATE ON SCHEMA step_up_lab TO {R};', '', 'simulate cross-schema CREATE drift')
        deny(R, pair(4,2), '42501', 'reader denied on foreign lab schema CREATE drift')
        ok('postgres', f'REVOKE CREATE ON SCHEMA step_up_lab FROM {R};', '', 'restore cross-schema permissions')
        ok(stepup_role, start(601,701,'OWNER',801), label='owner challenge committed')
        deny(stepup_role, start(603,701,'OWNER',803), '23505', 'duplicate owner challenge')
        deny(stepup_role, start(603,703,'OWNER',801), '23505', 'nonce reuse')
        deny(stepup_role, start(602,701,'APPROVER',802), '23514', 'owner challenge without auth is insufficient')
        deny(stepup_role, event(601,102,801,901), '23514', 'wrong subject')
        deny(stepup_role, event(601,104,802,901), '23514', 'wrong nonce')
        deny(stepup_role, event(601,104,801,901,"clock_timestamp()-interval '10 minutes'"), '23514', 'stale auth')
        deny(stepup_role, event(601,104,801,901,"clock_timestamp()+interval '10 minutes'"), '23514', 'future auth')
        deny(stepup_role, event(601,104,801,901,"date_trunc('second',clock_timestamp())-interval '0.5 seconds'"),
             '23514', 'fractional OIDC authentication rejected')
        ok(stepup_role, "BEGIN; SET LOCAL synchronous_commit=off; " + event(601,104,801,901)
           + " SHOW synchronous_commit; ROLLBACK;", 'on', 'step-up record forces synchronous commit')
        ok(stepup_role, event(601,104,801,901), '', 'owner event committed')
        deny(stepup_role, event(601,104,801,902), '23505', 'event replay')
        deny(stepup_role, start(602,701,'APPROVER',802,ctx='b'*64), '23514', 'context substitution')
        ok(stepup_role, start(602,701,'APPROVER',802), label='approver challenge committed')
        deny(stepup_role, event(602,102,802,901), '23505', 'same token digest cannot form two events')
        ok(stepup_role, event(602,102,802,902), '', 'approver event committed')
        deny(stepup_role, consume(701,602,601), '23514', 'swapped event roles')
        deny(stepup_role, consume(701,601,602,'b'*64), '23514', 'wrong consumption context')
        deny(R, consume(701,601,602), '42501', 'reader cannot consume')
        ok(stepup_role, "BEGIN; SET LOCAL synchronous_commit=off; " + consume(701,601,602)
           + " SHOW synchronous_commit; ROLLBACK;", '5\non', 'legacy consume forces synchronous commit')
        deny('postgres','SET session_replication_role=replica; SET ROLE safeai_idbind_owner; '
             'TRUNCATE step_up_lab.events,step_up_lab.consumptions;', '42501', 'step-up history protected in replica mode')
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            outcomes = list(pool.map(lambda _: raw(stepup_role, consume(701,601,602)), range(2)))
        if sum(p.returncode == 0 and p.stdout.strip() == '5' for p in outcomes) != 1 or \
                sum(p.returncode != 0 and '23505:' in p.stderr for p in outcomes) != 1:
            raise AssertionError('Concurrent consumption failed')
        count += 1
        print('PASS concurrent consumption: exactly one winner', flush=True)
        deny(stepup_role, consume(701,601,602), '23505', 'consumption replay')
        ok('postgres','SELECT count(*) FROM step_up_lab.consumptions;', '1', 'durable consumption')
        deny('postgres','SET ROLE safeai_idbind_owner; DELETE FROM step_up_lab.events;', '42501', 'append-only events')
        # A disposable admin fixture simulates an expired immutable challenge without sleeping.
        ok('postgres', "INSERT INTO step_up_lab.challenges VALUES ("
           + ','.join(q(v) for v in (ident(606),ident(706),context,ident(4),ident(2),'OWNER',digest(806)))
           + ",5,statement_timestamp()-interval '121 seconds',statement_timestamp()-interval '1 second');",
           '', 'expired challenge fixture')
        deny(stepup_role, event(606,104,806,906), '23514', 'expired challenge denied')
        deny(stepup_role, 'DELETE FROM step_up_lab.consumptions;', '42501', 'step-up cannot delete consumption')
        ok(stepup_role, start(604,704,'OWNER',804), label='second operation challenge')
        ok(stepup_role, event(604,104,804,904), '', 'second operation owner event')
        ok(stepup_role, start(605,704,'APPROVER',805), label='second operation approver challenge')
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

        def reserve(first, refs=None, deadline="clock_timestamp()+interval '10 seconds'", digest_n=None):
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
        ok(issuer_role, "BEGIN; SET LOCAL synchronous_commit=off; " + reserve(9001) +
           " SHOW synchronous_commit; ROLLBACK;", 't\non', 'journal forces synchronous commit in transaction')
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
        deny(issuer_role, 'DELETE FROM permit_issuance_lab.reservations;', '42501', 'issuer cannot release reservation')
        deny('postgres','SET ROLE safeai_idbind_owner; TRUNCATE permit_issuance_lab.used_refs;', '42501', 'append-only refs')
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

        def utf(value):
            encoded = value.encode('ascii')
            return struct.pack('>H', len(encoded)) + encoded

        def ts(value):
            return struct.pack('>qi', value, 0)

        def fixture(op, permit, epoch=7, age=0, lifetime=300):
            result = raw('postgres', "SELECT extract(epoch FROM date_trunc('second',clock_timestamp()))::bigint;")
            if result.returncode:
                raise AssertionError(result.stderr)
            created = int(result.stdout.strip()) - age
            expires = created + lifetime
            context_bytes = (utf('SAFEAI_LAB_SYNTHETIC_OPERATION_V1') + utf(ident(op)) + struct.pack('>qq', epoch, 1)
                + b''.join(utf(ident(n)) for n in (1901,201,301,1902,1903,302,1904,1905,1906))
                + struct.pack('>10q', *range(1,11)) + utf('a'*64) + utf('b'*64))
            for binding, subject, enrolled, user in ((10,110,7,301),(2,102,2,302)):
                context_bytes += (utf(ident(binding)) + utf(ISSUER) + utf(ident(subject)) + struct.pack('>q',enrolled)
                                  + utf(ident(201)) + utf(ident(user)))
            intent_bytes = (utf('SAFEAI_LAB_PREAUTH_INTENT_V1') + utf(hashlib.sha256(context_bytes).hexdigest())
                + utf(ident(permit)) + utf(ident(1910)) + struct.pack('>q',1) + utf(ident(1911))
                + struct.pack('>q',1) + utf('c'*64) + ts(created) + ts(expires) + ts(created+600))
            return {'op':op,'permit':permit,'epoch':epoch,'created':created,'expires':expires,
                    'context':context_bytes,'intent':intent_bytes,'digest':hashlib.sha256(intent_bytes).hexdigest()}

        def register(f, **overrides):
            x = dict(f, **overrides)
            return (f"SELECT persistent_intent_lab.register_intent({q(ident(x['op']))},{q(ident(x['permit']))},"
                    f"{q(x['digest'])},decode('{x['intent'].hex()}','hex'),decode('{x['context'].hex()}','hex'),"
                    f"'{ident(10)}','{ident(2)}',{x['epoch']},to_timestamp({x['created']}),to_timestamp({x['expires']}));")

        def start_intent(f, event_id, actor, nonce, ctx=None):
            return ("SELECT step_up_lab.start_challenge(" + ','.join(q(v) for v in
                    (ident(event_id),ident(f['op']),ctx or f['digest'],ident(10),ident(2),actor,digest(nonce)))
                    + f",{f['epoch']});")

        def consume_intent(f, owner_event, approver_event, **overrides):
            x = dict(f, **overrides)
            return ("SELECT registry_epoch FROM persistent_intent_lab.consume(" + ','.join(q(v) for v in
                    (ident(x['op']),ident(x['permit']),x['digest'],ident(owner_event),ident(approver_event))) + ");")

        # Re-hash both objects to prove that checking hashes alone is insufficient.
        def with_context(f, altered):
            replacement = hashlib.sha256(altered).hexdigest().encode('ascii')
            previous = hashlib.sha256(f['context']).hexdigest().encode('ascii')
            rewritten = f['intent'].replace(previous, replacement, 1)
            if rewritten == f['intent']:
                raise AssertionError('fixture context digest was not changed')
            return dict(f, context=altered, intent=rewritten, digest=hashlib.sha256(rewritten).hexdigest())

        def changed_actor(f, before, after):
            # Replace the last matching UUID in the actor records (not Binding metadata).
            index = f['context'].rfind(utf(ident(before)))
            if index < 0:
                raise AssertionError('missing actor fixture field')
            altered = f['context'][:index] + utf(ident(after)) + f['context'][index+38:]
            return with_context(f, altered)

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
        deny(intent_role, register(intent_fixture,intent=extended,digest=hashlib.sha256(extended).hexdigest()),
             '23514', 'rehashed intent trailing byte denied')
        ok('postgres','SELECT count(*) FROM persistent_intent_lab.intents;', '0', 'forged contexts left no rows')
        intent_fixture = fixture(1600,1700)
        deny(stepup_role, register(intent_fixture), '42501', 'verifier cannot register intent')
        deny(intent_role, consume_intent(intent_fixture,1800,1801), '42501', 'intent author cannot consume')
        deny(intent_role, 'SELECT * FROM persistent_intent_lab.intents;', '42501', 'author cannot read raw intents')
        deny(stepup_role, 'SELECT * FROM persistent_intent_lab.receipts;', '42501', 'verifier cannot read raw receipts')
        deny(stepup_role, consume_intent(intent_fixture,1800,1801), '23514', 'unregistered intent denied')
        deny(intent_role, register(intent_fixture, digest='0'*64), '23514', 'wrong canonical hash denied')
        deny(intent_role, register(intent_fixture, context=b'altered'), '23514', 'context bytes not bound to intent denied')
        deny(intent_role, register(intent_fixture, permit=1701), '23514', 'permit substitution denied')
        deny(intent_role, register(intent_fixture, op=1601), '23514', 'operation substitution denied')
        deny(intent_role, register(intent_fixture, epoch=6), '23514', 'stale epoch denied')
        deny(intent_role, register(intent_fixture, expires=intent_fixture['expires']-1), '23514', 'expiry substitution denied')
        deny(intent_role, register(fixture(1602,1702,age=20)), '23514', 'late registration denied')
        deny(intent_role, register(fixture(1603,1703,lifetime=301)), '23514', 'overlong intent denied')
        intent_fixture = fixture(1600,1700)
        ok(intent_role, "BEGIN; SET LOCAL synchronous_commit=off; " + register(intent_fixture) + " SHOW synchronous_commit; ROLLBACK;",
           't\non', 'registration forces synchronous commit')
        ok('postgres','SELECT count(*) FROM persistent_intent_lab.intents;', '0', 'rollback leaves no intent')
        intent_fixture = fixture(1600,1700)
        ok(intent_role, register(intent_fixture), 't', 'persistent intent committed')
        deny(intent_role, register(intent_fixture), '23505', 'duplicate registration denied')
        deny(intent_role, register(fixture(1604,1600)), '23505', 'cross-type reference replay denied')
        ok(stepup_role, start_intent(intent_fixture,1800,'OWNER',1850), label='persistent owner challenge')
        ok(stepup_role, event(1800,110,1850,1860), '', 'persistent owner event')
        ok(stepup_role, start_intent(intent_fixture,1801,'APPROVER',1851), label='persistent approver challenge')
        ok(stepup_role, event(1801,102,1851,1861), '', 'persistent approver event')
        deny(stepup_role, consume_intent(intent_fixture,1800,1801,permit=1701), '23514', 'wrong permit denied at consume')
        deny(stepup_role, consume_intent(intent_fixture,1800,1801,digest='e'*64), '23514', 'wrong digest denied at consume')
        deny(stepup_role, consume_intent(intent_fixture,1801,1800), '23514', 'swapped events denied')
        ok(stepup_role, "BEGIN; SET LOCAL synchronous_commit=off; " + consume_intent(intent_fixture,1800,1801)
           + " SHOW synchronous_commit; ROLLBACK;", '7\non', 'consumption forces synchronous commit')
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
        deny('postgres','SET ROLE safeai_idbind_owner; TRUNCATE persistent_intent_lab.receipts;', '42501', 'immutable receipt')
        # Even a no-op bulk UPDATE must be rejected by the immutable-history guard.
        deny('postgres','SET ROLE safeai_idbind_owner; UPDATE persistent_intent_lab.intents SET digest=digest;', '42501', 'immutable intent')
        late = fixture(1610,1710)
        ok(stepup_role, start_intent(late,1810,'OWNER',1870), label='legacy challenge before registration')
        deny(intent_role, register(late), '23514', 'cannot register after challenge')
        legacy = fixture(1611,1711)
        ok(intent_role, register(legacy),'t','register intent for legacy bypass test')
        ok(stepup_role, start_intent(legacy,1811,'OWNER',1871), label='legacy owner challenge')
        ok(stepup_role, event(1811,110,1871,1881),'','legacy owner event')
        ok(stepup_role, start_intent(legacy,1812,'APPROVER',1872), label='legacy approver challenge')
        ok(stepup_role, event(1812,102,1872,1882),'','legacy approver event')
        ok(stepup_role, consume(1611,1811,1812,legacy['digest']),'7','legacy consumption burns events')
        deny(stepup_role, consume_intent(legacy,1811,1812),'23505','legacy consumption cannot mint persistent receipt')
        ok('postgres','SELECT count(*) FROM persistent_intent_lab.receipts;','1','legacy path created no receipt')
        expired = fixture(1612,1712,age=30,lifetime=10)
        ok('postgres', "INSERT INTO persistent_intent_lab.intents VALUES ("
           + f"'{ident(expired['op'])}','{ident(expired['permit'])}','{expired['digest']}',"
           + f"decode('{expired['intent'].hex()}','hex'),decode('{expired['context'].hex()}','hex'),"
           + f"'{ident(10)}','{ident(2)}',7,to_timestamp({expired['created']}),"
           + f"to_timestamp({expired['created']+1}),to_timestamp({expired['expires']}));", '', 'expired intent fixture')
        deny(stepup_role,consume_intent(expired,1800,1801),'23514','expired intent denied')
        if opts.jdbc_v3:
            # Real pgJDBC and real registry. Only this disposable runner creates the
            # synthetic authority/manifest fixture. The privileged observer is test-only.
            here = pathlib.Path(__file__).resolve().parent
            target = here / 'target'
            driver = target / 'lib/postgresql-42.7.15.jar'
            harness = target / 'test-classes/ru/safeai/attestation/LabSourceEvidenceV3JdbcIT.class'
            if not driver.is_file() or not harness.is_file():
                raise RuntimeError('Missing reviewed JDBC driver or V3 test classes')
            classpath = os.pathsep.join(str(p) for p in (target/'test-classes', target/'classes', target/'lib/*'))
            passwords = {role: secrets.token_urlsafe(32) for role in (R, intent_role, stepup_role)}
            env = dict(os.environ, SAFEAI_V3_IT_URL=f'jdbc:postgresql://127.0.0.1:{loopback_port(container)}/{DB}',
                       SAFEAI_V3_IT_READER=passwords[R], SAFEAI_V3_IT_AUTHOR=passwords[intent_role],
                       SAFEAI_V3_IT_VERIFIER=passwords[stepup_role])
            def java_case(mode, f, owner_event, approver_event):
                result = subprocess.run([opts.java, '-cp', classpath, 'ru.safeai.attestation.LabSourceEvidenceV3JdbcIT',
                                         mode, str(f['op']), str(f['permit']), str(f['created']),
                                         str(owner_event), str(approver_event)], env=env, stdin=subprocess.DEVNULL,
                                        capture_output=True, text=True, timeout=60)
                if mode == 'crash-after-close':
                    if result.returncode != 73 or result.stdout.strip():
                        raise AssertionError('Disposable V3 JVM did not terminate at the injected close boundary')
                    return
                if result.returncode:
                    # Never print the process environment or credentials.
                    detail = result.stderr
                    for password in passwords.values():
                        detail = detail.replace(password, '[REDACTED]')
                    raise AssertionError(f'V3 JDBC case {mode} failed: {detail}')
                expected = ('REGISTERED '+f['digest']) if mode == 'register' else ('JDBC V3 CASE PASS: '+mode)
                if result.stdout.strip() != expected:
                    raise AssertionError('Unexpected V3 JDBC result: '+mode)
            def seed(role, sql, expected=None):
                result = raw(role, sql)
                if result.returncode or (expected is not None and result.stdout.strip()!=expected):
                    raise AssertionError('V3 disposable fixture failed: '+result.stderr)
            def observe(f, owner_event, approver_event):
                # Read-only reconciliation after all application threads/processes ended.
                # Absence here is a test assertion, NOT permission to retry in production.
                op = ident(f['op'])
                owner = ident(owner_event)
                approver = ident(approver_event)
                return admin("BEGIN READ ONLY; SELECT (SELECT count(*) FROM step_up_lab.consumptions WHERE operation_id="+q(op)+"),"
                             "(SELECT count(*) FROM persistent_intent_lab.receipts WHERE operation_id="+q(op)+"),"
                             "(SELECT count(*) FROM persistent_intent_lab.receipts r JOIN persistent_intent_lab.intents i USING(operation_id) "
                             "JOIN step_up_lab.consumptions c USING(operation_id) WHERE r.operation_id="+q(op)+
                             " AND i.permit_id="+q(ident(f['permit']))+" AND i.digest="+q(f['digest'])+
                             " AND r.owner_event="+q(owner)+" AND r.approver_event="+q(approver)+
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
                        seed(stepup_role,'BEGIN; '+consume_intent(f,oe,ae)+' ROLLBACK;','7')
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
        ok(stepup_role,start_intent(stale,1820,'OWNER',1890),label='owner before revocation')
        ok(stepup_role,event(1820,110,1890,1895),'','owner event before revocation')
        ok(stepup_role,start_intent(stale,1821,'APPROVER',1891),label='approver before revocation')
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
        for grant, revoke, message in (
                ('ALTER DEFAULT PRIVILEGES FOR ROLE safeai_idbind_owner IN SCHEMA permit_issuance_lab GRANT SELECT ON TABLES TO safeai_idbind_reader;',
                 'ALTER DEFAULT PRIVILEGES FOR ROLE safeai_idbind_owner IN SCHEMA permit_issuance_lab REVOKE SELECT ON TABLES FROM safeai_idbind_reader;',
                 'UNSAFE_SIGNING_DEFAULT_ACL'),
                ('GRANT SELECT ON permit_issuance_lab.reservations TO safeai_idbind_reader;',
                 'REVOKE SELECT ON permit_issuance_lab.reservations FROM safeai_idbind_reader;',
                 'UNSAFE_SIGNING_JOURNAL_ACL')):
            admin(grant)
            admin(f'ALTER ROLE {MIGRATOR} LOGIN;')
            try:
                rejected = raw(MIGRATOR, migration_sql(5), True)
                check_migration(rejected.returncode != 0 and message in rejected.stderr
                    and admin("SELECT to_regclass('permit_issuance_lab.signing_starts') IS NULL AND NOT EXISTS "
                              "(SELECT FROM pg_constraint WHERE conname='reservations_permit_digest_uq');") == 't',
                    'V5 ACL drift denied atomically: ' + message)
            finally:
                admin(f'ALTER ROLE {MIGRATOR} NOLOGIN;')
                admin(revoke)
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
            admin(f"ALTER ROLE {MIGRATOR} LOGIN PASSWORD '{migrator_password}';")
            try:
                flyway(container, migrator_password, 'validate')
                check_migration(True, 'Flyway validate V1-V5')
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
                    (copy / 'V6__rollback_probe.sql').write_text(
                        'SET LOCAL ROLE safeai_idbind_owner;\n'
                        'CREATE TABLE identity_binding.rollback_probe(id integer);\n'
                        "DO $$ BEGIN RAISE EXCEPTION 'SAFEAI_TEST_ROLLBACK'; END; $$;\n",
                        encoding='utf-8')
                    flyway(container, migrator_password, 'migrate', locations=copy, denial='SAFEAI_TEST_ROLLBACK')
                    check_migration(admin("SELECT to_regclass('identity_binding.rollback_probe') IS NULL "
                                          "AND NOT EXISTS (SELECT FROM attestation_history.flyway_schema_history "
                                          "WHERE version='6');") == 't', 'failed V6 rolls back DDL and history')
                flyway(container, migrator_password, 'validate')
                check_migration(True, 'original migration history remains valid')
            finally:
                admin(f'ALTER ROLE {MIGRATOR} NOLOGIN PASSWORD NULL;')
        check_migration(admin(f"SELECT NOT rolcanlogin FROM pg_roles WHERE rolname='{MIGRATOR}';") == 't',
                        'migrator disabled after migration')
        print(f'ATTESTATION MIGRATION PASS: {migration_checks} checks; '
              + ('real Flyway' if opts.flyway else 'transactional psql, no network'), flush=True)
    finally:
        subprocess.run(['docker', 'rm', '-f', '-v', container], capture_output=True, timeout=30)


if __name__ == '__main__':
    main()
