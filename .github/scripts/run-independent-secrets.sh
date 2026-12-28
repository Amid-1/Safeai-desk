#!/usr/bin/env bash
set -euo pipefail
work="$1"
reports="$2"
mkdir -p "$work" "$reports"
image='ghcr.io/gitleaks/gitleaks:v8.30.1@sha256:b109bc5f8f76a38196a3e413704fc5b9e3c32360bce4e4b603bd6f45b3721dbb'
printf '%s\n' "$image" > "$reports/image.txt"
docker pull "$image"
# Use stock detection config, not an ignore file from the untrusted target branch.
# /scan contains a Git archive of the checked-out SHA, without .git, credentials or ignored files.
mkdir -p "$work/source" "$work/raw"
git archive --format=tar HEAD | tar -xf - -C "$work/source"
# A Git archive may omit export-ignore entries or apply export-subst.
# Require the snapshot to contain every regular tracked blob, byte for byte.
python3 - "$work/source" <<'PY_CHECK'
import hashlib
from pathlib import Path
import subprocess
import sys
root = Path(sys.argv[1])
algorithm = subprocess.check_output(['git', 'rev-parse', '--show-object-format'], text=True).strip()
entries = subprocess.check_output(['git', 'ls-tree', '-r', '-z', 'HEAD']).split(b'\0')
for entry in filter(None, entries):
    metadata, name = entry.split(b'\t', 1)
    mode, kind, oid = metadata.split()
    path = root / name.decode('utf-8')
    if mode not in (b'100644', b'100755') or kind != b'blob' or path.is_symlink() or not path.is_file():
        raise SystemExit('FAIL: incomplete or non-regular Gitleaks snapshot')
    data = path.read_bytes()
    blob = b'blob ' + str(len(data)).encode() + b'\0' + data
    if hashlib.new(algorithm, blob).hexdigest().encode() != oid:
        raise SystemExit('FAIL: Gitleaks snapshot differs from tracked blob')
PY_CHECK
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
  "$image" dir /src --redact=100 --ignore-gitleaks-allow --exit-code 1 \
  --report-format json --report-path /out/findings.json > "$work/raw/scan.log" 2>&1 || status=$?
python3 .github/scripts/independent-security.py secrets "$work/raw/findings.json" \
  "$reports/findings.json" "$status"
