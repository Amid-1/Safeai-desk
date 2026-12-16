#!/usr/bin/env python3
"""Shared lab migration paths and isolated Flyway invocation; no production entry point."""
import os
from pathlib import Path
import re
import subprocess

HERE = Path(__file__).resolve().parent
DB = 'safeai_attestation_lab'
MIGRATOR = 'safeai_attestation_migrator'
MIGRATIONS = HERE / 'src/main/resources/db/migration'
FILES = ('V1__identity_binding.sql', 'V2__step_up.sql', 'V3__permit_issuance.sql',
         'V4__persistent_intent.sql', 'V5__signing_outcome.sql')
BOOTSTRAP = HERE / 'sql/bootstrap/bootstrap-roles.sql'


def migration_sql(version):
    if version not in range(1, len(FILES) + 1):
        raise ValueError('Unexpected migration version')
    return (MIGRATIONS / FILES[version - 1]).read_text(encoding='utf-8')


def loopback_port(container):
    address = subprocess.check_output(
        ['docker', 'port', container, '5432/tcp'], text=True, timeout=10).strip()
    match = re.fullmatch(r'127\.0\.0\.1:([1-9][0-9]{0,4})', address)
    if not match or not 1 <= int(match[1]) <= 65535:
        raise RuntimeError('Expected one IPv4 loopback publication')
    return int(match[1])


def flyway(container, password, goal, *, target=None, locations=None, denial=None, restore_database=None):
    # Only generated lab names and random launcher passwords. Caller owns lifecycle.
    if not re.fullmatch(r'safeai-(?:idbind-it|stepup-live)-[0-9a-f]{12}', container):
        raise ValueError('Expected disposable lab container name')
    if not re.fullmatch(r'[A-Za-z0-9_-]{43}', password):
        raise ValueError('Expected disposable migrator credential')
    if goal not in ('migrate', 'validate', 'info', 'clean'):
        raise ValueError('Unsupported Flyway goal')
    if goal == 'clean' and denial is None:
        raise ValueError('Clean is a negative test only')
    if restore_database is not None and (goal != 'validate' or restore_database not in
            ('safeai_attestation_restore_old', 'safeai_attestation_restore_latest') or target is not None
            or locations is not None or denial is not None):
        raise ValueError('Restored database permits only reviewed Flyway validation')
    database = DB if restore_database is None else restore_database
    env = {key: value for key, value in os.environ.items()
           if not key.upper().startswith('FLYWAY_') and key != 'MAVEN_ARGS'}
    env.update(FLYWAY_URL=f'jdbc:postgresql://127.0.0.1:{loopback_port(container)}/{database}?sslmode=disable',
               FLYWAY_USER=MIGRATOR, FLYWAY_PASSWORD=password)
    command = ['bash', str(HERE / 'maven.sh'), 'flyway:' + goal,
               '-Dflyway.cleanDisabled=true', '-Dflyway.baselineOnMigrate=false',
               '-Dflyway.createSchemas=false', '-Dflyway.validateOnMigrate=true',
               '-Dflyway.outOfOrder=false', '-Dflyway.validateMigrationNaming=true',
               '-Dflyway.defaultSchema=attestation_history', '-Dflyway.schemas=attestation_history',
               '-Dflyway.placeholderReplacement=false', '-Dflyway.executeInTransaction=true',
               '-Dflyway.mixed=false']
    if target is not None:
        command.append(f'-Dflyway.target={target}')
    if locations is not None:
        command.append('-Dflyway.locations=filesystem:' + str(locations.resolve()))
    result = subprocess.run(command, env=env, capture_output=True, text=True, timeout=300)
    output = (result.stdout + result.stderr).replace(password, '[REDACTED]')
    if denial is None:
        if result.returncode:
            raise RuntimeError('Flyway ' + goal + ' failed:\n' + output[-8000:])
    elif result.returncode == 0 or denial.lower() not in output.lower():
        raise AssertionError('Expected Flyway denial: ' + denial + '\n' + output[-8000:])
    return output
