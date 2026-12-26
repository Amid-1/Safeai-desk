package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only KMS boundary. No production proof, PERMIT or signature is returned. */
final class LabPermitOpenBaoBoundaryTest {
    private static final String DOMAIN = "SAFEAI_LAB_PERMIT_TRANSIT_BOUNDARY_PROBE_V1";
    private static final String PATH = "/v1/transit/sign/lab-permit-boundary";
    private static final HexFormat HEX = HexFormat.of();
    private static final int LIMIT = 8192;
    private LabPermitOpenBaoBoundaryTest() { }

    @FunctionalInterface
    private interface Transit { byte[] sign(byte[] statement) throws Exception; }

    private static final class Attempt {
        private final AtomicBoolean used = new AtomicBoolean();
        private final PublicKey pin;
        private final Transit transit;
        private final Clock clock;
        Attempt(PublicKey pin, Transit transit, Clock clock) {
            this.pin = pin;
            this.transit = transit;
            this.clock = clock;
        }

        // The entire attempt is burned even on malformed input or uncertain transport failure.
        boolean verifyProbe(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle,
                            IndependentTrustReader trust) {
            if (!used.compareAndSet(false, true)) return false;
            try {
                Instant start = clock.instant();
                if (!LabCryptographicEvidenceV3.verify(prepared, bundle, trust, clock)) return false;
                var before = trust.read().orElseThrow();
                var permitKey = before.signed().snapshot().keys().stream()
                    .filter(k -> k.purpose() == Purpose.PERMIT).findFirst().orElseThrow();
                var state = prepared.intent().state();
                Instant now = clock.instant();
                Instant deadline = prepared.expiresAt();
                for (var proof : bundle.proofs()) {
                    if (proof.statement().expiresAt().isBefore(deadline)) deadline = proof.statement().expiresAt();
                }
                if (before.expiresAt().isBefore(deadline)) deadline = before.expiresAt();
                if (now.isBefore(start) || !now.isBefore(deadline)
                    || !before.matches(state.deploymentId(), state.trustRevision(), state.trustDigest(), now)
                    || permitKey.revoked() || !permitKey.publicKeyHex().equals(HEX.formatHex(pin.getEncoded()))
                    || now.isBefore(permitKey.validFrom()) || deadline.isAfter(permitKey.validUntil())) return false;
                byte[] bytes = challenge(prepared, bundle, permitKey.keyId(), now, deadline);
                Instant sending = clock.instant();
                if (sending.isBefore(now) || !sending.isBefore(deadline)) return false;
                byte[] raw = transit.sign(bytes);
                if (raw == null || raw.length > LIMIT) return false;
                var response = StrictJson.object(raw);
                Instant received = clock.instant();
                if (received.isBefore(sending) || !received.isBefore(deadline)
                    || !(response.get("data") instanceof Map<?, ?> data)
                    || !(data.get("signature") instanceof String signature)
                    || !LabEd25519.verify(pin, bytes, signature)) return false;
                if (!LabCryptographicEvidenceV3.verify(prepared, bundle, trust, clock)) return false;
                var after = trust.read().orElseThrow();
                Instant end = clock.instant();
                return !end.isBefore(received) && end.isBefore(deadline)
                    && after.matches(state.deploymentId(), state.trustRevision(), state.trustDigest(), end)
                    && before.signed().equals(after.signed()) && before.pin().equals(after.pin());
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private static byte[] challenge(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle,
                                    String keyId, Instant issued, Instant deadline) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            var intent = prepared.intent();
            out.writeUTF(DOMAIN);
            out.writeUTF(keyId);
            out.writeUTF(UUID.randomUUID().toString());
            out.writeUTF(intent.operation().toString());
            out.writeUTF(intent.permitId().toString());
            out.writeUTF(intent.state().deploymentId().toString());
            out.writeLong(intent.state().trustRevision());
            out.writeUTF(intent.state().trustDigest());
            out.writeUTF(digest(prepared.bytes()));
            for (var proof : bundle.proofs()) {
                out.writeUTF(digest(proof.statement().bytes()));
                out.writeUTF(proof.signatureHex());
            }
            out.writeLong(issued.getEpochSecond());
            out.writeInt(issued.getNano());
            out.writeLong(deadline.getEpochSecond());
            out.writeInt(deadline.getNano());
        }
        byte[] bytes = buffer.toByteArray();
        if (bytes.length > LIMIT) throw new IOException("Probe size limit");
        return bytes;
    }

