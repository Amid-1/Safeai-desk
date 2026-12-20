package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.KeyEntry;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.Snapshot;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Real JCA Ed25519 keys and signatures; signing is confined to this test fixture. */
final class IndependentTrustReaderTest {
    private static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z");
    private static final UUID DEPLOYMENT = UUID.fromString("81000000-0000-0000-0000-000000000001");
    private static final HexFormat HEX = HexFormat.of();
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private int checks;
    private final KeyPair root = keyPair();
    private final KeyPair foreignRoot = keyPair();
    private final List<KeyEntry> keys = new ArrayList<>();
    private final Snapshot initial;
    private final byte[] original;
    private final byte[] currentPin;

    private IndependentTrustReaderTest() throws Exception {
        for (Purpose p : Purpose.values()) {
            keys.add(new KeyEntry(p, p.name() + "-v1", publicHex(keyPair()),
                NOW.minusSeconds(120), NOW.plusSeconds(600), false));
        }
        initial = snapshot(1, keys);
        original = signed(initial, root);
        currentPin = pin(initial);
    }

    static int runChecks() throws Exception {
        var suite = new IndependentTrustReaderTest();
        suite.cryptoAndRotation();
        suite.malformedAndMutation();
        suite.freshnessAndAvailability();
        suite.files();
        System.out.println("INDEPENDENT TRUST JAVA PASS: " + suite.checks + " checks; real Ed25519; external lab pin; no permit");
        return suite.checks;
    }

    public static void main(String[] args) throws Exception { runChecks(); }

    private void check(String name, boolean value) {
        if (!value) throw new AssertionError(name);
        checks++;
        System.out.println("PASS trust " + name);
    }

    private IndependentTrustReader reader(IndependentTrustReader.Source snapshot,
            IndependentTrustReader.Source pin, Clock clock) throws Exception {
        return new IndependentTrustReader(DEPLOYMENT, publicHex(root), rootFingerprint(), snapshot, pin, clock);
    }

    private IndependentTrustReader reader(byte[] snapshot, byte[] pin) throws Exception {
        return reader(() -> snapshot, () -> pin, CLOCK);
    }

    private void deny(String name, byte[] snapshot, byte[] pin) throws Exception {
        check(name, reader(snapshot, pin).read().isEmpty());
    }

    private void cryptoAndRotation() throws Exception {
        var observed = reader(original, currentPin).read().orElseThrow();
        String digest = ChatExecutionTrustStore.snapshotDigest(initial);
        check("valid-real-signature", observed.signed().snapshot().equals(initial));
        check("exact-external-pin", observed.pin().equals(new ExternalPin(DEPLOYMENT, 1, digest)));
        check("observation-time", observed.observedAt().equals(NOW));
        check("bounded-observation", observed.expiresAt().equals(NOW.plusSeconds(15)));
        check("matching-state", observed.matches(DEPLOYMENT, 1, digest, NOW));
        check("wrong-deployment-binding", !observed.matches(UUID.randomUUID(), 1, digest, NOW));
        check("wrong-revision-binding", !observed.matches(DEPLOYMENT, 2, digest, NOW));
        check("wrong-digest-binding", !observed.matches(DEPLOYMENT, 1, "a".repeat(64), NOW));
        check("missing-time-binding", !observed.matches(DEPLOYMENT, 1, digest, null));
        check("future-observation-binding", !observed.matches(DEPLOYMENT, 1, digest, NOW.minusNanos(1)));
        check("expired-observation-binding", !observed.matches(DEPLOYMENT, 1, digest, NOW.plusSeconds(15)));
        try {
            new IndependentTrustReader(DEPLOYMENT, publicHex(root), "0".repeat(64), () -> original, () -> currentPin, CLOCK);
            check("wrong-root-fingerprint", false);
        } catch (IllegalArgumentException expected) { check("wrong-root-fingerprint", true); }
        deny("forged-root-even-with-correct-pin", signed(initial, foreignRoot), currentPin);
        var foreign = new Snapshot(UUID.randomUUID(), 1, initial.validFrom(), initial.validUntil(), keys);
        deny("foreign-deployment-signed-and-pinned", signed(foreign, root), pin(foreign));
        var rotated = snapshot(2, replace(keys.getFirst(), publicHex(keyPair()), "IDENTITY-v2", false,
            NOW.minusSeconds(60), NOW.plusSeconds(600)));
        byte[] newBytes = signed(rotated, root), newPin = pin(rotated);
        var fresh = reader(newBytes, newPin).read().orElseThrow();
        check("rotation-current-generation", fresh.signed().snapshot().equals(rotated));
        check("rotation-different-material", !fresh.signed().snapshot().keys().equals(initial.keys()));
        deny("rollback-old-snapshot-new-pin", original, newPin);
        deny("future-snapshot-old-pin", newBytes, currentPin);
        var equivocation = new Snapshot(DEPLOYMENT, 1, initial.validFrom(), NOW.plusSeconds(240), keys);
        deny("same-revision-different-digest", signed(equivocation, root), currentPin);
        var rootAsLeaf = snapshot(2, replace(keys.getFirst(), publicHex(root), "root-leaf", false,
            NOW.minusSeconds(60), NOW.plusSeconds(600)));
        deny("root-cannot-be-purpose-key", signed(rootAsLeaf, root), pin(rootAsLeaf));
        for (KeyEntry k : keys) {
            var revoked = snapshot(3, replace(k, k.publicKeyHex(), k.keyId(), true, k.validFrom(), k.validUntil()));
            // Valid root signature and exact pin are necessary but NOT sufficient for usability.
            deny("revoked-" + k.purpose(), signed(revoked, root), pin(revoked));
        }
    }

