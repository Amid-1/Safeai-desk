#!/usr/bin/env bash
# Scan independent CycloneDX snapshots of resolved dependencies, with no exemptions/baseline.
set -euo pipefail
input="$1"
output="$2"
work="$3"
image='ghcr.io/google/osv-scanner:v2.8.1@sha256:d643fe87a1690564aad3675d994a2b602b03ac8284f54ee832b2222d0c0c2612'
mkdir -p "$output" "$work"
# Empty config from runner scratch; no repository-side advisory suppression.
: > "$input/osv-scanner.toml"
printf '%s\n' "$image" > "$output/image.txt"
docker pull "$image"
# Fetch complete public databases, never upload dependency coordinates to an API.
db="$work/db"
for ecosystem in Maven npm; do
  mkdir -p "$db/osv-scalibr/$ecosystem"
  curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
    --max-time 300 --max-filesize 536870912 \
    "https://osv-vulnerabilities.storage.googleapis.com/$ecosystem/all.zip" \
    --output "$db/osv-scalibr/$ecosystem/all.zip"
  unzip -tq "$db/osv-scalibr/$ecosystem/all.zip" >/dev/null
done
(cd "$db" && sha256sum osv-scalibr/{Maven,npm}/all.zip) > "$output/databases.sha256"
failed=0
for module in backend attestation frontend; do
  test -s "$input/$module.cdx.json"
  status=0
  docker run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
    --tmpfs /tmp:rw,nosuid,nodev,size=128m,mode=1777 \
    --user "$(id -u):$(id -g)" -e HOME=/tmp \
    -e OSV_SCANNER_LOCAL_DB_CACHE_DIRECTORY=/db \
    -v "$db:/db:ro" -v "$input:/input:ro" -w /input \
    "$image" scan source --offline --format=json --all-packages --config /input/osv-scanner.toml \
    --lockfile="/input/$module.cdx.json" > "$work/$module.json" 2> "$work/$module.log" || status=$?
  if ! python3 .github/scripts/independent-security.py osv "$work/$module.json" \
    "$output/$module.json" "$status" "$input/$module.cdx.json"; then
    failed=1
  fi
done
exit "$failed"
