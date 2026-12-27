// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/LabCanonicalMfaJdbcIT.java
package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

import java.time.Instant;
import java.util.UUID;

/** Independent live V6/V8 admission checks; test_permit_openbao.py supplies a disposable database. */
public final class LabCanonicalMfaJdbcIT {
    private LabCanonicalMfaJdbcIT() { }

    private static void require(boolean valid, String stage) {
        if (!valid) throw new AssertionError("MFA JDBC DIAGNOSTIC: " + stage);
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 0, "NO_ARGUMENTS");
        var fixture = new LabCanonicalMfaJdbcFixture();
        require(fixture.store.verifySnapshot(fixture.signed, fixture.pin), "TRUST_PIN");
        var reader = fixture.admission();
        Instant before = fixture.clock().instant();
        Instant ceiling = LabCanonicalMfaPolicy.earliest(fixture.deadline(), before.plusSeconds(10));
        var first = reader.observe(fixture.envelope, fixture.holdRevision, fixture.pin, ceiling)
            .orElseThrow(() -> new AssertionError("MFA JDBC DIAGNOSTIC: ADMISSION"));
        require(first.ownerEvent().equals(fixture.ownerEvent) && first.approverEvent().equals(fixture.approverEvent)
            && !first.ownerAuth().isAfter(first.approverAuth()) && !first.approverAuth().isAfter(first.observedAt())
            && !first.observedAt().isBefore(before) && first.observedAt().isBefore(first.deadline())
            && !first.deadline().isAfter(ceiling), "EXACT_ADMISSION");
        var second = reader.observe(fixture.envelope, fixture.holdRevision, fixture.pin, ceiling)
            .orElseThrow(() -> new AssertionError("MFA JDBC DIAGNOSTIC: FRESH_ADMISSION"));
        require(first.sameEvidence(second) && !second.observedAt().isBefore(first.observedAt()), "FRESH_ADMISSION");
        var wrongPin = new ExternalPin(UUID.randomUUID(), fixture.pin.revision(), fixture.pin.snapshotSha256());
        require(reader.observe(fixture.envelope, fixture.holdRevision + 1, fixture.pin, ceiling).isEmpty(), "WRONG_HOLD");
        require(reader.observe(fixture.envelope, fixture.holdRevision, wrongPin, ceiling).isEmpty(), "WRONG_PIN");
        require(fixture.deniedReader().observe(fixture.envelope, fixture.holdRevision, fixture.pin, ceiling).isEmpty(), "WRITER_SECRET");
        require(fixture.clock().instant().isBefore(ceiling), "DENIAL_AFTER_EXPIRY");
        System.out.println("CANONICAL MFA ADMISSION JDBC LIVE PASS: actual V6/V8; exact pair; fresh read; wrong hold, pin and secret denied; no PERMIT");
    }
}
