package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.attestation.JdbcInventorySource.Observation;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * R3a.1d.4b.2b: diagnostic pre-signing boundary. Binds a real JDBC receipt to
 * the registered intent and fresh independent observations. Not trusted Source
 * Evidence, an identity signature, or an execution permit. No signer or HTTP API.
 */
final class LabSourceEvidenceV3 {
    private static final String DOMAIN = "SAFEAI_LAB_SOURCE_EVIDENCE_V3_CANDIDATE";

    private LabSourceEvidenceV3() { }

    /** A fresh independent inventory/trust reader must supply this, not the client or Intent. */
    record Context(Binding binding, long holdRevision, UUID deploymentId,
                   long trustRevision, String trustDigest) { }

    @FunctionalInterface interface ContextSource { Context read() throws Exception; }

    /**
     * Uses the independent registry and V110 authority source, with inventory/trust
     * observations on both sides. Cross-database atomicity is NOT implied.
     * The caller must provision independent sources; this is not runtime wiring.
     */
    static LabCandidateHandoff.Current current(LabCandidateHandoff.Intent intent,
        IdentityBindingService.Registry registry, IdentityBindingService.Authority authority,
        ContextSource context, Clock clock) {
        Objects.requireNonNull(intent);
        Objects.requireNonNull(registry);
        Objects.requireNonNull(authority);
        Objects.requireNonNull(context);
        Objects.requireNonNull(clock);
        return () -> {
            Instant start = clock.instant();
            var expected = intent.state();
            var first = Objects.requireNonNull(context.read());
            var b = first.binding();
            if (!expected.binding().equals(b) || expected.holdRevision() != first.holdRevision()) {
                throw new IllegalStateException("Context mismatch");
            }
            UUID owner = expected.pair().owner().reference().bindingId();
            UUID approver = expected.pair().approver().reference().bindingId();
            var pair = registry.readPair(owner, approver).orElseThrow();
            var observation = authority.observe(b.requestId(), b.organizationId(), b.executionApproverId())
                .orElseThrow();
            Instant observed = clock.instant();
            if (!observation.matches(b, first.holdRevision(), observed)) {
                throw new IllegalStateException("Authority mismatch");
            }
            var secondPair = registry.readPair(owner, approver).orElseThrow();
            var second = context.read();
            // A second independent call must not reuse the first JDBC observation.
            var confirmation = authority.observe(b.requestId(), b.organizationId(), b.executionApproverId())
                .orElseThrow();
            Instant end = clock.instant();
            if (observed.isBefore(start) || end.isBefore(observed) || !end.isBefore(start.plusSeconds(15))
                || !pair.equals(secondPair) || !first.equals(second)
                || !observation.matches(b, first.holdRevision(), end)
                || !confirmation.matches(b, first.holdRevision(), end)
                || confirmation.observedAt().isBefore(observation.observedAt())
                || !observation.grantId().equals(confirmation.grantId())
                || observation.grantRevision() != confirmation.grantRevision()
                || !observation.grantExpiresAt().equals(confirmation.grantExpiresAt())) {
                throw new IllegalStateException("Observation changed or expired");
            }
            return new LabCandidateHandoff.State(b, pair, first.holdRevision(), observation.grantId(),
                observation.grantRevision(), observation.grantExpiresAt(), first.deploymentId(),
                first.trustRevision(), first.trustDigest());
        };
    }

    /** An immutable diagnostic candidate; its bytes are deliberately in a lab-only domain. */
    static final class Prepared {
        private final LabCandidateHandoff.Diagnostic handoff;
        private final JdbcPersistentIntentLab.Receipt receipt;

        private Prepared(LabCandidateHandoff.Diagnostic handoff, JdbcPersistentIntentLab.Receipt receipt)
            throws Exception {
            this.handoff = Objects.requireNonNull(handoff);
            this.receipt = Objects.requireNonNull(receipt);
            if (!receipt.checked(handoff.intent(), handoff.ownerEvent(), handoff.approverEvent())
                .equals(handoff.consumed())) throw new IllegalArgumentException("Receipt mismatch");
        }

        Instant expiresAt() { return handoff.sourceDeadline(); }

