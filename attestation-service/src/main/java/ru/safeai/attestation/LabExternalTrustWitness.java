package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * 3e.1: diagnostic external-witness response verifier. The witness owns its
 * independently maintained head; a challenge never tells it which head to sign.
 * No signing key, network endpoint, database write, PERMIT or runtime wiring.
 */
final class LabExternalTrustWitness {
    private static final byte[] DOMAIN = "SAFEAI_EXTERNAL_TRUST_WITNESS_LAB_V1".getBytes(StandardCharsets.US_ASCII);
    private static final HexFormat HEX = HexFormat.of();
    private static final UUID NIL = new UUID(0, 0);
    private static final int BODY_BYTES = DOMAIN.length + 16 + 32 + 8 + 8 + 3 * 32 + 2 * 12;
    private static final int SIGNATURE_BYTES = 64;
    private static final int MAX_SECONDS = 15;

    /** Digest values must be independently measured, not accepted from a caller's assertion. */
    record Head(ExternalPin trust, long sequence, String backendDigest, String attestationDigest) {
        Head {
            Objects.requireNonNull(trust);
            if (sequence <= 0) throw new IllegalArgumentException("Invalid witness sequence");
            requireHex(backendDigest, 64);
            requireHex(attestationDigest, 64);
        }
    }

    /** Only deployment and a fresh random challenge are sent to the witness. */
    record Challenge(UUID deployment, String nonce) {
        Challenge {
            if (deployment == null || NIL.equals(deployment)) throw new IllegalArgumentException("Invalid deployment");
            requireHex(nonce, 64);
        }
    }

    record Reply(Head head, String nonce, Instant issuedAt, Instant expiresAt) {
        Reply {
            Objects.requireNonNull(head);
            requireHex(nonce, 64);
            Objects.requireNonNull(issuedAt);
            Objects.requireNonNull(expiresAt);
            if (!issuedAt.isBefore(expiresAt) || expiresAt.isAfter(issuedAt.plusSeconds(MAX_SECONDS))) {
                throw new IllegalArgumentException("Invalid witness window");
            }
        }
    }

    @FunctionalInterface
    interface Source {
        /** Implementation must enforce a transport timeout. Never cache or sign a requested head. */
        byte[] read(Challenge challenge) throws Exception;
    }

    /** Separately provisioned restart floor. True only after durable monotonic comparison. */
    @FunctionalInterface
    interface DurableFloor { boolean retain(Head authenticatedHead) throws Exception; }

    private final DurableFloor floor;
    private final UUID deployment;
    private final PublicKey key;
    private final Source source;
    private final Clock clock;
    private final LongSupplier ticks;
    private final SecureRandom random = new SecureRandom();
    private Head highest;
    private boolean poisoned;
    private Instant lastWall;
    private long lastTick;
    private boolean reading;

    LabExternalTrustWitness(UUID deployment, String keyHex, String fingerprint, String trustRootHex,
                            Source source, Clock clock, LongSupplier ticks) throws Exception {
        this(deployment, keyHex, fingerprint, trustRootHex, source, clock, ticks, null);
    }

