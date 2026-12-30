// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionSourceEvidence.java
package ru.safeai.gateway.erasure;

import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.AuthorityObservation;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Candidate;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Outcome;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Verifies fresh attestations from independent identity and execution-authority sources.
 * Transport, real authentication, grant provisioning and private DB reads are external
 * prerequisites. No HTTP/Spring wiring, permit issuance, replay consumption or DB writes.
 */
final class ChatExecutionSourceEvidence {
    private static final Duration QUERY_TTL = Duration.ofSeconds(15);
    private static final UUID NIL = new UUID(0, 0);
    private final Clock clock;
    private final ChatExecutionTrustStore trustStore;
    private final ChatExecutionIndependentEvidence gate;

    enum Assurance {PHISHING_RESISTANT_MFA}

    /** Implement outside the application trust boundary. No local fallback or cached response. */
    @FunctionalInterface
    interface Source {
        Response fetch(Query query);
    }

    record Query(Candidate candidate, ExternalPin pin, UUID nonce, Instant issuedAt, Instant expiresAt,
                 ChatExecutionPermitVerifier.Profile profile) {
        Query(Candidate candidate, ExternalPin pin, UUID nonce, Instant issuedAt, Instant expiresAt) {
            this(candidate, pin, nonce, issuedAt, expiresAt, ChatExecutionPermitVerifier.Profile.HISTORICAL);
        }
        Query {
            Objects.requireNonNull(candidate);
            Objects.requireNonNull(pin);
            Objects.requireNonNull(profile);
            requireId(nonce);
            Objects.requireNonNull(issuedAt);
            Objects.requireNonNull(expiresAt);
            if (!issuedAt.isBefore(expiresAt) || issuedAt.isBefore(candidate.envelope().issuedAt())
                || expiresAt.isAfter(candidate.envelope().expiresAt())
                || Duration.between(issuedAt, expiresAt).compareTo(QUERY_TTL) > 0) {
                throw new IllegalArgumentException("Invalid source query window");
            }
        }
    }

    /** Event references identify independent, challenge-specific successful step-up operations. */
    record Identity(UUID ownerEvent, Instant ownerAuthenticatedAt, UUID approverEvent,
                    Instant approverAuthenticatedAt, Assurance assurance, Instant signedAt,
                    String keyId, String signature) {
        Identity {
            requireId(ownerEvent);
            requireId(approverEvent);
            Objects.requireNonNull(ownerAuthenticatedAt);
            Objects.requireNonNull(approverAuthenticatedAt);
            Objects.requireNonNull(assurance);
            Objects.requireNonNull(signedAt);
            requireSignature(keyId, signature);
        }
    }

    /** Positive assertion of a current explicit execution grant, not REVIEW or LEGAL. */
    record Authority(UUID grantId, long grantRevision, Instant observedAt, Instant grantExpiresAt,
                     String keyId, String signature) {
        Authority {
            requireId(grantId);
            if (grantRevision <= 0) throw new IllegalArgumentException("Invalid grant revision");
            Objects.requireNonNull(observedAt);
            Objects.requireNonNull(grantExpiresAt);
            if (!observedAt.isBefore(grantExpiresAt)) throw new IllegalArgumentException("Invalid grant expiry");
            requireSignature(keyId, signature);
        }
    }

    record Response(Identity identity, Authority authority) {
        Response {
            Objects.requireNonNull(identity);
            Objects.requireNonNull(authority);
        }
    }

    ChatExecutionSourceEvidence(Clock clock, ChatExecutionTrustStore trustStore) {
        this.clock = Objects.requireNonNull(clock);
        this.trustStore = Objects.requireNonNull(trustStore);
        this.gate = new ChatExecutionIndependentEvidence(clock, trustStore);
    }

    /** Internal observation only. This record is never a client DTO or execution credential. */
    record VerifiedSource(Query query, Response response) { }

    /** The source must attest the exact current grant, live actor state, global epochs and hold revision. */
    Outcome verify(Candidate candidate, SignedSnapshot snapshot, ExternalPin pin, List<Proof> proofs,
                   Source source, Supplier<ChatExecutionInventoryReader.Observation> currentInventory) {
        return verifyFresh(candidate, snapshot, pin, proofs, source, currentInventory).isPresent()
            ? Outcome.PRE_ISSUER_EVIDENCE_ONLY : Outcome.DENIED;
    }

    Optional<VerifiedSource> verifyFresh(Candidate candidate, SignedSnapshot snapshot, ExternalPin pin,
                                         List<Proof> proofs, Source source,
                                         Supplier<ChatExecutionInventoryReader.Observation> currentInventory) {
        return verifyFresh(candidate, snapshot, pin, proofs, source, currentInventory, Instant.MAX);
    }

