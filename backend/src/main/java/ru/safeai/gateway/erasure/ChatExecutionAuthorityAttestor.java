// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionAuthorityAttestor.java
package ru.safeai.gateway.erasure;

import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.AuthorityObservation;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Outcome;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Authority;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Identity;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Query;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;

import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Authority-side adapter. Deploy only in an independently reviewed service, with
 * a separate V109 DB login, independent pin, trusted inventory and external signer.
 * No Spring bean, HTTP endpoint, private key, execution or permit issuance here.
 * An attestation is only a short-lived observation, not an atomic reservation.
 */
final class ChatExecutionAuthorityAttestor {
    @FunctionalInterface
    interface Lookup {
        Optional<ChatExecutionAuthorityReader.Observation> observe(UUID request, UUID org, UUID approver)
            throws SQLException;
    }

    /** Must be an isolated signing service/KMS, not an application key. */
    @FunctionalInterface
    interface Signer {
        String sign(byte[] canonicalBytes);
    }

    private final Clock clock;
    private final ChatExecutionTrustStore trustStore;
    private final ChatExecutionSourceEvidence sourceEvidence;
    private final ChatExecutionIndependentEvidence gate;
    private final Lookup lookup;
    private final String keyId;
    private final Signer signer;

    ChatExecutionAuthorityAttestor(Clock clock, ChatExecutionTrustStore trustStore,
                                   Lookup lookup, String keyId, Signer signer) {
        this.clock = Objects.requireNonNull(clock);
        this.trustStore = Objects.requireNonNull(trustStore);
        this.lookup = Objects.requireNonNull(lookup);
        if (keyId == null || !keyId.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("Invalid authority signer key id");
        }
        this.keyId = keyId;
        this.signer = Objects.requireNonNull(signer);
        this.sourceEvidence = new ChatExecutionSourceEvidence(clock, trustStore);
        this.gate = new ChatExecutionIndependentEvidence(clock, trustStore);
    }

    /** Current pin and inventory supplier must be independently obtained, never client DTOs. */
    Optional<Authority> attest(Query query, Identity identity, SignedSnapshot snapshot, ExternalPin currentPin,
                               List<Proof> proofs, Supplier<ChatExecutionInventoryReader.Observation> inventory) {
        return attest(query, identity, snapshot, currentPin, proofs, inventory,
            ChatExecutionPermitVerifier.Profile.HISTORICAL);
    }

    /** Explicit LAB challenge-bound adapter; do not infer protocol from request data. */
    Optional<Authority> attestChallengeBound(Query query, Identity identity, SignedSnapshot snapshot,
                                             ExternalPin currentPin, List<Proof> proofs,
                                             Supplier<ChatExecutionInventoryReader.Observation> inventory) {
        return attest(query, identity, snapshot, currentPin, proofs, inventory,
            ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND);
    }

    private Optional<Authority> attest(Query query, Identity identity, SignedSnapshot snapshot, ExternalPin currentPin,
                                      List<Proof> proofs, Supplier<ChatExecutionInventoryReader.Observation> inventory,
                                      ChatExecutionPermitVerifier.Profile profile) {
        if (query == null || query.profile() != profile || currentPin == null || !currentPin.equals(query.pin()) || proofs == null
            || inventory == null) {
            return Optional.empty();
        }
        try {
            if (sourceEvidence.isIdentityInvalid(query, identity, snapshot)) return Optional.empty();
            var candidate = query.candidate();
            var envelope = candidate.envelope();
            var b = envelope.binding();
            proofs = List.copyOf(proofs);
            if (profile == ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND
                && !ChatExecutionSourceEvidence.proofsAfterAuthentication(query, identity, proofs)) return Optional.empty();
            var current = inventory.get();
            var observation = lookup.observe(b.requestId(), b.organizationId(), b.executionApproverId()).orElse(null);
            if (observation == null || !observation.matches(b, candidate.holdRevision(), clock.instant())
                || observation.grantExpiresAt().isBefore(envelope.expiresAt())
                || observation.observedAt().isBefore(identity.signedAt())
                || !clock.instant().isBefore(query.expiresAt())) return Optional.empty();
            var authority = new AuthorityObservation(b.organizationId(), b.executionApproverId(),
                b.approverTokenVersion(), b.organizationAuthVersion(), b.authorityEpoch(), b.allHoldsEpoch(), true);
            if (gate.verify(candidate, current, authority, snapshot, currentPin, proofs, profile)
                != Outcome.PRE_ISSUER_EVIDENCE_ONLY || !clock.instant().isBefore(query.expiresAt())) {
                return Optional.empty();
            }
            var unsigned = new Authority(observation.grantId(), observation.grantRevision(), observation.observedAt(),
                observation.grantExpiresAt(), keyId, "00".repeat(64));
            String signature = signer.sign(ChatExecutionSourceEvidence.authorityBytes(query, identity, unsigned));
            var signed = new Authority(unsigned.grantId(), unsigned.grantRevision(), unsigned.observedAt(),
                unsigned.grantExpiresAt(), keyId, signature);
            if (!trustStore.verifySourceSignature(snapshot, currentPin, Purpose.INDEPENDENT_DECISION, keyId,
                signed.observedAt(), query.expiresAt(), ChatExecutionSourceEvidence.authorityBytes(query, identity, signed),
                signed.signature()) || !clock.instant().isBefore(query.expiresAt())) return Optional.empty();
            return Optional.of(signed);
        } catch (SQLException | RuntimeException failure) {
            return Optional.empty();
        }
    }
}
