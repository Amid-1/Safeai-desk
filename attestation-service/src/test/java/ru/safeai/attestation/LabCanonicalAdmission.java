// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/LabCanonicalAdmission.java
package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Additional independent JDBC/receipt/semantic/witness gate for the canonical
 * issuer. No conversion of a diagnostic signature or synthetic step-up into
 * Backend Source Evidence. The actual canonical proofs must already have been
 * independently authenticated by the Backend issuer core. Lab only; not packaged.
 */
public final class LabCanonicalAdmission {
    private final LabSourceEvidenceV3.Prepared prepared;
    private final LabCryptographicEvidenceV3.Bundle bundle;
    private final LabTrustedSemanticEvidence semantic;
    private final LabExternalTrustWitness witness;
    private final long sequence;
    private final Clock clock;
    private final Envelope envelope;
    private final Instant deadline;

    /** Only the independently retained inputs, never a deserialized API request. */
    LabCanonicalAdmission(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle,
                          LabTrustedSemanticEvidence semantic, LabExternalTrustWitness witness,
                          long sequence, Clock clock) {
        this(prepared, bundle, semantic, witness, sequence, clock, Instant.MAX);
    }

    LabCanonicalAdmission(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle,
                          LabTrustedSemanticEvidence semantic, LabExternalTrustWitness witness,
                          long sequence, Clock clock, Instant ceiling) {
        this.prepared = Objects.requireNonNull(prepared);
        this.bundle = Objects.requireNonNull(bundle);
        this.semantic = Objects.requireNonNull(semantic);
        this.witness = Objects.requireNonNull(witness);
        this.clock = Objects.requireNonNull(clock);
        if (sequence <= 0 || !prepared.trustedContext() || bundle.proofs().size() != 3)
            throw new IllegalArgumentException("Retained independent admission required");
        this.sequence = sequence;
        var intent = prepared.intent();
        // Unlike the diagnostic handoff (minted AFTER consumption), the canonical
        // challenge must exist BEFORE step-up. It is deterministically bound to
        // the immutable, committed PREAUTH intent; never reuse diagnostic times.
        if (intent.expiresAt().isAfter(intent.createdAt().plusSeconds(120)))
            throw new IllegalArgumentException("Canonical preauthorization exceeds challenge TTL");
        this.envelope = new Envelope(intent.permitId(), intent.state().binding(), intent.createdAt(), intent.expiresAt());
        Instant end = prepared.expiresAt();
        for (var proof : bundle.proofs()) {
            if (proof.statement().expiresAt().isBefore(end)) end = proof.statement().expiresAt();
        }
        this.deadline = ceiling.isBefore(end) ? ceiling : end;
    }

    public Envelope envelope() { return envelope; }
    public long holdRevision() { return prepared.intent().state().holdRevision(); }
    public Instant deadline() { return deadline; }

    /** All three already-authenticated source proofs must be issued at or after the retained receipt. */
    public boolean proofsAfterReceipt(List<Proof> proofs) {
        try {
            Instant floor = prepared.receipt().consumed().consumedAt();
            return proofs != null && proofs.size() == 3
                && proofs.stream().noneMatch(p -> p == null || p.issuedAt().isBefore(floor));
        } catch (RuntimeException failure) {
            return false;
        }
    }

    /** Exact already-verified Backend source fields; never manufacture a signed assertion here. */
    public record SourceBinding(Envelope envelope, long holdRevision, ExternalPin pin, SignedSnapshot snapshot,
                                UUID ownerEvent, Instant ownerAuth, UUID approverEvent, Instant approverAuth,
                                UUID grant, long grantRevision, Instant grantExpires,
                                Instant issuedAt, Instant expiresAt) { }

    public boolean check(SourceBinding source) {
        try {
            var state = prepared.intent().state();
            var receipt = prepared.receipt();
            Instant before = clock.instant();
            if (source == null || !envelope.equals(source.envelope()) || holdRevision() != source.holdRevision()
                || !receipt.owner().equals(source.ownerEvent()) || !receipt.approver().equals(source.approverEvent())
                || !receipt.consumed().ownerAuth().equals(source.ownerAuth())
                || !receipt.consumed().approverAuth().equals(source.approverAuth())
                || !state.grantId().equals(source.grant()) || state.grantRevision() != source.grantRevision()
                || !state.grantExpiresAt().equals(source.grantExpires())
                || !state.deploymentId().equals(source.pin().deploymentId())
                || state.trustRevision() != source.pin().revision() || !state.trustDigest().equals(source.pin().snapshotSha256())
                || source.issuedAt().isBefore(receipt.consumed().consumedAt())
                || before.isBefore(source.issuedAt()) || !before.isBefore(source.expiresAt())
                || source.expiresAt().isAfter(deadline) || Thread.currentThread().isInterrupted()) return false;
            var verified = semantic.verify(prepared, bundle, source.expiresAt()).orElseThrow();
            if (verified.checkedAt().isBefore(before) || !verified.deadline().equals(source.expiresAt())) return false;
            var key = source.snapshot().snapshot().keys().stream().filter(k -> k.purpose() == Purpose.PERMIT)
                .findFirst().orElseThrow();
            // New domain binds the canonical key/scope to the exact persisted intent.
            // An old diagnostic witness publication is not valid for this attempt.
            var head = new LabExternalTrustWitness.Head(source.pin(), sequence,
                signingScope(envelope.binding().manifestDigest(), key.keyId(), key.publicKeyHex()), prepared.intent().digest());
            if (!witness.matchesDurably(head, source.expiresAt())) return false;
            Instant end = clock.instant();
            return !end.isBefore(verified.checkedAt()) && end.isBefore(source.expiresAt())
                && !Thread.currentThread().isInterrupted();
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Separate publisher must independently measure these inputs before publishing. */
    static String signingScope(String manifest, String keyId, String publicKeyHex) throws Exception {
        if (manifest == null || !manifest.matches("[0-9a-f]{64}") || keyId == null
            || !keyId.matches("[A-Za-z0-9._-]{1,64}") || publicKeyHex == null
            || !publicKeyHex.matches("302a300506032b6570032100[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid canonical witness scope");
        }
        String input = "SAFEAI_CANONICAL_CHALLENGE_BOUND_LAB_SIGNING_SCOPE_V2\n" + manifest + "\n" + keyId + "\n" + publicKeyHex;
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.US_ASCII)));
    }
}
