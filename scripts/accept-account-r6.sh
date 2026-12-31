#!/usr/bin/env bash
# SafeAI-Desk/scripts/accept-account-r6.sh
# Полный прогон на Mac с Docker. Не использует постоянную БД.
set -euo pipefail
cd "$(dirname "$0")/.."
git diff --check
python3 -B - <<'PYTHON'
import runpy
from pathlib import Path
gate = runpy.run_path(".github/scripts/check-trusted-source-final.py")
print("Trusted sources", gate["verify_sources"](Path.cwd()))
PYTHON
if command -v brew >/dev/null; then export PATH="$(brew --prefix postgresql@16)/bin:$(brew --prefix openssl@3)/bin:$PATH"; fi
python3 -B -m unittest discover -s infra/account -p test_reconcile.py
bash scripts/verify-account-r6.sh
python3 -B -m unittest discover -s infra/knowledge -p 'test_*.py'
bash scripts/verify-knowledge-controls.sh
(
  cd backend
  ./mvnw -B -ntp -Dtest=AccountPreparationV118IT,AccountErasureImpactTest,AccountProofTest,AccountBoundaryTest,KnowledgeV115IT,FlywaySequentialUpgradeIT,RuntimeAclPolicyTest,DatabaseMigrationMainTest,ErasureCaseIntakeIT,MessageIndependentResourceIT,MessageReviewReaderIT clean test
  python3 -I - <<'PY'
from pathlib import Path
from xml.etree import ElementTree
for name in "AccountPreparationV118IT AccountErasureImpactTest AccountProofTest AccountBoundaryTest KnowledgeV115IT FlywaySequentialUpgradeIT RuntimeAclPolicyTest DatabaseMigrationMainTest ErasureCaseIntakeIT MessageIndependentResourceIT MessageReviewReaderIT".split():
    report, = Path("target/surefire-reports").glob("TEST-*."+name+".xml")
    suite = ElementTree.parse(report).getroot()
    if int(suite.attrib["tests"]) < 1 or any(int(suite.attrib[k]) for k in ("skipped","errors","failures")):
        raise SystemExit("Не пройдена проверка " + name)
PY
)
git diff --check
git status --short
(
  cd frontend
  npm run typecheck
  npm run lint
  npm run test -- erasure --maxWorkers=1
  if [[ -z "${R6_CHROMIUM:-}" ]]; then node_modules/.bin/playwright install chromium; fi
  node_modules/.bin/playwright test -c e2e/r6.config.cjs
)
echo 'R6.6 LOCAL ACCEPTANCE PASS — LIVE MFA, OPENBAO AND KEYCLOAK PENDING — PRODUCTION HOLD'
