package ru.safeai.attestation;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/** One disposable lab exchange. No JDBC, application classes, or production key selection. */
final class LabIsolatedTransit {
    private static final String KEY = "lab-full-revalidation";
    private static final int LIMIT = 131072;
    private static final URI ENDPOINT = URI.create("http://lab-transit:8200/v1/transit/sign/" + KEY);

    private LabIsolatedTransit() { }

    private static void need(boolean valid) throws IOException {
        if (!valid) throw new IOException("Isolated lab exchange denied");
    }

    private static void field(DataInputStream in) throws IOException {
        int length = in.readInt();
        need(length > 0 && length <= in.available());
        in.skipNBytes(length);
    }

    static Instant validate(byte[] bytes, String pin, Instant now) throws IOException {
        need(bytes.length <= 96000);
        var in = new DataInputStream(new ByteArrayInputStream(bytes));
        need("SAFEAI_LAB_FULL_LIVE_SIGNING_V1".equals(in.readUTF()));
        need(KEY.equals(in.readUTF()) && pin.equals(in.readUTF()));
        String nonce = in.readUTF();
        need(UUID.fromString(nonce).toString().equals(nonce));
        Instant deadline = Instant.parse(in.readUTF());
        need(now.isBefore(deadline) && !deadline.isAfter(now.plusSeconds(15)));
        need(in.readInt() == 11);
        boolean found = false;
        String prior = "";
        for (int i = 0; i < 11; i++) {
            String ref = in.readUTF();
            need(UUID.fromString(ref).toString().equals(ref) && prior.compareTo(ref) < 0);
            found |= nonce.equals(ref);
            prior = ref;
        }
        need(found);
        field(in);
        need(in.readInt() == 3);
        for (int i = 0; i < 3; i++) {
            field(in);
            in.skipNBytes(64);
        }
        need(in.read() == -1);
        return deadline;
    }

    static String sign(URI uri, String token, byte[] request) throws Exception {
        if (token == null || !token.matches("[A-Za-z0-9._-]{8,1024}")) {
            throw new IllegalArgumentException("Invalid scoped KMS endpoint");
        }
        if (java.net.CookieHandler.getDefault() != null || java.net.Authenticator.getDefault() != null) {
            throw new IllegalStateException("Ambient HTTP credentials forbidden");
        }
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
            if (status != 200) throw new IOException("Transit denied");
            try (var stream = c.getInputStream()) {
                var response = StrictJson.object(stream.readNBytes(LIMIT + 1));
                if (response.get("data") instanceof Map<?, ?> data && data.get("signature") instanceof String signature) {
                    return signature;
                }
                throw new IllegalStateException("Missing Transit signature");
            }
        } finally { c.disconnect(); }
    }

    public static void main(String[] args) {
        try {
            need(args.length == 0 && "false".equals(System.getProperty("sun.net.http.retryPost")));
            need(System.getenv().keySet().stream().noneMatch(k -> k.startsWith("SAFEAI_")
                || k.startsWith("BAO_") || k.startsWith("VAULT_") || k.startsWith("PG")
                || k.equals("JAVA_TOOL_OPTIONS") || k.equals("_JAVA_OPTIONS") || k.equals("JDK_JAVA_OPTIONS")));
            need(ModuleLayer.boot().findModule("java.sql").isEmpty());
            need(ClassLoader.getSystemResource("ru/safeai/attestation/LabFullLiveSigningIT.class") == null);
            System.out.print("READY\n");
            System.out.flush();
            byte[] frame = System.in.readNBytes(98001);
            need(frame.length <= 98000);
            var in = new DataInputStream(new ByteArrayInputStream(frame));
            String pin = in.readUTF();
            var publicKey = LabEd25519.pinnedKey(pin);
            String token = in.readUTF();
            byte[] request = in.readAllBytes();
            Instant deadline = validate(request, pin, Instant.now());
            String signature = sign(ENDPOINT, token, request);
            need(LabEd25519.verify(publicKey, request, signature) && Instant.now().isBefore(deadline));
            System.out.write(signature.getBytes(StandardCharsets.US_ASCII));
            System.out.flush();
        } catch (Exception denied) {
            System.err.println("Isolated lab exchange denied");
            System.exit(1);
        }
    }
}
