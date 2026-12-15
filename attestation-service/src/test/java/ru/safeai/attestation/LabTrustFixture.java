package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.KeyEntry;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.Snapshot;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.EnumMap;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/** Test-only publisher. The two-database runner invokes it in a separate JVM. */
final class LabTrustFixture {
    private LabTrustFixture() { }

    record Material(ExternalPin pin, String root, String fingerprint, byte[] snapshot, byte[] pinBytes,
                    byte[] rotatedSnapshot, byte[] rotatedPin) { }

    static Material create(Instant now, Instant until) throws Exception {
        return create(now, until, Map.of());
    }

    static Material create(Instant now, Instant until, Map<Purpose, String> publicKeys) throws Exception {
        if (!publicKeys.isEmpty() && !publicKeys.keySet().equals(java.util.Set.copyOf(LabEvidenceSignerFixture.ROLES))) {
            throw new IllegalArgumentException("Three independent public lab keys required");
        }
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var root = generator.generateKeyPair();
        var hex = HexFormat.of();
        var keys = new ArrayList<KeyEntry>();
        for (var purpose : Purpose.values()) {
            String publicKey = publicKeys.containsKey(purpose) ? publicKeys.get(purpose)
                : hex.formatHex(generator.generateKeyPair().getPublic().getEncoded());
            keys.add(new KeyEntry(purpose, purpose.name()+"-v1", publicKey,
                now.minusSeconds(60), until, false));
        }
        var snapshot = new Snapshot(UUID.randomUUID(), 1, now.minusSeconds(60), until, keys);
        var rotated = new ArrayList<>(keys);
        var first = keys.getFirst();
        rotated.set(0, new KeyEntry(first.purpose(), first.purpose().name()+"-v2",
            hex.formatHex(generator.generateKeyPair().getPublic().getEncoded()), first.validFrom(), first.validUntil(), false));
        var next = new Snapshot(snapshot.deploymentId(), 2, snapshot.validFrom(), snapshot.validUntil(), rotated);
        var pin = pin(snapshot);
        return new Material(pin, hex.formatHex(root.getPublic().getEncoded()),
            hex.formatHex(MessageDigest.getInstance("SHA-256").digest(root.getPublic().getEncoded())),
            signed(snapshot, root), bytes(pin), signed(next, root), bytes(pin(next)));
    }

    private static ExternalPin pin(Snapshot snapshot) {
        return new ExternalPin(snapshot.deploymentId(), snapshot.revision(), ChatExecutionTrustStore.snapshotDigest(snapshot));
    }

    private static byte[] bytes(ExternalPin pin) {
        return (pin.deploymentId()+"\n"+pin.revision()+"\n"+pin.snapshotSha256()+"\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] signed(Snapshot snapshot, KeyPair root) throws Exception {
        byte[] canonical = ChatExecutionTrustStore.canonicalBytes(snapshot);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(root.getPrivate());
        signer.update(canonical);
        byte[] signature = signer.sign();
        byte[] result = Arrays.copyOf(canonical, canonical.length+signature.length);
        System.arraycopy(signature, 0, result, canonical.length, signature.length);
        return result;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2 || (args.length == 2 && !"--external-lab-signers".equals(args[1]))) {
            throw new IllegalArgumentException("Disposable directory required");
        }
        Path directory = Path.of(args[0]);
        Instant now = Instant.now();
        var keys = new EnumMap<Purpose, String>(Purpose.class);
        if (args.length == 2) {
            for (var role : LabEvidenceSignerFixture.ROLES) keys.put(role, LabEvidenceSignerFixture.publicKey(directory, role));
        }
        var material = create(now, now.plusSeconds(600), keys);
        var snapshots = Files.createDirectory(directory.resolve("trust-snapshots"));
        var pins = Files.createDirectory(directory.resolve("trust-pins"));
        Files.write(snapshots.resolve("initial.bin"), material.snapshot());
        Files.write(snapshots.resolve("rotated.bin"), material.rotatedSnapshot());
        Files.write(pins.resolve("initial.txt"), material.pinBytes());
        Files.write(pins.resolve("rotated.txt"), material.rotatedPin());
        var configuration = new Properties();
        configuration.setProperty("deployment", material.pin().deploymentId().toString());
        configuration.setProperty("root", material.root());
        configuration.setProperty("fingerprint", material.fingerprint());
        configuration.setProperty("revision", Long.toString(material.pin().revision()));
        configuration.setProperty("digest", material.pin().snapshotSha256());
        try (var out = Files.newOutputStream(directory.resolve("trust.properties"))) {
            configuration.store(out, "Public lab-only trust anchor; no private key persisted");
        }
    }
}
