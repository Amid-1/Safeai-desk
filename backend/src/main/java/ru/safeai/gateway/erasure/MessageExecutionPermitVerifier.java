package ru.safeai.gateway.erasure;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Message-specific candidate wire contract. NOT an issuer, Spring bean,
 * admission writer, replay consumer or authority to mask a message.
 * All expected values and the current trust pin must come from independent
 * authenticated sources, never from the envelope or the HTTP caller.
 */
public final class MessageExecutionPermitVerifier {
    public enum Scope { MESSAGE_CONTENT, AI_RESPONSE_CONTENT }
    public enum Purpose { IDENTITY, MANIFEST, INDEPENDENT_DECISION, PERMIT }
    public enum Result { VERIFIED_ENVELOPE_ONLY, DENIED }

    private static final String PROOF_DOMAIN = "SAFEAI_MESSAGE_ERASURE_CANDIDATE_V1";
    private static final String TRUST_DOMAIN = "SAFEAI_MESSAGE_ERASURE_TRUST_V1";
    private static final Duration MAX_TTL = Duration.ofMinutes(5);
    private static final Duration MAX_TRUST_TTL = Duration.ofHours(1);
    private static final HexFormat HEX = HexFormat.of();

    public record Versions(long caseVersion, long chatVersion, long reviewVersion,
                           long ownerTokenVersion, long reviewerTokenVersion, long approverTokenVersion,
                           long authVersion, long policyVersion, long authorityEpoch, long holdsEpoch) {
        public Versions {
            for (long value : new long[]{caseVersion, chatVersion, reviewVersion, ownerTokenVersion,
                    reviewerTokenVersion, approverTokenVersion, authVersion, policyVersion, authorityEpoch,
                    holdsEpoch}) {
                require(value >= 0);
            }
        }
    }

    /** Source commitments cover exact message identity/content/dependencies, not only the parent chat. */
    public record Binding(UUID deploymentId, UUID operationId, UUID requestId, UUID caseId,
                          UUID tenantId, UUID ownerId, UUID chatId, UUID messageId, Scope scope,
                          UUID reviewerId, UUID approverId, Versions versions,
                          String intakeDigest, String manifestDigest, String evidenceDigest) {
        public Binding {
            for (UUID id : List.of(deploymentId, operationId, requestId, caseId, tenantId, ownerId,
                    chatId, messageId, reviewerId, approverId)) {
                requireId(id);
            }
            require(!ownerId.equals(reviewerId) && !ownerId.equals(approverId)
                    && !reviewerId.equals(approverId));
            Objects.requireNonNull(scope);
            Objects.requireNonNull(versions);
            requireHex(intakeDigest, 64);
            requireHex(manifestDigest, 64);
            requireHex(evidenceDigest, 64);
        }
    }

    public record Envelope(UUID permitId, Binding binding, long trustRevision, String trustDigest,
                           Instant issuedAt, Instant expiresAt) {
        public Envelope {
            requireId(permitId);
            Objects.requireNonNull(binding);
            require(trustRevision > 0);
            requireHex(trustDigest, 64);
            window(issuedAt, expiresAt, MAX_TTL);
        }
    }

    /** Canonical Ed25519 SubjectPublicKeyInfo (44 bytes, RFC 8410). */
    public record TrustedKey(Purpose purpose, String keyId, String publicKeyHex,
                             Instant validFrom, Instant validUntil, boolean revoked) {
        public TrustedKey {
            Objects.requireNonNull(purpose);
            requireKeyId(keyId);
            requireHex(publicKeyHex, 88);
            require(publicKeyHex.startsWith("302a300506032b6570032100"));
            Objects.requireNonNull(validFrom);
            Objects.requireNonNull(validUntil);
            require(validFrom.isBefore(validUntil) && microsecondPrecision(validFrom)
                    && microsecondPrecision(validUntil));
        }
    }

    public record Snapshot(UUID deploymentId, long revision, Instant issuedAt, Instant expiresAt,
                           List<TrustedKey> keys, String rootSignature) {
        public Snapshot {
            requireId(deploymentId);
            require(revision > 0);
            window(issuedAt, expiresAt, MAX_TRUST_TTL);
            require(keys != null && keys.size() == Purpose.values().length);
            keys = List.copyOf(keys);
            requireHex(rootSignature, 128);
        }
    }

