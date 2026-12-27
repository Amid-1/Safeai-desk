package ru.safeai.attestation;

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
    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            var floor = new LabDurableTrustFloor(Path.of(args[0]),ID);
            if (floor.retain(OLD) || !floor.retain(NEW)) throw new AssertionError("Restart floor rollback");
            return;
        }
        var dir = Files.createTempDirectory("safeai-floor-",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        try {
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
                "-cp",System.getProperty("java.class.path"),LabDurableTrustFloorTest.class.getName(),dir.toString()).start();
            check(proc.waitFor(15,java.util.concurrent.TimeUnit.SECONDS) && proc.exitValue()==0);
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
        } finally {
            try (var files=Files.list(dir)) { for(var path:files.toList()) Files.deleteIfExists(path); }
            Files.delete(dir);
        }
        System.out.println("DURABLE TRUST FLOOR OFFLINE PASS: " + checks + " checks; signed witness; fresh JVM; no released PERMIT");
    }
}
