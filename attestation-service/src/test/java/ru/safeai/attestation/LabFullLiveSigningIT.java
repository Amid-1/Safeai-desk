package ru.safeai.attestation;

import com.sun.net.httpserver.HttpServer;
import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** Test-only integration. Dedicated lab domain and key; never builds or returns a Backend PERMIT. */
final class LabFullLiveSigningIT {
    private static final String KEY = "lab-full-revalidation";
    private static final String DOMAIN = "SAFEAI_LAB_FULL_LIVE_SIGNING_V1";
    private static final int LIMIT = 131072;
    private LabFullLiveSigningIT() { }

    @FunctionalInterface interface Rotation { void rotate() throws Exception; }
    @FunctionalInterface private interface Bind { void bind(PreparedStatement p) throws SQLException; }

    private static void require(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static DataSource source(String url, String role, String variable) {
        require("safeai_attestation_lab".equals(LocalDataSource.database(url)), "Disposable journal required");
        String secret = System.getenv(variable);
        require(secret != null && secret.matches("[A-Za-z0-9_-]{43}"), "Disposable journal credential required");
        return new LocalDataSource(url, role, secret.toCharArray());
    }

    private static Connection fresh(DataSource source) throws SQLException {
        var c = source.getConnection();
        try {
            if (!c.getAutoCommit() || c.isReadOnly()
                || c.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                throw new SQLException("Fresh journal connection required");
            }
            try (var p = c.createStatement()) {
                p.setQueryTimeout(5);
                p.execute("SET synchronous_commit=on");
            }
            return c;
        } catch (SQLException | RuntimeException failure) {
            c.close();
            throw failure;
        }
    }

    private static boolean result(PreparedStatement p) throws SQLException {
        try (var rows = p.executeQuery()) {
            if (!rows.next()) throw new SQLException("Missing journal result");
            boolean accepted = rows.getBoolean(1);
            if (rows.wasNull() || rows.next()) throw new SQLException("Invalid journal result");
            return accepted;
        }
    }

    private static boolean call(DataSource source, String sql, Bind bind) throws SQLException {
        try (var c = fresh(source); var p = c.prepareStatement(sql)) {
            p.setQueryTimeout(5);
            bind.bind(p);
            return result(p);
        }
    }

    private record Attempt(UUID permit, UUID nonce, String reservation, String request,
                           List<UUID> refs, java.time.Instant deadline) {
        void bind(PreparedStatement p) throws SQLException {
            p.setObject(1, permit);
            p.setString(2, reservation);
            p.setObject(3, nonce);
            p.setString(4, request);
        }
        boolean reserve(DataSource source) throws SQLException {
            try (var c = fresh(source);
                 var p = c.prepareStatement("SELECT permit_issuance_lab.reserve(?,?,?,?)")) {
                p.setQueryTimeout(5);
                p.setObject(1, permit);
                p.setString(2, reservation);
                var array = c.createArrayOf("uuid", refs.toArray(UUID[]::new));
                try {
                    p.setArray(3, array);
                    p.setObject(4, OffsetDateTime.ofInstant(deadline, ZoneOffset.UTC));
                    return result(p);
                } finally { array.free(); }
            }
        }
        boolean finish(DataSource source, String outcome, String signatureDigest) throws SQLException {
            return call(source, "SELECT permit_issuance_lab.finish_signing(?,?,?,?,?,?)", p -> {
                bind(p);
                p.setString(5, outcome);
                p.setString(6, signatureDigest);
            });
        }
        boolean confirm(DataSource source, String signatureDigest) throws SQLException {
            return call(source, "SELECT permit_issuance_lab.confirm_verified_outcome(?,?,?,?,?)", p -> {
                bind(p);
                p.setString(5, signatureDigest);
            });
        }
    }

    private static byte[] canonical(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle,
                                    String pin, UUID nonce, List<UUID> refs, java.time.Instant deadline) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF(DOMAIN);
            out.writeUTF(KEY);
            out.writeUTF(pin);
            out.writeUTF(nonce.toString());
            out.writeUTF(deadline.toString());
            out.writeInt(refs.size());
            for (UUID ref : refs) out.writeUTF(ref.toString());
            byte[] candidate = prepared.bytes();
            out.writeInt(candidate.length);
            out.write(candidate);
            out.writeInt(bundle.proofs().size());
            for (var proof : bundle.proofs()) {
                byte[] statement = proof.statement().bytes();
                out.writeInt(statement.length);
                out.write(statement);
                out.write(HexFormat.of().parseHex(proof.signatureHex()));
            }
        }
        return buffer.toByteArray();
    }

    private static String isolatedSignature(byte[] bytes) throws IOException {
        var out = new DataOutputStream(System.out);
        out.writeInt(bytes.length);
        out.write(bytes);
        out.flush();
        byte[] response = System.in.readNBytes(97);
        if (response.length != 97) throw new IOException("Isolated signer denied");
        return new String(response, StandardCharsets.US_ASCII);
    }

    private static void validateIsolatedFrame() throws Exception {
        var now = java.time.Instant.parse("2026-01-01T00:00:00Z");
        var deadline = now.plusSeconds(10);
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF(DOMAIN);
            out.writeUTF(KEY);
            out.writeUTF("test-pin");
            out.writeUTF(new UUID(0, 1).toString());
            out.writeUTF(deadline.toString());
            out.writeInt(11);
            for (int i = 1; i <= 11; i++) out.writeUTF(new UUID(0, i).toString());
            out.writeInt(1);
            out.writeByte(1);
            out.writeInt(3);
            for (int i = 0; i < 3; i++) {
                out.writeInt(1);
                out.writeByte(i);
                out.write(new byte[64]);
            }
        }
        byte[] frame = buffer.toByteArray();
        require(deadline.equals(LabIsolatedTransit.validate(frame, "test-pin", now)), "Worker deadline changed");
        for (String mutation : List.of("domain", "key", "pin", "expired", "future", "short", "extra")) {
            byte[] copy = frame.clone();
            switch (mutation) {
                case "domain" -> copy[2] ^= 1;
                case "key" -> copy[4 + DOMAIN.length()] ^= 1;
                case "short" -> copy = java.util.Arrays.copyOf(copy, copy.length - 1);
                case "extra" -> copy = java.util.Arrays.copyOf(copy, copy.length + 1);
                default -> { }
            }
            try {
                LabIsolatedTransit.validate(copy, mutation.equals("pin") ? "wrong" : "test-pin",
                    mutation.equals("expired") ? deadline : mutation.equals("future") ? now.minusSeconds(6) : now);
                throw new AssertionError("Accepted isolated frame mutation " + mutation);
            } catch (IOException expected) {
                // All seven mutations must fail before any transport operation.
            }
        }
    }

    /** Local wire regression, no Docker, database, external KMS or real credentials. */
    public static void main(String[] args) throws Exception {
        require(args.length == 0, "Offline wire regression takes no arguments");
        validateIsolatedFrame();
        byte[] diagnostic = "SAFEAI_LAB_FULL_LIVE_WIRE_REGRESSION".getBytes(StandardCharsets.US_ASCII);
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(keys.getPrivate());
        signer.update(diagnostic);
        String signature = "vault:v1:" + Base64.getEncoder().encodeToString(signer.sign());
        String token = "offline-wire-token";
        var requests = new AtomicInteger();
        var exact = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/transit/sign/" + KEY, exchange -> {
            int attempt = requests.incrementAndGet();
            try (exchange) {
                try {
                    var body = StrictJson.object(exchange.getRequestBody().readNBytes(LIMIT + 1));
                    if (!"POST".equals(exchange.getRequestMethod())
                        || !("/v1/transit/sign/" + KEY).equals(exchange.getRequestURI().toString())
                        || !token.equals(exchange.getRequestHeaders().getFirst("X-Vault-Token"))
                        || !"application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type"))
                        || !Map.of("input", Base64.getEncoder().encodeToString(diagnostic),
                            "key_version", "1").equals(body)) {
                        exchange.sendResponseHeaders(403, -1);
                        return;
                    }
                    exact.incrementAndGet();
                    if (attempt != 1) {
                        // A denied response must not be retried or returned as a signature.
                        exchange.sendResponseHeaders(403, -1);
                        return;
                    }
                    byte[] response = ("{\"data\":{\"signature\":\"" + signature + "\"}}")
                        .getBytes(StandardCharsets.US_ASCII);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } catch (Exception failure) {
                    exchange.sendResponseHeaders(500, -1);
                }
            }
        });
        server.start();
        try {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/transit/sign/" + KEY);
            require(LabEd25519.verify(keys.getPublic(), diagnostic, LabIsolatedTransit.sign(uri, token, diagnostic)),
                "Offline exact wire signature rejected");
            try {
                LabIsolatedTransit.sign(uri, token, diagnostic);
                throw new AssertionError("Offline HTTP denial accepted");
            } catch (IOException denied) {
                require("Transit denied".equals(denied.getMessage()), "Incorrect offline denial status");
            }
            require(requests.get() == 2 && exact.get() == 2, "Incorrect wire bytes or retry");
            System.out.println("FULL LIVE TRANSIT WIRE PASS: exact string key_version; HTTP denial; no PERMIT");
        } finally { server.stop(0); }
    }

    static void run(String mode, String url, LabSourceEvidenceV3.Prepared prepared,
                    LabCryptographicEvidenceV3.Bundle bundle, LabTrustedSemanticEvidence semantic,
                    Clock clock, LabLiveWitnessIT witness, Rotation rotation) throws Exception {
        var reserver = source(url, "safeai_permit_reserver", "SAFEAI_FULL_RESERVER");
        var writer = source(url, "safeai_permit_outcome_writer", "SAFEAI_FULL_WRITER");
        var verifier = source(url, "safeai_permit_outcome_verifier", "SAFEAI_FULL_VERIFIER");
        require(Stream.of(System.getenv("SAFEAI_FULL_RESERVER"), System.getenv("SAFEAI_FULL_WRITER"),
            System.getenv("SAFEAI_FULL_VERIFIER")).distinct().count()==3, "Distinct journal credentials required");
        String pin = System.getenv("SAFEAI_FULL_KMS_PIN");
        var publicKey = LabEd25519.pinnedKey(pin);
        var semanticResult = semantic.verify(prepared, bundle).orElseThrow();
        var deadline = semanticResult.deadline().truncatedTo(ChronoUnit.MICROS);
        var gate = new LabSigningRevalidation(semantic, prepared, bundle, clock, System::nanoTime, deadline);
        var b = prepared.intent().state().binding();
        UUID nonce = UUID.randomUUID();
        var refs = new ArrayList<>(List.of(prepared.intent().permitId(), prepared.intent().operation(),
            prepared.handoff().ownerEvent(), prepared.handoff().approverEvent(), b.identityProofRef(),
            b.manifestRef(), b.decisionRef(), nonce));
        // Independent, per-statement references; the complete signed proofs are also in the KMS bytes.
        for (var proof : bundle.proofs()) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(proof.statement().bytes());
            var bytes = java.nio.ByteBuffer.wrap(digest);
            refs.add(new UUID(bytes.getLong(), bytes.getLong()));
        }
        require(refs.size()==11 && refs.stream().distinct().count()==11, "Distinct journal references required");
        refs.sort(java.util.Comparator.comparing(UUID::toString));
        byte[] bytes = canonical(prepared, bundle, pin, nonce, refs, deadline);
        String request = hash(bytes);
        String reservation = hash(("SAFEAI_LAB_FULL_LIVE_RESERVATION_V1:" + request).getBytes(StandardCharsets.US_ASCII));
        var attempt = new Attempt(prepared.intent().permitId(), nonce, reservation, request, List.copyOf(refs), deadline);
        require(witness.check(LabSigningRevalidation.Checkpoint.RESERVATION, deadline)
            && gate.advance(LabSigningRevalidation.Checkpoint.RESERVATION) && deadline.equals(gate.deadline()),
            "Reservation revalidation failed");
        require(attempt.reserve(reserver), "Reservation denied");
        // Fresh connection; repeat the exact reservation, expect durable uniqueness rejection.
        try {
            attempt.reserve(reserver);
            throw new AssertionError("Reservation replay accepted");
        } catch (SQLException denied) {
            require("23505".equals(denied.getSQLState()), "Unexpected replay rejection");
        }
        require(call(writer, "SELECT permit_issuance_lab.begin_signing(?,?,?,?)", attempt::bind), "Start denied");
        require(call(writer, "SELECT permit_issuance_lab.confirm_signing_start(?,?,?,?)", attempt::bind),
            "Committed start not visible");
        String outcome;
        String signatureDigest = null;
        String observedSignatureDigest = "0".repeat(64);
        if ("full-pre-sign-denied".equals(mode)) {
            rotation.rotate();
            require(!witness.check(LabSigningRevalidation.Checkpoint.PRE_SIGN, deadline), "Witness accepted rotated trust");
            require(!gate.advance(LabSigningRevalidation.Checkpoint.PRE_SIGN), "Rotated trust accepted before KMS");
            outcome = "UNKNOWN";
        } else {
            require(witness.check(LabSigningRevalidation.Checkpoint.PRE_SIGN, deadline)
                && gate.advance(LabSigningRevalidation.Checkpoint.PRE_SIGN) && deadline.equals(gate.deadline()),
                "Pre-sign revalidation failed");
            try {
                String signature = isolatedSignature(bytes);
                if (!LabEd25519.verify(publicKey, bytes, signature)) {
                    throw new IllegalStateException("Invalid real KMS signature");
                }
                observedSignatureDigest = hash(Base64.getDecoder().decode(signature.substring("vault:v1:".length())));
            } catch (Exception failure) {
                require(attempt.finish(writer, "UNKNOWN", null), "Could not record unknown result");
                throw new IllegalStateException("Isolated lab signing failed");
            }
            if ("full-post-sign-denied".equals(mode)) {
                rotation.rotate();
                require(!witness.check(LabSigningRevalidation.Checkpoint.POST_SIGN, deadline), "Witness accepted rotated trust");
                require(!gate.advance(LabSigningRevalidation.Checkpoint.POST_SIGN), "Rotated trust accepted after KMS");
                outcome = "DENIED";
            } else {
                require(witness.check(LabSigningRevalidation.Checkpoint.POST_SIGN, deadline)
                    && gate.advance(LabSigningRevalidation.Checkpoint.POST_SIGN) && deadline.equals(gate.deadline()),
                    "Post-sign revalidation failed");
                require(witness.check(LabSigningRevalidation.Checkpoint.OUTCOME_CONFIRMATION, deadline)
                    && gate.advance(LabSigningRevalidation.Checkpoint.OUTCOME_CONFIRMATION) && deadline.equals(gate.deadline()),
                    "Outcome revalidation failed");
                outcome = "VERIFIED";
                signatureDigest = observedSignatureDigest;
            }
        }
        witness.requireComplete(mode);
        require(attempt.finish("VERIFIED".equals(outcome) ? verifier : writer, outcome, signatureDigest),
            "Terminal journal write denied");
        if ("VERIFIED".equals(outcome)) {
            require(attempt.confirm(verifier, signatureDigest), "Fresh committed outcome not visible");
            require(!attempt.confirm(verifier, "0".repeat(64)), "Wrong signature digest confirmed");
        } else {
            require(!attempt.confirm(verifier, observedSignatureDigest), "Denied attempt confirmed");
        }
        require(!gate.advance(LabSigningRevalidation.Checkpoint.PRE_SIGN), "Terminal attempt reopened");
        String refDigest = hash(String.join("\n", refs.stream().map(UUID::toString).toList())
            .getBytes(StandardCharsets.US_ASCII));
        // Only the disposable observer receives identifiers and digests, never a signature or token.
        System.out.println("FULL LIVE RESULT: " + String.join("|", mode, prepared.receipt().digest(), reservation,
            nonce.toString(), request, signatureDigest==null ? "-" : signatureDigest, refDigest, outcome));
    }
}