    /** Current exact revision/digest, provisioned outside the execution database and request. */
    public record ExternalPin(UUID deploymentId, long revision, String snapshotDigest, String rootPublicKeyHex) {
        public ExternalPin {
            requireId(deploymentId);
            require(revision > 0);
            requireHex(snapshotDigest, 64);
            requireHex(rootPublicKeyHex, 88);
            require(rootPublicKeyHex.startsWith("302a300506032b6570032100"));
        }
    }

    public record Proof(Purpose purpose, String keyId, UUID nonce, Instant issuedAt,
                        Instant expiresAt, String signature) {
        public Proof {
            Objects.requireNonNull(purpose);
            requireKeyId(keyId);
            requireId(nonce);
            window(issuedAt, expiresAt, MAX_TTL);
            requireHex(signature, 128);
        }
    }

    /** Unsigned final-proof metadata. Not a signature and not a permit. */
    public record PermitPlan(String keyId, UUID nonce, Instant issuedAt, Instant expiresAt) {
        public PermitPlan {
            requireKeyId(keyId);
            requireId(nonce);
            window(issuedAt, expiresAt, MAX_TTL);
        }
    }

    private record Metadata(Purpose purpose, String keyId, UUID nonce, Instant issuedAt, Instant expiresAt) {
        static Metadata from(Proof proof) {
            return new Metadata(proof.purpose(), proof.keyId(), proof.nonce(), proof.issuedAt(), proof.expiresAt());
        }
        static Metadata from(PermitPlan plan) {
            return new Metadata(Purpose.PERMIT, plan.keyId(), plan.nonce(), plan.issuedAt(), plan.expiresAt());
        }
    }

    private final Clock clock;

    public MessageExecutionPermitVerifier(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * A successful signature check is not execution permission. Durable replay,
     * trust-floor freshness, source revalidation and the SQL barrier are separate gates.
     */
    public Result verify(Envelope envelope, UUID expectedPermitId, Binding expected,
                         Snapshot snapshot, ExternalPin pin, List<Proof> proofs) {
        try {
            Instant now = clock.instant();
            var byPurpose = proofMap(proofs);
            var permit = byPurpose.remove(Purpose.PERMIT);
            var plan = new PermitPlan(permit.keyId(), permit.nonce(), permit.issuedAt(), permit.expiresAt());
            TrustedKey finalKey = verifyEvidence(envelope, expectedPermitId, expected, snapshot, pin,
                    byPurpose, plan, now);
            require(verifySignature(finalKey.publicKeyHex(),
                    proofBytes(envelope, Metadata.from(plan), byPurpose), permit.signature()));
            return Result.VERIFIED_ENVELOPE_ONLY;
        } catch (GeneralSecurityException | RuntimeException failure) {
            return Result.DENIED;
        }
    }

    /**
     * Independent issuer-side check BEFORE contacting the final-purpose key.
     * Precisely three signed proofs and unsigned final metadata are required.
     * Success is not a permit, nor a durable reservation.
     */
    public boolean verifyBeforeSigning(Envelope envelope, UUID expectedPermitId, Binding expected,
                                       Snapshot snapshot, ExternalPin pin, List<Proof> evidence, PermitPlan plan) {
        try {
            verifyEvidence(envelope, expectedPermitId, expected, snapshot, pin, evidenceMap(evidence),
                    plan, clock.instant());
            return true;
        } catch (GeneralSecurityException | RuntimeException failure) {
            return false;
        }
    }

    private static TrustedKey verifyEvidence(Envelope envelope, UUID expectedPermitId, Binding expected,
                                             Snapshot snapshot, ExternalPin pin,
                                             EnumMap<Purpose, Proof> evidence, PermitPlan plan, Instant now)
            throws GeneralSecurityException {
        requireId(expectedPermitId);
        require(envelope.permitId().equals(expectedPermitId) && envelope.binding().equals(expected));
        require(pin.deploymentId().equals(expected.deploymentId())
                && envelope.trustRevision() == pin.revision() && envelope.trustDigest().equals(pin.snapshotDigest()));
        var keys = authenticatedKeys(snapshot, pin);
        require(active(now, snapshot.issuedAt(), snapshot.expiresAt())
                && active(now, envelope.issuedAt(), envelope.expiresAt())
                && !envelope.issuedAt().isBefore(snapshot.issuedAt())
                && !envelope.expiresAt().isAfter(snapshot.expiresAt()));
        for (TrustedKey key : keys.values()) {
            require(!key.revoked()
                    && !envelope.issuedAt().isBefore(key.validFrom())
                    && !envelope.expiresAt().isAfter(key.validUntil()));
        }
        var nonces = new HashSet<UUID>();
        for (Purpose purpose : List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION)) {
            Proof proof = Objects.requireNonNull(evidence.get(purpose));
            TrustedKey key = keys.get(purpose);
            verifyMetadata(Metadata.from(proof), key, envelope, snapshot, now, nonces);
            require(verifySignature(key.publicKeyHex(), proofBytes(envelope, Metadata.from(proof), evidence),
                    proof.signature()));
        }
        TrustedKey permitKey = keys.get(Purpose.PERMIT);
        verifyMetadata(Metadata.from(plan), permitKey, envelope, snapshot, now, nonces);
        require(plan.issuedAt().equals(envelope.issuedAt()) && plan.expiresAt().equals(envelope.expiresAt()));
        return permitKey;
    }