    /** The independent issuer may narrow, never extend, the original source window. */
    Optional<VerifiedSource> verifyFresh(Candidate candidate, SignedSnapshot snapshot, ExternalPin pin,
                                         List<Proof> proofs, Source source,
                                         Supplier<ChatExecutionInventoryReader.Observation> currentInventory,
                                         Instant deadlineCeiling) {
        return verifyFresh(candidate, snapshot, pin, proofs, source, currentInventory, deadlineCeiling,
            ChatExecutionPermitVerifier.Profile.HISTORICAL);
    }

    Optional<VerifiedSource> verifyFresh(Candidate candidate, SignedSnapshot snapshot, ExternalPin pin,
                                         List<Proof> proofs, Source source,
                                         Supplier<ChatExecutionInventoryReader.Observation> currentInventory,
                                         Instant deadlineCeiling, ChatExecutionPermitVerifier.Profile profile) {
        if (candidate == null || snapshot == null || pin == null || proofs == null
            || source == null || currentInventory == null || deadlineCeiling == null || profile == null) return Optional.empty();
        try {
            proofs = List.copyOf(proofs);
            var envelope = candidate.envelope();
            Instant now = clock.instant();
            Instant deadline = now.plus(QUERY_TTL);
            if (envelope.expiresAt().isBefore(deadline)) deadline = envelope.expiresAt();
            if (deadlineCeiling.isBefore(deadline)) deadline = deadlineCeiling;
            if (!now.isBefore(deadline)) return Optional.empty();
            Query query = new Query(candidate, pin, UUID.randomUUID(), now, deadline, profile);
            Response response = source.fetch(query);
            var verified = new VerifiedSource(query, response);
            return recheck(verified, snapshot, pin, proofs, currentInventory, profile)
                ? Optional.of(verified) : Optional.empty();
        } catch (RuntimeException failure) {
            return Optional.empty();
        }
    }

    /** Recheck the exact signed response and a new inventory, within the original query window. */
    boolean recheck(VerifiedSource verified, SignedSnapshot snapshot, ExternalPin pin, List<Proof> proofs,
                    Supplier<ChatExecutionInventoryReader.Observation> inventory) {
        return recheck(verified, snapshot, pin, proofs, inventory, ChatExecutionPermitVerifier.Profile.HISTORICAL);
    }

    boolean recheck(VerifiedSource verified, SignedSnapshot snapshot, ExternalPin pin, List<Proof> proofs,
                    Supplier<ChatExecutionInventoryReader.Observation> inventory, ChatExecutionPermitVerifier.Profile profile) {
        try {
            Query q = verified.query();
            Response response = verified.response();
            if (q.profile() != profile || !q.pin().equals(pin) || response == null || !fresh(q)
                || !validResponse(q, response, snapshot)
                || (profile == ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND
                    && !proofsAfterAuthentication(q, response.identity(), proofs))) return false;
            var b = q.candidate().envelope().binding();
            var authority = new AuthorityObservation(b.organizationId(), b.executionApproverId(),
                b.approverTokenVersion(), b.organizationAuthVersion(), b.authorityEpoch(), b.allHoldsEpoch(), true);
            return gate.verify(q.candidate(), inventory.get(), authority, snapshot, pin, proofs, profile)
                == Outcome.PRE_ISSUER_EVIDENCE_ONLY && fresh(q) && validResponse(q, response, snapshot);
        } catch (RuntimeException failure) {
            return false;
        }
    }

    static boolean proofsAfterAuthentication(Query query, Identity identity, List<Proof> proofs) {
        // The V2 pre-proofs attest evidence that already exists, not future MFA.
        // Query issuance is a fixed upper bound, not a moving wall-clock check.
        Instant floor = identity.ownerAuthenticatedAt().isAfter(identity.approverAuthenticatedAt())
            ? identity.ownerAuthenticatedAt() : identity.approverAuthenticatedAt();
        return proofs.stream().allMatch(p -> !p.issuedAt().isBefore(floor)
            && !p.issuedAt().isAfter(query.issuedAt()));
    }

    private boolean fresh(Query query) {
        Instant now = clock.instant();
        return !now.isBefore(query.issuedAt()) && now.isBefore(query.expiresAt());
    }

