#!/usr/bin/env bash
# Candidate scanner: use exact reviewed rule bytes from the checkout; scan offline.
set -euo pipefail
scope="$1"
work="$2"
reports="$3"
root="$PWD"
image='semgrep/semgrep:1.189.0@sha256:2408c330d17e5454690bb878ecbe48161ca20dca131c763128f0dc4b01e27d40'

# Publish only fixed stage names, exit codes and public rule digests, even when
# an early fail-closed check prevents the scanner from producing a report.
mkdir -p "$reports"
stage=prepare
active_pack=
expected_digest=
observed_digest=
scanner_exit=null
finish() {
  local code="$1" result=FAIL
  trap - EXIT
  if (( code == 0 )); then result=PASS; fi
  if ! printf '{"status":"%s","stage":"%s","exit_code":%d,"scanner_exit":%s,"rule_pack":"%s","expected_sha256":"%s","observed_sha256":"%s"}\n' \
      "$result" "$stage" "$code" "$scanner_exit" "$active_pack" "$expected_digest" "$observed_digest" \
      > "$reports/run-status.json"; then
    echo 'SAST: FAIL; unable to write execution status' >&2
    exit 1
  fi
  if (( code != 0 )); then
    printf 'SAST: FAIL; stage=%s; rule_pack=%s; exit=%d; scanner_exit=%s\n' \
      "$stage" "${active_pack:-none}" "$code" "$scanner_exit" >&2
    if [[ -n "$expected_digest" && -n "$observed_digest" ]]; then
      printf 'SAST rule digest: expected=%s observed=%s\n' "$expected_digest" "$observed_digest" >&2
    fi
  fi
  exit "$code"
}
trap 'finish "$?"' EXIT

# Reject reused workspaces: stale rules or scanner output must never be accepted.
mkdir -p "$work"
mkdir "$work/rules" "$work/raw"
stage=scope
case "$scope" in
  backend-java|attestation-java) packs=(java) ;;
  frontend-and-workflows) packs=(javascript typescript github-actions default) ;;
  *) echo 'Unknown scanner scope' >&2; exit 1 ;;
esac
stage=target-inventory
python3 .github/scripts/independent-security.py targets "$scope" "$work/targets.json"
# Exact Git-tracked file arguments: no PR content evaluated as shell source.
# Avoid process substitution: failure generating the argument list must propagate.
python3 -c 'import json,sys; [sys.stdout.buffer.write(p.encode()+b"\0") for p in json.load(open(sys.argv[1]))]' "$work/targets.json" > "$work/targets.nul"
# Compatible with the system Bash on macOS; preserve each NUL-separated name.
targets=()
while IFS= read -r -d '' target; do
  targets+=("$target")
done < "$work/targets.nul"
(( ${#targets[@]} > 0 ))

# Use only the already reviewed, byte-for-byte snapshot. No registry request,
# cache fallback, rule substitution or automatic lock update is permitted.
rule_dir="$root/.github/security/semgrep-rules"
lock="$root/.github/security/semgrep-rules.sha256"
stage=rule-source
[[ -d "$rule_dir" && ! -L "$rule_dir" ]]
[[ -f "$lock" && ! -L "$lock" ]]
for pack in "${packs[@]}"; do
  active_pack="$pack"
  expected_digest=
  observed_digest=
  stage=rule-lock
  locked="$(grep -E "^[0-9a-f]{64}  ${pack}\.yml$" "$lock")"
  [[ "$locked" =~ ^[0-9a-f]{64}\ \ [a-z-]+\.yml$ ]]
  expected_digest="${locked%% *}"
  stage=rule-source
  printf 'SAST: loading reviewed rule pack %s\n' "$pack"
  source="$rule_dir/$pack.yml"
  [[ -f "$source" && ! -L "$source" && -s "$source" ]]
  stage=rule-copy
  cp -- "$source" "$work/rules/$pack.yml"
  stage=rule-digest
  actual="$(cd "$work/rules" && sha256sum -- "$pack.yml")"
  digest="${actual%% *}"
  [[ "$digest" =~ ^[0-9a-f]{64}$ ]]
  observed_digest="$digest"
  [[ "$observed_digest" == "$expected_digest" ]]
done
active_pack=
expected_digest=
observed_digest=
stage=rule-inventory
(cd "$work/rules" && sha256sum -- *.yml) > "$reports/rules.sha256"
stage=image-pull
docker pull "$image"
# Run by the resolved image ID, not a mutable tag; record its registry digest separately.
stage=image-identity
resolved="$(docker image inspect --format '{{.Id}}' "$image")"
[[ "$resolved" =~ ^sha256:[0-9a-f]{64}$ ]]
docker image inspect --format '{{json .RepoDigests}}' "$image" > "$reports/image-digests.json"
stage=scanner-version
version="$(docker run --rm --network none --entrypoint semgrep "$resolved" --version)"
test "$version" = '1.189.0'
printf '%s\n' "$version" > "$reports/version.txt"
# No credentials, writable checkout or scanner network access; raw reports stay in runner scratch.
stage=scanner-run
status=0
docker run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
  --tmpfs /tmp:rw,nosuid,nodev,size=256m,mode=1777 \
  --user "$(id -u):$(id -g)" -e HOME=/tmp -e XDG_CACHE_HOME=/tmp \
  -e SEMGREP_SEND_METRICS=off \
  -v "$root:/src:ro" -v "$work/rules:/rules:ro" -v "$work/raw:/out:rw" -w /src \
  --entrypoint semgrep "$resolved" scan --config /rules --metrics=off --disable-version-check \
  --strict --error --disable-nosem --no-git-ignore --max-target-bytes 0 --timeout-threshold 1 \
  --json --output /out/findings.json "${targets[@]}" > "$work/raw/scan.log" 2>&1 || status=$?
scanner_exit="$status"
# Validate the actual reported files and findings independently of the scanner exit code.
stage=report-validation
python3 .github/scripts/independent-security.py sast "$work/raw/findings.json" \
  "$reports/findings.json" "$status" "$work/targets.json" --source-root "$root"
stage=complete