        /** Canonical immutable bytes, NOT signed evidence. No production verifier accepts this domain. */
        byte[] bytes() throws Exception {
            var i = handoff.intent();
            var s = i.state();
            byte[] context = LabEvidence.contextBytes(i.operation(), s.pair(), s.binding(), s.holdRevision());
            byte[] intent = i.canonicalBytes();
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                out.writeUTF(DOMAIN);
                out.writeInt(context.length); out.write(context);
                out.writeInt(intent.length); out.write(intent);
                out.writeUTF(receipt.operation().toString());
                out.writeUTF(receipt.permit().toString());
                out.writeUTF(receipt.digest());
                out.writeUTF(receipt.owner().toString());
                out.writeUTF(receipt.approver().toString());
                var c = receipt.consumed();
                out.writeLong(c.epoch());
                for (Instant t : new Instant[]{c.ownerAuth(), c.approverAuth(), c.consumedAt(),
                    handoff.envelope().issuedAt(), handoff.envelope().expiresAt(), expiresAt()}) {
                    out.writeLong(t.getEpochSecond()); out.writeInt(t.getNano());
                }
            }
            return buffer.toByteArray();
        }
    }

    @FunctionalInterface interface InventorySource {
        Optional<Observation> observe(UUID requestId, UUID organizationId) throws Exception;
    }

    /**
     * New diagnostic path. Recompute Inventory V1 from each independently read
     * set of row IDs. The existing lab-only synthetic path remains for old fixtures;
     * this entry point never falls back to that path on missing/invalid Inventory.
     * Real V111 provisioning and a trusted runtime entry point are separate work.
     */
    static Optional<Prepared> prepareWithInventory(LabCandidateHandoff.Intent intent, UUID ownerEvent,
        UUID approverEvent, IdentityBindingService.Registry registry, IdentityBindingService.Authority authority,
        ContextSource context, InventorySource inventory, JdbcPersistentIntentLab jdbc, Clock clock) {
        return prepare(intent, ownerEvent, approverEvent, registry, authority, () -> {
            var expected = intent.state().binding();
            var candidate = Objects.requireNonNull(context.read());
            if (!expected.equals(candidate.binding())) throw new IllegalStateException("Inventory binding mismatch");
            Instant start = clock.instant();
            var actual = inventory.observe(expected.requestId(), expected.organizationId()).orElseThrow();
            if (!actual.matches(expected, start, clock.instant())) throw new IllegalStateException("Inventory mismatch");
            return candidate;
        }, jdbc, clock);
    }

    /**
     * Only the JDBC persistent-intent path can supply a receipt. Legacy consume_pair
     * and a caller-supplied receipt are not entry points. Any error denies, including
     * an ambiguous commit. The operation is never retried or unconsumed here.
     */
    static Optional<Prepared> prepare(LabCandidateHandoff.Intent intent, UUID ownerEvent, UUID approverEvent,
        IdentityBindingService.Registry registry, IdentityBindingService.Authority authority,
        ContextSource context, JdbcPersistentIntentLab jdbc, Clock clock) {
        try {
            Objects.requireNonNull(jdbc);
            var fresh = current(intent, registry, authority, context, clock);
            var receipts = new JdbcPersistentIntentLab.Receipt[1];
            var handoff = LabCandidateHandoff.handoff(intent, ownerEvent, approverEvent, fresh,
                (operation, digest, owner, approver) -> {
                    if (receipts[0] != null || !intent.operation().equals(operation)) {
                        throw new IllegalStateException("Unexpected consumption");
                    }
                    receipts[0] = jdbc.consumeReceipt(intent, digest, owner, approver);
                    return receipts[0].consumed();
                }, clock);
            if (handoff.isEmpty() || receipts[0] == null) return Optional.empty();
            var prepared = new Prepared(handoff.get(), receipts[0]);
            // Validate canonical encoding before returning; no signature is produced.
            prepared.bytes();
            Instant now = clock.instant();
            if (now.isBefore(handoff.get().envelope().issuedAt()) || !now.isBefore(prepared.expiresAt())) {
                return Optional.empty();
            }
            return Optional.of(prepared);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
