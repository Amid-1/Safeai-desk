#!/usr/bin/env bash
# One local run for the authority candidate. No production service or interactive credential.
set -euo pipefail
export PYTHONDONTWRITEBYTECODE=1
cd "$(git rev-parse --show-toplevel)"
python3 -B .github/scripts/check-java-style.py
python3 -B tools/ide/check-message-unified-lab.py
bash .github/scripts/run-message-unified-acceptance.sh --authority
python3 -B .github/scripts/check-message-unified-reports.py backend/target/surefire-reports --authority
python3 -B infra/identity-lab/message_live.py --controls
echo "MESSAGE R3b.5g.2 AUTHORITY AND RECOVERY CONTROLS PASS — R3b.5g.1 LIVE PENDING — production sealed"