    private static String digest(byte[] bytes) throws Exception {
        return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    // Only the disposable lab driver supplies the port/token. No URL, generic signer endpoint or redirects.
    private static Transit loopback(int port, String token) {
        if (port < 1 || port > 65535 || token == null || !token.matches("[A-Za-z0-9._-]{8,1024}")) {
            throw new IllegalArgumentException("Invalid disposable lab configuration");
        }
        URI endpoint = URI.create("http://127.0.0.1:" + port + PATH);
        return bytes -> {
            if (java.net.CookieHandler.getDefault() != null || java.net.Authenticator.getDefault() != null
                || bytes.length > LIMIT) throw new IOException("Ambient HTTP configuration denied");
            var connection = (HttpURLConnection) endpoint.toURL().openConnection(Proxy.NO_PROXY);
            try {
                connection.setConnectTimeout(3000);
                connection.setReadTimeout(4000);
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setRequestMethod("POST");
                connection.setRequestProperty("X-Vault-Token", token);
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("Content-Type", "application/json");
                byte[] body = ("{\"input\":\"" + Base64.getEncoder().encodeToString(bytes)
                    + "\",\"key_version\":\"1\"}").getBytes(StandardCharsets.US_ASCII);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                try (var stream = connection.getOutputStream()) { stream.write(body); }
                if (connection.getResponseCode() != 200) throw new IOException("Transit denied");
                try (var stream = connection.getInputStream()) {
                    byte[] response = stream.readNBytes(LIMIT + 1);
                    if (response.length > LIMIT) throw new IOException("Transit response too large");
                    return response;
                }
            } finally { connection.disconnect(); }
        };
    }

    private static byte[] response(KeyPair pair, byte[] bytes, String prefix) throws Exception {
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update(bytes);
        return ("{\"data\":{\"signature\":\"" + prefix + Base64.getEncoder().encodeToString(signer.sign())
            + "\"}}").getBytes(StandardCharsets.US_ASCII);
    }

    private static void require(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        System.out.println("PASS PERMIT BOUNDARY " + label);
    }

    private static void offline() throws Exception {
        var f = new LabCryptographicEvidenceV3Test.Fixture();
        var prepared = f.prepared();
        var bundle = f.collect(prepared, f.trust).orElseThrow();
        var key = f.keys.get(Purpose.PERMIT);
        var foreign = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var calls = new AtomicInteger();
        Transit good = bytes -> {
            calls.incrementAndGet();
            require(new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes)).readUTF().equals(DOMAIN), "lab domain only");
            return response(key, bytes, "vault:v1:");
        };
        var once = new Attempt(key.getPublic(), good, f.clock);
        require(once.verifyProbe(prepared, bundle, f.trust), "valid diagnostic probe");
        require(!once.verifyProbe(prepared, bundle, f.trust) && calls.get() == 1, "same attempt cannot sign twice");
        require(!new Attempt(foreign.getPublic(), good, f.clock).verifyProbe(prepared, bundle, f.trust)
            && calls.get() == 1, "foreign public pin rejected before transport");
        require(!new Attempt(key.getPublic(), good, f.clock).verifyProbe(null, bundle, f.trust)
            && calls.get() == 1, "missing prepared rejected");
        require(!new Attempt(key.getPublic(), good, f.clock).verifyProbe(prepared,
            new LabCryptographicEvidenceV3.Bundle(bundle.proofs().subList(0, 2)), f.trust) && calls.get() == 1,
            "incomplete bundle rejected before transport");
        var tampered = new ArrayList<>(bundle.proofs());
        var first = tampered.getFirst();
        byte[] bad = HEX.parseHex(first.signatureHex());
        bad[0] ^= 1;
        tampered.set(0, new LabCryptographicEvidenceV3.Proof(first.statement(), HEX.formatHex(bad)));
        require(!new Attempt(key.getPublic(), good, f.clock).verifyProbe(prepared,
            new LabCryptographicEvidenceV3.Bundle(tampered), f.trust) && calls.get() == 1, "tampered evidence denied");
        require(!new Attempt(key.getPublic(), bytes -> response(foreign, bytes, "vault:v1:"), f.clock)
            .verifyProbe(prepared, bundle, f.trust), "wrong transit key denied");
        require(!new Attempt(key.getPublic(), bytes -> response(key, bytes, "vault:v2:"), f.clock)
            .verifyProbe(prepared, bundle, f.trust), "wrong transit version denied");
        require(!new Attempt(key.getPublic(), bytes -> response(key, Arrays.copyOf(bytes, bytes.length + 1), "vault:v1:"), f.clock)
            .verifyProbe(prepared, bundle, f.trust), "signature on different bytes denied");
        require(!new Attempt(key.getPublic(), bytes -> "{\"data\":{},\"data\":{}}".getBytes(StandardCharsets.US_ASCII), f.clock)
            .verifyProbe(prepared, bundle, f.trust), "duplicate JSON fields denied");
        require(!new Attempt(key.getPublic(), bytes -> new byte[0], f.clock)
            .verifyProbe(prepared, bundle, f.trust), "empty response denied");
        var errors = new AtomicInteger();
        var failed = new Attempt(key.getPublic(), bytes -> { errors.incrementAndGet(); throw new IOException("simulated uncertainty"); }, f.clock);
        require(!failed.verifyProbe(prepared, bundle, f.trust), "transport failure denies");
        require(!failed.verifyProbe(prepared, bundle, f.trust) && errors.get() == 1, "uncertain attempt is burned");
        Instant original = f.clock.now;
        require(!new Attempt(key.getPublic(), bytes -> { f.clock.now = prepared.expiresAt(); return response(key, bytes, "vault:v1:"); }, f.clock)
            .verifyProbe(prepared, bundle, f.trust), "expiry during signing denies");
        f.clock.now = original;
        require(!new Attempt(key.getPublic(), bytes -> { f.clock.now = original.minusNanos(1); return response(key, bytes, "vault:v1:"); }, f.clock)
            .verifyProbe(prepared, bundle, f.trust), "clock rollback denies");
        f.clock.now = original;
        var reads = new AtomicInteger();
        var drifting = f.reader(() -> f.signed, () -> {
            if (reads.incrementAndGet() > 6) throw new IOException("witness disappeared");
            return (f.pin.deploymentId()+"\n"+f.pin.revision()+"\n"+f.pin.snapshotSha256()+"\n").getBytes(StandardCharsets.US_ASCII);
        });
        var postCalls = new AtomicInteger();
        require(!new Attempt(key.getPublic(), bytes -> { postCalls.incrementAndGet(); return response(key, bytes, "vault:v1:"); }, f.clock)
            .verifyProbe(prepared, bundle, drifting) && postCalls.get() == 1, "post-sign trust loss denies");
        require(!new Attempt(key.getPublic(), good, f.clock).verifyProbe(prepared, bundle, null) && calls.get() == 1,
            "missing trust denies before transport");
        f.clock.now = prepared.expiresAt();
        require(!new Attempt(key.getPublic(), good, f.clock).verifyProbe(prepared, bundle, f.trust) && calls.get() == 1,
            "already expired candidate never signs");
        System.out.println("PERMIT BOUNDARY OFFLINE PASS: 19 checks; no PERMIT");
    }

