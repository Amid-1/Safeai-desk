package ru.safeai.attestation;

import com.sun.net.httpserver.HttpServer;
import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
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

    private static final class TransitDenied extends IOException {
        private static final long serialVersionUID = 1L;
        private final int status;

        TransitDenied(int status) {
            super("Scoped Transit request denied");
            this.status = status;
        }
    }

    private static String sign(int port, String token, byte[] request) throws Exception {
        if (port < 1 || port > 65535 || token == null || !token.matches("[A-Za-z0-9._-]{8,1024}")) {
            throw new IllegalArgumentException("Invalid scoped KMS endpoint");
        }
        if (java.net.CookieHandler.getDefault() != null || java.net.Authenticator.getDefault() != null) {
            throw new IllegalStateException("Ambient HTTP credentials forbidden");
        }
        var uri = URI.create("http://127.0.0.1:" + port + "/v1/transit/sign/" + KEY);
        var c = (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
        try {
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setRequestMethod("POST");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("X-Vault-Token", token);
            // The disposable ACL allowed_parameters pins the JSON string "1",
            // not the JSON number 1. Match the accepted issuer-core wire format.
            byte[] body = ("{\"input\":\"" + Base64.getEncoder().encodeToString(request)
                + "\",\"key_version\":\"1\"}").getBytes(StandardCharsets.US_ASCII);
            if (body.length > LIMIT) throw new IOException("Diagnostic request too large");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try (var stream = c.getOutputStream()) { stream.write(body); }
            int status = c.getResponseCode();
            if (status != 200) throw new TransitDenied(status);
            try (var stream = c.getInputStream()) {
                var response = StrictJson.object(stream.readNBytes(LIMIT + 1));
                if (response.get("data") instanceof Map<?, ?> data && data.get("signature") instanceof String signature) {
                    return signature;
                }
                throw new IllegalStateException("Missing Transit signature");
            }
        } finally { c.disconnect(); }
    }

    /** Local wire regression, no Docker, database, external KMS or real credentials. */
    public static void main(String[] args) throws Exception {
        require(args.length == 0, "Offline wire regression takes no arguments");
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
            int port = server.getAddress().getPort();
            require(LabEd25519.verify(keys.getPublic(), diagnostic, sign(port, token, diagnostic)),
                "Offline exact wire signature rejected");
            try {
                sign(port, token, diagnostic);
                throw new AssertionError("Offline HTTP denial accepted");
            } catch (TransitDenied denied) {
                require(denied.status == 403, "Incorrect offline denial status");
            }
            require(requests.get() == 2 && exact.get() == 2, "Incorrect wire bytes or retry");
            System.out.println("FULL LIVE TRANSIT WIRE PASS: exact string key_version; HTTP denial; no PERMIT");
        } finally { server.stop(0); }
    }

    static void run(String mode, String url, LabSourceEvidenceV3.Prepared prepared,
                    LabCryptographicEvidenceV3.Bundle bundle, LabTrustedSemanticEvidence semantic,
                    Clock clock, Rotation rotation) throws Exception {
        var reserver = source(url, "safeai_permit_reserver", "SAFEAI_FULL_RESERVER");
        var writer = source(url, "safeai_permit_outcome_writer", "SAFEAI_FULL_WRITER");
        var verifier = source(url, "safeai_permit_outcome_verifier", "SAFEAI_FULL_VERIFIER");
        require(Stream.of(System.getenv("SAFEAI_FULL_RESERVER"), System.getenv("SAFEAI_FULL_WRITER"),
            System.getenv("SAFEAI_FULL_VERIFIER")).distinct().count()==3, "Distinct journal credentials required");
        String token = new String(System.in.readNBytes(1025), StandardCharsets.US_ASCII).strip();
        int port = Integer.parseInt(System.getenv("SAFEAI_FULL_KMS_PORT"));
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
        require(gate.advance(LabSigningRevalidation.Checkpoint.RESERVATION) && deadline.equals(gate.deadline()),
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
            require(!gate.advance(LabSigningRevalidation.Checkpoint.PRE_SIGN), "Rotated trust accepted before KMS");
            outcome = "UNKNOWN";
        } else {
            require(gate.advance(LabSigningRevalidation.Checkpoint.PRE_SIGN) && deadline.equals(gate.deadline()),
                "Pre-sign revalidation failed");
            try {
                String signature = sign(port, token, bytes);
                if (!LabEd25519.verify(publicKey, bytes, signature)) {
                    throw new IllegalStateException("Invalid real KMS signature");
                }
                observedSignatureDigest = hash(Base64.getDecoder().decode(signature.substring("vault:v1:".length())));
            } catch (Exception failure) {
                require(attempt.finish(writer, "UNKNOWN", null), "Could not record unknown result");
                // Only the HTTP status is safe to disclose. Never print response
                // bodies, request bytes, tokens or exception details from the KMS.
                String detail = failure instanceof TransitDenied denied
                    ? ": HTTP " + denied.status : "";
                throw new IllegalStateException("Disposable KMS exchange failed" + detail);
            }
            if ("full-post-sign-denied".equals(mode)) {
                rotation.rotate();
                require(!gate.advance(LabSigningRevalidation.Checkpoint.POST_SIGN), "Rotated trust accepted after KMS");
                outcome = "DENIED";
            } else {
                require(gate.advance(LabSigningRevalidation.Checkpoint.POST_SIGN) && deadline.equals(gate.deadline()),
                    "Post-sign revalidation failed");
                require(gate.advance(LabSigningRevalidation.Checkpoint.OUTCOME_CONFIRMATION) && deadline.equals(gate.deadline()),
                    "Outcome revalidation failed");
                outcome = "VERIFIED";
                signatureDigest = observedSignatureDigest;
            }
        }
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
