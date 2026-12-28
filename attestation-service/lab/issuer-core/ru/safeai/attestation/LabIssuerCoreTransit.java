package ru.safeai.attestation;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Test-only one-use adapter for an ephemeral issuer-core key. No runtime binding. */
public final class LabIssuerCoreTransit {
    private static final String PATH = "/v1/transit/sign/lab-issuer-core";
    private static final int LIMIT = 8192;
    private final PublicKey pin;
    private final Transport transport;
    private final boolean challengeBound;
    private final AtomicBoolean used = new AtomicBoolean();

    @FunctionalInterface
    public interface Transport { byte[] sign(byte[] bytes) throws Exception; }

    public LabIssuerCoreTransit(PublicKey pin, Transport transport) {
        this(pin, transport, false);
    }

    /** Separate LAB profile, never fall back to the historical frame. */
    public static LabIssuerCoreTransit challengeBound(PublicKey pin, Transport transport) {
        return new LabIssuerCoreTransit(pin, transport, true);
    }

    private LabIssuerCoreTransit(PublicKey pin, Transport transport, boolean challengeBound) {
        this.pin = Objects.requireNonNull(pin);
        this.transport = Objects.requireNonNull(transport);
        this.challengeBound = challengeBound;
    }

    public static PublicKey pinnedKey(String raw) throws Exception { return LabEd25519.pinnedKey(raw); }

    public String sign(byte[] bytes) {
        if (!used.compareAndSet(false, true)) throw new IllegalStateException("Attempt already burned");
        try {
            byte[] canonical = Objects.requireNonNull(bytes).clone();
            if (canonical.length > LIMIT) throw new IOException("Statement limit");
            if (!(challengeBound
                ? ru.safeai.gateway.erasure.LabCanonicalSigningFrame.validChallengeBound(canonical)
                : ru.safeai.gateway.erasure.LabCanonicalSigningFrame.valid(canonical)))
                throw new IOException("Invalid canonical signing frame");
            byte[] response = transport.sign(canonical.clone());
            if (response == null || response.length > LIMIT) throw new IOException("Response limit");
            var object = StrictJson.object(response);
            if (!(object.get("data") instanceof Map<?, ?> data)
                || !(data.get("signature") instanceof String signature)
                || !LabEd25519.verify(pin, canonical, signature)) throw new IOException("Invalid KMS signature");
            return HexFormat.of().formatHex(Base64.getDecoder().decode(signature.substring("vault:v1:".length())));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Issuer core test signature denied");
        }
    }

    /** Never forward KMS response metadata or unchecked strings over the worker pipe. */
    public static byte[] signatureOnly(byte[] response) throws Exception {
        var object = StrictJson.object(response);
        if (!(object.get("data") instanceof Map<?, ?> data)
            || !(data.get("signature") instanceof String value)
            || !value.matches("vault:v1:[A-Za-z0-9+/]{86}=="))
            throw new IOException("Malformed Transit response");
        var raw = Base64.getDecoder().decode(value.substring("vault:v1:".length()));
        if (raw.length != 64 || !value.equals("vault:v1:" + Base64.getEncoder().encodeToString(raw)))
            throw new IOException("Noncanonical Transit signature");
        return ("{\"data\":{\"signature\":\"" + value + "\"}}").getBytes(StandardCharsets.US_ASCII);
    }

    public static Transport loopback(int port, String token) {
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

}
