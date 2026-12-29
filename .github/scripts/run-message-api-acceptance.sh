#!/usr/bin/env bash
# Single local acceptance of the request API and chat UI. No live credentials or deployment.
set -euo pipefail
if [[ $# -ne 0 ]]; then
    echo "Expected no arguments" >&2
    exit 2
fi
export PYTHONDONTWRITEBYTECODE=1
cd "$(git rev-parse --show-toplevel)"
python3 -B .github/scripts/check-java-style.py
python3 -B tools/ide/check-message-unified-lab.py
SAFEAI_MESSAGE_UI_CONTRACT=1 bash .github/scripts/run-message-unified-acceptance.sh --api
python3 -B .github/scripts/check-message-unified-reports.py backend/target/surefire-reports --authority
python3 -B .github/scripts/check-message-unified-reports.py backend/target/surefire-reports --worker
python3 -B .github/scripts/check-message-unified-reports.py backend/target/surefire-reports --api
python3 -B infra/identity-lab/message_live.py --controls
(
    # Keep npm ci, Vite and the dependency audit away from the developer's checkout.
    work="$(mktemp -d "${TMPDIR:-/tmp}/safeai-message-api.XXXXXXXX")"
    work="$(cd "$work" && pwd -P)"
    trap 'rm -rf -- "$work"' EXIT
    python3 -B - "$work" <<'PY'
import os
from pathlib import Path
import shutil
import subprocess
import sys

destination = Path(sys.argv[1])


def files(*args: str) -> set[Path]:
    listing = subprocess.check_output(['git', 'ls-files', '-z', *args])
    return {Path(os.fsdecode(name)) for name in listing.split(b'\0') if name}


# Use worktree bytes, including newly applied source files before the package stages them.
sources = files('--cached', '--', 'frontend/')
sources.update(files('--others', '--exclude-standard', '--', 'frontend/src/'))
sources.add(Path('frontend/e2e/tests/message-erasure.spec.cjs'))
sources.add(Path('.github/scripts/message-wire.test.mjs'))
sources.add(Path('backend/target/message-ui-contract.json'))
sources.add(Path('.github/workflows/browser-ci.yml'))
# package.json resolves the verifier relative to the temporary frontend directory.
verifier = Path('scripts/verify-build.mjs')
if verifier not in files('--cached', '--', str(verifier)):
    verifier = Path('infra/scripts/verify-build.mjs')
    if verifier not in files('--cached', '--', str(verifier)):
        raise SystemExit('Missing tracked frontend bundle verifier')
sources.add(verifier)
for source in sorted(sources):
    if (source.is_absolute() or '..' in source.parts or 'node_modules' in source.parts
            or any(parent.is_symlink() for parent in source.parents)
            or source.is_symlink() or not source.is_file()):
        raise SystemExit(f'Invalid or missing UI acceptance source: {source}')
    target = destination / ('scripts/verify-build.mjs' if source == verifier else source)
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)
PY
    mkdir "$work/home"
    cd "$work/frontend"
    npm ci --no-fund --no-audit --ignore-scripts
    HOME="$work/home" npm run architecture:check
    npm run lint
    npm test -- src/features/chat/ --maxWorkers=3
    cp ../.github/scripts/message-wire.test.mjs ./message-wire.test.mjs
    ./node_modules/.bin/vitest run message-wire.test.mjs
    rm ./message-wire.test.mjs
    npm run build
)
echo "MESSAGE R3b.6–8 API AND UI CONTROLS PASS — R3b.5g.1 LIVE PENDING — production sealed"