    private boolean validResponse(Query q, Response response, SignedSnapshot snapshot) {
        Identity i = response.identity();
        Authority a = response.authority();
        if (isIdentityInvalid(q, i, snapshot)
            || a.observedAt().isBefore(i.signedAt()) || a.observedAt().isAfter(clock.instant())
            || a.grantExpiresAt().isBefore(q.candidate().envelope().expiresAt())) {
            return false;
        }
        return trustStore.verifySourceSignature(snapshot, q.pin(), Purpose.INDEPENDENT_DECISION, a.keyId(),
            a.observedAt(), q.expiresAt(), authorityBytes(q, i, a), a.signature());
    }

    /** Shared with the independent authority attestor; not an IdP authenticator. */
    boolean isIdentityInvalid(Query q, Identity i, SignedSnapshot snapshot) {
        if (q == null || i == null || snapshot == null || !fresh(q)) return true;
        Instant start = q.candidate().envelope().issuedAt();
        return i.ownerEvent().equals(i.approverEvent()) || i.ownerEvent().equals(q.nonce())
            || i.approverEvent().equals(q.nonce()) || i.ownerAuthenticatedAt().isBefore(start)
            || i.approverAuthenticatedAt().isBefore(start) || i.ownerAuthenticatedAt().isAfter(i.signedAt())
            || i.approverAuthenticatedAt().isAfter(i.signedAt()) || i.signedAt().isBefore(q.issuedAt())
            || !trustStore.verifySourceSignature(snapshot, q.pin(), Purpose.IDENTITY, i.keyId(),
                i.signedAt(), q.expiresAt(), identityBytes(q, i), i.signature());
    }

    /** Canonical signer contract. Signature fields are excluded from their own signed bytes. */
    static byte[] identityBytes(Query q, Identity identity) {
        return bytes(q, Purpose.IDENTITY, identity.keyId(),
            q.profile() == ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND
                ? "SAFEAI_CHAT_STEP_UP_SOURCE_CHALLENGE_BOUND_V2" : "SAFEAI_CHAT_STEP_UP_SOURCE_V1", out -> {
            uuid(out, identity.ownerEvent());
            instant(out, identity.ownerAuthenticatedAt());
            uuid(out, identity.approverEvent());
            instant(out, identity.approverAuthenticatedAt());
            out.writeUTF(identity.assurance().name());
            instant(out, identity.signedAt());
        });
    }

    static byte[] authorityBytes(Query q, Identity identity, Authority authority) {
        return bytes(q, Purpose.INDEPENDENT_DECISION, authority.keyId(),
            q.profile() == ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND
                ? "SAFEAI_CHAT_EXECUTION_AUTHORITY_SOURCE_CHALLENGE_BOUND_V3" : "SAFEAI_CHAT_EXECUTION_AUTHORITY_SOURCE_V2", out -> {
                out.writeUTF("EXPLICIT_EXECUTION_GRANT_CURRENT");
                uuid(out, authority.grantId());
                out.writeLong(authority.grantRevision());
                instant(out, authority.observedAt());
                instant(out, authority.grantExpiresAt());
                // Bind the exact identity attestation, including its signature.
                byte[] identityData = identityBytes(q, identity);
                out.writeInt(identityData.length);
                out.write(identityData);
                out.writeUTF(identity.signature());
            });
    }

    @FunctionalInterface
    private interface Writer {
        void write(DataOutputStream out) throws IOException;
    }

    private static byte[] bytes(Query q, Purpose purpose, String keyId, String domain, Writer writer) {
        try (var buffer = new ByteArrayOutputStream(); var out = new DataOutputStream(buffer)) {
            out.writeUTF(domain);
            uuid(out, q.pin().deploymentId());
            out.writeLong(q.pin().revision());
            out.writeUTF(q.pin().snapshotSha256());
            out.writeLong(q.candidate().holdRevision());
            byte[] envelope = ChatExecutionPermitVerifier.signingBytes(q.candidate().envelope(), purpose,
                keyId, q.nonce(), q.issuedAt(), q.expiresAt(), q.profile());
            out.writeInt(envelope.length);
            out.write(envelope);
            writer.write(out);
            out.flush();
            return buffer.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException("Source evidence canonicalization failed", failure);
        }
    }

    private static void requireId(UUID id) {
        if (id == null || NIL.equals(id)) throw new IllegalArgumentException("Invalid source reference");
    }

    private static void requireSignature(String keyId, String signature) {
        if (keyId == null || !keyId.matches("[A-Za-z0-9._-]{1,64}")
            || signature == null || !signature.matches("[0-9a-f]{128}")) {
            throw new IllegalArgumentException("Invalid source signature representation");
        }
    }

    private static void uuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static void instant(DataOutputStream out, Instant time) throws IOException {
        out.writeLong(time.getEpochSecond());
        out.writeInt(time.getNano());
    }
}
