package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.KeyEntry;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.DataOutputStream;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Lab-only signed commitments to a strict Prepared candidate. Synthetic step-up
 * is NOT an authenticated identity assertion. The domains cannot be used as
 * production proofs. No private keys, signer endpoints, persistence or PERMIT.
 * Signer adapters must be independently provisioned; this is not runtime wiring.
 */
final class LabCryptographicEvidenceV3 {
    private static final String DOMAIN = "SAFEAI_LAB_SOURCE_EVIDENCE_V3_SIGNED_COMMITMENT_V1";
    private static final String CHAIN_DOMAIN = "SAFEAI_LAB_SOURCE_EVIDENCE_V3_CHAIN_LINK_V1";
    static final int MAX_STATEMENT_BYTES = 1024;
    private static final String GENESIS = "0".repeat(64);
    private static final UUID NIL = new UUID(0, 0);
    private static final List<Purpose> PURPOSES = List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION);
    private static final HexFormat HEX = HexFormat.of();

    private LabCryptographicEvidenceV3() { }

    /** Immutable untrusted wire-shaped fields; validated against the local candidate. */
    record Statement(Purpose purpose, String keyId, UUID operation, UUID reference, ExternalPin pin,
                     String candidateDigest, String priorDigest, Instant issuedAt, Instant expiresAt) {
        Statement {
            Objects.requireNonNull(purpose);
            Objects.requireNonNull(pin);
            Objects.requireNonNull(issuedAt);
            Objects.requireNonNull(expiresAt);
            if (purpose == Purpose.PERMIT || keyId == null || !keyId.matches("[A-Za-z0-9._-]{1,64}") || operation == null || NIL.equals(operation)
                || reference == null || NIL.equals(reference) || candidateDigest == null || !candidateDigest.matches("[0-9a-f]{64}")
                || priorDigest == null || !priorDigest.matches("[0-9a-f]{64}") || !issuedAt.isBefore(expiresAt)) {
                throw new IllegalArgumentException("Invalid lab statement");
            }
        }

        byte[] bytes() throws Exception {
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                out.writeUTF(DOMAIN);
                out.writeUTF(purpose.name());
                out.writeUTF(keyId);
                uuid(out, operation);
                uuid(out, reference);
                uuid(out, pin.deploymentId());
                out.writeLong(pin.revision());
                out.writeUTF(pin.snapshotSha256());
                out.writeUTF(candidateDigest);
                out.writeUTF(priorDigest);
                instant(out, issuedAt);
                instant(out, expiresAt);
            }
            return buffer.toByteArray();
        }

        /** Bounded canonical lab transport, not a production proof parser. */
        static Statement decode(byte[] bytes) throws Exception {
            if (bytes == null || bytes.length == 0 || bytes.length > MAX_STATEMENT_BYTES) {
                throw new IOException("Invalid lab statement size");
            }
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                if (!DOMAIN.equals(in.readUTF())) throw new IOException("Invalid lab statement domain");
                var purpose = Purpose.valueOf(in.readUTF());
                String keyId = in.readUTF();
                UUID operation = uuid(in), reference = uuid(in);
                var pin = new ExternalPin(uuid(in), in.readLong(), in.readUTF());
                var statement = new Statement(purpose, keyId, operation, reference, pin,
                    in.readUTF(), in.readUTF(), instant(in), instant(in));
                if (in.read() != -1 || !Arrays.equals(bytes, statement.bytes())) {
                    throw new IOException("Noncanonical lab statement");
                }
                return statement;
            }
        }
    }

    record Proof(Statement statement, String signatureHex) {
        Proof {
            Objects.requireNonNull(statement);
            if (signatureHex == null || !signatureHex.matches("[0-9a-f]{128}")) {
                throw new IllegalArgumentException("Invalid lab signature");
            }
        }

        private String link() throws Exception {
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                out.writeUTF(CHAIN_DOMAIN);
                byte[] canonical = statement.bytes();
                out.writeInt(canonical.length);
                out.write(canonical);
                out.write(HEX.parseHex(signatureHex));
            }
            return digest(buffer.toByteArray());
        }
    }

    /** No serialization to the production proof or permit format. */
    record Bundle(List<Proof> proofs) {
        Bundle {
            if (proofs == null || proofs.size() > PURPOSES.size()) throw new IllegalArgumentException("Invalid proof count");
            proofs = List.copyOf(proofs);
        }
    }

    /** Each callback represents a separately provisioned lab signing purpose. */
    @FunctionalInterface interface Signer { String sign(Statement statement) throws Exception; }

    /** One attempt per purpose; never retry or return a partial bundle. */
    static Optional<Bundle> collect(LabSourceEvidenceV3.Prepared prepared, IndependentTrustReader trust, Clock clock,
                                    Signer identity, Signer manifest, Signer decision) {
        try {
            var signers = List.of(identity, manifest, decision);
            Instant start = clock.instant();
            if (!eligible(prepared, start)) return Optional.empty();
            var observation = trust.read().orElseThrow();
            Instant issued = clock.instant();
            Instant expires = earliest(prepared.expiresAt(), observation.expiresAt());
            if (issued.isBefore(start) || observation.observedAt().isBefore(start)
                || !issued.isBefore(expires) || !matches(prepared, observation, issued)) {
                return Optional.empty();
            }
            String candidateDigest = digest(prepared.bytes());
            String previous = GENESIS;
            var proofs = new ArrayList<Proof>();
            Instant last = issued;
            for (int i = 0; i < PURPOSES.size(); i++) {
                var purpose = PURPOSES.get(i);
                var key = key(observation, purpose);
                Instant before = clock.instant();
                if (before.isBefore(last) || !before.isBefore(expires)) return Optional.empty();
                var statement = expected(prepared, observation.pin(), key, candidateDigest, previous, issued, expires);
                var proof = new Proof(statement, signers.get(i).sign(statement));
                Instant after = clock.instant();
                if (after.isBefore(before) || !after.isBefore(expires) || !validSignature(key, proof)) return Optional.empty();
                proofs.add(proof);
                previous = proof.link();
                last = after;
            }
            var bundle = new Bundle(proofs);
            if (clock.instant().isBefore(last) || !verify(prepared, bundle, trust, clock)) return Optional.empty();
            Instant end = clock.instant();
            return end.isBefore(last) || !end.isBefore(expires) ? Optional.empty() : Optional.of(bundle);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    /** Public-key-only re-verification of the exact local strict candidate. No cached trust. */
    static boolean verify(LabSourceEvidenceV3.Prepared prepared, Bundle bundle, IndependentTrustReader trust, Clock clock) {
        try {
            Instant start = clock.instant();
            if (!eligible(prepared, start) || bundle == null || bundle.proofs().size() != PURPOSES.size()) return false;
            var first = trust.read().orElseThrow();
            Instant now = clock.instant();
            if (now.isBefore(start) || first.observedAt().isBefore(start) || !matches(prepared, first, now)) return false;
            var initial = bundle.proofs().getFirst().statement();
            Instant issued = initial.issuedAt(), expires = initial.expiresAt();
            if (issued.isBefore(prepared.issuedAt()) || issued.isBefore(first.signed().snapshot().validFrom())
                || start.isBefore(issued) || !now.isBefore(expires)
                || expires.isAfter(prepared.expiresAt()) || expires.isAfter(first.expiresAt())) return false;
            String candidateDigest = digest(prepared.bytes());
            String previous = GENESIS;
            for (int i = 0; i < PURPOSES.size(); i++) {
                var key = key(first, PURPOSES.get(i));
                var proof = bundle.proofs().get(i);
                if (!expected(prepared, first.pin(), key, candidateDigest, previous, issued, expires).equals(proof.statement())
                    || !validSignature(key, proof)) return false;
                previous = proof.link();
            }
            Instant before = clock.instant();
            if (before.isBefore(now) || !before.isBefore(expires)) return false;
            var second = trust.read().orElseThrow();
            Instant end = clock.instant();
            return !end.isBefore(before) && !second.observedAt().isBefore(before) && end.isBefore(expires)
                && matches(prepared, second, end)
                && first.pin().equals(second.pin()) && end.isBefore(first.expiresAt());
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean eligible(LabSourceEvidenceV3.Prepared prepared, Instant now) {
        return prepared != null && prepared.trustedContext() && !now.isBefore(prepared.issuedAt())
            && now.isBefore(prepared.expiresAt());
    }

    private static boolean matches(LabSourceEvidenceV3.Prepared prepared, IndependentTrustReader.Observation observation, Instant now) {
        var state = prepared.intent().state();
        return observation.matches(state.deploymentId(), state.trustRevision(), state.trustDigest(), now);
    }

    private static KeyEntry key(IndependentTrustReader.Observation observation, Purpose purpose) {
        return observation.signed().snapshot().keys().stream().filter(k -> k.purpose() == purpose).findFirst().orElseThrow();
    }

    private static Statement expected(LabSourceEvidenceV3.Prepared prepared, ExternalPin pin, KeyEntry key,
                                      String candidateDigest, String previous, Instant issued, Instant expires) {
        var intent = prepared.intent();
        var binding = intent.state().binding();
        UUID reference = switch (key.purpose()) {
            case IDENTITY -> binding.identityProofRef();
            case MANIFEST -> binding.manifestRef();
            case INDEPENDENT_DECISION -> binding.decisionRef();
            case PERMIT -> throw new IllegalArgumentException("PERMIT is forbidden");
        };
        return new Statement(key.purpose(), key.keyId(), intent.operation(), reference, pin, candidateDigest, previous, issued, expires);
    }

    private static boolean validSignature(KeyEntry key, Proof proof) throws Exception {
        var s = proof.statement();
        if (key.revoked() || s.issuedAt().isBefore(key.validFrom()) || s.expiresAt().isAfter(key.validUntil())) return false;
        var publicKey = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(HEX.parseHex(key.publicKeyHex())));
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(publicKey);
        verifier.update(s.bytes());
        return verifier.verify(HEX.parseHex(proof.signatureHex()));
    }

    private static String digest(byte[] bytes) throws Exception {
        return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private static Instant earliest(Instant a, Instant b) { return a.isBefore(b) ? a : b; }
    private static void uuid(DataOutputStream out, UUID id) throws Exception {
        out.writeLong(id.getMostSignificantBits()); out.writeLong(id.getLeastSignificantBits());
    }
    private static void instant(DataOutputStream out, Instant t) throws IOException {
        out.writeLong(t.getEpochSecond()); out.writeInt(t.getNano());
    }
    private static UUID uuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }
    private static Instant instant(DataInputStream in) throws IOException {
        long seconds = in.readLong();
        int nanos = in.readInt();
        if (nanos < 0 || nanos >= 1_000_000_000) throw new IOException("Invalid lab statement time");
        return Instant.ofEpochSecond(seconds, nanos);
    }
}