    private static void verifyMetadata(Metadata proof, TrustedKey key, Envelope envelope, Snapshot snapshot,
                                       Instant now, HashSet<UUID> nonces) {
        require(nonces.add(proof.nonce()) && key.keyId().equals(proof.keyId())
                && active(now, proof.issuedAt(), proof.expiresAt())
                && !proof.issuedAt().isBefore(snapshot.issuedAt())
                && !proof.issuedAt().isBefore(key.validFrom())
                && !proof.issuedAt().isAfter(envelope.issuedAt())
                && !proof.expiresAt().isBefore(envelope.expiresAt())
                && !proof.expiresAt().isAfter(key.validUntil())
                && !proof.expiresAt().isAfter(snapshot.expiresAt()));
    }

    private static EnumMap<Purpose, Proof> evidenceMap(List<Proof> evidence) {
        require(evidence != null && evidence.size() == 3);
        var map = new EnumMap<Purpose, Proof>(Purpose.class);
        for (Proof item : List.copyOf(evidence)) {
            require(item.purpose() != Purpose.PERMIT && map.putIfAbsent(item.purpose(), item) == null);
        }
        return map;
    }

    /** Exact unsigned final frame. All three evidence signatures are included. */
    public static byte[] permitFrame(Envelope envelope, PermitPlan plan, List<Proof> evidence) {
        return proofBytes(envelope, Metadata.from(plan), evidenceMap(evidence));
    }

    /** Shared 5f.2a canonical source frame. Computes a commitment only, never grants trust. */
    public static String observationCommitment(UUID permitId, Binding b, Snapshot snapshot,
                                               ExternalPin p, Instant deadline) throws GeneralSecurityException {
        var v = b.versions();
        if (deadline.getNano() % 1000 != 0) throw new IllegalArgumentException("Source deadline precision");
        return digest(encode(out -> {
            out.writeUTF("SAFEAI_MESSAGE_SOURCE_OBSERVATION_LAB_V1");
            for (UUID id : List.of(permitId, b.deploymentId(), b.operationId(), b.requestId(),
                    b.caseId(), b.tenantId(), b.ownerId(), b.chatId(), b.messageId(), b.reviewerId(), b.approverId(),
                    p.deploymentId())) {
                out.writeLong(id.getMostSignificantBits());
                out.writeLong(id.getLeastSignificantBits());
            }
            out.writeUTF(b.scope().name());
            for (long value : new long[]{v.caseVersion(), v.chatVersion(), v.reviewVersion(), v.ownerTokenVersion(),
                    v.reviewerTokenVersion(), v.approverTokenVersion(), v.authVersion(), v.policyVersion(),
                    v.authorityEpoch(), v.holdsEpoch(), p.revision()}) out.writeLong(value);
            for (String value : List.of(b.intakeDigest(), b.manifestDigest(), b.evidenceDigest(),
                    p.snapshotDigest(), p.rootPublicKeyHex(), snapshot.rootSignature())) out.writeUTF(value);
            byte[] trust = snapshotBytes(snapshot);
            out.writeInt(trust.length);
            out.write(trust);
            out.writeLong(deadline.getEpochSecond());
            out.writeInt(deadline.getNano());
        }));
    }