    private static void live(int port, String rawPin) throws Exception {
        String token = new String(System.in.readNBytes(1025), StandardCharsets.US_ASCII);
        PublicKey key = LabEd25519.pinnedKey(rawPin);
        var fixture = new LabCryptographicEvidenceV3Test.Fixture(LabPersistentIntentTest.START.plusSeconds(840), key);
        require(!fixture.keys.containsKey(Purpose.PERMIT), "no local permit private key");
        var prepared = fixture.prepared();
        var bundle = fixture.collect(prepared, fixture.trust).orElseThrow();
        // Historical deterministic source fixture; real elapsed time from this point on is bounded by the original deadline.
        fixture.clock.tickStart = System.nanoTime();
        var attempt = new Attempt(key, loopback(port, token), fixture.clock);
        require(attempt.verifyProbe(prepared, bundle, fixture.trust), "real pinned OpenBao Ed25519 signature");
        require(!attempt.verifyProbe(prepared, bundle, fixture.trust), "same live attempt cannot sign twice");
        System.out.println("PERMIT BOUNDARY LIVE JAVA PASS: dedicated lab key; strict bundle; no PERMIT");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("offline")) offline();
        else if (args.length == 3 && args[0].equals("live")) live(Integer.parseInt(args[1]), args[2]);
        else throw new IllegalArgumentException("Only the disposable lab probe is available");
    }
}