    private void malformedAndMutation() throws Exception {
        deny("null-snapshot", null, currentPin);
        deny("empty-snapshot", new byte[0], currentPin);
        deny("oversized-snapshot", new byte[8193], currentPin);
        deny("truncated-snapshot", Arrays.copyOf(original, original.length - 1), currentPin);
        deny("null-pin", original, null);
        deny("empty-pin", original, new byte[0]);
        deny("oversized-pin", original, new byte[257]);
        deny("missing-pin-final-lf", original, Arrays.copyOf(currentPin, currentPin.length - 1));
        deny("extra-pin-line", original, (new String(currentPin, StandardCharsets.US_ASCII) + "extra\n").getBytes(StandardCharsets.US_ASCII));
        deny("noncanonical-pin-revision", original, new String(currentPin, StandardCharsets.US_ASCII).replace("\n1\n", "\n01\n").getBytes(StandardCharsets.US_ASCII));
        deny("wrong-pin-digest", original, pin(new ExternalPin(DEPLOYMENT, 1, "0".repeat(64))));
        deny("wrong-pin-deployment", original, pin(new ExternalPin(UUID.randomUUID(), 1, ChatExecutionTrustStore.snapshotDigest(initial))));
        byte[] changed = original.clone();
        changed[changed.length - 1] ^= 1;
        deny("signature-bit-flip", changed, currentPin);
        changed = original.clone();
        changed[2] ^= 1;
        deny("domain-bit-flip", changed, currentPin);
        byte[] canonical = ChatExecutionTrustStore.canonicalBytes(initial);
        check("independent-encoding-agrees-with-v1", Arrays.equals(canonical, malformed("none")));
        byte[] trailing = Arrays.copyOf(canonical, canonical.length + 1);
        deny("trailing-canonical-byte-even-signed", signedBytes(trailing, root), currentPin);
        // Construct deliberately malformed signed encodings independently of the
        // validated Snapshot constructor. A matching digest does not bypass parsing.
        for (String mutation : List.of("wrong-count", "duplicate-purpose", "duplicate-id", "duplicate-material",
                "unknown-purpose", "reordered-keys", "noncanonical-boolean", "noncanonical-nanos", "negative-nanos", "wrong-spki", "wrong-key-id", "bad-revision", "excessive-ttl")) {
            byte[] raw = malformed(mutation);
            deny(mutation, signedBytes(raw, root), pin(new ExternalPin(DEPLOYMENT, 1, hash(raw))));
        }
        byte[] swapped = original.clone();
        // Valid bytes of a different domain are not acceptable even with the original signature.
        swapped[3] ^= 1;
        deny("domain-separation", swapped, currentPin);
    }

