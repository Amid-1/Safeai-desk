// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionIndependentEvidence.java
package ru.safeai.gateway.erasure;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Pre-issuer evidence gate. Not an authenticator, authority reader, signing service,
 * permit issuer or executable authorization. No Spring or HTTP wiring.
 * The independently reviewed caller must obtain both observations from trusted
 * current sources, never deserialize them from the requesting client.
 */
final class ChatExecutionIndependentEvidence {
    private static final Duration CHALLENGE_TTL = Duration.ofMinutes(2);
    private static final UUID NIL = new UUID(0, 0);
    private final Clock clock;
    private final ChatExecutionTrustStore trustStore;

    /** Explicit execution grant observation; REVIEW/LEGAL alone must never set it. */
    record AuthorityObservation(UUID organizationId, UUID approverId, long approverTokenVersion,
                                long organizationAuthVersion, long authorityEpoch,
                                long allHoldsEpoch, boolean executionGrant) {
        AuthorityObservation {
            Objects.requireNonNull(organizationId);
            Objects.requireNonNull(approverId);
            if (NIL.equals(organizationId) || NIL.equals(approverId) || approverTokenVersion < 0
                || organizationAuthVersion < 0 || authorityEpoch < 0 || allHoldsEpoch < 0) {
                throw new IllegalArgumentException("Invalid authority observation");
            }
        }
    }

    /** The challenge and observed hold revision are retained on the trusted side only. */
    record Candidate(Envelope envelope, long holdRevision) {
        Candidate {
            Objects.requireNonNull(envelope);
            if (holdRevision < 0) throw new IllegalArgumentException("Invalid hold revision");
        }
    }

    enum Outcome {PRE_ISSUER_EVIDENCE_ONLY, DENIED}

    ChatExecutionIndependentEvidence(Clock clock, ChatExecutionTrustStore trustStore) {
        this.clock = Objects.requireNonNull(clock);
        this.trustStore = Objects.requireNonNull(trustStore);
    }

    Optional<Candidate> prepare(ChatExecutionInventoryReader.Observation observation,
                                AuthorityObservation authority) {
        if (observation == null || authority == null) return Optional.empty();
        var a = observation.assessmentBinding();
        var manifest = observation.manifest();
        if (isIneligible(a, authority)) return Optional.empty();
        try {
            Binding binding = binding(a, authority, manifest, UUID.randomUUID(), UUID.randomUUID());
            if (!manifest.matchesBinding(binding)) return Optional.empty();
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            return Optional.of(new Candidate(new Envelope(UUID.randomUUID(), binding,
                now, now.plus(CHALLENGE_TTL)), a.holdRevision()));
        } catch (IllegalArgumentException | NullPointerException failure) {
            return Optional.empty();
        }
    }

    /**
     * Check three independently signed proofs against a fresh trusted observation.
     * Rebase only the generated manifest reference: a fresh inventory has a new UUID.
     * All contents, scope and versions must still match the originally signed digest.
     * No PERMIT proof is accepted here and no replay state is consumed.
     */
    Outcome verify(Candidate candidate, ChatExecutionInventoryReader.Observation current,
                   AuthorityObservation authority, SignedSnapshot snapshot, ExternalPin pin,
                   List<Proof> proofs) {
        return verify(candidate, current, authority, snapshot, pin, proofs, ChatExecutionPermitVerifier.Profile.HISTORICAL);
    }

    Outcome verify(Candidate candidate, ChatExecutionInventoryReader.Observation current,
                   AuthorityObservation authority, SignedSnapshot snapshot, ExternalPin pin,
                   List<Proof> proofs, ChatExecutionPermitVerifier.Profile profile) {
        if (candidate == null || current == null || authority == null) return Outcome.DENIED;
        var a = current.assessmentBinding();
        if (isIneligible(a, authority) || a.holdRevision() != candidate.holdRevision()) return Outcome.DENIED;
        Envelope envelope = candidate.envelope();
        Instant now = clock.instant();
        if (now.isBefore(envelope.issuedAt()) || !now.isBefore(envelope.expiresAt())
            || Duration.between(envelope.issuedAt(), envelope.expiresAt()).compareTo(CHALLENGE_TTL) > 0) {
            return Outcome.DENIED;
        }
        try {
            Binding original = envelope.binding();
            var observedManifest = current.manifest();
            // Check the live observation's own scope before rebasing its generated reference.
            Binding live = binding(a, authority, observedManifest,
                original.identityProofRef(), original.decisionRef());
            if (!observedManifest.matchesBinding(live)) return Outcome.DENIED;
            var s = observedManifest.scope();
            var rebased = new ChatExecutionFrozenManifest(new ChatExecutionFrozenManifest.Scope(
                original.manifestRef(), s.requestId(), s.organizationId(), s.ownerId(), s.chatId(),
                s.caseVersion(), s.resourceVersion(), s.intakeDigest()),
                observedManifest.messageIds(), observedManifest.retrievalRunIds());
            Binding expected = binding(a, authority, rebased,
                original.identityProofRef(), original.decisionRef());
            return trustStore.verifyPreIssuerProofs(snapshot, pin, envelope, proofs, expected, profile)
                ? Outcome.PRE_ISSUER_EVIDENCE_ONLY : Outcome.DENIED;
        } catch (IllegalArgumentException | NullPointerException failure) {
            return Outcome.DENIED;
        }
    }

    private static boolean isIneligible(ChatExecutionAssessment.Binding a, AuthorityObservation authority) {
        return a == null || !authority.executionGrant()
            || !authority.organizationId().equals(a.organizationId())
            || authority.organizationAuthVersion() != a.organizationAuthVersion()
            || a.ownerId() == null || a.reviewerId() == null || a.ownerId().equals(a.reviewerId())
            || authority.approverId().equals(a.ownerId()) || authority.approverId().equals(a.reviewerId())
            || a.holdRevision() < 0;
    }

    private static Binding binding(ChatExecutionAssessment.Binding a, AuthorityObservation authority,
                                   ChatExecutionFrozenManifest manifest, UUID identityRef, UUID decisionRef) {
        return new Binding(a.requestId(), a.organizationId(), a.ownerId(), a.chatId(), a.reviewerId(),
            authority.approverId(), a.caseVersion(), a.resourceVersion(), a.reviewVersion(),
            a.ownerTokenVersion(), a.reviewerTokenVersion(), authority.approverTokenVersion(),
            a.organizationAuthVersion(), a.policyVersion(), authority.authorityEpoch(), authority.allHoldsEpoch(),
            a.intakeDigest(), manifest.digest(), identityRef, manifest.scope().manifestRef(), decisionRef);
    }
}
