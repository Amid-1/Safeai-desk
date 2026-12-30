#!/usr/bin/env bash
set -euo pipefail
work="$1"
reports="$2"
mkdir -p "$work" "$reports"
# Docker Engine (not the CLI host or DOCKER_DEFAULT_PLATFORM) determines the native platform.
if ! platform=$(docker version --format '{{.Server.Os}}/{{.Server.Arch}}' 2>/dev/null); then
  echo 'FAIL: cannot determine Docker Engine platform' >&2
  exit 1
fi
# Official Gitleaks v8.30.1 platform-specific, immutable manifest digests.
# https://github.com/gitleaks/gitleaks/pkgs/container/gitleaks
case "$platform" in
  linux/amd64)
    image='ghcr.io/gitleaks/gitleaks:v8.30.1@sha256:b109bc5f8f76a38196a3e413704fc5b9e3c32360bce4e4b603bd6f45b3721dbb'
    ;;
  linux/arm64)
    image='ghcr.io/gitleaks/gitleaks:v8.30.1@sha256:6b2d52241f9d176fc59e6e3b026ea52c98f390070587d9475d6ee2bc64941815'
    ;;
  *)
    echo 'FAIL: unsupported Docker Engine platform; no fallback or emulation' >&2
    exit 1
    ;;
esac
printf '%s\n' "$platform" > "$reports/platform.txt"
printf '%s\n' "$image" > "$reports/image.txt"
printf 'Gitleaks platform: %s\n' "$platform"
docker pull --platform "$platform" "$image"
# Use stock detection config, not an ignore file from the untrusted target branch.
# Materialize raw committed blobs: archive/checkout may apply CRLF and export attributes.
mkdir "$work/raw"
python3 .github/scripts/create-security-snapshot.py "$work/source"
# Prevent repository-side suppression files. Fail rather than silently skip them.
for name in .gitleaks.toml .gitleaksignore; do
  if [[ -e "$work/source/$name" || -L "$work/source/$name" ]]; then
    echo 'Unexpected repository Gitleaks configuration; separate security review required' >&2
    exit 1
  fi
done
status=0
docker run --platform "$platform" --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
  --tmpfs /tmp:rw,nosuid,nodev,size=128m,mode=1777 \
  --user "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$work/source:/src:ro" -v "$work/raw:/out:rw" -w /src \
  "$image" dir /src --redact=100 --ignore-gitleaks-allow --exit-code 42 \
  --report-format json --report-path /out/findings.json > "$work/raw/scan.log" 2>&1 || status=$?
# Persist only the numeric exit code; raw logs and raw findings remain private.
printf '%s\n' "$status" > "$reports/scanner-exit.txt"
printf 'Gitleaks scanner exit: %s\n' "$status"
python3 .github/scripts/independent-security.py secrets "$work/raw/findings.json" \
  "$reports/findings.json" "$status" --source-root "$work/source"