    LabExternalTrustWitness(UUID deployment, String keyHex, String fingerprint, String trustRootHex,
                            Source source, Clock clock, LongSupplier ticks, DurableFloor floor) throws Exception {
        this.floor = floor;
        if (deployment == null || NIL.equals(deployment)) throw new IllegalArgumentException("Invalid deployment");
        requireHex(keyHex, 88);
        requireHex(trustRootHex, 88);
        requireHex(fingerprint, 64);
        if (!keyHex.startsWith("302a300506032b6570032100") || keyHex.equals(trustRootHex)) {
            throw new IllegalArgumentException("Separate Ed25519 witness key required");
        }
        byte[] encoded = HEX.parseHex(keyHex);
        if (!HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(encoded)).equals(fingerprint)) {
            throw new IllegalArgumentException("Wrong witness fingerprint");
        }
        this.key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
        this.deployment = deployment;
        this.source = Objects.requireNonNull(source);
        this.clock = Objects.requireNonNull(clock);
        this.ticks = Objects.requireNonNull(ticks);
    }

    /**
     * A true result is one fresh diagnostic comparison only. An authentic
     * newer head is retained even when the candidate did not match. Observed
     * equivocation or regression permanently denies this instance.
     * Persistence and independence across JVM restart belong to the witness,
     * not to this in-memory defense.
     */
    /** The canonical path cannot fall back to the historical in-memory-only witness. */
    synchronized boolean matchesDurably(Head measured, Instant ceiling) {
        return floor != null && matches(measured, ceiling);
    }

    synchronized boolean matches(Head measured, Instant ceiling) {
        if (reading || poisoned || measured == null || ceiling == null || !deployment.equals(measured.trust().deploymentId())
            || Thread.currentThread().isInterrupted()) return false;
        try {
            reading = true;
            long before = ticks.getAsLong();
            Instant start = clock.instant();
            if (lastWall != null && (start.isBefore(lastWall) || before - lastTick < 0)) return false;
            Instant deadline = start.plusSeconds(MAX_SECONDS);
            if (ceiling.isBefore(deadline)) deadline = ceiling;
            if (!start.isBefore(deadline)) return false;
            byte[] nonce = new byte[32];
            random.nextBytes(nonce);
            var challenge = new Challenge(deployment, HEX.formatHex(nonce));
            byte[] bytes = source.read(challenge);
            if (bytes == null || bytes.length != BODY_BYTES + SIGNATURE_BYTES) return false;
            // Keep the signature and parser on the same immutable returned bytes.
            byte[] wire = bytes.clone();
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(wire, 0, BODY_BYTES);
            if (!verifier.verify(wire, BODY_BYTES, SIGNATURE_BYTES)) return false;
            Reply reply = decode(Arrays.copyOf(wire, BODY_BYTES));
            Instant end = clock.instant();
            long finished = ticks.getAsLong();
            long elapsed = finished - before;
            if (!reply.nonce().equals(challenge.nonce()) || !deployment.equals(reply.head().trust().deploymentId())
                || reply.issuedAt().isBefore(start) || reply.issuedAt().isAfter(end)
                || end.isBefore(start) || elapsed < 0 || !end.isBefore(deadline)
                || !end.isBefore(reply.expiresAt()) || !start.plusNanos(elapsed).isBefore(deadline)
                || !start.plusNanos(elapsed).isBefore(reply.expiresAt())
                || Thread.currentThread().isInterrupted()) return false;

            Head current = reply.head();
            if (highest != null && (current.sequence() < highest.sequence()
                || current.trust().revision() < highest.trust().revision()
                || (current.sequence() == highest.sequence() && !current.equals(highest))
                || (current.trust().revision() == highest.trust().revision() && !current.trust().equals(highest.trust())))) {
                poisoned = true;
                return false;
            }
            if (floor != null) {
                // Retain every authentic head, even a newer one that mismatches the
                // measured candidate. Never bootstrap an absent floor in this path.
                if (!floor.retain(current)) {
                    poisoned = true;
                    return false;
                }
                Instant retained = clock.instant();
                long retainedTick = ticks.getAsLong();
                if (retained.isBefore(end) || retainedTick - finished < 0
                    || retainedTick - before < 0 || !retained.isBefore(deadline)
                    || !retained.isBefore(reply.expiresAt())
                    || !start.plusNanos(retainedTick - before).isBefore(deadline)
                    || !start.plusNanos(retainedTick - before).isBefore(reply.expiresAt())
                    || Thread.currentThread().isInterrupted()) return false;
                end = retained;
                finished = retainedTick;
            }
            lastWall = end;
            lastTick = finished;
            highest = current;
            return current.equals(measured);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        } finally {
            reading = false;
        }
    }

    /** Fixed-width big-endian canonical body, followed on the wire by exactly 64 raw signature bytes. */
    static byte[] canonical(Reply reply) {
        Head head = reply.head();
        UUID id = head.trust().deploymentId();
        var out = ByteBuffer.allocate(BODY_BYTES);
        out.put(DOMAIN).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        out.put(HEX.parseHex(reply.nonce())).putLong(head.sequence()).putLong(head.trust().revision());
        out.put(HEX.parseHex(head.trust().snapshotSha256()));
        out.put(HEX.parseHex(head.backendDigest())).put(HEX.parseHex(head.attestationDigest()));
        putInstant(out, reply.issuedAt());
        putInstant(out, reply.expiresAt());
        return out.array();
    }

    private static Reply decode(byte[] body) {
        var in = ByteBuffer.wrap(body);
        byte[] domain = new byte[DOMAIN.length];
        in.get(domain);
        if (!Arrays.equals(domain, DOMAIN)) throw new IllegalArgumentException("Wrong witness domain");
        UUID id = new UUID(in.getLong(), in.getLong());
        String nonce = readHex(in);
        long seq = in.getLong();
        long revision = in.getLong();
        var head = new Head(new ExternalPin(id, revision, readHex(in)), seq, readHex(in), readHex(in));
        return new Reply(head, nonce, readInstant(in), readInstant(in));
    }

    private static void putInstant(ByteBuffer out, Instant instant) {
        out.putLong(instant.getEpochSecond()).putInt(instant.getNano());
    }

    private static Instant readInstant(ByteBuffer in) {
        long seconds = in.getLong();
        int nanos = in.getInt();
        if (nanos < 0 || nanos >= 1_000_000_000) throw new IllegalArgumentException("Noncanonical witness time");
        return Instant.ofEpochSecond(seconds, nanos);
    }

    private static String readHex(ByteBuffer in) {
        byte[] value = new byte[32];
        in.get(value);
        return HEX.formatHex(value);
    }

    private static void requireHex(String value, int size) {
        if (value == null || value.length() != size || !value.matches("[0-9a-f]+")) {
            throw new IllegalArgumentException("Invalid witness hex");
        }
    }
}
