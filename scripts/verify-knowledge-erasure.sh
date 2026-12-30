#!/usr/bin/env bash
# SafeAI-Desk/scripts/verify-knowledge-erasure.sh
# Локальная приёмка. Не применяет миграции к существующим базам.
set -euo pipefail
cd "$(dirname "$0")/.."
git diff --check
git diff --cached --check
docker info >/dev/null
python3 -B -m unittest discover -s infra/scripts -p test_knowledge_restore_check.py
(
  cd backend
  bash mvnw -B -ntp clean test -Dsafeai.erasure.load-tests=true \
    '-Dtest=Knowledge*Test,Knowledge*IT,S3ObjectStorageIntegrationTest,S3VerifiedKnowledgeObjectPurgeIntegrationTest,VerifiedKnowledgeObjectPurgeTest,RuntimeAclPolicyTest,DatabaseMigrationMainTest,FlywaySequentialUpgradeIT,ChatExecutionV106MigrationIT,ErasureCaseIntakeIT,MessageIndependentResourceIT,MessageReviewReaderIT'
)
python3 -B - <<'PY'
from pathlib import Path
from xml.etree import ElementTree as ET

required = set("""
RuntimeAclPolicyTest DatabaseMigrationMainTest FlywaySequentialUpgradeIT ChatExecutionV106MigrationIT ErasureCaseIntakeIT MessageIndependentResourceIT MessageReviewReaderIT
KnowledgeBaseDeletionEndToEndIntegrationTest KnowledgeBaseDeletionRealJvmCrashIntegrationTest
KnowledgeBaseDeletionRecoveryConcurrencyIntegrationTest KnowledgeBaseObjectLockIntegrationTest
KnowledgeDocumentDeletionAcceptanceIntegrationTest KnowledgeDocumentDeletionExecutorIntegrationTest
KnowledgeErasureReceiptV89IT KnowledgeDocumentErasureRealMinioIntegrationTest
KnowledgeLegalHoldIT KnowledgeSignedWorkerIT KnowledgeErasureReviewGateTest KnowledgeErasureJournalCompliancePolicyTest
KnowledgeErasureTombstoneJournalWiringTest S3VerifiedKnowledgeObjectPurgeIntegrationTest
""".split())
total = 0
for report in Path("backend/target/surefire-reports").glob("TEST-*.xml"):
    root = ET.parse(report).getroot()
    name = root.attrib["name"].split(".")[-1]
    if any(int(root.attrib[k]) for k in ("skipped", "errors", "failures")):
        raise SystemExit(f"Неполный прогон {name}")
    count = int(root.attrib["tests"])
    if count > 0:
        total += count
        required.discard(name)
if required:
    raise SystemExit(f"Отсутствуют отчёты {sorted(required)}")
print(f"Backend Knowledge — {total} тестов")
PY
(
  cd frontend
  npm ci --no-fund --no-audit
  npm run typecheck
  npm run lint
  npm test -- knowledge --maxWorkers=1
)
git diff --check
echo "KNOWLEDGE ERASURE LAB PASS — PRODUCTION HOLD"
