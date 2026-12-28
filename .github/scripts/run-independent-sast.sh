#!/usr/bin/env bash
# Candidate scanner: fetch public rules without mounting application code; scan offline.
set -euo pipefail
scope="$1"
work="$2"
reports="$3"
root="$PWD"
image='semgrep/semgrep:1.189.0'
mkdir -p "$work/rules" "$work/raw" "$reports"
case "$scope" in
  backend-java|attestation-java) packs=(java) ;;
  frontend-and-workflows) packs=(javascript typescript github-actions default) ;;
  *) echo 'Unknown scanner scope' >&2; exit 1 ;;
esac
python3 .github/scripts/independent-security.py targets "$scope" "$work/targets.json"
# Exact Git-tracked file arguments: no PR content evaluated as shell source.
mapfile -d '' -t targets < <(python3 -c 'import json,sys; [sys.stdout.buffer.write(p.encode()+b"\0") for p in json.load(open(sys.argv[1]))]' "$work/targets.json")
(( ${#targets[@]} > 0 ))
# Registry rules are for internal security scanning. Record the exact bytes used.
# A reviewed immutable rule/image lock is still required before acceptance of this migration.
for pack in "${packs[@]}"; do
  curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
    --max-time 120 --max-filesize 33554432 \
    "https://semgrep.dev/c/p/$pack" --output "$work/rules/$pack.yml"
  test -s "$work/rules/$pack.yml"
done
(cd "$work/rules" && sha256sum -- *.yml) > "$reports/rules.sha256"
docker pull "$image"
# Run by the resolved image ID, not a mutable tag; record its registry digest separately.
resolved="$(docker image inspect --format '{{.Id}}' "$image")"
[[ "$resolved" =~ ^sha256:[0-9a-f]{64}$ ]]
docker image inspect --format '{{json .RepoDigests}}' "$image" > "$reports/image-digests.json"
version="$(docker run --rm --network none --entrypoint semgrep "$resolved" --version)"
test "$version" = '1.189.0'
printf '%s\n' "$version" > "$reports/version.txt"
# No credentials, writable checkout or scanner network access; raw reports stay in runner scratch.
status=0
docker run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
  --tmpfs /tmp:rw,nosuid,nodev,size=256m,mode=1777 \
  --user "$(id -u):$(id -g)" -e HOME=/tmp -e XDG_CACHE_HOME=/tmp \
  -e SEMGREP_SEND_METRICS=off \
  -v "$root:/src:ro" -v "$work/rules:/rules:ro" -v "$work/raw:/out:rw" -w /src \
  --entrypoint semgrep "$resolved" scan --config /rules --metrics=off --disable-version-check \
  --strict --error --disable-nosem --no-git-ignore --max-target-bytes 0 --timeout-threshold 1 \
  --json --output /out/findings.json "${targets[@]}" > "$work/raw/scan.log" 2>&1 || status=$?
# Validate the actual reported files and findings independently of the scanner exit code.
python3 .github/scripts/independent-security.py sast "$work/raw/findings.json" \
  "$reports/findings.json" "$status" "$work/targets.json"
