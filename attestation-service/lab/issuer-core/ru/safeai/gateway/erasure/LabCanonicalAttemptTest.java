package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LabCanonicalAdmissionFixture;
import ru.safeai.attestation.LabCanonicalMfaFixture;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Profile;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import java.util.UUID;

/** Test the composite entry, including failures at both sides of the Transit boundary. */
public final class LabCanonicalAttemptTest {
    private LabCanonicalAttemptTest() { }
    private enum Fault { NONE, RACE, AFTER_START, AFTER_KMS, AFTER_TERMINAL, LOST_REPLY, BAD_PIN, REVOKED, LOST_COMMIT }

    private static void pipeline(Fault fault) throws Exception {
        try(var f=new LabCanonicalMfaFixture()) {
            var b=f.base;
            var e=b.admission.envelope();
            var binding=e.binding();
            var now=f.clock().instant();
            var proofs=new java.util.ArrayList<ChatExecutionPermitVerifier.Proof>();
            for(var key:b.signed.snapshot().keys()) {
                var purpose=key.purpose(); if(purpose==Purpose.PERMIT) continue;
                UUID nonce=UUID.randomUUID();
                proofs.add(new ChatExecutionPermitVerifier.Proof(purpose,key.keyId(),nonce,now,e.expiresAt(),
                    LabCanonicalAdmissionFixture.sign(b.keys.get(purpose),ChatExecutionPermitVerifier.signingBytes(
                        e,purpose,key.keyId(),nonce,now,e.expiresAt(),Profile.CHALLENGE_BOUND))));
            }
            java.util.function.Supplier<ChatExecutionInventoryReader.Observation> inventory=()->new ChatExecutionInventoryReader.Observation(
                new ChatExecutionAssessment.Binding(binding.requestId(),binding.organizationId(),binding.ownerId(),binding.chatId(),
                    binding.caseVersion(),binding.resourceVersion(),binding.reviewVersion(),b.admission.holdRevision(),
                    binding.reviewerId(),binding.reviewerTokenVersion(),binding.ownerTokenVersion(),binding.organizationAuthVersion(),
                    binding.policyVersion(),binding.intakeDigest()),b.inventory.manifest(binding.manifestRef()));

            var trace = new java.util.ArrayList<String>();
            var key = b.keys.get(Purpose.PERMIT);
            var pin = fault == Fault.BAD_PIN ? b.keys.get(Purpose.IDENTITY).getPublic() : key.getPublic();
            var attempt = new LabCanonicalAttempt(b.admission, f.admission, b.store,
                () -> new ChatExecutionPermitIssuer.TrustView(b.signed, b.pin),
                (r, o, a) -> java.util.Optional.of(b.authority), inventory, pin);
            if (fault == Fault.REVOKED) f.missingRows = true;
            var journal=new LabSigningOutcomeJournal.Sink() {
                @Override public void begin(LabSigningOutcomeJournal.Attempt attempt) {
                    trace.add("start");
                    if(fault==Fault.AFTER_START) f.policyLost=true;
                }
                @Override public void finish(LabSigningOutcomeJournal.Attempt attempt,LabSigningOutcomeJournal.State state,
                                             LabSigningOutcomeJournal.VerifiedObservation proof) {
                    trace.add(state.name());
                    if(state==LabSigningOutcomeJournal.State.VERIFIED) {
                        if(proof==null) throw new AssertionError("Missing observation");
                        proof.digestFor(attempt);
                    }
                    if (fault == Fault.LOST_COMMIT) throw new IllegalStateException("Lost commit acknowledgement");
                    if(fault==Fault.AFTER_TERMINAL) f.policyLost=true;
                }
            };

            java.util.function.BooleanSupplier run = () -> attempt.verify(proofs,
                bytes -> LabCanonicalAdmissionFixture.sign(b.keys.get(Purpose.IDENTITY), bytes),
                bytes -> LabCanonicalAdmissionFixture.sign(b.keys.get(Purpose.INDEPENDENT_DECISION), bytes),
                reservation -> { trace.add("reserve"); return true; }, journal, bytes -> {
                    trace.add("sign");
                    if (fault == Fault.AFTER_KMS) f.policyLost = true;
                    if (fault == Fault.LOST_REPLY) throw new java.io.IOException("No response");
                    var raw = java.util.HexFormat.of().parseHex(LabCanonicalAdmissionFixture.sign(key, bytes));
                    String signature = java.util.Base64.getEncoder().encodeToString(raw);
                    return ("{\"data\":{\"signature\":\"vault:v1:" + signature + "\"}}")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                }, f.clock());
            var expected = switch (fault) {
                case NONE, RACE, AFTER_TERMINAL, LOST_COMMIT -> java.util.List.of("reserve","start","sign","VERIFIED");
                case AFTER_START -> java.util.List.of("reserve","start","UNKNOWN");
                case AFTER_KMS -> java.util.List.of("reserve","start","sign","DENIED");
                case LOST_REPLY -> java.util.List.of("reserve","start","sign","UNKNOWN");
                case BAD_PIN, REVOKED -> java.util.List.of();
            };
            int accepted = 0;
            if (fault == Fault.RACE) {
                try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    var gate = new java.util.concurrent.CyclicBarrier(8);
                    var tasks = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                    for (int i = 0; i < 8; i++) tasks.add(pool.submit(() -> {
                        gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                        return run.getAsBoolean();
                    }));
                    for (var task : tasks) if (task.get(10, java.util.concurrent.TimeUnit.SECONDS)) accepted++;
                }
            } else if (run.getAsBoolean()) {
                accepted++;
            }
            int expectedCount = fault == Fault.NONE || fault == Fault.RACE ? 1 : 0;
            if (accepted != expectedCount || run.getAsBoolean() || !trace.equals(expected))
                throw new AssertionError("Unexpected canonical path " + fault + " " + trace);
        }
    }

    public static void main(String[] args) throws Exception {
        for (var fault : Fault.values()) pipeline(fault);
        System.out.println("CANONICAL ATTEMPT PASS: 9 scenarios including 8 concurrent callers; simulated MFA, KMS and journal; no released PERMIT");
    }
}
