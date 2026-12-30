#!/usr/bin/env bash
# SafeAI-Desk/infra/scripts/prepare-local-knowledge-v115.sh
# Только подготовка локальной БД V114. Flyway запускается отдельно.
set -euo pipefail
cd "$(dirname "$0")/.."
test -f postgres/prepare-knowledge-v115.sql
case "$(docker context inspect --format '{{.Endpoints.docker.Host}}')" in unix://*) ;; *) echo "Требуется локальный Docker" >&2; exit 1 ;; esac
case "${DOCKER_HOST:-}" in ""|unix://*) ;; *) exit 1 ;; esac
docker compose --env-file ../backend/.env -f docker-compose.local.yml exec -T postgres sh -eu -c '
  test "$POSTGRES_DB" = safeai
  test "$POSTGRES_USER" = safeai
  export PGPASSWORD="$POSTGRES_PASSWORD"
  exec psql -X -w -v ON_ERROR_STOP=1 -h 127.0.0.1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -f -
' < postgres/prepare-knowledge-v115.sql
echo "Роль NOLOGIN и пустая схема подготовлены. Миграции не запускались."
