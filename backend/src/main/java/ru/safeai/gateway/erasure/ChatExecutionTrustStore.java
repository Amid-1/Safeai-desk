// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionTrustStore.java
package ru.safeai.gateway.erasure;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Result;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.TrustedKey;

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
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * R3a.1d.1: root-signed, externally pinned public trust snapshot.
 * No runtime wiring, signing keys, issuance, database writes or execution authority.
 * The caller must obtain the current pin from a trusted independent source, not HTTP
 * input, the snapshot file itself, or a rollbackable copy of the application database.
 */
public final class ChatExecutionTrustStore {
    private static final String DOMAIN = "SAFEAI_CHAT_EXECUTION_TRUST_SNAPSHOT_V1";
    private static final String ED25519_SPKI_PREFIX = "302a300506032b6570032100";
    private static final Duration MAX_SNAPSHOT_TTL = Duration.ofHours(24);
    private static final HexFormat HEX = HexFormat.of();
    private static final UUID NIL = new UUID(0, 0);

    /** Key material is immutable canonical X.509 SPKI, not arbitrary provider objects. */
    public record KeyEntry(Purpose purpose, String keyId, String publicKeyHex,
                           Instant validFrom, Instant validUntil, boolean revoked) {
        public KeyEntry {
            Objects.requireNonNull(purpose);
            if (keyId == null || !keyId.matches("[A-Za-z0-9._-]{1,64}")) {
                throw new IllegalArgumentException("Invalid trust key id");
            }
            decodeKey(publicKeyHex);
            requireWindow(validFrom, validUntil);
        }
    }

    /** One key per purpose. Rotation replaces the complete snapshot, not individual rows. */
    public record Snapshot(UUID deploymentId, long revision, Instant validFrom,
                           Instant validUntil, List<KeyEntry> keys) {
        public Snapshot {
            requireId(deploymentId);
            if (revision <= 0) throw new IllegalArgumentException("Invalid trust revision");
            requireWindow(validFrom, validUntil);
            if (Duration.between(validFrom, validUntil).compareTo(MAX_SNAPSHOT_TTL) > 0) {
                throw new IllegalArgumentException("Trust snapshot lifetime exceeds 24 hours");
            }
            if (keys == null || keys.size() != Purpose.values().length) {
                throw new IllegalArgumentException("Four trust purposes required");
            }
            keys = List.copyOf(keys);
            var purposes = EnumSet.noneOf(Purpose.class);
            var ids = new HashSet<String>();
            var material = new HashSet<String>();
            for (KeyEntry key : keys) {
                if (key == null || !purposes.add(key.purpose()) || !ids.add(key.keyId())
                    || !material.add(key.publicKeyHex())) {
                    throw new IllegalArgumentException("Distinct trust anchors required");
                }
            }
            keys = keys.stream().sorted(Comparator.comparing(key -> key.purpose().name())).toList();
        }
    }

    public record SignedSnapshot(Snapshot snapshot, String signatureHex) {
        public SignedSnapshot {
            Objects.requireNonNull(snapshot);
            requireHex(signatureHex, 128);
        }
    }

    /** Exact currently accepted revision AND digest, obtained independently. */
    public record ExternalPin(UUID deploymentId, long revision, String snapshotSha256) {
        public ExternalPin {
            requireId(deploymentId);
            if (revision <= 0) throw new IllegalArgumentException("Invalid pin revision");
            requireHex(snapshotSha256, 64);
        }
    }

    private final UUID deploymentId;
    private final PublicKey root;
    private final String rootKeyHex;
    private final Clock clock;

