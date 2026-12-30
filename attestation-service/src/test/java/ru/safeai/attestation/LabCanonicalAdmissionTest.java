// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/LabCanonicalAdmissionTest.java
package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;

import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Direct chronology contract against the retained synthetic receipt.
 * Proof signature bytes here are deliberately only structurally valid;
 * cryptographic authentication and exact purposes are the issuer core's job.
 */
public final class LabCanonicalAdmissionTest {
    private static final List<Purpose> PURPOSES =
        List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION);

    private LabCanonicalAdmissionTest() { }

    private static Proof proof(Purpose purpose, Instant issuedAt) {
        return new Proof(purpose, purpose.name() + "-v1", UUID.randomUUID(),
            issuedAt, issuedAt.plusSeconds(5), "00".repeat(64));
    }

    private static List<Proof> proofs(Instant issuedAt) {
        return PURPOSES.stream().map(purpose -> proof(purpose, issuedAt)).toList();
    }

    private static void require(boolean actual, String scenario) {
        if (!actual) throw new AssertionError("Canonical receipt chronology: " + scenario);
    }

    public static void main(String[] args) throws Exception {
        runChecks();
    }

    static int runChecks() throws Exception {
        int count = 0;
        try (var fixture = new LabCanonicalAdmissionFixture()) {
            var admission = fixture.admission;
            Instant floor = fixture.prepared.receipt().consumed().consumedAt();
            var equal = proofs(floor);
            var later = proofs(floor.plusNanos(1));
            require(admission.proofsAfterReceipt(equal), "exact committed receipt boundary"); count++;
            require(admission.proofsAfterReceipt(later), "strictly after receipt"); count++;
            require(admission.proofsAfterReceipt(List.of(equal.get(0), later.get(1), equal.get(2))),
                "mixed equality and later"); count++;
            require(admission.proofsAfterReceipt(equal.reversed()), "chronology independent of list order"); count++;
            require(!admission.proofsAfterReceipt(proofs(floor.minusNanos(1))), "all before receipt"); count++;
            for (int i = 0; i < PURPOSES.size(); i++) {
                var old = new ArrayList<>(later);
                old.set(i, proof(PURPOSES.get(i), floor.minusNanos(1)));
                require(!admission.proofsAfterReceipt(old), "one prior proof at index " + i); count++;
            }
            require(!admission.proofsAfterReceipt(null), "null list"); count++;
            require(!admission.proofsAfterReceipt(List.of()), "empty list"); count++;
            require(!admission.proofsAfterReceipt(equal.subList(0, 2)), "missing proof"); count++;
            var extra = new ArrayList<>(equal);
            extra.add(proof(Purpose.PERMIT, floor));
            require(!admission.proofsAfterReceipt(extra), "extra proof"); count++;
            for (int i = 0; i < PURPOSES.size(); i++) {
                var missing = new ArrayList<>(equal);
                missing.set(i, null);
                require(!admission.proofsAfterReceipt(missing), "null proof at index " + i); count++;
            }
            List<Proof> unavailable = new AbstractList<>() {
                @Override public int size() { return 3; }
                @Override public Proof get(int index) { throw new IllegalStateException("Unavailable proof"); }
            };
            require(!admission.proofsAfterReceipt(unavailable), "list access failure"); count++;
        }
        System.out.println("CANONICAL RECEIPT CHRONOLOGY PASS: " + count + " checks; retained simulated receipt; no PERMIT");
        return count;
    }
}
