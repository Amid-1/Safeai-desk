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
import java.util.function.Supplier;

/**
 * R3a.1d.4b.2b: diagnostic pre-signing boundary. Binds a real JDBC receipt to
 * the registered intent and fresh independent observations. Not trusted Source
 * Evidence, an identity signature, or an execution permit. No signer or HTTP API.
 */
final class LabSourceEvidenceV3 {
    private static final String DOMAIN = "SAFEAI_LAB_SOURCE_EVIDENCE_V3_CANDIDATE";
    private static final String TRUSTED_DOMAIN = "SAFEAI_LAB_SOURCE_EVIDENCE_V3_TRUSTED_CONTEXT_CANDIDATE";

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
        private final Instant sourceDeadline;
        private final String domain;

        private Prepared(LabCandidateHandoff.Diagnostic handoff, JdbcPersistentIntentLab.Receipt receipt, Instant sourceDeadline, String domain)
            throws Exception {
            this.handoff = Objects.requireNonNull(handoff);
            this.receipt = Objects.requireNonNull(receipt);
            this.sourceDeadline = earliest(handoff.sourceDeadline(), sourceDeadline);
            this.domain = domain;
            if (!receipt.checked(handoff.intent(), handoff.ownerEvent(), handoff.approverEvent())
                .equals(handoff.consumed())) throw new IllegalArgumentException("Receipt mismatch");
        }

        Instant expiresAt() { return sourceDeadline; }

        // Only a Prepared minted by the strict path is eligible for lab signing.
        boolean trustedContext() { return TRUSTED_DOMAIN.equals(domain); }
        Instant issuedAt() { return handoff.envelope().issuedAt(); }
        LabCandidateHandoff.Diagnostic handoff() { return handoff; }
        LabCandidateHandoff.Intent intent() { return handoff.intent(); }
        JdbcPersistentIntentLab.Receipt receipt() { return receipt; }


        /** Canonical immutable bytes, NOT signed evidence. No production verifier accepts this domain. */
        byte[] bytes() throws Exception {
            var i = handoff.intent();
            var s = i.state();
            byte[] context = LabEvidence.contextBytes(i.operation(), s.pair(), s.binding(), s.holdRevision());
            byte[] intent = i.canonicalBytes();
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                out.writeUTF(domain);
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
     * Strict lab path: no ContextSource supplied by the caller. The intent is an
     * expected binding, never a source of trust. The two current-state checks
     * each read inventory and authenticate trust twice, with no cached fallback.
     * The deadline includes the entire attempt and every trust observation.
     * This is still diagnostic; it neither signs evidence nor authorizes execution.
     */
    static Optional<Prepared> prepareTrusted(LabCandidateHandoff.Intent intent, UUID ownerEvent,
        UUID approverEvent, IdentityBindingService.Registry registry, IdentityBindingService.Authority authority,
        IndependentTrustReader trust, InventorySource inventory, JdbcPersistentIntentLab jdbc, Clock clock) {
        try {
            Objects.requireNonNull(trust);
            Objects.requireNonNull(inventory);
            Objects.requireNonNull(authority);
            Instant started = clock.instant();
            Instant[] deadline = {started.plusSeconds(15)};
            Instant[] last = {started};
            var expected = intent.state();
            var b = expected.binding();
            IdentityBindingService.Authority freshAuthority = (request, organization, approver) -> {
                Instant begin = clock.instant();
                if (begin.isBefore(last[0]) || !begin.isBefore(deadline[0])) {
                    throw new IllegalStateException("Authority window elapsed");
                }
                var actual = authority.observe(request, organization, approver).orElseThrow();
                Instant now = clock.instant();
                if (actual.observedAt().isBefore(begin) || now.isBefore(actual.observedAt())) {
                    throw new IllegalStateException("Authority observation was not fresh");
                }
                deadline[0] = earliest(deadline[0], earliest(actual.observedAt().plusSeconds(15), actual.grantExpiresAt()));
                if (!now.isBefore(deadline[0])) throw new IllegalStateException("Authority window expired");
                last[0] = now;
                return Optional.of(actual);
            };
            return prepareInternal(intent, ownerEvent, approverEvent, registry, freshAuthority, () -> {
                Instant begin = clock.instant();
                if (begin.isBefore(last[0]) || !begin.isBefore(deadline[0])) {
                    throw new IllegalStateException("Trusted context window elapsed");
                }
                var actual = inventory.observe(b.requestId(), b.organizationId()).orElseThrow();
                if (!actual.matches(b, begin, clock.instant())) throw new IllegalStateException("Inventory mismatch");
                var verified = trust.read().orElseThrow();
                Instant now = clock.instant();
                if (verified.observedAt().isBefore(begin)
                    || !verified.matches(expected.deploymentId(), expected.trustRevision(), expected.trustDigest(), now)) {
                    throw new IllegalStateException("Trust mismatch");
                }
                deadline[0] = earliest(deadline[0], verified.expiresAt());
                if (!now.isBefore(deadline[0])) throw new IllegalStateException("Trusted context expired");
                last[0] = now;
                var pin = verified.pin();
                return new Context(b, expected.holdRevision(), pin.deploymentId(), pin.revision(), pin.snapshotSha256());
            }, jdbc, clock, () -> {
                Instant now = clock.instant();
                if (now.isBefore(last[0]) || !now.isBefore(deadline[0])) {
                    throw new IllegalStateException("Trusted context expired or clock rolled back");
                }
                last[0] = now;
                return deadline[0];
            }, TRUSTED_DOMAIN);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static Instant earliest(Instant a, Instant b) { return a.isBefore(b) ? a : b; }

    /**
     * Only the JDBC persistent-intent path can supply a receipt. Legacy consume_pair
     * and a caller-supplied receipt are not entry points. Any error denies, including
     * an ambiguous commit. The operation is never retried or unconsumed here.
     */
    static Optional<Prepared> prepare(LabCandidateHandoff.Intent intent, UUID ownerEvent, UUID approverEvent,
        IdentityBindingService.Registry registry, IdentityBindingService.Authority authority,
        ContextSource context, JdbcPersistentIntentLab jdbc, Clock clock) {
        return prepareInternal(intent, ownerEvent, approverEvent, registry, authority, context, jdbc, clock,
            () -> Instant.MAX, DOMAIN);
    }

    private static Optional<Prepared> prepareInternal(LabCandidateHandoff.Intent intent, UUID ownerEvent,
        UUID approverEvent, IdentityBindingService.Registry registry, IdentityBindingService.Authority authority,
        ContextSource context, JdbcPersistentIntentLab jdbc, Clock clock, Supplier<Instant> deadline, String domain) {
        try {
            Objects.requireNonNull(jdbc);
            var fresh = current(intent, registry, authority, context, clock);
            var receipts = new JdbcPersistentIntentLab.Receipt[1];
            var handoff = LabCandidateHandoff.handoff(intent, ownerEvent, approverEvent, fresh,
                (operation, digest, owner, approver) -> {
                    if (receipts[0] != null || !intent.operation().equals(operation)) {
                        throw new IllegalStateException("Unexpected consumption");
                    }
                    deadline.get(); // Recheck freshness immediately before the only consumption attempt.
                    receipts[0] = jdbc.consumeReceipt(intent, digest, owner, approver);
                    return receipts[0].consumed();
                }, clock);
            if (handoff.isEmpty() || receipts[0] == null) return Optional.empty();
            var prepared = new Prepared(handoff.get(), receipts[0], deadline.get(), domain);
            // Validate canonical encoding before returning; no signature is produced.
            prepared.bytes();
            deadline.get();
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