    /** Root key and fingerprint must come from independently provisioned configuration. */
    public ChatExecutionTrustStore(UUID deploymentId, String rootKeyHex,
                                   String pinnedRootSha256, Clock clock) {
        requireId(deploymentId);
        requireHex(pinnedRootSha256, 64);
        this.root = decodeKey(rootKeyHex);
        if (!sha256(root.getEncoded()).equals(pinnedRootSha256)) {
            throw new IllegalArgumentException("Trust root fingerprint mismatch");
        }
        this.deploymentId = deploymentId;
        this.rootKeyHex = rootKeyHex;
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * Authenticate only the public snapshot against the independent current pin.
     * A valid snapshot may describe revoked keys; this is not proof or permit
     * verification and grants no execution authority.
     */
    public boolean verifySnapshot(SignedSnapshot signed, ExternalPin pin) {
        return signed != null && pin != null && !isSnapshotRejected(signed, pin, clock.instant());
    }

    /**
     * No cached verifier or fallback to an old snapshot. The exact current pin must be
     * supplied on every call. VERIFIED_ENVELOPE_ONLY remains non-executable.
     */
    public Result verify(SignedSnapshot signed, ExternalPin pin, Envelope envelope,
                         List<Proof> proofs, Binding expected) {
        return verify(signed, pin, envelope, proofs, expected, ChatExecutionPermitVerifier.Profile.HISTORICAL);
    }

    Result verify(SignedSnapshot signed, ExternalPin pin, Envelope envelope, List<Proof> proofs, Binding expected,
                  ChatExecutionPermitVerifier.Profile profile) {
        if (proofs == null || proofs.size() != Purpose.values().length) return Result.DENIED;
        try {
            proofs = List.copyOf(proofs);
        } catch (NullPointerException failure) {
            return Result.DENIED;
        }
        ChatExecutionPermitVerifier verifier = verifierFor(signed, pin, envelope, proofs);
        return verifier == null ? Result.DENIED : verifier.verify(envelope, proofs, expected, profile);
    }

    boolean verifyPreIssuerProofs(SignedSnapshot signed, ExternalPin pin, Envelope envelope,
                                  List<Proof> proofs, Binding expected) {
        return verifyPreIssuerProofs(signed, pin, envelope, proofs, expected,
            ChatExecutionPermitVerifier.Profile.HISTORICAL);
    }

    boolean verifyPreIssuerProofs(SignedSnapshot signed, ExternalPin pin, Envelope envelope,
                                 List<Proof> proofs, Binding expected, ChatExecutionPermitVerifier.Profile profile) {
        if (proofs == null || proofs.size() != 3) return false;
        try {
            proofs = List.copyOf(proofs);
        } catch (NullPointerException failure) {
            return false;
        }
        ChatExecutionPermitVerifier verifier = verifierFor(signed, pin, envelope, proofs);
        return verifier != null && verifier.verifyPreIssuerProofs(envelope, proofs, expected, profile);
    }

    private ChatExecutionPermitVerifier verifierFor(SignedSnapshot signed, ExternalPin pin,
                                                     Envelope envelope, List<Proof> proofs) {
        if (signed == null || pin == null || envelope == null || proofs == null) return null;
        Instant now = clock.instant();
        Snapshot snapshot = signed.snapshot();
        if (isSnapshotRejected(signed, pin, now)
            || isOutsideSnapshotWindow(envelope.issuedAt(), envelope.expiresAt(), snapshot)) return null;
        for (Proof proof : proofs) {
            if (proof == null
                || isOutsideSnapshotWindow(proof.issuedAt(), proof.expiresAt(), snapshot)) return null;
        }
        var trusted = snapshot.keys().stream().map(key -> new TrustedKey(
            key.purpose(), key.keyId(), decodeKey(key.publicKeyHex()),
            key.validFrom(), key.validUntil(), key.revoked())).toList();
        return new ChatExecutionPermitVerifier(trusted, Clock.fixed(now, ZoneOffset.UTC));
    }

    /** Source attestations use separate domain bytes, never the permit proof format directly. */
    boolean verifySourceSignature(SignedSnapshot signed, ExternalPin pin, Purpose purpose, String keyId,
                                  Instant issuedAt, Instant expiresAt, byte[] bytes, String signatureHex) {
        if (signed == null || pin == null || (purpose != Purpose.IDENTITY
            && purpose != Purpose.INDEPENDENT_DECISION) || keyId == null || issuedAt == null
            || expiresAt == null || bytes == null || bytes.length == 0 || bytes.length > 16384
            || signatureHex == null || !signatureHex.matches("[0-9a-f]{128}")) return false;
        Instant now = clock.instant();
        Snapshot snapshot = signed.snapshot();
        if (!issuedAt.isBefore(expiresAt) || now.isBefore(issuedAt) || !now.isBefore(expiresAt)
            || Duration.between(issuedAt, expiresAt).compareTo(Duration.ofSeconds(15)) > 0
            || isSnapshotRejected(signed, pin, now) || isOutsideSnapshotWindow(issuedAt, expiresAt, snapshot)) return false;
        for (KeyEntry key : snapshot.keys()) {
            if (key.purpose() != purpose || !key.keyId().equals(keyId) || key.revoked()
                || issuedAt.isBefore(key.validFrom()) || expiresAt.isAfter(key.validUntil())) continue;
            try {
                Signature verifier = Signature.getInstance("Ed25519");
                verifier.initVerify(decodeKey(key.publicKeyHex()));
                verifier.update(bytes);
                return verifier.verify(HEX.parseHex(signatureHex));
            } catch (GeneralSecurityException failure) {
                return false;
            }
        }
        return false;
    }

    private boolean isSnapshotRejected(SignedSnapshot signed, ExternalPin pin, Instant now) {
        Snapshot snapshot = signed.snapshot();
        if (!deploymentId.equals(snapshot.deploymentId()) || !deploymentId.equals(pin.deploymentId())
            || snapshot.revision() != pin.revision()
            || now.isBefore(snapshot.validFrom()) || !now.isBefore(snapshot.validUntil())) {
            return true;
        }
        if (snapshot.keys().stream().anyMatch(key -> rootKeyHex.equals(key.publicKeyHex()))) {
            return true;
        }
        byte[] bytes = canonicalBytes(snapshot);
        if (!sha256(bytes).equals(pin.snapshotSha256())) return true;
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(root);
            verifier.update(bytes);
            return !verifier.verify(HEX.parseHex(signed.signatureHex()));
        } catch (GeneralSecurityException failure) {
            return true;
        }
    }

