package ru.safeai.attestation;

import ru.safeai.attestation.LabExternalTrustWitness.Challenge;
import ru.safeai.attestation.LabExternalTrustWitness.Head;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Real independent JVM per operation, disposable private filesystem, synthetic database digests. */
final class LabPersistentWitnessTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final String A = "a".repeat(64), B = "b".repeat(64), C = "c".repeat(64);
    private final UUID id = UUID.randomUUID();
    private final KeyPair publisher;
    private final KeyPair witness;
    private final KeyPair root;
    private final Path directory;
    private final Path key;
    private int count;

    private LabPersistentWitnessTest(Path home) throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        publisher = generator.generateKeyPair();
        witness = generator.generateKeyPair();
        root = generator.generateKeyPair();
        directory = home.resolve("state");
        key = Files.createFile(home.resolve("key"), PosixFilePermissions.asFileAttribute(
            PosixFilePermissions.fromString("rw-------")));
        Files.write(key, witness.getPrivate().getEncoded());
    }

    private static String publicHex(KeyPair pair) {
        return HEX.formatHex(pair.getPublic().getEncoded());
    }

    private static String classes(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private Process start(String action, byte[] input) throws Exception {
        String cp = classes(LabPersistentWitness.class) + File.pathSeparator + classes(LabExternalTrustWitness.class);
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", cp, LabPersistentWitness.class.getName(), action, directory.toString(),
            id.toString(), publicHex(publisher), publicHex(witness), key.toString());
        builder.environment().clear();
        var process = builder.start();
        try (var stream = process.getOutputStream()) {
            stream.write(input);
        } catch (IOException failure) {
            process.destroyForcibly();
            throw failure;
        }
        return process;
    }

    private static byte[] finish(Process process) throws Exception {
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IOException("Witness timeout");
            byte[] data = process.getInputStream().readNBytes(513);
            if (data.length > 512) throw new IOException("Oversized response");
            if (process.exitValue() == 0) return data;
            if (process.exitValue() != 1 || data.length != 0 ||
                !new String(process.getErrorStream().readNBytes(256), java.nio.charset.StandardCharsets.UTF_8)
                    .strip().equals("Persistent lab witness denied")) {
                throw new IOException("Unexpected witness process failure");
            }
            return null;
        } finally {
            process.destroyForcibly();
        }
    }

    private byte[] call(String action, byte[] data) throws Exception {
        return finish(start(action, data));
    }

    private static boolean accepted(byte[] result) {
        return Arrays.equals(result, new byte[]{1});
    }

    private boolean matches(Head measured) throws Exception {
        String pin = HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(witness.getPublic().getEncoded()));
        var reader = new LabExternalTrustWitness(id, publicHex(witness), pin, publicHex(root),
            challenge -> call("read", LabPersistentWitness.request(challenge)), Clock.systemUTC(), System::nanoTime);
        return reader.matches(measured, Instant.now().plusSeconds(15));
    }

    private byte[] publish(Head previous, Head next) throws Exception {
        return LabPersistentWitness.publication(publisher.getPrivate(), witness.getPublic(), previous, next);
    }

    private void check(String label, boolean ok) {
        if (!ok) throw new AssertionError(label);
        count++;
        System.out.println("PASS PERSISTENT WITNESS " + label);
    }

    private void exercise() throws Exception {
        var old = new Head(new ExternalPin(id, 1, A), 1, B, C);
        var current = new Head(new ExternalPin(id, 2, B), 2, C, A);
        var next = new Head(current.trust(), 3, A, B);
        var other = new Head(current.trust(), 3, B, C);
        byte[] init = publish(null, old);
        byte[] read = LabPersistentWitness.request(new Challenge(id, A));
        check("no implicit bootstrap", call("read", read) == null && !Files.exists(directory));
        check("invalid genesis", call("init", publish(null, current)) == null);
        check("signed genesis", accepted(call("init", init)));
        check("fresh JVM reads genesis", matches(old));
        check("cannot reinitialize", call("init", init) == null);
        check("foreign deployment", call("read", LabPersistentWitness.request(
            new Challenge(UUID.randomUUID(), A))) == null);
        check("no caller-selected head", call("read", publish(old, current)) == null);
        check("bad publisher", call("advance", LabPersistentWitness.publication(
            root.getPrivate(), witness.getPublic(), old, current)) == null);
        check("wrong target", call("advance", LabPersistentWitness.publication(
            publisher.getPrivate(), root.getPublic(), old, current)) == null);
        check("sequence gap", call("advance", publish(old, next)) == null);
        check("different deployment update", call("advance", publish(old, new Head(
            new ExternalPin(UUID.randomUUID(), 2, B), 2, C, A))) == null);
        byte[] update = publish(old, current);
        check("truncated", call("advance", Arrays.copyOf(update, update.length - 1)) == null);
        check("trailing bytes", call("advance", Arrays.copyOf(update, update.length + 1)) == null);
        check("advance", accepted(call("advance", update)));
        check("restart rejects old snapshot and pin", !matches(old));
        check("restart sees new head", matches(current));
        check("replay", call("advance", update) == null);
        check("trust regression", call("advance", publish(current, new Head(old.trust(), 3, B, C))) == null);
        check("same revision conflict", call("advance", publish(current,
            new Head(new ExternalPin(id, 2, C), 3, A, B))) == null);
        check("wrong predecessor", call("advance", publish(new Head(current.trust(), 2, A, A), next)) == null);
        check("mixed database pair", !matches(new Head(current.trust(), 2, C, C)));
        Path state = directory.resolve("head");
        byte[] before = Files.readAllBytes(state);
        Files.write(directory.resolve(".pending-abandoned.bin"), update);
        check("abandoned temporary ignored", matches(current));
        Process first = start("advance", publish(current, next));
        Process second = start("advance", publish(current, other));
        boolean won = accepted(finish(first));
        boolean rival = accepted(finish(second));
        check("single CAS winner", won != rival);
        Head winner = won ? next : other;
        check("winner recovered", matches(winner));
        check("loser rejected", !matches(won ? other : next));
        byte[] committed = Files.readAllBytes(state);
        check("durable bytes changed", !Arrays.equals(before, committed));
        byte[] damaged = committed.clone();
        damaged[0] ^= 1;
        Files.write(state, damaged);
        check("tamper", call("read", read) == null);
        check("no repair by advance", call("advance", publish(winner, new Head(winner.trust(), 4, A, C))) == null);
        Files.write(state, Arrays.copyOf(committed, committed.length - 1));
        check("truncated state", call("read", read) == null);
        Files.delete(state);
        check("missing head", call("read", read) == null && call("init", init) == null);
        Path link = Files.write(directory.resolve("copy"), committed);
        Files.createSymbolicLink(state, link);
        check("symlink denied", call("read", read) == null);
        Files.delete(state);
        Files.move(link, state);
        check("exact state recovery", matches(winner));
    }

    static int runChecks() throws Exception {
        Path home = Files.createTempDirectory("safeai-witness-");
        try {
            var test = new LabPersistentWitnessTest(home);
            test.exercise();
            if (test.count != 32) throw new AssertionError(test.count);
            System.out.println("PERSISTENT WITNESS JAVA PASS: 32 checks; separate JVMs; signed CAS; no PERMIT");
            return test.count;
        } finally {
            try (var paths = Files.walk(home)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        runChecks();
    }
}
