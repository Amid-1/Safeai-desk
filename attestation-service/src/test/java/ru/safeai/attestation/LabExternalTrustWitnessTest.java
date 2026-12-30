package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.attestation.LabExternalTrustWitness.Challenge;
import ru.safeai.attestation.LabExternalTrustWitness.Head;
import ru.safeai.attestation.LabExternalTrustWitness.Reply;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** Real Ed25519 signatures; simulated external source, no durable witness or PERMIT. */
final class LabExternalTrustWitnessTest {
    private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
    private static final UUID ID = UUID.fromString("467d6d1e-0b3f-4d0e-9af0-611058a6a746");
    private static final String A = "a".repeat(64), B = "b".repeat(64), C = "c".repeat(64), D = "d".repeat(64);
    private static final Head OLD = head(ID, 1, 1, A, B, C);
    private static final Head LATEST = head(ID, 2, 2, D, A, B);
    private static final HexFormat HEX = HexFormat.of();
    private static int checks;

    private LabExternalTrustWitnessTest() { }

    private static Head head(UUID id, long seq, long rev, String trust, String backend, String attestation) {
        return new Head(new ExternalPin(id, rev, trust), seq, backend, attestation);
    }

    private static void check(String label, boolean condition) {
        if (!condition) throw new AssertionError(label);
        checks++;
        System.out.println("PASS EXTERNAL WITNESS " + label);
    }

    @FunctionalInterface
    private interface Checked { void run() throws Exception; }

