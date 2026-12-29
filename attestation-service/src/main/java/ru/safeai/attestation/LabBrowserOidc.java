package ru.safeai.attestation;

import com.sun.net.httpserver.HttpServer;
import java.awt.Desktop;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Browser authorization-code flow, confined to the existing disposable Keycloak client. */
final class LabBrowserOidc {
    private static final String OIDC = StepUpOidc.ISSUER + "/protocol/openid-connect";
    private static final String LOCAL = "http://127.0.0.1:18881/realms/safeai-erasure-lab/protocol/openid-connect";
    private static final String REDIRECT = "http://localhost:18882/callback";
    private static final SecureRandom RANDOM = new SecureRandom();

    static String random() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return StepUpOidc.urlEncode(b);
    }

    StepUpOidc.Verified authenticate(UUID subject, String nonce, Instant started, Clock clock) throws Exception {
        return authenticate(subject, nonce, started, clock, null);
    }

    StepUpOidc.Verified authenticate(UUID subject, String nonce, Instant started, Clock clock,
                                     java.util.function.Consumer<String> isolatedBrowser) throws Exception {
        String state = random();
        String verifier = random();
        String challenge = StepUpOidc.urlEncode(MessageDigest.getInstance("SHA-256")
            .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        var result = new CompletableFuture<String>();
        HttpServer callback = HttpServer.create(new InetSocketAddress("127.0.0.1", 18882), 4);
        callback.createContext("/callback", exchange -> {
            String response = "Authentication not accepted. Return to the terminal.";
            int status = 400;
            try {
                if ("GET".equals(exchange.getRequestMethod()) && "/callback".equals(exchange.getRequestURI().getPath())
                    && java.util.List.of("localhost:18882").equals(exchange.getRequestHeaders().get("Host"))) {
                    Map<String,String> q = query(exchange.getRequestURI().getRawQuery());
                    if (state.equals(q.get("state"))) {
                        if (!StepUpOidc.ISSUER.equals(q.get("iss")) || q.containsKey("error")
                            || q.get("code") == null || !q.get("code").matches("[A-Za-z0-9._~-]{1,2048}")) {
                            result.completeExceptionally(new IllegalStateException("Authorization denied"));
                        } else if (result.complete(q.get("code"))) {
                            response = "Callback received. Return to the terminal; verification is not yet complete.";
                            status = 200;
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // No raw URL or parameters in logs.
            } finally {
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
                try {
                    exchange.sendResponseHeaders(status, bytes.length);
                    try (var out = exchange.getResponseBody()) { out.write(bytes); }
                } finally {
                    exchange.close();
                }
            }
        });
        callback.start();
        try {
            String url = OIDC + "/auth?" + LabHttp.form(Map.of(
                "client_id", StepUpOidc.CLIENT, "redirect_uri", REDIRECT, "response_type", "code",
                "scope", "openid", "state", state, "nonce", nonce, "code_challenge", challenge,
                "code_challenge_method", "S256", "prompt", "login", "max_age", "0"))
                + "&" + LabHttp.form(Map.of("claims", "{\"id_token\":{\"acr\":{\"essential\":true,\"values\":[\"2\"]}}}"));
            System.out.println("Complete password + WebAuthn for the expected lab user. No token or URL is logged.");
            // On macOS /usr/bin/open avoids headless AWT problems. No shell expansion.
            if (isolatedBrowser != null) {
                // A fresh profile per participant. Keep the authorization parameters out of process arguments.
                String entry = "/" + random();
                var unused = new java.util.concurrent.atomic.AtomicBoolean(true);
                callback.createContext(entry, request -> {
                    try {
                        if ("GET".equals(request.getRequestMethod()) && entry.equals(request.getRequestURI().toString())
                            && java.util.List.of("localhost:18882").equals(request.getRequestHeaders().get("Host"))
                            && unused.compareAndSet(true, false)) {
                            request.getResponseHeaders().set("Cache-Control", "no-store");
                            request.getResponseHeaders().set("Referrer-Policy", "no-referrer");
                            request.getResponseHeaders().set("Location", url);
                            request.sendResponseHeaders(302, -1);
                        } else request.sendResponseHeaders(400, -1);
                    } finally {
                        request.close();
                    }
                });
                isolatedBrowser.accept("http://localhost:18882" + entry);
            } else if (System.getProperty("os.name").startsWith("Mac")) {
                var process = new ProcessBuilder("/usr/bin/open", url)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                try {
                    if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) {
                        throw new IllegalStateException("Browser unavailable");
                    }
                } finally {
                    if (process.isAlive()) process.destroyForcibly();
                }
            } else if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
            } else throw new IllegalStateException("Interactive browser required");
            long remaining = java.time.Duration.between(clock.instant(), started.plusSeconds(120)).toMillis();
            if (remaining <= 0 || remaining > 120000) throw new IllegalStateException("Challenge expired");
            String code = result.get(remaining, TimeUnit.MILLISECONDS);
            var tokenResponse = StrictJson.object(LabHttp.exchange(LOCAL + "/token", LabHttp.form(Map.of(
                "grant_type", "authorization_code", "client_id", StepUpOidc.CLIENT, "code", code,
                "redirect_uri", REDIRECT, "code_verifier", verifier)),
                "application/x-www-form-urlencoded", null));
            byte[] jwks = LabHttp.exchange(LOCAL + "/certs", null, null, null);
            return StepUpOidc.validate((String) tokenResponse.get("id_token"), jwks, subject, nonce, started, clock.instant());
        } finally { callback.stop(0); }
    }

    static Map<String,String> query(String raw) {
        if (raw == null || raw.length() > 8192) throw new IllegalArgumentException("Invalid callback");
        Map<String,String> q = new HashMap<>();
        for (String field : raw.split("&", -1)) {
            String[] p = field.split("=", 2);
            if (p.length != 2 || q.putIfAbsent(URLDecoder.decode(p[0], StandardCharsets.UTF_8),
                URLDecoder.decode(p[1], StandardCharsets.UTF_8)) != null) throw new IllegalArgumentException("Invalid callback");
        }
        return q;
    }
}
