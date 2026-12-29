package ru.safeai.attestation;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ru.safeai.gateway.erasure.MessageIdentityAuthority;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Event;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Policy;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Receipt;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/** Synthetic loopback HTTP responses with real ephemeral signing keys. No live credentials. */
public final class LiveMessageTransitTest {
    private static final HexFormat HEX = HexFormat.of();

    static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final KeyPair mfa;
        private final KeyPair permit;
        private final String first = UUID.randomUUID().toString();
        private final String second = UUID.randomUUID().toString();
        private final AtomicInteger mfaCalls = new AtomicInteger();
        private final AtomicInteger permitCalls = new AtomicInteger();
        private volatile boolean wrongKey;
        private volatile boolean wrongVersion;

        Fixture() throws Exception {
            var keys = KeyPairGenerator.getInstance("Ed25519");
            mfa = keys.generateKeyPair();
            permit = keys.generateKeyPair();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 2);
            server.createContext("/v1/transit/sign/lab-message-mfa",
                    x -> respond(x, first, wrongKey ? permit : mfa, mfaCalls));
            server.createContext("/v1/transit/sign/lab-message-permit",
                    x -> respond(x, second, permit, permitCalls));
            server.start();
        }

        private void respond(HttpExchange exchange, String token, KeyPair key, AtomicInteger calls)
                throws IOException {
            try (exchange) {
                try {
                    check(calls.incrementAndGet() == 1 && "POST".equals(exchange.getRequestMethod()));
                    check(exchange.getHttpContext().getPath().equals(exchange.getRequestURI().toString()));
                    check(List.of(token).equals(exchange.getRequestHeaders().get("X-Vault-Token")));
                    var request = StrictJson.object(exchange.getRequestBody().readNBytes(16384));
                    check(request.keySet().equals(Set.of("input", "key_version")));
                    check("1".equals(request.get("key_version")));
                    var sig = Signature.getInstance("Ed25519");
                    sig.initSign(key.getPrivate());
                    sig.update(Base64.getDecoder().decode((String) request.get("input")));
                    String value = (wrongVersion ? "vault:v2:" : "vault:v1:")
                            + Base64.getEncoder().encodeToString(sig.sign());
                    byte[] response = ("{\"data\":{\"signature\":\"" + value + "\"}}").getBytes(StandardCharsets.US_ASCII);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } catch (Exception | AssertionError error) {
                    exchange.sendResponseHeaders(403, -1);
                }
            }
        }

        String mfaSpki() { return HEX.formatHex(mfa.getPublic().getEncoded()); }
        String permitSpki() { return HEX.formatHex(permit.getPublic().getEncoded()); }

        LiveMessageTransit client() throws Exception {
            return new LiveMessageTransit(server.getAddress().getPort(), mfaSpki(), first, permitSpki(), second);
        }

        void assertBothSigned() { check(mfaCalls.get() == 1 && permitCalls.get() == 1); }
        @Override public void close() { server.stop(0); }
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Unexpected Transit result");
    }

    @FunctionalInterface private interface Probe { void run() throws Exception; }
    private static void denied(Probe probe) throws Exception {
        try {
            probe.run();
            throw new AssertionError("Unexpected acceptance");
        } catch (IOException expected) {
            // Expected fail-closed boundary.
        }
    }

    private static UUID id() { return UUID.randomUUID(); }

    private static Event event(String n, String t, Instant now) {
        return new Event(id(), id(), id(), n.repeat(32), t.repeat(32), now.truncatedTo(ChronoUnit.SECONDS));
    }

    public static void main(String[] args) throws Exception {
        var b = new Binding(id(), id(), id(), id(), id(), id(), id(), id(), Scope.MESSAGE_CONTENT, id(), id(),
                new Versions(1,2,3,4,5,6,7,8,9,10), "11".repeat(32), "22".repeat(32), "33".repeat(32));
        UUID permit = id();
        String context = MessageIdentityAuthority.context(b, permit);
        for (String mode : List.of("ok", "wrongKey", "wrongVersion", "differentPermit", "noMfa")) {
            try (var f = new Fixture()) {
                f.wrongKey = "wrongKey".equals(mode);
                f.wrongVersion = "wrongVersion".equals(mode);
                denied(() -> new LiveMessageTransit(18200, f.mfaSpki(), f.first, f.mfaSpki(), f.second));
                denied(() -> new LiveMessageTransit(18200, f.mfaSpki(), f.first, f.permitSpki(), f.first));
                var client = f.client();
                Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS), expires = now.plusSeconds(14);
                var policy = new Policy(b.deploymentId(), StepUpOidc.ISSUER, StepUpOidc.CLIENT, 1, "11".repeat(32),
                        "22".repeat(32), f.mfaSpki(), now.minusSeconds(5), now.plusSeconds(60));
                var pair = new Receipt(context, b.tenantId(), b.ownerId(), b.approverId(), StepUpOidc.ISSUER,
                        1, event("11", "22", now), event("33", "44", now), now);
                var env = new Envelope("differentPermit".equals(mode) ? id() : permit, b, 1,
                        "11".repeat(32), now, expires);
                var plan = new PermitPlan(LabMessagePermitTransit.KEY, id(), now, expires);
                var proofs = List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION).stream()
                        .map(p -> new Proof(p, p.name(), id(), now, expires, "00".repeat(64))).toList();
                Probe auth = () -> client.attest(policy, pair, now, expires);
                Probe sign = () -> client.permitSigner().sign(env, plan, proofs);
                if (f.wrongKey || f.wrongVersion) {
                    denied(auth);
                } else if (!"noMfa".equals(mode)) {
                    auth.run();
                }
                if ("ok".equals(mode)) sign.run();
                denied(sign);
                denied(auth);
                if ("ok".equals(mode)) f.assertBothSigned();
                else check(f.permitCalls.get() == 0 && f.mfaCalls.get() == ("noMfa".equals(mode) ? 0 : 1));
            }
        }
        System.out.println("MESSAGE TRANSIT OFFLINE PASS");
    }
}
