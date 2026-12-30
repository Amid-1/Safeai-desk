package ru.safeai.gateway.erasure;

import com.sun.net.httpserver.HttpServer;
import ru.safeai.attestation.LabIssuerCoreTransit;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Profile;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;

import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** A disposable supervisor supplies the credential before handing off the pipes. No journal or real case. */
public final class LabCanonicalProcessTest {
    private LabCanonicalProcessTest() { }

    private static void require(boolean valid) {
        if (!valid) throw new AssertionError("Canonical process contract");
    }

    private static byte[] frame(Instant now, Profile profile) {
        var b = new Binding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, "a".repeat(64), "b".repeat(64),
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var envelope = new Envelope(UUID.randomUUID(), b, now.minusSeconds(5), now.plusSeconds(60));
        return ChatExecutionPermitVerifier.signingBytes(envelope, Purpose.PERMIT, "lab-issuer-core",
            UUID.randomUUID(), now, envelope.expiresAt(), profile);
    }

    private static Path workerClasses;

    private static void stageWorker(Path directory) throws IOException {
        for (String name : List.of(
                "attestation/LabIssuerCoreTransit", "attestation/LabIssuerCoreTransit$Transport",
                "attestation/StrictJson", "attestation/LabEd25519", "gateway/erasure/LabCanonicalProcessTransit",
                "gateway/erasure/LabCanonicalSigningFrame",
                "gateway/erasure/ChatExecutionPermitVerifier", "gateway/erasure/ChatExecutionPermitVerifier$Binding",
                "gateway/erasure/ChatExecutionPermitVerifier$Proof", "gateway/erasure/ChatExecutionPermitVerifier$Profile",
                "gateway/erasure/ChatExecutionPermitVerifier$Purpose", "gateway/erasure/ChatExecutionPermitVerifier$Envelope")) {
            String resource = "ru/safeai/" + name + ".class";
            Path path = directory.resolve(resource);
            Files.createDirectories(path.getParent());
            try (var source = LabCanonicalProcessTest.class.getResourceAsStream("/" + resource)) {
                if (source == null) throw new IOException("Missing worker class");
                Files.copy(source, path);
            }
        }
        workerClasses = directory;
    }

    private static Process start(int port, String token) throws IOException {
        require(port > 0 && port <= 65535 && token.matches("[A-Za-z0-9._-]{8,1024}"));
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "--limit-modules", "java.base", "-XX:+DisableAttachMechanism", "-cp", workerClasses.toString(),
            LabCanonicalProcessTransit.class.getName());
        builder.directory(workerClasses.toFile());
        builder.environment().clear();
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process child = builder.start();
        try {
            var stream = new DataOutputStream(child.getOutputStream());
            stream.writeShort(port);
            stream.writeShort(token.length());
            stream.writeBytes(token);
            stream.flush();
            return child;
        } catch (IOException failed) {
            child.destroyForcibly();
            throw failed;
        }
    }

    private static void exchange(Process child, PublicKey pin, byte[] frame) throws Exception {
        try (var transport = new LabCanonicalProcessTransit(child)) {
            transport.bind(Instant.now().plusSeconds(7));
            var adapter = LabIssuerCoreTransit.challengeBound(pin, transport);
            require(adapter.sign(frame).length() == 128);
            try {
                transport.sign(frame);
                throw new AssertionError("Replayed pipe");
            } catch (IOException expected) {
                require(!child.isAlive());
            }
        }
    }

    private static void denied(byte[] frame, Instant now) throws IOException {
        try {
            LabCanonicalProcessTransit.deadline(frame, now);
            throw new AssertionError("Invalid frame accepted");
        } catch (IOException expected) {
            // Expected codec/time denial.
        }
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("safeai-v2-worker-");
        try {
            stageWorker(directory);
            run(args);
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void run(String[] args) throws Exception {
        if (args.length == 2) {
            var pin = LabIssuerCoreTransit.pinnedKey(args[1]);
            String token = new String(System.in.readNBytes(1025), StandardCharsets.US_ASCII);
            var bytes = frame(Instant.now(), Profile.CHALLENGE_BOUND);
            exchange(start(Integer.parseInt(args[0]), token), pin, bytes);
            System.out.println("CANONICAL TRANSIT LIVE PASS: V2; separate JVM; OpenBao; synthetic frame; no released PERMIT");
            return;
        }
        require(args.length == 0);
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Instant now = Instant.now();
        byte[] bytes = frame(now, Profile.CHALLENGE_BOUND);
        denied(frame(now, Profile.HISTORICAL), now);
        denied(bytes, now.minusNanos(1));
        denied(bytes, now.plusSeconds(60));
        denied(java.util.Arrays.copyOf(bytes, bytes.length + 1), now);
        denied(new byte[8193], now);
        String token = UUID.randomUUID().toString();
        var calls = new AtomicInteger();
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        signer.update(bytes);
        String signature = Base64.getEncoder().encodeToString(signer.sign());
        byte[] reply = ("{\"data\":{\"signature\":\"vault:v1:" + signature + "\"}}").getBytes(StandardCharsets.US_ASCII);
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
        http.createContext("/v1/transit/sign/lab-issuer-core", request -> {
            try (request) {
                calls.incrementAndGet();
                require("POST".equals(request.getRequestMethod()));
                require(token.equals(request.getRequestHeaders().getFirst("X-Vault-Token")));
                String body = new String(request.getRequestBody().readNBytes(16384), StandardCharsets.US_ASCII);
                require(body.equals("{\"input\":\"" + Base64.getEncoder().encodeToString(bytes) + "\",\"key_version\":\"1\"}"));
                request.sendResponseHeaders(200, reply.length);
                request.getResponseBody().write(reply);
            }
        });
        http.start();
        try {
            int port = http.getAddress().getPort();
            exchange(start(port, token), key.getPublic(), bytes);
            var child = start(port, token);
            try (var transport = new LabCanonicalProcessTransit(child)) {
                transport.bind(now);
                try {
                    transport.sign(bytes);
                    throw new AssertionError("Expired journal window");
                } catch (IOException expected) {
                    require(calls.get() == 1);
                }
            }
        } finally {
            http.stop(0);
        }
        System.out.println("CANONICAL PROCESS PASS: V2; separate JVM; simulated Transit; no released PERMIT");
    }
}