    /** Public for an independently implemented signer; no private keys accepted here. */
    public static byte[] canonicalBytes(Snapshot snapshot) {
        Objects.requireNonNull(snapshot);
        try (var bytes = new ByteArrayOutputStream(); var out = new DataOutputStream(bytes)) {
            out.writeUTF(DOMAIN);
            out.writeLong(snapshot.deploymentId().getMostSignificantBits());
            out.writeLong(snapshot.deploymentId().getLeastSignificantBits());
            out.writeLong(snapshot.revision());
            writeInstant(out, snapshot.validFrom());
            writeInstant(out, snapshot.validUntil());
            out.writeInt(snapshot.keys().size());
            for (KeyEntry key : snapshot.keys()) {
                out.writeUTF(key.purpose().name());
                out.writeUTF(key.keyId());
                out.writeUTF(key.publicKeyHex());
                writeInstant(out, key.validFrom());
                writeInstant(out, key.validUntil());
                out.writeBoolean(key.revoked());
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException("Trust snapshot canonicalization failed", failure);
        }
    }

    public static String snapshotDigest(Snapshot snapshot) {
        return sha256(canonicalBytes(snapshot));
    }

    private static boolean isOutsideSnapshotWindow(Instant from, Instant until, Snapshot snapshot) {
        return from.isBefore(snapshot.validFrom()) || until.isAfter(snapshot.validUntil());
    }

    private static PublicKey decodeKey(String value) {
        requireHex(value, 88);
        if (!value.startsWith(ED25519_SPKI_PREFIX)) {
            throw new IllegalArgumentException("Canonical Ed25519 SPKI required");
        }
        try {
            PublicKey key = KeyFactory.getInstance("Ed25519")
                .generatePublic(new X509EncodedKeySpec(HEX.parseHex(value)));
            if (!value.equals(HEX.formatHex(key.getEncoded()))) {
                throw new IllegalArgumentException("Noncanonical public key");
            }
            Signature.getInstance("Ed25519").initVerify(key);
            return key;
        } catch (GeneralSecurityException failure) {
            throw new IllegalArgumentException("Invalid Ed25519 public key", failure);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static void requireHex(String value, int length) {
        if (value == null || value.length() != length || !value.matches("[0-9a-f]+")) {
            throw new IllegalArgumentException("Invalid lowercase hex");
        }
    }

    private static void requireId(UUID id) {
        if (id == null || NIL.equals(id)) throw new IllegalArgumentException("Invalid deployment id");
    }

    private static void requireWindow(Instant from, Instant until) {
        Objects.requireNonNull(from);
        Objects.requireNonNull(until);
        if (!from.isBefore(until)) throw new IllegalArgumentException("Invalid trust validity window");
    }

    private static void writeInstant(DataOutputStream out, Instant value) throws IOException {
        out.writeLong(value.getEpochSecond());
        out.writeInt(value.getNano());
    }
}
