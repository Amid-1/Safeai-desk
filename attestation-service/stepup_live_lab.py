#!/usr/bin/env python3
"""Disposable synthetic local E2E only. No access to the SafeAI database or OpenBao admin API."""
import argparse
import os
import pathlib
import secrets
import subprocess
import time
import uuid

from lab_migrations import BOOTSTRAP, MIGRATOR, flyway

HERE = pathlib.Path(__file__).resolve().parent
DB = 'safeai_attestation_lab'
ISSUER = 'http://localhost:18881/realms/safeai-erasure-lab'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--image', default='pgvector/pgvector:0.8.7-pg16-trixie@sha256:'
                        '9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a')
    opts = parser.parse_args()
    if input('Synthetic local lab, no SafeAI data. Type LAB to continue: ') != 'LAB':
        raise RuntimeError('Cancelled')
    owner, approver = (uuid.UUID(input(f'Keycloak {actor} Subject UUID: ').strip())
                       for actor in ('owner', 'approver'))
    if owner == approver or not owner.int or not approver.int:
        raise RuntimeError('Distinct subjects required')
    image = subprocess.check_output(['docker', 'image', 'inspect', '--format', '{{.Id}}', opts.image],
                                    text=True).strip()
    if not image.startswith('sha256:') or len(image) != 71:
        raise RuntimeError('Expected one local image ID')
    container = 'safeai-stepup-live-' + uuid.uuid4().hex[:12]
    reader, writer, admin, migrator = (secrets.token_urlsafe(32) for _ in range(4))
    owner_id, approver_id, org, owner_user, approver_user = (uuid.uuid4() for _ in range(5))
    started = False

    def sql(role, statement, transaction=False):
        cmd = ['docker', 'exec', '-i', container, 'psql', '-X', '-qAt', '-v',
               'ON_ERROR_STOP=1', '-U', role, '-d', DB]
        if transaction:
            cmd.append('-1')
        proc = subprocess.run(cmd + ['-f', '-'], input=statement, text=True,
                              capture_output=True, timeout=30)
        if proc.returncode:
            raise RuntimeError('Disposable database statement failed (details withheld)')
        return proc.stdout.strip()

    try:
        # Docker metadata includes the disposable admin password; never use a real secret here.
        env = dict(os.environ, POSTGRES_PASSWORD=admin)
        subprocess.run(['docker', 'run', '--rm', '-d', '--pull', 'never', '--name', container,
                        '-p', '127.0.0.1::5432', '-e', 'POSTGRES_PASSWORD', '-e', 'POSTGRES_DB='+DB,
                        '-e', 'POSTGRES_HOST_AUTH_METHOD=scram-sha-256',
                        image], env=env, check=True, capture_output=True, timeout=45)
        started = True
        for _ in range(90):
            ready = subprocess.run(['docker', 'exec', container, 'sh', '-c',
                                    'test "$(cat /proc/1/comm)" = postgres && '
                                    'pg_isready -q -U postgres -d safeai_attestation_lab'],
                                   capture_output=True, timeout=5)
            if ready.returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError('Disposable PostgreSQL not ready')
        if not 160000 <= int(sql('postgres', 'SHOW server_version_num;')) < 170000:
            raise RuntimeError('Expected PostgreSQL 16')
        sql('postgres', BOOTSTRAP.read_text(encoding='utf-8'), True)
        sql('postgres', f"ALTER ROLE {MIGRATOR} LOGIN PASSWORD '{migrator}';")
        try:
            flyway(container, migrator, 'migrate')
            flyway(container, migrator, 'validate')
        finally:
            sql('postgres', f'ALTER ROLE {MIGRATOR} NOLOGIN PASSWORD NULL;')
        sql('postgres', 'ALTER ROLE safeai_idbind_proposer LOGIN; ALTER ROLE safeai_idbind_approver LOGIN;'
            f"ALTER ROLE safeai_idbind_reader LOGIN PASSWORD '{reader}';"
            f"ALTER ROLE safeai_stepup_lab LOGIN PASSWORD '{writer}';")
        for binding, subject, user in ((owner_id, owner, owner_user), (approver_id, approver, approver_user)):
            sql('safeai_idbind_proposer', f"SELECT identity_binding.propose('{binding}','{ISSUER}',"
                f"'{subject}','{org}','{user}','{uuid.uuid4()}');")
            sql('safeai_idbind_approver', f"SELECT identity_binding.approve('{binding}','{uuid.uuid4()}');")
        sql('postgres', 'ALTER ROLE safeai_idbind_proposer NOLOGIN; ALTER ROLE safeai_idbind_approver NOLOGIN;')
        address = subprocess.check_output(['docker','port',container,'5432/tcp'], text=True).strip()
        host, port = address.rsplit(':', 1)
        if host != '127.0.0.1' or not port.isdigit():
            raise RuntimeError('Expected IPv4 loopback only')
        env = dict(os.environ, SAFEAI_STEPUP_DISPOSABLE_READER=reader, SAFEAI_STEPUP_DISPOSABLE_WRITER=writer)
        subprocess.run(['bash', str(HERE/'run.sh'), 'stepup-live',
                        f'jdbc:postgresql://127.0.0.1:{port}/{DB}', str(owner_id), str(approver_id)],
                       env=env, check=True)
    finally:
        if started:
            subprocess.run(['docker','rm','-f','-v',container], capture_output=True, timeout=30, check=True)


if __name__ == '__main__':
    try:
        main()
    except (Exception, KeyboardInterrupt):
        raise SystemExit('STEP-UP LIVE LAB FAILED (no secrets printed)')
