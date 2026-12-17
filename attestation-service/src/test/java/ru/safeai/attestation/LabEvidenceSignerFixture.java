package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Test-only one-shot role signer. Each JVM owns one ephemeral private key and
 * sees only canonical public lab commitment bytes, not database credentials.
 * It does NOT authenticate a user or independently attest source semantics.
 * No production transport, persistent key store, or PERMIT support.
 */
final class LabEvidenceSignerFixture {
    static final List<Purpose> ROLES = List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION);
    private LabEvidenceSignerFixture() { }

    static Path roleDirectory(Path directory, Purpose role) {
        if (!ROLES.contains(role)) throw new IllegalArgumentException("No PERMIT signer");
        return directory.resolve("evidence-"+role.name());
    }

    static String publicKey(Path directory, Purpose role) throws Exception {
        String value = new String(read(roleDirectory(directory, role).resolve("public.hex"), 88), StandardCharsets.US_ASCII);
        if (!value.matches("302a300506032b6570032100[0-9a-f]{64}")) throw new IOException("Invalid signer public key");
        return value;
    }

    static LabCryptographicEvidenceV3.Signer remote(Path directory, Purpose role) {
        Path channel = roleDirectory(directory, role);
        return statement -> {
            if (statement.purpose() != role) throw new IOException("Wrong signer purpose");
            publish(channel.resolve("request.bin"), statement.bytes());
            await(channel.resolve("signature.hex"), Duration.ofSeconds(3));
            return new String(read(channel.resolve("signature.hex"), 128), StandardCharsets.US_ASCII);
        };
    }

    private static byte[] read(Path path, int limit) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing regular signer file");
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(limit+1);
            if (data.length == 0 || data.length > limit) throw new IOException("Invalid signer file length");
            return data;
        }
    }

    private static void publish(Path path, byte[] bytes) throws IOException {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Signer replay refused");
        Path temporary = path.resolveSibling(path.getFileName()+".tmp");
        Files.write(temporary, bytes, StandardOpenOption.CREATE_NEW);
        Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void await(Path path, Duration limit) throws Exception {
        long start = System.nanoTime();
        while (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (System.nanoTime()-start >= limit.toNanos()) throw new IOException("Signer fixture timed out");
            TimeUnit.MILLISECONDS.sleep(10);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Disposable directory and role required");
        var role = Purpose.valueOf(args[1]);
        Path channel = roleDirectory(Path.of(args[0]), role);
        Files.createDirectory(channel);
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        publish(channel.resolve("public.hex"), HexFormat.of().formatHex(keys.getPublic().getEncoded()).getBytes(StandardCharsets.US_ASCII));
        Path request = channel.resolve("request.bin");
        await(request, Duration.ofSeconds(120));
        var statement = LabCryptographicEvidenceV3.Statement.decode(read(request, LabCryptographicEvidenceV3.MAX_STATEMENT_BYTES));
        if (statement.purpose() != role || !statement.keyId().equals(role.name()+"-v1")) {
            throw new IllegalArgumentException("Wrong signing role");
        }
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(keys.getPrivate());
        signer.update(statement.bytes());
        publish(channel.resolve("signature.hex"), HexFormat.of().formatHex(signer.sign()).getBytes(StandardCharsets.US_ASCII));
    }
}
