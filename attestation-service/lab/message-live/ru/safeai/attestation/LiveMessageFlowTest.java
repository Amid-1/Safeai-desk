package ru.safeai.attestation;

import ru.safeai.gateway.erasure.LiveMessageFlow;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Policy;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Disposable PG16 with a real RS256 verification path and simulated IdP and Transit. Never live evidence. */
final class LiveMessageFlowTest {
    private LiveMessageFlowTest() { }

    public static void main(String[] args) throws Exception {
        var oidc = new LiveMessageIdentityTest();
        var counter = new AtomicInteger();
        try (var transit = new LiveMessageTransitTest.Fixture()) {
            LiveMessageFlow.run(UUID.randomUUID(), UUID.randomUUID(), transit.permitSpki(), transit.client(),
                    (binding, permit, owner, approver, registry, events, receipts, pins, signer, clock) ->
                            LiveMessageIdentity.authenticate(binding, permit, owner, approver, registry, events,
                                    receipts, pins, signer, clock, oidc::verify),
                    (deployment, start, end) -> {
                        counter.incrementAndGet();
                        return new Policy(deployment, StepUpOidc.ISSUER, StepUpOidc.CLIENT, 1, "11".repeat(32),
                                oidc.spkiDigest(), transit.mfaSpki(), start, end);
                    });
            transit.assertBothSigned();
            if (counter.get() != 24) throw new AssertionError("Missing source rechecks");
        }
        System.out.println("R3B CONTROL PASS: three PostgreSQL databases, simulated IdP and Transit");
    }
}
