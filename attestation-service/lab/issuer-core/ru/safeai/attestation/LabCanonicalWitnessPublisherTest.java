package ru.safeai.attestation;

import ru.safeai.attestation.LabExternalTrustWitness.Head;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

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
import java.util.concurrent.atomic.AtomicInteger;

/** Real separate witness JVM, signed CAS and persistent floor; simulated source observations. */
public final class LabCanonicalWitnessPublisherTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final String A = "a".repeat(64), B = "b".repeat(64), C = "c".repeat(64);
    private static final Instant NOW = LabCanonicalAdmissionFixture.NOW;
    private static int checks;
    private LabCanonicalWitnessPublisherTest() { }

    private static void check(boolean valid) {
        if (!valid) throw new AssertionError("Canonical witness publication check " + (checks + 1));
        checks++;
    }

    private static String keyHex(KeyPair pair) {
        return HEX.formatHex(pair.getPublic().getEncoded());
    }

    private static final class Witness {
        private final Path directory, key;
        private final KeyPair publisher, witness, root;
        private final UUID deployment;
        private final AtomicInteger advances = new AtomicInteger();

        Witness(Path home, UUID deployment) throws Exception {
            this.deployment = deployment;
            var generator = KeyPairGenerator.getInstance("Ed25519");
            publisher = generator.generateKeyPair();
            witness = generator.generateKeyPair();
            root = generator.generateKeyPair();
            directory = home.resolve("witness");
            key = Files.createFile(home.resolve("witness-key"), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rw-------")));
            Files.write(key, witness.getPrivate().getEncoded());
        }

        byte[] call(String action, byte[] input) throws Exception {
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("java.class.path"),LabPersistentWitness.class.getName(), action,
                directory.toString(), deployment.toString(), keyHex(publisher), keyHex(witness), key.toString());
            builder.environment().clear();
            var process = builder.start();
            try {
                try (var stream = process.getOutputStream()) { stream.write(input); }
                if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IOException("Witness timeout");
                byte[] output = process.getInputStream().readNBytes(513);
                byte[] errors = process.getErrorStream().readNBytes(256);
                if (process.exitValue() == 0 && errors.length == 0 && output.length <= 512) return output;
                if (process.exitValue() == 1 && output.length == 0) return null;
                throw new IOException("Unexpected witness process failure");
            } finally { process.destroyForcibly(); }
        }

        boolean commit(String action, Head old, Head next) throws Exception {
            return Arrays.equals(call(action, LabPersistentWitness.publication(
                publisher.getPrivate(), witness.getPublic(), old,next)), new byte[]{1});
        }

        boolean advance(Head old, Head next) throws Exception {
            advances.incrementAndGet();
            return commit("advance", old, next);
        }

        LabExternalTrustWitness reader(LabExternalTrustWitness.DurableFloor floor) throws Exception {
            String fingerprint = HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(witness.getPublic().getEncoded()));
            return new LabExternalTrustWitness(deployment, keyHex(witness), fingerprint, keyHex(root),
                challenge -> call("read", LabPersistentWitness.request(challenge)), Clock.systemUTC(), System::nanoTime, floor);
        }

        boolean matches(Head measured, LabExternalTrustWitness.DurableFloor floor) throws Exception {
            return reader(floor).matchesDurably(measured, Instant.now().plusSeconds(15));
        }
    }

    private static Head expected(LabCanonicalAdmissionFixture f, long sequence) throws Exception {
        var key = f.signed.snapshot().keys().stream().filter(k -> k.purpose() == Purpose.PERMIT).findFirst().orElseThrow();
        return new Head(f.pin, sequence, LabCanonicalAdmission.signingScope(f.admission.envelope().binding().manifestDigest(),
            key.keyId(), key.publicKeyHex()), f.prepared.intent().digest());
    }

    private static LabCanonicalWitnessPublisher publisher(LabCanonicalAdmissionFixture f,
                                                         LabCanonicalWitnessPublisher.CurrentHead current,
                                                         LabCanonicalWitnessPublisher.Publication writer) {
        return new LabCanonicalWitnessPublisher(f.semantic, f.trust, current, writer, f.clock, System::nanoTime);
    }

    private static void exercise(Path home, LabCanonicalAdmissionFixture f) throws Exception {
        var w = new Witness(home, f.pin.deploymentId());
        var old = new Head(f.pin,1,A,B);
        var floorPath = Files.createDirectory(home.resolve("floor"),PosixFilePermissions.asFileAttribute(
            PosixFilePermissions.fromString("rwx------")));
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        Files.createFile(floorPath.resolve("lock"),mode);
        Path floorState = Files.createFile(floorPath.resolve("floor"),mode);
        Files.write(floorState, LabDurableTrustFloor.encode(old));
        var floor = new LabDurableTrustFloor(floorPath,f.pin.deploymentId());
        LabCanonicalWitnessPublisher.CurrentHead currentGuard = head -> w.matches(head,floor);
        var p = publisher(f,currentGuard,w::advance);
        Instant ceiling = f.admission.deadline();
        check(p.publish(f.prepared,f.bundle,null,ceiling).isEmpty() && w.advances.get()==0);
        check(p.publish(f.prepared,f.bundle,new Head(new ExternalPin(UUID.randomUUID(),1,A),1,A,B),ceiling).isEmpty()
            && w.advances.get()==0);
        check(p.publish(f.prepared,f.bundle,old,NOW).isEmpty() && w.advances.get()==0);
        check(p.publish(f.prepared,new LabCryptographicEvidenceV3.Bundle(java.util.List.of()),old,ceiling).isEmpty()
            && w.advances.get()==0);
        f.drift = true;
        check(p.publish(f.prepared,f.bundle,old,ceiling).isEmpty() && w.advances.get()==0);
        f.drift = false;
        check(p.publish(f.prepared,f.bundle,new Head(new ExternalPin(f.pin.deploymentId(),2,A),1,A,B),ceiling).isEmpty()
            && w.advances.get()==0);
        String otherDigest = A.equals(f.pin.snapshotSha256()) ? B : A;
        check(p.publish(f.prepared,f.bundle,new Head(new ExternalPin(f.pin.deploymentId(),f.pin.revision(),otherDigest),1,A,B),
            ceiling).isEmpty() && w.advances.get()==0);
        check(p.publish(f.prepared,f.bundle,new Head(f.pin,Long.MAX_VALUE,A,B),ceiling).isEmpty() && w.advances.get()==0);
        // Publisher is not a provisioner: a missing witness denies without creating a store.
        check(p.publish(f.prepared,f.bundle,old,ceiling).isEmpty() && w.advances.get()==0 && !Files.exists(w.directory));
        check(w.commit("init",null,old));
        byte[] genesis = Files.readAllBytes(w.directory.resolve("head"));
        check(w.matches(old,floor));
        var current = expected(f,2);
        check(p.publish(f.prepared,f.bundle,old,ceiling).orElseThrow().equals(current) && w.advances.get()==1);
        check(w.matches(current,floor) && Arrays.equals(Files.readAllBytes(floorState), LabDurableTrustFloor.encode(current)));
        // A fresh verifier with the external floor also denies old/mixed/diagnostic heads.
        check(w.matches(current,new LabDurableTrustFloor(floorPath,f.pin.deploymentId())));
        check(!w.matches(old,floor) && !w.matches(new Head(f.pin,2,A,current.attestationDigest()),floor));
        check(p.publish(f.prepared,f.bundle,old,ceiling).isEmpty() && w.advances.get()==1);
        check(p.publish(f.prepared,f.bundle,current,ceiling).isEmpty() && w.advances.get()==1);
        byte[] committed = Files.readAllBytes(w.directory.resolve("head"));
        Files.write(w.directory.resolve("head"),genesis);
        check(!w.matches(old,new LabDurableTrustFloor(floorPath,f.pin.deploymentId())));
        check(Arrays.equals(Files.readAllBytes(floorState),LabDurableTrustFloor.encode(current)));
        check(p.publish(f.prepared,f.bundle,old,ceiling).isEmpty() && w.advances.get()==1);
        Files.write(w.directory.resolve("head"),committed);
        check(w.matches(current,floor));
        check(!w.matches(current,null));

        // In the following faults the real witness CAS commits, but a permission
        // to use the head is NOT returned and no automatic second CAS occurs.
        var third = new Head(f.pin,3,C,A);
        check(w.commit("advance",current,third));
        var fourth = expected(f,4);
        var drift = publisher(f,currentGuard,(prev,next) -> {
            boolean result = w.advance(prev,next);
            f.drift = true;
            return result;
        });
        check(drift.publish(f.prepared,f.bundle,third,ceiling).isEmpty() && w.advances.get()==2);
        f.drift = false;
        check(w.matches(fourth,floor));
        var fifth = new Head(f.pin,5,C,B);
        check(w.commit("advance",fourth,fifth));
        var sixth = expected(f,6);
        var ambiguous = publisher(f,currentGuard,(prev,next) -> {
            if (!w.advance(prev,next)) return false;
            throw new IOException("Simulated acknowledgement loss");
        });
        check(ambiguous.publish(f.prepared,f.bundle,fifth,ceiling).isEmpty() && w.advances.get()==3);
        check(w.matches(sixth,floor));

        var seventh = new Head(f.pin,7,B,C);
        check(w.commit("advance",sixth,seventh));
        var eighth = expected(f,8);
        var expiry = publisher(f,currentGuard,(prev,next) -> {
            boolean result = w.advance(prev,next);
            ((LabCryptographicEvidenceV3Test.MutableClock) f.clock).now = ceiling;
            return result;
        });
        check(expiry.publish(f.prepared,f.bundle,seventh,ceiling).isEmpty() && w.advances.get()==4);
        ((LabCryptographicEvidenceV3Test.MutableClock) f.clock).now = NOW;
        check(w.matches(eighth,floor));

        var ninth = new Head(f.pin,9,A,C);
        check(w.commit("advance",eighth,ninth));
        var tenth = expected(f,10);
        var confirmations = new AtomicInteger();
        var finalUnavailable = publisher(f,head -> confirmations.incrementAndGet()==1 && currentGuard.confirm(head),w::advance);
        check(finalUnavailable.publish(f.prepared,f.bundle,ninth,ceiling).isEmpty()
            && confirmations.get()==2 && w.advances.get()==5);
        check(w.matches(tenth,floor));

        // Interruption must survive denial; no new publication.
        try {
            Thread.currentThread().interrupt();
            check(p.publish(f.prepared,f.bundle,tenth,ceiling).isEmpty()
                && Thread.currentThread().isInterrupted() && w.advances.get()==5);
        } finally { Thread.interrupted(); }
    }

    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("safeai-canonical-publisher-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (var fixture = new LabCanonicalAdmissionFixture()) {
            exercise(home,fixture);
            System.out.println("CANONICAL WITNESS PUBLICATION PASS: " + checks
                + " checks; separate witness JVM, signed CAS and durable floor; simulated source observations; no PERMIT");
        } finally {
            try (var paths = Files.walk(home)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
