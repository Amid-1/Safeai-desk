package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.KeyEntry;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.Snapshot;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Diagnostic public-trust reader. The exact existing V1 snapshot is signed by
 * an external root; its current pin must be supplied by a separate trusted
 * operator-controlled source, never by the snapshot publisher or Backend DB.
 * No private keys, writes, signer, HTTP endpoint, or execution authority.
 */
final class IndependentTrustReader {
    private static final String DOMAIN = "SAFEAI_CHAT_EXECUTION_TRUST_SNAPSHOT_V1";
    private static final int MAX_SNAPSHOT_BYTES = 8192;
    private static final int MAX_PIN_BYTES = 256;
    private static final int SIGNATURE_BYTES = 64;

    @FunctionalInterface
    interface Source { byte[] read() throws Exception; }

    /** Verified, immutable, short-lived observation; not an execution permit. */
    static final class Observation {
        private final SignedSnapshot signed;
        private final ExternalPin pin;
        private final Instant observedAt;
        private final Instant expiresAt;

        private Observation(SignedSnapshot signed, ExternalPin pin, Instant observedAt, Instant expiresAt) {
            this.signed = signed;
            this.pin = pin;
            this.observedAt = observedAt;
            this.expiresAt = expiresAt;
        }

        SignedSnapshot signed() { return signed; }
        ExternalPin pin() { return pin; }
        Instant observedAt() { return observedAt; }
        Instant expiresAt() { return expiresAt; }

        /** Does not reread external state; caller must request a fresh observation. */
        boolean matches(UUID deployment, long revision, String digest, Instant now) {
            return pin.deploymentId().equals(deployment) && pin.revision() == revision
                && pin.snapshotSha256().equals(digest) && now != null
                && !now.isBefore(observedAt) && now.isBefore(expiresAt);
        }
    }

    private final Source snapshotSource;
    private final Source pinSource;
    private final ChatExecutionTrustStore store;
    private final Clock clock;

    IndependentTrustReader(UUID deployment, String rootKeyHex, String rootFingerprint,
                           Source snapshotSource, Source pinSource, Clock clock) {
        this.clock = Objects.requireNonNull(clock);
        this.store = new ChatExecutionTrustStore(deployment, rootKeyHex, rootFingerprint, clock);
        this.snapshotSource = Objects.requireNonNull(snapshotSource);
        this.pinSource = Objects.requireNonNull(pinSource);
    }

    /** Only trusted local configuration may supply these paths. No remote URL or caller input. */
    static IndependentTrustReader files(UUID deployment, String rootKeyHex, String rootFingerprint,
                                        Path snapshot, Path pin, Clock clock) {
        Path snapshotPath = snapshot.toAbsolutePath().normalize();
        Path pinPath = pin.toAbsolutePath().normalize();
        if (snapshotPath.equals(pinPath)) throw new IllegalArgumentException("Independent pin path required");
        return new IndependentTrustReader(deployment, rootKeyHex, rootFingerprint,
            () -> readFile(snapshotPath, MAX_SNAPSHOT_BYTES), () -> readFile(pinPath, MAX_PIN_BYTES), clock);
    }

    /** Every call reads pin/snapshot/pin anew. No fallback or cached last-good value. */
    Optional<Observation> read() {
        try {
            Instant start = clock.instant();
            ExternalPin first = decodePin(pinSource.read());
            SignedSnapshot signed = decodeSnapshot(snapshotSource.read());
            if (!store.verifySnapshot(signed, first)) return Optional.empty();
            ExternalPin second = decodePin(pinSource.read());
            if (!first.equals(second)) return Optional.empty();
            Instant end = clock.instant();
            Snapshot snapshot = signed.snapshot();
            // Reject clock rollback, stale reads and a validity window that did not
            // contain the complete observation. This is not a filesystem IO deadline.
            Instant deadline = start.plusSeconds(15);
            if (end.isBefore(start) || !end.isBefore(deadline) || start.isBefore(snapshot.validFrom())
                || !end.isBefore(snapshot.validUntil())) return Optional.empty();
            if (snapshot.validUntil().isBefore(deadline)) deadline = snapshot.validUntil();
            // Conservative diagnostic gate: all four purposes must be active now.
            // A correctly signed revoked snapshot is authentic but unusable here.
            for (KeyEntry key : snapshot.keys()) {
                if (key.revoked() || start.isBefore(key.validFrom()) || !end.isBefore(key.validUntil())) {
                    return Optional.empty();
                }
                if (key.validUntil().isBefore(deadline)) deadline = key.validUntil();
            }
            return Optional.of(new Observation(signed, first, end, deadline));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static byte[] readFile(Path path, int limit) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Trust source unavailable");
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return in.readNBytes(limit + 1);
        }
    }

    /** Transport: exact shared canonical bytes followed by a raw 64-byte Ed25519 signature. */
    private static SignedSnapshot decodeSnapshot(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length <= SIGNATURE_BYTES || bytes.length > MAX_SNAPSHOT_BYTES) {
            throw new IOException("Invalid trust snapshot size");
        }
        int size = bytes.length - SIGNATURE_BYTES;
        byte[] canonical = Arrays.copyOf(bytes, size);
        try (var in = new DataInputStream(new ByteArrayInputStream(canonical))) {
            if (!DOMAIN.equals(in.readUTF())) throw new IOException("Invalid trust domain");
            UUID deployment = new UUID(in.readLong(), in.readLong());
            long revision = in.readLong();
            Instant from = instant(in), until = instant(in);
            if (in.readInt() != Purpose.values().length) throw new IOException("Invalid trust key count");
            var keys = new ArrayList<KeyEntry>();
            for (int i = 0; i < Purpose.values().length; i++) {
                keys.add(new KeyEntry(Purpose.valueOf(in.readUTF()), in.readUTF(), in.readUTF(),
                    instant(in), instant(in), in.readBoolean()));
            }
            Snapshot snapshot = new Snapshot(deployment, revision, from, until, keys);
            // Reject alternate order, noncanonical booleans/UTF/time and trailing bytes.
            if (in.read() != -1 || !Arrays.equals(canonical, ChatExecutionTrustStore.canonicalBytes(snapshot))) {
                throw new IOException("Noncanonical trust snapshot");
            }
            return new SignedSnapshot(snapshot, HexFormat.of().formatHex(bytes, size, bytes.length));
        }
    }

    private static Instant instant(DataInputStream in) throws IOException {
        long seconds = in.readLong();
        int nanos = in.readInt();
        if (nanos < 0 || nanos >= 1_000_000_000) throw new IOException("Invalid trust timestamp");
        return Instant.ofEpochSecond(seconds, nanos);
    }

    /** Separate pin transport: canonical UUID, decimal revision, lowercase digest, LF each. */
    private static ExternalPin decodePin(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_PIN_BYTES) throw new IOException("Invalid pin size");
        String[] parts = new String(bytes, StandardCharsets.US_ASCII).split("\n", -1);
        if (parts.length != 4 || !parts[3].isEmpty()) throw new IOException("Invalid pin format");
        var pin = new ExternalPin(UUID.fromString(parts[0]), Long.parseLong(parts[1]), parts[2]);
        String canonical = pin.deploymentId() + "\n" + pin.revision() + "\n" + pin.snapshotSha256() + "\n";
        if (!Arrays.equals(bytes, canonical.getBytes(StandardCharsets.US_ASCII))) throw new IOException("Noncanonical pin");
        return pin;
    }
}
