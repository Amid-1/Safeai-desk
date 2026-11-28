#!/usr/bin/env python3
"""Disposable actual PostgreSQL ACL/state tests. No host ports or main DB access."""
import argparse
import concurrent.futures
import pathlib
import subprocess
import time
import uuid

HERE = pathlib.Path(__file__).resolve().parent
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
    parser.add_argument('--image', default='pgvector/pgvector:0.8.6-pg16-bookworm')
    opts = parser.parse_args()
    image = subprocess.check_output(['docker', 'image', 'inspect', '--format', '{{.Id}}',
                                     opts.image], text=True).strip()
    if not image.startswith('sha256:') or len(image) != 71:
        raise RuntimeError('Expected a single existing local PostgreSQL image ID')
    container = 'safeai-idbind-it-' + uuid.uuid4().hex[:12]
    count = 0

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
        subprocess.run(['docker', 'run', '--rm', '-d', '--pull', 'never', '--network', 'none',
                        '--name', container, '-e', 'POSTGRES_HOST_AUTH_METHOD=trust', '-e',
                        'POSTGRES_DB=' + DB, image], check=True, capture_output=True, timeout=45)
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
        bootstrap = (HERE / 'sql' / 'bootstrap-lab.sql').read_text()
        proc = raw('postgres', bootstrap, single_transaction=True)
        if proc.returncode:
            raise AssertionError(proc.stderr)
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
        deny('postgres', 'SET ROLE safeai_idbind_owner; DELETE FROM identity_binding.bindings;', '42501', 'append-only trigger')
        ok('postgres', f'ALTER ROLE {R} INHERIT;', '', 'simulate role drift')
        deny(R, pair(4, 2), '42501', 'unsafe reader role rejected')
        ok('postgres', f'ALTER ROLE {R} NOINHERIT;', '', 'restore test role')
        ok(R, pair(4, 2), '2', 'reader recovered after role repair')
        print(f'IDENTITY BINDING POSTGRES PASS: {count} checks; disposable DB only', flush=True)
        baseline_count = count
        stepup = (HERE / 'sql' / 'step-up-lab.sql').read_text()
        proc = raw('postgres', stepup, single_transaction=True)
        if proc.returncode:
            raise AssertionError('Step-up migration failed: ' + proc.stderr)
        S = 'safeai_stepup_lab'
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

        ok('postgres', f"SELECT rolcanlogin FROM pg_roles WHERE rolname='{S}';", 'f', 'step-up role NOLOGIN')
        ok('postgres', f'ALTER ROLE {S} LOGIN;', '', 'enable disposable step-up role')
        deny(R, start(601,701,'OWNER',801), '42501', 'binding reader cannot create challenge')
        deny(S, 'SELECT * FROM identity_binding.bindings;', '42501', 'step-up cannot read raw bindings')
        deny(S, 'SELECT * FROM step_up_lab.events;', '42501', 'step-up cannot read raw events')
        deny(S, propose(9,109,201,309,499), '42501', 'step-up cannot enroll actors')
        deny(S, start(602,701,'APPROVER',802), '23514', 'approver cannot start before owner')
        deny(S, start(601,701,'OWNER',801,4), '23514', 'stale registry epoch rejected')
        ok(S, start(601,701,'OWNER',801), label='owner challenge committed')
        deny(S, start(603,701,'OWNER',803), '23505', 'duplicate owner challenge')
        deny(S, start(603,703,'OWNER',801), '23505', 'nonce reuse')
        deny(S, start(602,701,'APPROVER',802), '23514', 'owner challenge without auth is insufficient')
        deny(S, event(601,102,801,901), '23514', 'wrong subject')
        deny(S, event(601,104,802,901), '23514', 'wrong nonce')
        deny(S, event(601,104,801,901,"clock_timestamp()-interval '10 minutes'"), '23514', 'stale auth')
        deny(S, event(601,104,801,901,"clock_timestamp()+interval '10 minutes'"), '23514', 'future auth')
        ok(S, event(601,104,801,901), '', 'owner event committed')
        deny(S, event(601,104,801,902), '23505', 'event replay')
        deny(S, start(602,701,'APPROVER',802,ctx='b'*64), '23514', 'context substitution')
        ok(S, start(602,701,'APPROVER',802), label='approver challenge committed')
        deny(S, event(602,102,802,901), '23505', 'same token digest cannot form two events')
        ok(S, event(602,102,802,902), '', 'approver event committed')
        deny(S, consume(701,602,601), '23514', 'swapped event roles')
        deny(S, consume(701,601,602,'b'*64), '23514', 'wrong consumption context')
        deny(R, consume(701,601,602), '42501', 'reader cannot consume')
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            outcomes = list(pool.map(lambda _: raw(S, consume(701,601,602)), range(2)))
        if sum(p.returncode == 0 and p.stdout.strip() == '5' for p in outcomes) != 1 or \
                sum(p.returncode != 0 and '23505:' in p.stderr for p in outcomes) != 1:
            raise AssertionError('Concurrent consumption failed')
        count += 1
        print('PASS concurrent consumption: exactly one winner', flush=True)
        deny(S, consume(701,601,602), '23505', 'consumption replay')
        ok('postgres','SELECT count(*) FROM step_up_lab.consumptions;', '1', 'durable consumption')
        deny('postgres','SET ROLE safeai_idbind_owner; DELETE FROM step_up_lab.events;', '42501', 'append-only events')
        # A disposable admin fixture simulates an expired immutable challenge without sleeping.
        ok('postgres', "INSERT INTO step_up_lab.challenges VALUES ("
           + ','.join(q(v) for v in (ident(606),ident(706),context,ident(4),ident(2),'OWNER',digest(806)))
           + ",5,statement_timestamp()-interval '121 seconds',statement_timestamp()-interval '1 second');",
           '', 'expired challenge fixture')
        deny(S, event(606,104,806,906), '23514', 'expired challenge denied')
        deny(S, 'DELETE FROM step_up_lab.consumptions;', '42501', 'step-up cannot delete consumption')
        ok(S, start(604,704,'OWNER',804), label='second operation challenge')
        ok(S, event(604,104,804,904), '', 'second operation owner event')
        ok(S, start(605,704,'APPROVER',805), label='second operation approver challenge')
        ok(S, event(605,102,805,905), '', 'second operation approver event')
        ok(A, revoke(4,499), '6', 'revoke while events exist')
        deny(S, consume(704,604,605), '23514', 'revocation invalidates unconsumed pair')
        ok('postgres',f'ALTER ROLE {S} INHERIT;', '', 'simulate step-up role drift')
        deny(S, consume(701,601,602), '42501', 'unsafe step-up role denied')
        ok('postgres', f'ALTER ROLE {S} NOLOGIN NOINHERIT;', '', 'disable disposable actor')
        print(f'STEP-UP POSTGRES PASS: {count-baseline_count} checks; disposable DB only', flush=True)
    finally:
        subprocess.run(['docker', 'rm', '-f', '-v', container], capture_output=True, timeout=30)


if __name__ == '__main__':
    main()
