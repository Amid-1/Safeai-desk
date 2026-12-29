#!/usr/bin/env bash
# The previous pinned Trivy action installs the explicit v0.76.2 binary.
# No raw findings or scanner logs are written to the checkout or artifact.
set -euo pipefail
umask 077
if [[ $# != 1 || "$1" != /* || -e "$1" || -L "$1" ]]; then
    echo 'TRIVY-SECRETS: invalid or existing summary path' >&2
    exit 1
fi
summary="$1"
root="$(git rev-parse --show-toplevel)"
cd "$root"
case "$summary" in
    "$root"/*) echo 'TRIVY-SECRETS: summary must be outside checkout' >&2; exit 1 ;;
esac
printf '{"status":"FAIL","stage":"preflight"}\n' > "$summary"
work="$(mktemp -d "${TMPDIR:-/tmp}/safeai-trivy-secret-XXXXXX")"
trap 'rm -rf -- "$work"' EXIT
if ! trivy --version > "$work/version.log" 2>&1 ||
   ! grep -Fxq 'Version: 0.76.2' "$work/version.log"; then
    echo 'TRIVY-SECRETS: expected Trivy 0.76.2 is unavailable' >&2
    exit 1
fi
# Explicit empty config and no ignore files: no candidate-side Trivy filters.
printf '{}\n' > "$work/config.yaml"
printf '{"status":"FAIL","stage":"scan"}\n' > "$summary"
status=0
trivy --config "$work/config.yaml" fs \
    --scanners secret --severity UNKNOWN,LOW,MEDIUM,HIGH,CRITICAL \
    --ignorefile="" --secret-config="" \
    --exit-code 42 --format json --output "$work/findings.json" . \
    > "$work/scan.log" 2>&1 || status=$?
printf '{"status":"FAIL","stage":"report","scanner_exit":%d}\n' "$status" > "$summary"
python3 -B .github/scripts/independent-security.py trivy-secrets \
    "$work/findings.json" "$summary" "$status" --source-root "$root"
