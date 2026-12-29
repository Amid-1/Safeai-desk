#!/usr/bin/env bash
# One local acceptance run. No deployment, permit release, staging, commit or push.
set -euo pipefail
export PYTHONDONTWRITEBYTECODE=1
if [[ $# -gt 1 || ( $# -eq 1 && "$1" != "--authority" && "$1" != "--worker" && "$1" != "--api" ) ]]; then
    echo "Expected no arguments, --authority, --worker or --api" >&2
    exit 2
fi
cd "$(git rev-parse --show-toplevel)"
git diff --check
git diff --cached --check
python3 -B .github/scripts/check-flyway-migrations.py --base HEAD
python3 -B .github/scripts/check-infra-security-policy.py
python3 -B tools/ide/check-message-erasure-r3b.py
python3 -B - <<'PY'
from pathlib import Path
import runpy
check = runpy.run_path(".github/scripts/check-trusted-source-final.py")
count = check["verify_sources"](Path.cwd())
print(f"PASS: {count} trusted source files verified")
PY
python3 -B -m unittest discover -s .github/scripts -p 'test_*.py'
(
    classes="$(mktemp -d "${TMPDIR:-/tmp}/safeai-message-issuer.XXXXXXXX")"
    trap 'rm -rf -- "$classes"' EXIT
    javac --release 21 -Xlint:all -Werror -proc:none -d "$classes" \
        -sourcepath attestation-service/src/main/java:backend/src/main/java:attestation-service/lab/issuer-core \
        attestation-service/lab/issuer-core/ru/safeai/attestation/LabMessagePermit*.java
    java -cp "$classes" ru.safeai.attestation.LabMessagePermitPostgresTest
    java -cp "$classes" ru.safeai.attestation.LabMessagePermitIssuerTest
)
(
    cd backend
    suites=MessageExecutionPermitVerifierTest,MessageExecutionResourceReaderTest,MessageIndependentResourceIT
    suites+=,MessageIdentityAuthorityTest,MessageIdentitySourceIT,MessageReviewReaderTest,MessageReviewReaderIT
    suites+=,MessageTrustGuardTest,MessageExecutionWorkerTest
    if [[ $# -eq 1 ]]; then
        suites+=,MessageAuthorityPolicyTest,MessageAuthorityLedgerIT,MessageWitnessRecoveryIT
    fi
    if [[ "${1-}" == "--worker" || "${1-}" == "--api" ]]; then
        suites+=,MessageWorkerDispatchTest,MessageWorkerIsolatedIT
    fi
    if [[ "${1-}" == "--api" ]]; then
        suites+=,MessageErasureHttpIT,MessageErasureInventoryIT,MessageErasureAccessTest
        suites+=,DatabaseMigrationMainTest,RuntimeAclPolicyTest
    fi
    ./mvnw --batch-mode --no-transfer-progress "-Dtest=$suites" clean test
)
python3 -B .github/scripts/check-message-resource-reports.py backend/target/surefire-reports
python3 -B .github/scripts/check-message-unified-reports.py backend/target/surefire-reports
echo "MESSAGE R3b LAB ACCEPTANCE PASS — production remains sealed"
