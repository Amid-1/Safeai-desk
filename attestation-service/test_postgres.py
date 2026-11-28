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
    finally:
        subprocess.run(['docker', 'rm', '-f', '-v', container], capture_output=True, timeout=30)


if __name__ == '__main__':
    main()
