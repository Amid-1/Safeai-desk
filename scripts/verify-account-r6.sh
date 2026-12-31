#!/usr/bin/env bash
# SafeAI-Desk/scripts/verify-account-r6.sh
# Только временная PostgreSQL 16, loopback с одноразовым паролем SCRAM.
set -euo pipefail
cd "$(dirname "$0")/.."
if command -v brew >/dev/null; then export PATH="$(brew --prefix postgresql@16)/bin:$PATH"; fi
m=backend/src/main/resources/db/migration
test -f "$m/V117__knowledge_signed_execution.sql"
test "$(find "$m" -iname 'V118*sql')" = "$m/V118__account_lifecycle.sql"
pg_ctl --version | grep ' 16\.'
t=$(mktemp -d /tmp/safeai-r6.XXXXXXXX)
cleanup() {
  if [[ -f "$t/db/postmaster.pid" ]]; then pg_ctl -D "$t/db" stop -m fast || return 1; fi
  rm -rf "$t"
}
trap cleanup EXIT
unset PGHOSTADDR PGHOST PGSERVICE PGSERVICEFILE PGOPTIONS PGDATABASE PGUSER PGPASSWORD PGPORT
export R6_TMP="$t" PGHOST=127.0.0.1 PGUSER=postgres
PGPORT=$(python3 -I -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1])')
PGPASSWORD=$(openssl rand -hex 32)
export PGPORT PGPASSWORD
printf '%s' "$PGPASSWORD" > "$t/password"
export PGDATABASE=safeai_r6_disposable
initdb -U postgres -D "$t/db" -A scram-sha-256 --pwfile "$t/password" --locale=C -E UTF8 >/dev/null
pg_ctl -D "$t/db" -l "$t/log" -o "-h 127.0.0.1 -p $PGPORT -c unix_socket_directories=''" start || { cat "$t/log"; exit 1; }
createdb "$PGDATABASE"
psql -Xq -v ON_ERROR_STOP=1 -f infra/account/fixture.sql
for i in 1 2; do psql -Xq -v ON_ERROR_STOP=1 -f infra/postgres/prepare-account-v118.sql; done
# Ошибка в конце DDL должна откатить все таблицы, типы и функции.
psql -Xq -v ON_ERROR_STOP=1 -c 'ALTER DEFAULT PRIVILEGES FOR ROLE safeai_migrator IN SCHEMA account_guard GRANT SELECT ON TABLES TO safeai_account_api'
if psql -Xq -v ON_ERROR_STOP=1 -1 -c 'SET SESSION AUTHORIZATION safeai_migrator' -f "$m/V118__account_lifecycle.sql" 2>"$t/expected"; then
  echo 'Опасные права не отклонены' >&2
  exit 1
fi
grep -qF "R6 unexpected default grants" "$t/expected"
test "$(psql -XAt -c "SELECT NOT EXISTS(SELECT FROM pg_class WHERE relnamespace='account_guard'::regnamespace)
  AND NOT EXISTS(SELECT FROM pg_type WHERE typnamespace='account_guard'::regnamespace)
  AND NOT EXISTS(SELECT FROM pg_proc WHERE pronamespace='account_guard'::regnamespace)")" = t
psql -Xq -v ON_ERROR_STOP=1 -c 'ALTER DEFAULT PRIVILEGES FOR ROLE safeai_migrator IN SCHEMA account_guard REVOKE SELECT ON TABLES FROM safeai_account_api'
psql -Xq -v ON_ERROR_STOP=1 -1 -c 'SET SESSION AUTHORIZATION safeai_migrator' -f $m/V118__account_lifecycle.sql
javac -encoding UTF-8 -d "$t" backend/src/main/java/ru/safeai/gateway/erasure/AccountProof.java infra/account/AccountProofDrill.java
python3 -I -B infra/account/acceptance.py
pg_dump -Fc -f "$t/dump"
createdb r6_restore
pg_restore -e -1 -d r6_restore "$t/dump"
test "$(psql -XAt -d r6_restore -c "SELECT count(*) FROM account_guard.receipt WHERE result='LOCAL_ACCESS_DISABLED'")" = 1
test "$(psql -XAt -d r6_restore -c "SELECT account_guard.active()")" = f
test "$(psql -XAt -d r6_restore -c "SELECT account_guard.catalog_ok()")" = t
python3 -I -B infra/account/crash_restore.py
echo 'R6 SQL LAB PASS — PRODUCTION HOLD'
