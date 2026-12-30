// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/LabDurableTrustFloorTest.java
package ru.safeai.attestation;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import ru.safeai.attestation.LabExternalTrustWitness.Head;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

/** Real signed witness and persistent floor; independent lab provisioner simulated. */
public final class LabDurableTrustFloorTest {
    private static final Instant NOW = Instant.parse("2026-12-27T00:00:00Z");
    private static final UUID ID = UUID.fromString("467d6d1e-0b3f-4d0e-9af0-611058a6a746");
    private static final Head OLD = head(1,1,"a"), NEW = head(2,2,"b");
    private static final HexFormat HEX = HexFormat.of();
    private static int checks;
    private LabDurableTrustFloorTest() { }
    private static Head head(long seq,long rev,String digest) {
        return new Head(new ExternalPin(ID,rev,digest.repeat(64)),seq,"c".repeat(64),"d".repeat(64));
    }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Durable trust floor check " + (checks + 1));
        checks++;
    }
    private static byte[] reply(KeyPair pair, LabExternalTrustWitness.Challenge c, Head head) throws Exception {
        byte[] body = LabExternalTrustWitness.canonical(new LabExternalTrustWitness.Reply(head,c.nonce(),NOW,NOW.plusSeconds(5)));
        var sig = Signature.getInstance("Ed25519");
        sig.initSign(pair.getPrivate()); sig.update(body);
        byte[] wire = Arrays.copyOf(body,body.length+64);
        System.arraycopy(sig.sign(),0,wire,body.length,64);
        return wire;
    }
    /** Simulate a channel that accepts at most seven bytes per write. */
    private static final class PartialChannel implements WritableByteChannel {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final int stopAfter;
        private final boolean fail;
        private boolean open = true;
        PartialChannel(int stopAfter, boolean fail) { this.stopAfter=stopAfter; this.fail=fail; }
        @Override public int write(ByteBuffer buffer) throws IOException {
            if (!open) throw new IOException("Closed fixture");
            if (bytes.size() >= stopAfter) {
                if (fail) throw new IOException("Injected write failure");
                return 0;
            }
            int size = Math.min(7, Math.min(buffer.remaining(), stopAfter - bytes.size()));
            byte[] data = new byte[size];
            buffer.get(data);
            bytes.writeBytes(data);
            return size;
        }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { open=false; }
        byte[] stored() { return bytes.toByteArray(); }
    }

    private static void writeContract() throws IOException {
        byte[] expected = LabDurableTrustFloor.encode(NEW);
        try (var partial = new PartialChannel(expected.length, false)) {
            var data = ByteBuffer.wrap(expected);
            LabDurableTrustFloor.writeFully(partial, data);
            check(!data.hasRemaining() && Arrays.equals(expected, partial.stored()));
        }
        for (boolean fail : new boolean[]{false, true}) {
            try (var broken = new PartialChannel(7, fail)) {
                var data = ByteBuffer.wrap(expected);
                try {
                    LabDurableTrustFloor.writeFully(broken, data);
                    throw new AssertionError("Incomplete write accepted");
                } catch (IOException expectedFailure) {
                    check(data.remaining() == expected.length - 7
                        && Arrays.equals(Arrays.copyOf(expected, 7), broken.stored()));
                }
            }
        }
    }

    /** Bound both waits; a late exit is still a failed restart check. */
    private static int awaitChildExit(Process child) throws IOException, InterruptedException {
        try {
            if (child.waitFor(15, TimeUnit.SECONDS)) return child.exitValue();
            child.destroyForcibly();
            if (!child.waitFor(5, TimeUnit.SECONDS)) {
                throw new IOException("Floor restart test child did not terminate");
            }
            throw new IOException("Floor restart test child timed out");
        } catch (InterruptedException interrupted) {
            // InterruptedException clears the flag. Make a bounded cleanup
            // attempt before restoring it, without replacing the original cause.
            try {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    if (!child.waitFor(5, TimeUnit.SECONDS)) {
                        interrupted.addSuppressed(new IOException("Interrupted floor child did not terminate"));
                    }
                }
            } catch (InterruptedException | RuntimeException cleanup) {
                if (cleanup != interrupted) interrupted.addSuppressed(cleanup);
            } finally {
                Thread.currentThread().interrupt();
            }
            throw interrupted;
        }
    }

    private enum Wait { DONE, TIMEOUT, INTERRUPT }

    /** Test process lifecycle without sleeps or real non-terminating subprocesses. */
    private static final class FakeChild extends Process {
        private final int code;
        private final boolean killFails;
        private final Wait[] results;
        private int waits;
        private int kills;
        private boolean exited;

        FakeChild(int code, boolean killFails, Wait... results) {
            this.code=code; this.killFails=killFails; this.results=results.clone();
        }
        @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
        @Override public InputStream getInputStream() { return InputStream.nullInputStream(); }
        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
        @Override public int waitFor() { throw new AssertionError("Unbounded wait"); }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            if (unit != TimeUnit.SECONDS || timeout != (waits == 0 ? 15 : 5) || waits >= results.length)
                throw new AssertionError("Unexpected process wait");
            return switch (results[waits++]) {
                case DONE -> { exited=true; yield true; }
                case TIMEOUT -> false;
                case INTERRUPT -> throw new InterruptedException("Injected process wait interruption");
            };
        }
        @Override public int exitValue() {
            if (!exited) throw new IllegalThreadStateException("Still running");
            return code;
        }
        @Override public void destroy() { throw new AssertionError("Unbounded termination"); }
        @Override public Process destroyForcibly() {
            kills++;
            if (killFails) throw new IllegalStateException("Injected termination failure");
            return this;
        }
        @Override public boolean isAlive() { return !exited; }
    }

    private static void expectTimeout(FakeChild child, boolean terminates) throws InterruptedException {
        try {
            awaitChildExit(child);
            throw new AssertionError("Timed-out child accepted");
        } catch (IOException failure) {
            check(child.waits == 2 && child.kills == 1 && child.isAlive() != terminates
                && failure.getMessage().equals(terminates
                    ? "Floor restart test child timed out" : "Floor restart test child did not terminate"));
        }
    }

    private static void expectInterrupted(FakeChild child, int waits, int kills,
                                          Class<? extends Throwable> suppressed) throws IOException {
        InterruptedException observed;
        boolean restored;
        try {
            awaitChildExit(child);
            throw new AssertionError("Interrupted child accepted");
        } catch (InterruptedException failure) {
            observed=failure;
        } finally {
            restored=Thread.interrupted();
        }
        Throwable[] cleanup=observed.getSuppressed();
        check(restored && !Thread.currentThread().isInterrupted()
            && observed.getMessage().equals("Injected process wait interruption")
            && child.waits == waits && child.kills == kills
            && (suppressed == null
                ? cleanup.length == 0 && !child.isAlive()
                : cleanup.length == 1 && suppressed.isInstance(cleanup[0]) && child.isAlive()));
    }

    private static void processContract() throws IOException, InterruptedException {
        var success = new FakeChild(0, false, Wait.DONE);
        check(awaitChildExit(success) == 0 && success.waits == 1 && success.kills == 0);
        var failed = new FakeChild(7, false, Wait.DONE);
        check(awaitChildExit(failed) == 7 && failed.waits == 1 && failed.kills == 0);
        expectTimeout(new FakeChild(0, false, Wait.TIMEOUT, Wait.DONE), true);
        expectTimeout(new FakeChild(0, false, Wait.TIMEOUT, Wait.TIMEOUT), false);
        expectInterrupted(new FakeChild(0, false, Wait.INTERRUPT, Wait.DONE), 2, 1, null);
        expectInterrupted(new FakeChild(0, false, Wait.TIMEOUT, Wait.INTERRUPT, Wait.DONE), 3, 2, null);
        expectInterrupted(new FakeChild(0, false, Wait.INTERRUPT, Wait.TIMEOUT), 2, 1, IOException.class);
        expectInterrupted(new FakeChild(0, true, Wait.INTERRUPT), 1, 1, IllegalStateException.class);
    }

    /** Try-with-resources keeps a failure in directory cleanup suppressed under the first failure. */
    private record FloorDirectory(Path path) implements AutoCloseable {
        @Override public void close() throws IOException {
            try (var files=Files.list(path)) {
                for (var entry : files.toList()) Files.deleteIfExists(entry);
            }
            Files.delete(path);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            var floor = new LabDurableTrustFloor(Path.of(args[0]),ID);
            if (floor.retain(OLD) || !floor.retain(NEW)) throw new AssertionError("Restart floor rollback");
            return;
        }
        if (args.length != 0) throw new IllegalArgumentException("Invalid floor test arguments");
        runChecks();
    }

    static int runChecks() throws Exception {
        checks=0;
        writeContract();
        processContract();
        var perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        try (var temporary = new FloorDirectory(Files.createTempDirectory("safeai-floor-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))))) {
            var dir = temporary.path();
            var lock = Files.createFile(dir.resolve("lock"),perms);
            var floor = new LabDurableTrustFloor(dir,ID);
            try { floor.retain(OLD); throw new AssertionError("Bootstrapped"); }
            catch (java.io.IOException expected) { check(!Files.exists(dir.resolve("floor"))); }
            var state = Files.createFile(dir.resolve("floor"),perms);
            Files.write(state,LabDurableTrustFloor.encode(OLD));
            var gen = KeyPairGenerator.getInstance("Ed25519");
            var signer = gen.generateKeyPair(); var root = gen.generateKeyPair();
            String key = HEX.formatHex(signer.getPublic().getEncoded());
            String rootKey = HEX.formatHex(root.getPublic().getEncoded());
            String fp = HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(signer.getPublic().getEncoded()));
            var clock = Clock.fixed(NOW,ZoneOffset.UTC);
            var reader = new LabExternalTrustWitness(ID,key,fp,rootKey,c -> reply(signer,c,NEW),clock,()->0,floor);
            check(!reader.matchesDurably(OLD,NOW.plusSeconds(4))); // authentic mismatching head still advances floor
            check(reader.matchesDurably(NEW,NOW.plusSeconds(4)));
            check(Arrays.equals(Files.readAllBytes(state),LabDurableTrustFloor.encode(NEW)));
            var proc = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                LabDurableTrustFloorTest.class.getName(),dir.toString()).start();
            check(awaitChildExit(proc)==0);
            var restored = new LabExternalTrustWitness(ID,key,fp,rootKey,c -> reply(signer,c,OLD),clock,()->0,
                new LabDurableTrustFloor(dir,ID));
            check(!restored.matchesDurably(OLD,NOW.plusSeconds(4)));
            check(!floor.retain(head(2,2,"e")));
            check(!floor.retain(head(3,1,"a")));
            check(!floor.retain(head(3,2,"e")));
            var noFloor = new LabExternalTrustWitness(ID,key,fp,rootKey,c -> reply(signer,c,NEW),clock,()->0);
            check(!noFloor.matchesDurably(NEW,NOW.plusSeconds(4)));
            var invalid = new LabExternalTrustWitness(ID,key,fp,rootKey,c -> reply(root,c,head(3,3,"e")),clock,()->0,floor);
            check(!invalid.matchesDurably(head(3,3,"e"),NOW.plusSeconds(4))
                && Arrays.equals(Files.readAllBytes(state),LabDurableTrustFloor.encode(NEW)));
            Files.write(state,new byte[]{1});
            try { floor.retain(NEW); throw new AssertionError("Corruption accepted"); }
            catch (java.io.IOException expected) { check(Files.size(state)==1); }
            Files.delete(state); Files.delete(lock);
        }
        System.out.println("DURABLE TRUST FLOOR OFFLINE PASS: " + checks + " checks; signed witness; fresh JVM; no released PERMIT");
        return checks;
    }
}