    /** Stable order by purpose; signature excluded from signed trust bytes. */
    public static byte[] snapshotBytes(Snapshot snapshot) {
        var keys = keyMap(snapshot);
        return encode(out -> {
            out.writeUTF(TRUST_DOMAIN);
            id(out, snapshot.deploymentId());
            out.writeLong(snapshot.revision());
            time(out, snapshot.issuedAt());
            time(out, snapshot.expiresAt());
            for (Purpose purpose : Purpose.values()) {
                TrustedKey key = keys.get(purpose);
                out.writeUTF(purpose.name());
                out.writeUTF(key.keyId());
                out.write(HEX.parseHex(key.publicKeyHex()));
                time(out, key.validFrom());
                time(out, key.validUntil());
                out.writeBoolean(key.revoked());
            }
        });
    }

    /**
     * The final PERMIT proof additionally binds the exact three earlier signed
     * proofs, in fixed order. They cannot be exchanged after signing.
     */
    public static byte[] proofBytes(Envelope envelope, Proof proof, List<Proof> evidence) {
        Objects.requireNonNull(proof);
        require(evidence != null && evidence.size() <= 3);
        var map = new EnumMap<Purpose, Proof>(Purpose.class);
        for (Proof item : List.copyOf(evidence)) {
            require(item.purpose() != Purpose.PERMIT && map.putIfAbsent(item.purpose(), item) == null);
        }
        require(proof.purpose() == Purpose.PERMIT ? map.size() == 3 : map.isEmpty());
        return proofBytes(envelope, Metadata.from(proof), map);
    }

    /**
     * V113 persistence commitment: SHA-256(final canonical proof frame || raw
     * 64-byte signature). Only persist after independent verification. Computing
     * this value alone says nothing about authenticity or permission.
     */
    public static String permitCommitment(Envelope envelope, List<Proof> proofs)
            throws GeneralSecurityException {
        var byPurpose = proofMap(proofs);
        var permit = byPurpose.get(Purpose.PERMIT);
        byte[] frame = proofBytes(envelope, Metadata.from(permit), byPurpose);
        var sha = MessageDigest.getInstance("SHA-256");
        sha.update(frame);
        sha.update(HEX.parseHex(permit.signature()));
        return HEX.formatHex(sha.digest());
    }

