#!/usr/bin/env bash
set -euo pipefail
work="$1"
reports="$2"
mkdir -p "$work" "$reports"
image='ghcr.io/gitleaks/gitleaks:v8.30.1@sha256:b109bc5f8f76a38196a3e413704fc5b9e3c32360bce4e4b603bd6f45b3721dbb'
printf '%s\n' "$image" > "$reports/image.txt"
docker pull "$image"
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
docker run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
  --tmpfs /tmp:rw,nosuid,nodev,size=128m,mode=1777 \
  --user "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$work/source:/src:ro" -v "$work/raw:/out:rw" -w /src \
  "$image" dir /src --redact=100 --ignore-gitleaks-allow --exit-code 42 \
  --report-format json --report-path /out/findings.json > "$work/raw/scan.log" 2>&1 || status=$?
python3 .github/scripts/independent-security.py secrets "$work/raw/findings.json" \
  "$reports/findings.json" "$status" --source-root "$work/source"
