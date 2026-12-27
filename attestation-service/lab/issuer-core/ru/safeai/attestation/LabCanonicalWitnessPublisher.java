package ru.safeai.attestation;

import ru.safeai.attestation.LabExternalTrustWitness.Head;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Independent canonical V2 publication boundary. Measures the retained
 * committed intent through separately provisioned semantic/receipt, authority,
 * inventory and external-trust readers. A request never supplies digests,
 * key material, sequence or the proposed head. No PERMIT or runtime wiring.
 */
final class LabCanonicalWitnessPublisher {
    @FunctionalInterface
    interface Publication {
        /**
         * Authenticated, bounded compare-and-swap against the current durable
         * witness head. A true result requires a committed acknowledgement.
         * The independently provisioned publisher credential belongs to this
         * boundary, never to the issuer. No automatic retry or initialization.
         */
        boolean advance(Head previous, Head next) throws Exception;
    }

    @FunctionalInterface
    interface CurrentHead {
        /**
         * Fresh authenticated challenge, exact head match and durable floor
         * comparison. A trusted transport enforces its own bounded timeout.
         */
        boolean confirm(Head expected) throws Exception;
    }

    private record Measurement(Head head, Instant checkedAt, Instant deadline) { }
    private final LabTrustedSemanticEvidence semantic;
    private final IndependentTrustReader trust;
    private final CurrentHead currentHead;
    private final Publication publication;
    private final Clock clock;
    private final LongSupplier ticks;

    LabCanonicalWitnessPublisher(LabTrustedSemanticEvidence semantic, IndependentTrustReader trust,
                                 CurrentHead currentHead, Publication publication, Clock clock, LongSupplier ticks) {
        this.semantic = Objects.requireNonNull(semantic);
        this.trust = Objects.requireNonNull(trust);
        this.currentHead = Objects.requireNonNull(currentHead);
        this.publication = Objects.requireNonNull(publication);
        this.clock = Objects.requireNonNull(clock);
        this.ticks = Objects.requireNonNull(ticks);
    }

    /**
     * previous is only a CAS expectation from trusted administration. A fresh
     * independent observation determines every field of next, including pin.
     * The witness itself must authenticate previous/next and compare them
     * atomically. Never reset a witness or floor to recover from failure.
     */
    synchronized Optional<Head> publish(LabSourceEvidenceV3.Prepared prepared,
                                      LabCryptographicEvidenceV3.Bundle bundle,
                                      Head previous, Instant ceiling) {
        try {
            if (prepared == null || bundle == null || previous == null || ceiling == null
                || !prepared.trustedContext() || !previous.trust().deploymentId().equals(prepared.intent().state().deploymentId())
                || Thread.currentThread().isInterrupted()) return Optional.empty();
            Instant start = clock.instant();
            long started = ticks.getAsLong();
            Instant limit = earliest(ceiling, earliest(prepared.expiresAt(), prepared.intent().expiresAt()));
            if (!start.isBefore(limit)
                || prepared.intent().expiresAt().isAfter(prepared.intent().createdAt().plusSeconds(120))) return Optional.empty();
            long sequence = Math.incrementExact(previous.sequence());
            var first = measure(prepared, bundle, sequence, start, limit);
            Instant measuredAt = clock.instant();
            long measuredTick = ticks.getAsLong();
            if (!canAdvance(previous, first.head()) || !within(start, started, started, measuredTick,
                first.checkedAt(), measuredAt, first.deadline()) || !currentHead.confirm(previous)) return Optional.empty();
            Instant beforeCommit = clock.instant();
            long beforeCommitTick = ticks.getAsLong();
            if (!within(start, started, measuredTick, beforeCommitTick, measuredAt, beforeCommit, first.deadline()))
                return Optional.empty();
            // One authenticated CAS. A lost acknowledgement is unresolved,
            // not permission to retry; the independently retained floor stays intact.
            if (!publication.advance(previous, first.head())) return Optional.empty();
            Instant afterCommit = clock.instant();
            long afterCommitTick = ticks.getAsLong();
            if (!within(start, started, beforeCommitTick, afterCommitTick, beforeCommit, afterCommit, first.deadline()))
                return Optional.empty();
            var second = measure(prepared, bundle, sequence, afterCommit, first.deadline());
            // A committed but no longer current head is not returned as usable.
            // Never undo or overwrite it on that basis; later operator reconciliation.
            Instant checked = clock.instant();
            long checkedTick = ticks.getAsLong();
            if (!first.head().equals(second.head())
                || !within(start, started, afterCommitTick, checkedTick, second.checkedAt(), checked, second.deadline())
                || !currentHead.confirm(second.head())) return Optional.empty();
            Instant end = clock.instant();
            long finished = ticks.getAsLong();
            if (!within(start, started, checkedTick, finished, checked, end, second.deadline())) return Optional.empty();
            return Optional.of(second.head());
        } catch (Exception denied) {
            if (denied instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private Measurement measure(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle,
                                long sequence, Instant earliestStart, Instant ceiling) throws Exception {
        Instant start = clock.instant();
        if (start.isBefore(earliestStart) || !start.isBefore(ceiling)) throw new IllegalStateException("Publication window elapsed");
        var observed = semantic.verify(prepared, bundle, ceiling).orElseThrow();
        Instant beforeTrust = clock.instant();
        var current = trust.read().orElseThrow();
        Instant end = clock.instant();
        var expected = prepared.intent().state();
        Instant deadline = earliest(ceiling, earliest(observed.deadline(), current.expiresAt()));
        if (observed.checkedAt().isBefore(start) || beforeTrust.isBefore(observed.checkedAt())
            || current.observedAt().isBefore(beforeTrust) || end.isBefore(current.observedAt())
            || !current.matches(expected.deploymentId(), expected.trustRevision(), expected.trustDigest(), end)
            || !end.isBefore(deadline) || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Publication sources changed or expired");
        }
        var key = current.signed().snapshot().keys().stream().filter(k -> k.purpose() == Purpose.PERMIT)
            .findFirst().orElseThrow();
        String scope = LabCanonicalAdmission.signingScope(expected.binding().manifestDigest(), key.keyId(), key.publicKeyHex());
        return new Measurement(new Head(current.pin(), sequence, scope, prepared.intent().digest()), end, deadline);
    }

    private static boolean within(Instant start, long started, long previous, long sampled,
                                  Instant last, Instant now, Instant deadline) {
        long elapsed = sampled - started;
        return sampled - previous >= 0 && elapsed >= 0 && !now.isBefore(last) && now.isBefore(deadline)
            && start.plusNanos(elapsed).isBefore(deadline) && !Thread.currentThread().isInterrupted();
    }

    private static boolean canAdvance(Head previous, Head next) {
        var old = previous.trust();
        var current = next.trust();
        if (!old.deploymentId().equals(current.deploymentId()) || current.revision() < old.revision()
            || (current.revision() == old.revision() && !old.equals(current))) return false;
        // Don't advance sequence for an identical publication. The issuer must
        // independently read the current authenticated head, not republish it.
        return !old.equals(current) || !previous.backendDigest().equals(next.backendDigest())
            || !previous.attestationDigest().equals(next.attestationDigest());
    }

    private static Instant earliest(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }
}