    private static byte[] proofBytes(Envelope envelope, Metadata proof, EnumMap<Purpose, Proof> evidence) {
        return encode(out -> {
            out.writeUTF(PROOF_DOMAIN);
            id(out, envelope.permitId());
            Binding b = envelope.binding();
            for (UUID value : List.of(b.deploymentId(), b.operationId(), b.requestId(), b.caseId(), b.tenantId(),
                    b.ownerId(), b.chatId(), b.messageId(), b.reviewerId(), b.approverId())) {
                id(out, value);
            }
            out.writeUTF(b.scope().name());
            Versions v = b.versions();
            for (long value : new long[]{v.caseVersion(), v.chatVersion(), v.reviewVersion(), v.ownerTokenVersion(),
                    v.reviewerTokenVersion(), v.approverTokenVersion(), v.authVersion(), v.policyVersion(),
                    v.authorityEpoch(), v.holdsEpoch()}) {
                out.writeLong(value);
            }
            for (String value : List.of(b.intakeDigest(), b.manifestDigest(), b.evidenceDigest())) {
                out.write(HEX.parseHex(value));
            }
            out.writeLong(envelope.trustRevision());
            out.write(HEX.parseHex(envelope.trustDigest()));
            time(out, envelope.issuedAt());
            time(out, envelope.expiresAt());
            proofMetadata(out, proof);
            if (proof.purpose() == Purpose.PERMIT) {
                for (Purpose purpose : List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION)) {
                    Proof item = Objects.requireNonNull(evidence.get(purpose));
                    proofMetadata(out, Metadata.from(item));
                    out.write(HEX.parseHex(item.signature()));
                }
            }
        });
    }

    /** Authenticate a snapshot even when it records a revocation. Execution checks validity separately. */
    static EnumMap<Purpose, TrustedKey> authenticatedKeys(Snapshot snapshot, ExternalPin pin)
            throws GeneralSecurityException {
        require(snapshot.deploymentId().equals(pin.deploymentId()) && snapshot.revision() == pin.revision());
        byte[] trust = snapshotBytes(snapshot);
        require(digest(trust).equals(pin.snapshotDigest())
                && verifySignature(pin.rootPublicKeyHex(), trust, snapshot.rootSignature()));
        var keys = keyMap(snapshot);
        var fingerprints = new HashSet<String>();
        fingerprints.add(pin.rootPublicKeyHex());
        var ids = new HashSet<String>();
        for (TrustedKey key : keys.values()) {
            require(fingerprints.add(key.publicKeyHex()) && ids.add(key.keyId()));
        }
        return keys;
    }

    private static EnumMap<Purpose, TrustedKey> keyMap(Snapshot snapshot) {
        var map = new EnumMap<Purpose, TrustedKey>(Purpose.class);
        for (TrustedKey key : snapshot.keys()) {
            require(map.putIfAbsent(key.purpose(), key) == null);
        }
        require(map.size() == Purpose.values().length);
        return map;
    }

    private static EnumMap<Purpose, Proof> proofMap(List<Proof> proofs) {
        require(proofs != null && proofs.size() == Purpose.values().length);
        var copy = List.copyOf(proofs);
        var map = new EnumMap<Purpose, Proof>(Purpose.class);
        for (Proof proof : copy) {
            require(map.putIfAbsent(proof.purpose(), proof) == null);
        }
        return map;
    }

    private static void proofMetadata(DataOutputStream out, Metadata proof) throws IOException {
        out.writeUTF(proof.purpose().name());
        out.writeUTF(proof.keyId());
        id(out, proof.nonce());
        time(out, proof.issuedAt());
        time(out, proof.expiresAt());
    }

    private static void id(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static void time(DataOutputStream out, Instant instant) throws IOException {
        out.writeLong(instant.getEpochSecond());
        out.writeInt(instant.getNano());
    }

    @FunctionalInterface
    private interface Encoding { void write(DataOutputStream out) throws IOException; }

    private static byte[] encode(Encoding encoding) {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            encoding.write(out);
        } catch (IOException failure) {
            throw new IllegalStateException("Message permit encoding failed", failure);
        }
        return buffer.toByteArray();
    }

    public static String digest(byte[] bytes) throws GeneralSecurityException {
        return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    static boolean verifySignature(String publicKeyHex, byte[] bytes, String signature)
            throws GeneralSecurityException {
        PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(
                new X509EncodedKeySpec(HEX.parseHex(publicKeyHex)));
        require(publicKeyHex.equals(HEX.formatHex(key.getEncoded())));
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(bytes);
        return verifier.verify(HEX.parseHex(signature));
    }

    private static boolean active(Instant now, Instant start, Instant end) {
        return !now.isBefore(start) && now.isBefore(end);
    }

    private static void window(Instant issued, Instant expires, Duration limit) {
        // PostgreSQL timestamptz is microsecond-precision. Never round signed values.
        require(microsecondPrecision(issued) && microsecondPrecision(expires)
                && issued.isBefore(expires) && Duration.between(issued, expires).compareTo(limit) <= 0);
    }

    private static boolean microsecondPrecision(Instant instant) {
        return instant != null && instant.getNano() % 1_000 == 0;
    }

    private static void requireId(UUID id) {
        require(id != null && (id.getMostSignificantBits() != 0 || id.getLeastSignificantBits() != 0));
    }

    private static void requireKeyId(String value) {
        require(value != null && value.matches("[A-Za-z0-9._-]{1,64}"));
    }

    private static void requireHex(String value, int length) {
        require(value != null && value.length() == length && value.matches("[0-9a-f]+"));
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid message permit evidence");
    }
}