    private static void rejected(String label, Checked action) throws Exception {
        try {
            action.run();
            check(label, false);
        } catch (IllegalArgumentException | NullPointerException expected) {
            check(label, true);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    private static final class Fixture {
        private final KeyPair witness = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        private final KeyPair root = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        private final MutableClock clock = new MutableClock();
        private final AtomicLong tick = new AtomicLong();
        private final String key = hex(witness);
        private final String rootKey = hex(root);
        private final String digest = HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(witness.getPublic().getEncoded()));
        private final HashSet<String> nonces = new HashSet<>();
        private Head current = LATEST;
        private byte[] last;
        private int reads;
        private LabExternalTrustWitness.Source source = this::answer;

        private Fixture() throws Exception { }

        private LabExternalTrustWitness reader() throws Exception {
            return reader(null);
        }

        private LabExternalTrustWitness reader(LabExternalTrustWitness.DurableFloor floor) throws Exception {
            return new LabExternalTrustWitness(ID, key, digest, rootKey, challenge -> {
                reads++;
                if (!nonces.add(challenge.nonce())) throw new AssertionError("Reused challenge");
                return source.read(challenge);
            }, clock, tick::get, floor);
        }

        private byte[] answer(Challenge challenge) throws Exception {
            last = signed(reply(challenge, current, NOW, NOW.plusSeconds(5)), witness);
            return last;
        }
    }

    private static String hex(KeyPair key) { return HEX.formatHex(key.getPublic().getEncoded()); }

    private static Reply reply(Challenge challenge, Head head, Instant issue, Instant expiry) {
        return new Reply(head, challenge.nonce(), issue, expiry);
    }

    private static byte[] signed(Reply reply, KeyPair key) throws Exception {
        return signBody(LabExternalTrustWitness.canonical(reply), key);
    }

    private static byte[] signBody(byte[] body, KeyPair key) throws Exception {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(key.getPrivate());
        signature.update(body);
        byte[] raw = signature.sign();
        byte[] wire = Arrays.copyOf(body, body.length + raw.length);
        System.arraycopy(raw, 0, wire, body.length, raw.length);
        return wire;
    }

    private static void trustAndRestore() throws Exception {
        var f = new Fixture();
        var reader = f.reader();
        check("latest exact pair", reader.matches(LATEST, NOW.plusSeconds(10)));
        check("same current head fresh nonce", reader.matches(LATEST, NOW.plusSeconds(10)) && f.nonces.size() == 2);
        check("authentic old pair denied even on new reader", !f.reader().matches(OLD, NOW.plusSeconds(10)));
        check("old backend only denied", !reader.matches(head(ID, 2, 2, D, B, B), NOW.plusSeconds(10)));
        check("old attestation only denied", !reader.matches(head(ID, 2, 2, D, A, C), NOW.plusSeconds(10)));
        check("equal trust revision wrong digest denied", !reader.matches(head(ID, 2, 2, A, A, B), NOW.plusSeconds(10)));
        check("wrong sequence denied", !reader.matches(head(ID, 3, 2, D, A, B), NOW.plusSeconds(10)));
        int previous = f.reads;
        check("foreign measured deployment rejected before read",
            !reader.matches(head(UUID.randomUUID(), 2, 2, D, A, B), NOW.plusSeconds(10)) && f.reads == previous);

        var newer = head(ID, 3, 2, D, B, C);
        f.current = newer;
        check("head may advance with same trust", reader.matches(newer, NOW.plusSeconds(10)));
        f.current = OLD;
        check("freshly signed lower head denied", !reader.matches(OLD, NOW.plusSeconds(10)));
        f.current = newer;
        previous = f.reads;
        check("observed rollback poisons instance", !reader.matches(newer, NOW.plusSeconds(10)) && f.reads == previous);

        var missed = f.reader();
        f.current = LATEST;
        check("valid observed head retained on mismatch", !missed.matches(OLD, NOW.plusSeconds(10)));
        f.current = OLD;
        check("rollback after prior mismatch denied", !missed.matches(OLD, NOW.plusSeconds(10)));

        for (Head invalid : new Head[]{
            head(ID, 2, 2, D, C, B), // equal witness sequence, different database digest
            head(ID, 3, 1, A, A, B), // higher sequence, lower trust revision
            head(ID, 3, 2, A, A, B)  // higher sequence, equivocal digest at same trust revision
        }) {
            f.current = LATEST;
            var fresh = f.reader();
            check("baseline before incompatible head", fresh.matches(LATEST, NOW.plusSeconds(10)));
            f.current = invalid;
            check("authentic incompatible head denied " + invalid, !fresh.matches(invalid, NOW.plusSeconds(10)));
        }
    }

    private static void badResponses() throws Exception {
        var f = new Fixture();
        var reader = f.reader();
        check("first authentic response", reader.matches(LATEST, NOW.plusSeconds(10)));
        byte[] replay = f.last;
        f.source = challenge -> replay;
        check("old response replay denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> signed(reply(challenge, LATEST, NOW, NOW.plusSeconds(5)), f.root);
        check("trust root cannot impersonate witness", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> signed(reply(challenge, head(UUID.randomUUID(), 2, 2, D, A, B), NOW, NOW.plusSeconds(5)), f.witness);
        check("foreign signed deployment denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> {
            byte[] value = f.answer(challenge);
            value[80] ^= 1;
            return value;
        };
        check("tampered body denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> {
            byte[] value = f.answer(challenge);
            value[value.length - 1] ^= 1;
            return value;
        };
        check("tampered signature denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> Arrays.copyOf(f.answer(challenge), f.last.length - 1);
        check("truncated denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> Arrays.copyOf(f.answer(challenge), f.last.length + 1);
        check("trailing bytes denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> new byte[4096];
        check("oversized denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> null;
        check("missing response denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> { throw new IOException("unavailable"); };
        check("unavailable denies without cache", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> { throw new InterruptedException("interrupted"); };
        try {
            check("interrupt denies and preserved", !reader.matches(LATEST, NOW.plusSeconds(10)) && Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        f.source = challenge -> {
            byte[] body = LabExternalTrustWitness.canonical(reply(challenge, LATEST, NOW, NOW.plusSeconds(5)));
            body[0] ^= 1;
            return signBody(body, f.witness);
        };
        check("authentic wrong domain denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = challenge -> {
            byte[] body = LabExternalTrustWitness.canonical(reply(challenge, LATEST, NOW, NOW.plusSeconds(5)));
            ByteBuffer.wrap(body).putInt(body.length - 4, 1_000_000_000);
            return signBody(body, f.witness);
        };
        check("authentic noncanonical time denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.source = f::answer;
        check("recovery requires fresh matching response", reader.matches(LATEST, NOW.plusSeconds(10)));
    }

    private static void timeAndConfiguration() throws Exception {
        var f = new Fixture();
        var reader = f.reader();
        check("expired candidate before read", !reader.matches(LATEST, NOW) && f.reads == 0);
        check("missing measured head", !reader.matches(null, NOW.plusSeconds(5)) && f.reads == 0);
        check("missing original ceiling", !reader.matches(LATEST, null) && f.reads == 0);
        Thread.currentThread().interrupt();
        try {
            check("pre-existing interrupt before read", !reader.matches(LATEST, NOW.plusSeconds(5)) && f.reads == 0);
        } finally {
            Thread.interrupted();
        }
        f.source = ch -> signed(reply(ch, LATEST, NOW.minusNanos(1), NOW.plusSeconds(4)), f.witness);
        check("response issued before challenge denied", !reader.matches(LATEST, NOW.plusSeconds(5)));
        f.source = ch -> signed(reply(ch, LATEST, NOW.plusNanos(1), NOW.plusSeconds(5)), f.witness);
        check("future witness time denied", !reader.matches(LATEST, NOW.plusSeconds(5)));
        f.source = ch -> {
            byte[] wire = f.answer(ch);
            f.clock.now = NOW.plusSeconds(5);
            return wire;
        };
        check("reply expiry equality denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.clock.now = NOW;
        f.source = ch -> {
            byte[] wire = f.answer(ch);
            f.clock.now = NOW.plusSeconds(2);
            return wire;
        };
        check("original deadline equality denied", !reader.matches(LATEST, NOW.plusSeconds(2)));
        f.clock.now = NOW;
        f.source = ch -> {
            byte[] wire = f.answer(ch);
            f.clock.now = NOW.minusNanos(1);
            return wire;
        };
        check("wall-clock rollback denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.clock.now = NOW;
        f.source = ch -> { byte[] wire = f.answer(ch); f.tick.set(-1); return wire; };
        check("monotonic rollback denied", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.tick.set(0);
        f.source = ch -> { byte[] wire = f.answer(ch); f.tick.set(5_000_000_000L); return wire; };
        check("frozen clock cannot extend witness expiry", !reader.matches(LATEST, NOW.plusSeconds(10)));
        f.tick.set(0);
        f.source = ch -> { byte[] wire = f.answer(ch); f.tick.set(2_000_000_000L); return wire; };
        check("monotonic original ceiling", !reader.matches(LATEST, NOW.plusSeconds(2)));
        f.tick.set(0);
        f.source = ch -> {
            byte[] wire = signed(reply(ch, LATEST, NOW, NOW.plusSeconds(15)), f.witness);
            f.clock.now = NOW.plusSeconds(15);
            return wire;
        };
        check("maximum local observation elapsed", !reader.matches(LATEST, NOW.plusSeconds(30)));
        f.clock.now = NOW;
        f.source = ch -> { byte[] wire = f.answer(ch); Thread.currentThread().interrupt(); return wire; };
        try {
            check("completion interrupt denies", !reader.matches(LATEST, NOW.plusSeconds(5)));
        } finally {
            Thread.interrupted();
        }
        rejected("same key as trust root", () -> new LabExternalTrustWitness(ID, f.key, f.digest, f.key, f::answer, f.clock, f.tick::get));
        rejected("wrong witness fingerprint", () -> new LabExternalTrustWitness(ID, f.key, A, f.rootKey, f::answer, f.clock, f.tick::get));
        rejected("wrong key encoding", () -> new LabExternalTrustWitness(ID, A + "a".repeat(24), f.digest, f.rootKey, f::answer, f.clock, f.tick::get));
        rejected("nil deployment", () -> new LabExternalTrustWitness(new UUID(0, 0), f.key, f.digest, f.rootKey, f::answer, f.clock, f.tick::get));
        rejected("malformed hex", () -> new Head(LATEST.trust(), 2, A.toUpperCase(java.util.Locale.ROOT), B));
        rejected("missing digest", () -> new Head(LATEST.trust(), 2, null, B));
        rejected("zero sequence", () -> new Head(LATEST.trust(), 0, A, B));
        rejected("expired signed window", () -> new Reply(LATEST, A, NOW, NOW));
        rejected("oversized signed window", () -> new Reply(LATEST, A, NOW, NOW.plusSeconds(16)));
        rejected("bad nonce", () -> new Challenge(ID, "bad"));
        rejected("nil challenge deployment", () -> new Challenge(new UUID(0, 0), A));
    }

    private static void rotationAndReplay() throws Exception {
        var f = new Fixture();
        var material = LabTrustFixture.create(NOW, NOW.plusSeconds(60));
        UUID deployment = material.pin().deploymentId();
        var rotated = new IndependentTrustReader(deployment, material.root(), material.fingerprint(),
            material::rotatedSnapshot, material::rotatedPin, f.clock).read().orElseThrow();
        var original = new IndependentTrustReader(deployment, material.root(), material.fingerprint(),
            material::snapshot, material::pinBytes, f.clock).read().orElseThrow();
        var old = new Head(original.pin(), 1, A, B);
        var latest = new Head(rotated.pin(), 2, A, B);
        f.current = latest;
        var verifier = new LabExternalTrustWitness(deployment, f.key, f.digest, material.root(),
            f::answer, f.clock, f.tick::get);
        check("root-signed old snapshot and matching old pin denied", !verifier.matches(old, NOW.plusSeconds(5)));
        check("current root-signed snapshot accepted", verifier.matches(latest, NOW.plusSeconds(5)));
        f.current = old;
        check("signed trust rollback with matching old pin denied", !verifier.matches(old, NOW.plusSeconds(5)));

        var g = new Fixture();
        var reader = g.reader();
        g.tick.set(100);
        check("initial time samples", reader.matches(LATEST, NOW.plusSeconds(10)));
        g.clock.now = NOW.minusSeconds(1);
        check("wall regression between reads denied before transport",
            !reader.matches(LATEST, NOW.plusSeconds(10)) && g.reads == 1);
        g.clock.now = NOW;
        g.tick.set(99);
        check("tick regression between reads denied before transport",
            !reader.matches(LATEST, NOW.plusSeconds(10)) && g.reads == 1);
        g.tick.set(101);
        g.source = challenge -> {
            if (reader.matches(LATEST, NOW.plusSeconds(10))) throw new AssertionError("Reentrant witness read");
            return g.answer(challenge);
        };
        check("no recursive challenge", reader.matches(LATEST, NOW.plusSeconds(5)) && g.reads == 2);

        // Independent fixed wire vector: exact lab domain, field order, widths and big-endian timestamps.
        String vector = HEX.formatHex("SAFEAI_EXTERNAL_TRUST_WITNESS_LAB_V1".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
            + "467d6d1e0b3f4d0e9af0611058a6a746" + C + "00000000000000020000000000000002"
            + D + A + B + "000000000000000100000002000000000000000300000004";
        var value = new Reply(LATEST, C, Instant.ofEpochSecond(1, 2), Instant.ofEpochSecond(3, 4));
        check("canonical wire vector", HEX.formatHex(LabExternalTrustWitness.canonical(value)).equals(vector));
    }

    private static void durableFloorChecks() throws Exception {
        var noFloor = new Fixture();
        check("durable admission requires provisioned floor", !noFloor.reader().matchesDurably(LATEST, NOW.plusSeconds(5))
            && noFloor.reads == 0);
        var retained = new Fixture();
        var last = new java.util.concurrent.atomic.AtomicReference<Head>();
        var reader = retained.reader(head -> { last.set(head); return true; });
        check("authentic mismatching head still retained", !reader.matchesDurably(OLD, NOW.plusSeconds(5))
            && last.get().equals(LATEST));
        check("exact retained head accepted", reader.matchesDurably(LATEST, NOW.plusSeconds(5)));
        var stale = new Fixture();
        var rejected = stale.reader(head -> false);
        check("floor rejects and poisons reader", !rejected.matchesDurably(LATEST, NOW.plusSeconds(5))
            && !rejected.matchesDurably(LATEST, NOW.plusSeconds(5)) && stale.reads == 1);
        var unavailable = new Fixture();
        check("floor exception denied", !unavailable.reader(head -> { throw new IOException("fixture"); })
            .matchesDurably(LATEST, NOW.plusSeconds(5)));
        var elapsed = new Fixture();
        check("floor wall deadline denied", !elapsed.reader(head -> {
            elapsed.clock.now = NOW.plusSeconds(5); return true;
        }).matchesDurably(LATEST, NOW.plusSeconds(5)));
        var monotonic = new Fixture();
        check("floor monotonic deadline denied", !monotonic.reader(head -> {
            monotonic.tick.set(5_000_000_000L); return true;
        }).matchesDurably(LATEST, NOW.plusSeconds(5)));
        var rollback = new Fixture();
        check("floor wall rollback denied", !rollback.reader(head -> {
            rollback.clock.now = NOW.minusNanos(1); return true;
        }).matchesDurably(LATEST, NOW.plusSeconds(5)));
        var rollbackTick = new Fixture();
        check("floor monotonic rollback denied", !rollbackTick.reader(head -> {
            rollbackTick.tick.set(-1); return true;
        }).matchesDurably(LATEST, NOW.plusSeconds(5)));
        var interrupted = new Fixture();
        try {
            check("floor interruption preserved", !interrupted.reader(head -> {
                throw new InterruptedException("fixture");
            }).matchesDurably(LATEST, NOW.plusSeconds(5)) && Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
    }

    static int runChecks() throws Exception {
        checks = 0;
        trustAndRestore();
        badResponses();
        timeAndConfiguration();
        rotationAndReplay();
        durableFloorChecks();
        System.out.println("EXTERNAL WITNESS JAVA PASS: " + checks + " checks; signed fresh head; simulated witness; no PERMIT");
        return checks;
    }

    public static void main(String[] args) throws Exception { runChecks(); }
}
