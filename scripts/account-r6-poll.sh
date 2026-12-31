#!/usr/bin/env bash
# SafeAI-Desk/scripts/account-r6-poll.sh
# Один диспетчер на процесс. Повторный захват и предел попыток контролирует PostgreSQL.
set -euo pipefail
cd "$(dirname "$0")/.."
test "${SAFEAI_R6_ISOLATED:-}" = true
test "${SAFEAI_R6_REALM_MODE:-}" = isolated-realm
test "${SPRING_PROFILES_ACTIVE:-}" = dev
trap 'exit 0' TERM INT
delay=2
while true; do
  if result=$(bash scripts/account-r6-live.sh dispatch); then
    printf '%s\n' "$result"
    delay=2
    if [[ "$result" = NO_READY_JOB ]]; then sleep 10; fi
  else
    printf 'R6_DISPATCH_NOT_CONFIRMED retry=%s\n' "$delay" >&2
    sleep "$delay"
    if ((delay < 60)); then delay=$((delay*2)); fi
  fi
done
