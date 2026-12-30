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
fail_preflight() {
    # Only fixed internal reason codes are passed here. No scanner output.
    printf '{"status":"FAIL","stage":"preflight","reason":"%s"}\n' "$1" > "$summary"
    echo "TRIVY-SECRETS: FAIL; stage=preflight; reason=$1" >&2
    exit 1
}
commit="$(git rev-parse --verify HEAD)" || fail_preflight checkout-unavailable
if [[ ! "$commit" =~ ^([0-9a-f]{40}|[0-9a-f]{64})$ ]] ||
   [[ "${GITHUB_SHA:-$commit}" != "$commit" ]]; then
    fail_preflight checkout-commit-mismatch
fi
command -v trivy >/dev/null 2>&1 || fail_preflight trivy-not-found
work="$(mktemp -d "${TMPDIR:-/tmp}/safeai-trivy-secret-XXXXXX")" || fail_preflight scratch-unavailable
trap 'rm -rf -- "$work"' EXIT
trivy --version > "$work/version.log" 2>&1 || fail_preflight trivy-version-command-failed
grep -Fxq 'Version: 0.76.2' "$work/version.log" || fail_preflight trivy-version-mismatch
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
if [[ "$(git rev-parse --verify HEAD)" != "$commit" ]]; then
    printf '{"status":"FAIL","stage":"report","reason":"checkout-commit-changed","scanner_exit":%d}\n' "$status" > "$summary"
    echo 'TRIVY-SECRETS: checkout commit changed during scan' >&2
    exit 1
fi
python3 -B .github/scripts/independent-security.py trivy-secrets \
    "$work/findings.json" "$summary" "$status" --source-root "$root" --expected-commit "$commit"
