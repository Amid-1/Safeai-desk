#!/usr/bin/env bash
# SafeAI-Desk/scripts/account-r6-live.sh
# Однократный запуск только с отдельно подготовленным окружением роли на тестовом стенде.
set -euo pipefail
cd "$(dirname "$0")/../backend"
test "${SPRING_PROFILES_ACTIVE:-}" = dev
test "${SAFEAI_R6_ISOLATED:-}" = true
test -z "${SAFEAI_R6_BAO_TOKEN:-}${SAFEAI_R6_VERIFIER_PASSWORD:-}${SAFEAI_R6_API_PASSWORD:-}"
case "${1:-}" in
  prepare) test "$#" -eq 2; test -z "${SAFEAI_R6_DISPATCH_PASSWORD:-}${SAFEAI_R6_LOGOUT_TOKEN:-}" ;;
  dispatch) test "$#" -eq 1; test -z "${SAFEAI_R6_BAO_READ_TOKEN:-}"; test -z "${SAFEAI_R6_WORKER_PASSWORD:-}" ;;
  *) exit 2 ;;
esac
test -s target/r6-runtime-classpath.txt
exec java -cp "target/classes:$(cat target/r6-runtime-classpath.txt)" ru.safeai.gateway.erasure.AccountLifecycleCommand "$@"
