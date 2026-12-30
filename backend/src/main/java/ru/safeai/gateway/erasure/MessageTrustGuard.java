package ru.safeai.gateway.erasure;

import org.jspecify.annotations.NonNull;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/**
 * Message-only execution candidate, no runtime wiring. A witness signs its own
 * durable state, never candidate-supplied digests. Both journals are measured
 * separately. Publishers and readers must agree on canonical committed heads,
 * including each reservation/outcome, and bound their own I/O deadlines.
 */
public final class MessageTrustGuard {
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] DOMAIN =
            "SAFEAI_MESSAGE_EXECUTION_WITNESS_V1".getBytes(StandardCharsets.US_ASCII);

    public record Heads(String backend, String issuer) {
        public Heads { hex(backend, 64); hex(issuer, 64); }
    }

    /** Sequence advances for any change of trust or either journal. */
    public record Head(long sequence, ExternalPin pin, Heads journals) {
        public Head {
            if (sequence <= 0) throw new IllegalArgumentException("Invalid sequence");
            Objects.requireNonNull(pin);
            Objects.requireNonNull(journals);
        }
        public boolean succeeds(Head prior) {
            return pin.deploymentId().equals(prior.pin.deploymentId())
                    && pin.rootPublicKeyHex().equals(prior.pin.rootPublicKeyHex())
                    && (sequence > prior.sequence || equals(prior))
                    && (pin.revision() > prior.pin.revision() || pin.equals(prior.pin));
        }
    }

    public record Reply(Head head, String challenge, Instant issuedAt, Instant expiresAt, String signature) {
        public Reply {
            Objects.requireNonNull(head);
            hex(challenge, 64);
            hex(signature, 128);
            if (!issuedAt.isBefore(expiresAt) || expiresAt.isAfter(issuedAt.plusSeconds(5))) {
                throw new IllegalArgumentException("Invalid witness window");
            }
        }
        public byte[] frame() {
            var pin = head.pin();
            var id = pin.deploymentId();
            // Deployment, challenge, sequence + revision, SPKI, three digests, two instants.
            var bytes = ByteBuffer.allocate(DOMAIN.length + 16 + 32 + 16 + 44 + 96 + 24);
            bytes.put(DOMAIN).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits())
                    .put(HEX.parseHex(challenge)).putLong(head.sequence()).putLong(pin.revision())
                    .put(HEX.parseHex(pin.rootPublicKeyHex())).put(HEX.parseHex(pin.snapshotDigest()))
                    .put(HEX.parseHex(head.journals().backend())).put(HEX.parseHex(head.journals().issuer()));
            for (var t : List.of(issuedAt, expiresAt)) bytes.putLong(t.getEpochSecond()).putInt(t.getNano());
            return bytes.array();
        }
        @Override public @NonNull String toString() { return "Reply[private]"; }
    }

    /** Receipt must originate from a fresh read of a committed, validated masking journal. */
    public record Receipt(UUID operation, UUID permit, UUID tenant, UUID owner, UUID chat, UUID message,
                          Scope scope, UUID request, String commitment, String outcome) {
        @Override public @NonNull String toString() { return "Receipt[private]"; }
    }

    public record Burn(List<UUID> refs, String commitment) {
        public Burn {
            refs = List.copyOf(refs);
            if (refs.size() != 8 || new HashSet<>(refs).size() != 8 || refs.contains(new UUID(0,0))) {
                throw new IllegalArgumentException("Invalid reservation");
            }
            hex(commitment, 64);
        }
        @Override public @NonNull String toString() { return "Burn[private]"; }
    }

    @FunctionalInterface public interface Witness { Reply read(UUID deployment, String challenge) throws Exception; }
    @FunctionalInterface public interface Snapshots { Snapshot read() throws Exception; }
    @FunctionalInterface public interface Measurement { Heads read() throws Exception; }
    @FunctionalInterface public interface Receipts { Receipt read(UUID operation) throws Exception; }

    /** Independently provisioned durable store outside either restore domain.
     * Each call must be linearizable and acknowledged only after durable commit.
     * Missing or corrupt state must never initialize on first access. */
    public interface Ledger {
        boolean retain(Head head) throws Exception; // atomically require head.succeeds(prior)
        boolean reserve(Head expected, Burn burn) throws Exception; // CAS exact head and burn every ref globally
        boolean reserved(Burn burn) throws Exception;
        boolean markConfirmed(Head expected, Burn burn) throws Exception; // idempotent CAS, never release refs
    }

    private final UUID deployment;
    private final String root;
    private final String witnessHex;
    private final PublicKey witnessKey;
    private final Witness witness;
    private final Snapshots snapshots;
    private final Measurement measurement;
    private final Receipts receipts;
    private final Ledger ledger;
    private final Clock clock;
    private final SecureRandom rng = new SecureRandom();
    private Instant lastWall;
    private boolean poisoned;

    /** Public keys must be pinned independently of both DBs and the request. */
    public MessageTrustGuard(UUID deployment, String root, String witnessHex, Witness witness,
                             Snapshots snapshots, Measurement measurement, Receipts receipts,
                             Ledger ledger, Clock clock) throws java.security.GeneralSecurityException {
        this.deployment = Objects.requireNonNull(deployment);
        hex(root, 88);
        hex(witnessHex, 88);
        if (root.equals(witnessHex) || !root.startsWith("302a300506032b6570032100")
                || !witnessHex.startsWith("302a300506032b6570032100")) {
            throw new IllegalArgumentException("Distinct public pins required");
        }
        this.root = root;
        this.witnessHex = witnessHex;
        witnessKey = KeyFactory.getInstance("Ed25519").generatePublic(
                new X509EncodedKeySpec(HEX.parseHex(witnessHex)));
        this.witness = Objects.requireNonNull(witness);
        this.snapshots = Objects.requireNonNull(snapshots);
        this.measurement = Objects.requireNonNull(measurement);
        this.receipts = Objects.requireNonNull(receipts);
        this.ledger = Objects.requireNonNull(ledger);
        this.clock = Objects.requireNonNull(clock);
    }

    private static void hex(String value, int size) {
        if (value == null || value.length() != size || !value.matches("[0-9a-f]+")) {
            throw new IllegalArgumentException("Invalid canonical hex");
        }
    }

    private Instant wall() {
        Instant now = clock.instant();
        if (lastWall != null && now.isBefore(lastWall)) poisoned = true;
        lastWall = now;
        if (poisoned || Thread.currentThread().isInterrupted()) throw new IllegalStateException();
        return now;
    }

    private void deadline(Instant start, long tick, Instant limit) {
        Instant now = wall();
        long elapsed = System.nanoTime() - tick;
        if (elapsed < 0 || !now.isBefore(limit) || !start.plusNanos(elapsed).isBefore(limit)) {
            throw new IllegalStateException();
        }
    }

    private Reply trusted() throws Exception {
        Instant start = wall();
        long tick = System.nanoTime();
        byte[] nonce = new byte[32];
        rng.nextBytes(nonce);
        String challenge = HEX.formatHex(nonce);
        Reply reply = witness.read(deployment, challenge);
        var pin = reply.head().pin();
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(witnessKey);
        verifier.update(reply.frame());
        if (!challenge.equals(reply.challenge()) || !deployment.equals(pin.deploymentId())
                || !root.equals(pin.rootPublicKeyHex()) || !verifier.verify(HEX.parseHex(reply.signature()))
                || reply.issuedAt().isBefore(start) || reply.issuedAt().isAfter(wall())) {
            throw new IllegalStateException();
        }
        deadline(start, tick, reply.expiresAt());
        // Retain every authentic head, even if the candidate is stale or now revoked.
        if (!ledger.retain(reply.head())) {
            poisoned = true;
            throw new IllegalStateException();
        }
        if (!reply.head().journals().equals(measurement.read())) throw new IllegalStateException();
        deadline(start, tick, reply.expiresAt());
        return reply;
    }

    private Head verified(Envelope e, UUID permit, Binding expected, List<Proof> proofs) throws Exception {
        Instant start = wall();
        long tick = System.nanoTime();
        Snapshot snapshot = snapshots.read();
        Reply reply = trusted();
        if (snapshot.keys().stream().anyMatch(k -> witnessHex.equals(k.publicKeyHex()))
                || new MessageExecutionPermitVerifier(Clock.fixed(wall(), ZoneOffset.UTC))
                .verify(e, permit, expected, snapshot, reply.head().pin(), proofs) != Result.VERIFIED_ENVELOPE_ONLY) {
            throw new IllegalStateException();
        }
        deadline(start, tick, reply.expiresAt());
        deadline(start, tick, e.expiresAt());
        deadline(start, tick, start.plusSeconds(5));
        return reply.head();
    }

    private static Burn burn(Envelope e, List<Proof> proofs) throws Exception {
        var b = e.binding();
        var refs = new ArrayList<>(List.of(e.permitId(), b.operationId(), b.requestId(), b.messageId()));
        proofs.stream().sorted(java.util.Comparator.comparing(Proof::purpose)).forEach(p -> refs.add(p.nonce()));
        return new Burn(refs, permitCommitment(e, proofs));
    }

    public synchronized boolean current(Envelope e, UUID permit, Binding expected, List<Proof> proofs) {
        try {
            verified(e, permit, expected, List.copyOf(proofs));
            return true;
        } catch (Exception failure) { return deny(failure); }
    }

    /** One attempt only. Failure after reserve, including lost acknowledgement, leaves refs burned. */
    public synchronized boolean reserve(Envelope e, UUID permit, Binding expected, List<Proof> proofs) {
        try {
            var copy = List.copyOf(proofs);
            var prior = verified(e, permit, expected, copy);
            var attempt = burn(e, copy);
            return ledger.reserve(prior, attempt) && ledger.reserved(attempt)
                    && prior.equals(verified(e, permit, expected, copy));
        } catch (Exception failure) { return deny(failure); }
    }

    public boolean confirm(Envelope e, List<Proof> proofs) { return reconcile(e, proofs); }

    /** Historical observation only, even after expiry/rotation. No execution, issuance or retry. */
    public synchronized boolean reconcile(Envelope e, List<Proof> proofs) {
        try {
            if (!deployment.equals(e.binding().deploymentId())) return false;
            var attempt = burn(e, List.copyOf(proofs));
            if (!ledger.reserved(attempt)) return false;
            var b = e.binding();
            var expected = new Receipt(b.operationId(), e.permitId(), b.tenantId(), b.ownerId(), b.chatId(),
                    b.messageId(), b.scope(), b.requestId(), attempt.commitment(), "LOCAL_CONTENT_MASKED");
            Instant start = wall();
            long tick = System.nanoTime();
            var before = trusted();
            if (!expected.equals(receipts.read(b.operationId()))) return false;
            var after = trusted();
            if (!before.head().equals(after.head()) || !ledger.markConfirmed(after.head(), attempt)) return false;
            deadline(start, tick, before.expiresAt());
            deadline(start, tick, start.plusSeconds(5));
            return true;
        } catch (Exception failure) { return deny(failure); }
    }

    private static boolean deny(Exception failure) {
        if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        return false;
    }
}
