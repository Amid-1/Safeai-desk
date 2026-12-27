#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/.." && pwd)"
erasure="$repo/backend/src/main/java/ru/safeai/gateway/erasure"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
sources=("$here"/src/main/java/ru/safeai/attestation/*.java)
if [[ "${1:-}" == test ]]; then
  for suite in IdentityBindingServiceTest StepUpLabTest LabCandidateHandoffTest LabPersistentIntentTest LabSourceEvidenceV3Test LabIndependentInventoryTest IndependentTrustReaderTest LabTrustFixture LabEvidenceSignerFixture LabTrustedContextTest LabCryptographicEvidenceV3Test AttestationHardeningChecks LabSourceAdmissionContractTest JdbcCommittedReceiptReaderTest LabIndependentAdmissionTest LabTrustedSemanticEvidenceTest LabSigningRevalidationTest LabExternalTrustWitnessTest LabPersistentWitness LabPersistentWitnessTest JdbcMfaEventReaderTest LabCanonicalAdmission LabCanonicalAdmissionTest LabDurableTrustFloor LabDurableTrustFloorTest LabCanonicalAdmissionFixture LabCanonicalMfaFixture LabCanonicalMfaTest; do
    sources+=("$here/src/test/java/ru/safeai/attestation/$suite.java")
  done
fi
javac --release 21 -Xlint:all -Werror -d "$work" \
  "$erasure/ChatExecutionPermitVerifier.java" "$erasure/ChatExecutionAuthorityReader.java" \
  "$erasure/ChatExecutionFrozenManifest.java" "$erasure/ChatExecutionTrustStore.java" \
  "$erasure/../chat/service/ChatErasureLimits.java" \
  "${sources[@]}"
if [[ "${1:-}" == test ]]; then
  java -cp "$work" ru.safeai.attestation.IdentityBindingServiceTest
  java -cp "$work" ru.safeai.attestation.StepUpLabTest
  java -cp "$work" ru.safeai.attestation.LabCandidateHandoffTest
  java -cp "$work" ru.safeai.attestation.LabPersistentIntentTest
  java -cp "$work" ru.safeai.attestation.LabSourceEvidenceV3Test
  java -cp "$work" ru.safeai.attestation.LabIndependentInventoryTest
  java -cp "$work" ru.safeai.attestation.IndependentTrustReaderTest
  java -cp "$work" ru.safeai.attestation.LabTrustedContextTest
  java -cp "$work" ru.safeai.attestation.LabCryptographicEvidenceV3Test
  java -cp "$work" ru.safeai.attestation.AttestationHardeningChecks
  java -cp "$work" ru.safeai.attestation.LabSourceAdmissionContractTest
  java -cp "$work" ru.safeai.attestation.JdbcCommittedReceiptReaderTest
  java -cp "$work" ru.safeai.attestation.LabIndependentAdmissionTest
  java -cp "$work" ru.safeai.attestation.LabTrustedSemanticEvidenceTest
  java -cp "$work" ru.safeai.attestation.LabSigningRevalidationTest
  java -cp "$work" ru.safeai.attestation.LabExternalTrustWitnessTest
  java -cp "$work" ru.safeai.attestation.LabPersistentWitnessTest
  java -cp "$work" ru.safeai.attestation.JdbcMfaEventReaderTest
  java -cp "$work" ru.safeai.attestation.LabDurableTrustFloorTest
  java -cp "$work" ru.safeai.attestation.LabCanonicalAdmissionTest
  java -cp "$work" ru.safeai.attestation.LabCanonicalMfaTest
elif [[ "${1:-}" == --help ]]; then
  java -cp "$work" ru.safeai.attestation.AttestationLabMain --help
else
  driver="${SAFEAI_ATTESTATION_JDBC_JAR:-$HOME/.m2/repository/org/postgresql/postgresql/42.7.15/postgresql-42.7.15.jar}"
  [[ -f "$driver" ]] || { echo 'Reviewed PostgreSQL JDBC jar not found; use existing Maven cache' >&2; exit 2; }
  if [[ "${1:-}" == stepup-live ]]; then
    shift
    java -cp "$work:$driver" ru.safeai.attestation.StepUpLabMain "$@"
  else
    java -cp "$work:$driver" ru.safeai.attestation.AttestationLabMain "$@"
  fi
fi
