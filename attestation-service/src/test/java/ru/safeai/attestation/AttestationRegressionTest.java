// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/AttestationRegressionTest.java
package ru.safeai.attestation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Executes all existing checks under JUnit without replacing the independent runner. */
class AttestationRegressionTest {
    @Test
    void identityBinding() {
        assertEquals(31, IdentityBindingServiceTest.runChecks());
    }

    @Test
    void stepUp() throws Exception {
        assertEquals(36, StepUpLabTest.runChecks());
    }

    @Test
    void candidateHandoff() throws Exception {
        assertEquals(31, LabCandidateHandoffTest.runChecks());
    }

    @Test
    void persistentIntent() throws Exception {
        assertEquals(27, LabPersistentIntentTest.runChecks());
    }
    @Test
    void sourceEvidenceV3() throws Exception {
        assertEquals(120, LabSourceEvidenceV3Test.runChecks());
    }
    @Test
    void inventoryVerification() throws Exception {
        assertEquals(130, LabIndependentInventoryTest.runChecks());
    }
    @Test
    void trustVerification() throws Exception {
        assertEquals(79, IndependentTrustReaderTest.runChecks());
    }
    @Test
    void trustedContextIntegration() throws Exception {
        assertEquals(67, LabTrustedContextTest.runChecks());
    }
    @Test
    void cryptographicEvidenceV3() throws Exception {
        assertEquals(141, LabCryptographicEvidenceV3Test.runChecks());
    }
    @Test
    void securityHardening() throws Exception {
        assertEquals(82, AttestationHardeningChecks.runChecks());
    }
    @Test
    void sourceAdmissionContract() throws Exception {
        assertEquals(45, LabSourceAdmissionContractTest.runChecks());
    }
    @Test
    void committedReceiptJdbc() throws Exception {
        assertEquals(109, JdbcCommittedReceiptReaderTest.runChecks());
    }
    @Test
    void independentAdmission() throws Exception {
        assertEquals(111, LabIndependentAdmissionTest.runChecks());
    }
    @Test
    void trustedSemanticEvidence() throws Exception {
        assertEquals(60, LabTrustedSemanticEvidenceTest.runChecks());
    }
    @Test
    void signingRevalidation() throws Exception {
        assertEquals(68, LabSigningRevalidationTest.runChecks());
    }
    @Test
    void externalTrustWitness() throws Exception {
        assertEquals(77, LabExternalTrustWitnessTest.runChecks());
    }
    @Test
    void persistentWitness() throws Exception {
        assertEquals(32, LabPersistentWitnessTest.runChecks());
    }
    @Test
    void durableTrustFloor() throws Exception {
        assertEquals(23, LabDurableTrustFloorTest.runChecks());
    }
    @Test
    void canonicalReceiptChronology() throws Exception {
        assertEquals(16, LabCanonicalAdmissionTest.runChecks());
    }
    @Test
    void canonicalMfaAdmission() throws Exception {
        assertEquals(22, LabCanonicalMfaTest.runChecks());
    }
    @Test
    void mfaEventReaderJdbc() {
        assertEquals(132, JdbcMfaEventReaderTest.runChecks());
    }
}