    private void freshnessAndAvailability() throws Exception {
        var expired = new Snapshot(DEPLOYMENT, 1, NOW.minusSeconds(60), NOW, keys);
        deny("snapshot-expired-at-boundary", signed(expired, root), pin(expired));
        var future = new Snapshot(DEPLOYMENT, 1, NOW.plusNanos(1), NOW.plusSeconds(60), keys);
        deny("snapshot-future-by-nanosecond", signed(future, root), pin(future));
        var shortSnapshot = new Snapshot(DEPLOYMENT, 1, NOW.minusSeconds(60), NOW.plusSeconds(2), keys);
        check("snapshot-shortens-observation", reader(signed(shortSnapshot, root), pin(shortSnapshot)).read().orElseThrow().expiresAt().equals(NOW.plusSeconds(2)));
        KeyEntry k = keys.getFirst();
        var shortKey = snapshot(1, replace(k, k.publicKeyHex(), k.keyId(), false, NOW.minusSeconds(60), NOW.plusSeconds(1)));
        check("key-shortens-observation", reader(signed(shortKey, root), pin(shortKey)).read().orElseThrow().expiresAt().equals(NOW.plusSeconds(1)));
        var expiredKey = snapshot(1, replace(k, k.publicKeyHex(), k.keyId(), false, NOW.minusSeconds(60), NOW));
        deny("expired-key", signed(expiredKey, root), pin(expiredKey));
        var futureKey = snapshot(1, replace(k, k.publicKeyHex(), k.keyId(), false, NOW.plusNanos(1), NOW.plusSeconds(60)));
        deny("future-key", signed(futureKey, root), pin(futureKey));
        var count = new AtomicInteger();
        var unstable = reader(() -> original, () -> count.getAndIncrement() == 0 ? currentPin : pin(new ExternalPin(DEPLOYMENT, 2, "b".repeat(64))), CLOCK);
        check("pin-drift-during-read", unstable.read().isEmpty() && count.get() == 2);
        check("pin-unavailable", reader(() -> original, () -> { throw new IOException("fixture"); }, CLOCK).read().isEmpty());
        check("snapshot-unavailable", reader(() -> { throw new IOException("fixture"); }, () -> currentPin, CLOCK).read().isEmpty());
        count.set(0);
        var noCache = reader(() -> count.getAndIncrement() == 0 ? original : null, () -> currentPin, CLOCK);
        check("first-read-valid", noCache.read().isPresent());
        check("second-read-no-stale-fallback", noCache.read().isEmpty());
        boolean denied;
        boolean interrupted;
        try {
            denied = reader(() -> { throw new InterruptedException("fixture"); }, () -> currentPin, CLOCK).read().isEmpty();
        } finally {
            interrupted = Thread.interrupted();
        }
        check("interruption-denied-and-preserved", denied && interrupted);
        var slow = new MutableClock();
        check("read-deadline", reader(() -> { slow.now = NOW.plusSeconds(15); return original; }, () -> currentPin, slow).read().isEmpty());
        var backwards = new MutableClock();
        check("clock-rollback", reader(() -> { backwards.now = NOW.minusNanos(1); return original; }, () -> currentPin, backwards).read().isEmpty());
        var crossed = new MutableClock();
        check("snapshot-expires-during-read", reader(() -> { crossed.now = NOW.plusSeconds(2); return signed(shortSnapshot, root); }, () -> pin(shortSnapshot), crossed).read().isEmpty());
        var startsTooEarly = new MutableClock();
        check("snapshot-not-valid-at-start", reader(() -> { startsTooEarly.now = NOW.plusSeconds(1); return signed(future, root); }, () -> pin(future), startsTooEarly).read().isEmpty());
        var keyStartsTooEarly = new MutableClock();
        check("key-not-valid-at-start", reader(() -> { keyStartsTooEarly.now = NOW.plusSeconds(1); return signed(futureKey, root); }, () -> pin(futureKey), keyStartsTooEarly).read().isEmpty());
        var keyCrossed = new MutableClock();
        check("key-expires-during-read", reader(() -> { keyCrossed.now = NOW.plusSeconds(1); return signed(shortKey, root); }, () -> pin(shortKey), keyCrossed).read().isEmpty());
    }

