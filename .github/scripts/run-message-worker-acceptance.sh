#!/usr/bin/env bash
# One offline worker run. PostgreSQL fixtures and the mTLS endpoints are disposable.
set -euo pipefail
if [[ $# -ne 0 ]]; then
    echo "Expected no arguments" >&2
    exit 2
fi
export PYTHONDONTWRITEBYTECODE=1
cd "$(git rev-parse --show-toplevel)"
python3 -B .github/scripts/check-java-style.py
python3 -B tools/ide/check-message-unified-lab.py
bash .github/scripts/run-message-unified-acceptance.sh --worker
python3 -B .github/scripts/check-message-unified-reports.py backend/target/surefire-reports --authority
python3 -B .github/scripts/check-message-unified-reports.py backend/target/surefire-reports --worker
python3 -B infra/identity-lab/message_live.py --controls
echo "MESSAGE R3b.5g.3 ISOLATED WORKER CONTROLS PASS — R3b.5g.1 LIVE PENDING — production sealed"
