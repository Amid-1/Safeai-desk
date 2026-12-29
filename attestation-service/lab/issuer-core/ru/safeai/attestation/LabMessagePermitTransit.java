package ru.safeai.attestation;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/** Isolated, one-use synthetic message key adapter. Not a raw signing endpoint. */
final class LabMessagePermitTransit implements LabMessagePermitIssuer.Signer {
    static final String KEY = "lab-message-permit";
    private static final int LIMIT = 8192;
    private final URI endpoint;
    private final String token;
    private final PublicKey pin;
    private final AtomicBoolean used = new AtomicBoolean();

    LabMessagePermitTransit(int port, String token, PublicKey pin) {
        if (port < 1 || port > 65535 || token == null || !token.matches("[A-Za-z0-9._-]{8,1024}")) {
            throw new IllegalArgumentException("Invalid disposable configuration");
        }
        endpoint = URI.create("http://127.0.0.1:" + port + "/v1/transit/sign/" + KEY);
        this.token = token;
        this.pin = Objects.requireNonNull(pin);
    }

    @Override
    public String sign(Envelope envelope, PermitPlan plan, List<Proof> evidence) throws Exception {
        if (!used.compareAndSet(false, true) || !KEY.equals(plan.keyId())
                || java.net.CookieHandler.getDefault() != null || java.net.Authenticator.getDefault() != null) {
            throw new IOException("Lab Transit denied");
        }
        byte[] frame = permitFrame(envelope, plan, evidence);
        if (frame.length > LIMIT) throw new IOException("Lab frame limit");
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
            byte[] body = ("{\"input\":\"" + Base64.getEncoder().encodeToString(frame)
                    + "\",\"key_version\":\"1\"}").getBytes(StandardCharsets.US_ASCII);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
            try (var stream = connection.getOutputStream()) { stream.write(body); }
            if (connection.getResponseCode() != 200) throw new IOException("Lab Transit denied");
            try (var stream = connection.getInputStream()) {
                byte[] response = stream.readNBytes(LIMIT + 1);
                if (response.length > LIMIT) throw new IOException("Lab response limit");
                var object = StrictJson.object(response);
                if (!(object.get("data") instanceof Map<?, ?> data)
                        || !(data.get("signature") instanceof String value)
                        || !value.matches("vault:v1:[A-Za-z0-9+/]{86}==")
                        || !LabEd25519.verify(pin, frame, value)) throw new IOException("Lab signature denied");
                byte[] raw = Base64.getDecoder().decode(value.substring("vault:v1:".length()));
                if (raw.length != 64 || !value.equals("vault:v1:" + Base64.getEncoder().encodeToString(raw))) {
                    throw new IOException("Noncanonical lab signature");
                }
                return HexFormat.of().formatHex(raw);
            }
        } finally { connection.disconnect(); }
    }
}