    private void files() throws Exception {
        Path directory = Files.createTempDirectory("safeai-trust-test-");
        try {
            Path publisher = Files.createDirectory(directory.resolve("publisher"));
            Path witness = Files.createDirectory(directory.resolve("witness"));
            Path snapshot = Files.write(publisher.resolve("snapshot.bin"), original);
            Path externalPin = Files.write(witness.resolve("pin.txt"), currentPin);
            var reader = IndependentTrustReader.files(DEPLOYMENT, publicHex(root), rootFingerprint(), snapshot, externalPin, CLOCK);
            check("real-separate-files", reader.read().isPresent());
            Files.write(snapshot, new byte[8193]);
            check("bounded-file-read", reader.read().isEmpty());
            Files.write(snapshot, original);
            Files.write(externalPin, new byte[257]);
            check("bounded-pin-file-read", reader.read().isEmpty());
            Files.write(externalPin, currentPin);
            Files.delete(snapshot);
            check("deleted-source-no-fallback", reader.read().isEmpty());
            Files.createSymbolicLink(snapshot, externalPin);
            check("symlink-denied", reader.read().isEmpty());
            Files.delete(snapshot);
            Files.createDirectory(snapshot);
            check("directory-denied", reader.read().isEmpty());
            try {
                IndependentTrustReader.files(DEPLOYMENT, publicHex(root), rootFingerprint(), externalPin, externalPin, CLOCK);
                check("same-source-refused", false);
            } catch (IllegalArgumentException expected) { check("same-source-refused", true); }
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    private List<KeyEntry> replace(KeyEntry old, String material, String id, boolean revoked, Instant from, Instant until) {
        var copy = new ArrayList<>(keys);
        copy.set(copy.indexOf(old), new KeyEntry(old.purpose(), id, material, from, until, revoked));
        return copy;
    }

    private static Snapshot snapshot(long revision, List<KeyEntry> entries) {
        return new Snapshot(DEPLOYMENT, revision, NOW.minusSeconds(60), NOW.plusSeconds(300), entries);
    }

    private byte[] malformed(String mutation) throws IOException {
        var entries = new ArrayList<>(initial.keys());
        if (mutation.equals("reordered-keys")) java.util.Collections.reverse(entries);
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SAFEAI_CHAT_EXECUTION_TRUST_SNAPSHOT_V1");
            out.writeLong(DEPLOYMENT.getMostSignificantBits()); out.writeLong(DEPLOYMENT.getLeastSignificantBits());
            out.writeLong(mutation.equals("bad-revision") ? 0 : 1);
            writeInstant(out, initial.validFrom());
            writeInstant(out, mutation.equals("excessive-ttl") ? NOW.plusSeconds(86401) : initial.validUntil());
            out.writeInt(mutation.equals("wrong-count") ? 5 : entries.size());
            for (int i = 0; i < entries.size(); i++) {
                KeyEntry e = entries.get(i), first = entries.getFirst();
                out.writeUTF(i == 1 && mutation.equals("duplicate-purpose") ? first.purpose().name()
                    : i == 1 && mutation.equals("unknown-purpose") ? "UNKNOWN" : e.purpose().name());
                out.writeUTF(i == 1 && mutation.equals("duplicate-id") ? first.keyId()
                    : i == 1 && mutation.equals("wrong-key-id") ? "invalid id" : e.keyId());
                out.writeUTF(i == 1 && mutation.equals("duplicate-material") ? first.publicKeyHex()
                    : i == 1 && mutation.equals("wrong-spki") ? "00".repeat(44) : e.publicKeyHex());
                out.writeLong(e.validFrom().getEpochSecond());
                out.writeInt(i == 1 && mutation.equals("noncanonical-nanos") ? 1_000_000_000
                    : i == 1 && mutation.equals("negative-nanos") ? -1 : e.validFrom().getNano());
                writeInstant(out, e.validUntil());
                out.writeByte(i == 1 && mutation.equals("noncanonical-boolean") ? 2 : 0);
            }
        }
        return buffer.toByteArray();
    }

    private static void writeInstant(DataOutputStream out, Instant instant) throws IOException {
        out.writeLong(instant.getEpochSecond()); out.writeInt(instant.getNano());
    }

    private static KeyPair keyPair() throws java.security.GeneralSecurityException { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
    private static String publicHex(KeyPair pair) { return HEX.formatHex(pair.getPublic().getEncoded()); }
    private String rootFingerprint() throws Exception { return hash(root.getPublic().getEncoded()); }
    private static String hash(byte[] bytes) throws Exception { return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static byte[] pin(Snapshot snapshot) { return pin(new ExternalPin(snapshot.deploymentId(), snapshot.revision(), ChatExecutionTrustStore.snapshotDigest(snapshot))); }
    private static byte[] pin(ExternalPin pin) { return (pin.deploymentId() + "\n" + pin.revision() + "\n" + pin.snapshotSha256() + "\n").getBytes(StandardCharsets.US_ASCII); }
    private static byte[] signed(Snapshot snapshot, KeyPair pair) throws Exception { return signedBytes(ChatExecutionTrustStore.canonicalBytes(snapshot), pair); }
    private static byte[] signedBytes(byte[] payload, KeyPair pair) throws Exception {
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate()); signer.update(payload);
        byte[] signature = signer.sign();
        byte[] result = Arrays.copyOf(payload, payload.length + signature.length);
        System.arraycopy(signature, 0, result, payload.length, signature.length);
        return result;
    }
}
