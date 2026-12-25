package ru.safeai.attestation;

import ru.safeai.attestation.LabExternalTrustWitness.Head;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Disposable V111 restore probe. Trusted launcher retains the exact floor across child restarts. */
final class LabWitnessRestoreIT {
    private static final HexFormat HEX = HexFormat.of();
    private final Path fixture;
    private final Path state;
    private final Path key;
    private final String publisher;
    private final String witness;
    private final UUID deployment;
    private final String root;
    private final String fingerprint;

    private LabWitnessRestoreIT(Path fixture, String publisher, String witness) throws Exception {
        this.fixture = fixture;
        this.state = fixture.resolve("witness-state");
        this.key = fixture.resolve("witness.pk8");
        this.publisher = publisher;
        this.witness = witness;
        var config = new Properties();
        try (var in = Files.newInputStream(fixture.resolve("trust.properties"), NOFOLLOW_LINKS)) {
            config.load(in);
        }
        deployment = UUID.fromString(config.getProperty("deployment"));
        root = config.getProperty("root");
        fingerprint = config.getProperty("fingerprint");
        require(!publisher.equals(root) && !witness.equals(root) && !publisher.equals(witness));
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("Witness restore invariant failed");
    }

    private static String hash(byte[] bytes) throws Exception {
        return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private String anchor(Head head) throws Exception {
        String body = String.join("\n", "SAFEAI_LAB_RESTORE_ANCHOR_V1", publisher, witness, root,
            deployment.toString(), Long.toString(head.sequence()), Long.toString(head.trust().revision()),
            head.trust().snapshotSha256(), head.backendDigest(), head.attestationDigest());
        return hash(body.getBytes(StandardCharsets.US_ASCII));
    }

    private Head head(boolean latest, String backend, String attestation) {
        String name = latest ? "rotated" : "initial";
        var pin = IndependentTrustReader.files(deployment, root, fingerprint,
            fixture.resolve("trust-snapshots").resolve(name + ".bin"),
            fixture.resolve("trust-pins").resolve(name + ".txt"), Clock.systemUTC()).read().orElseThrow().pin();
        require(pin.revision() == (latest ? 2 : 1));
        return new Head(pin, latest ? 2 : 1, backend, attestation);
    }

    private byte[] invoke(String command, byte[] input) throws Exception {
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), LabPersistentWitness.class.getName(),
            command, state.toString(), deployment.toString(), publisher, witness, key.toString());
        builder.environment().clear();
        var child = builder.start();
        try {
            try (var out = child.getOutputStream()) {
                out.write(input);
            }
            if (!child.waitFor(10, TimeUnit.SECONDS)) throw new IOException("Witness timeout");
            byte[] data = child.getInputStream().readNBytes(513);
            require(child.exitValue() == 0 && data.length <= 512);
            return data;
        } finally {
            child.destroyForcibly();
        }
    }

    private boolean fresh(Head measured) throws Exception {
        var reader = new LabExternalTrustWitness(deployment, witness, hash(HEX.parseHex(witness)), root,
            challenge -> invoke("read", LabPersistentWitness.request(challenge)), Clock.systemUTC(), System::nanoTime);
        return reader.matches(measured, Instant.now().plusSeconds(15));
    }

    private boolean accepted(Head measured, String floor) throws Exception {
        return anchor(measured).equals(floor) && fresh(measured);
    }

    private void publish(java.security.PrivateKey signer, java.security.PublicKey target,
                         Head previous, Head next) throws Exception {
        byte[] response = invoke(previous == null ? "init" : "advance",
            LabPersistentWitness.publication(signer, target, previous, next));
        require(response.length == 1 && response[0] == 1 && fresh(next));
    }

    private static void prepare(Path fixture, String[] args) throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var publisher = generator.generateKeyPair();
        var witness = generator.generateKeyPair();
        var lab = new LabWitnessRestoreIT(fixture, HEX.formatHex(publisher.getPublic().getEncoded()),
            HEX.formatHex(witness.getPublic().getEncoded()));
        var old = lab.head(false, args[2], args[3]);
        boolean live = args[0].equals("publish-live");
        var latest = live ? old : lab.head(true, args[4], args[5]);
        Files.createFile(lab.key, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(lab.key, witness.getPrivate().getEncoded());
        lab.publish(publisher.getPrivate(), witness.getPublic(), null, old);
        if (!live) {
            Files.copy(lab.state.resolve("head"), fixture.resolve("witness-old"));
            lab.publish(publisher.getPrivate(), witness.getPublic(), old, latest);
        }
        System.out.println(lab.publisher + " " + lab.witness + " " + lab.anchor(latest));
    }

    /** Public inputs only. The launcher owns the persistent store and serves nonce challenges. */
    static LabExternalTrustWitness liveReader(Path directory, Head expected, String anchorLine,
                                              LabExternalTrustWitness.Source source) throws Exception {
        require(anchorLine.matches("[0-9a-f]{88} [0-9a-f]{88} [0-9a-f]{64}"));
        String[] parts = anchorLine.split(" ");
        var lab = new LabWitnessRestoreIT(directory, parts[0], parts[1]);
        require(expected.equals(lab.head(false, expected.backendDigest(), expected.attestationDigest())));
        require(lab.anchor(expected).equals(parts[2]));
        return new LabExternalTrustWitness(lab.deployment, lab.witness, hash(HEX.parseHex(lab.witness)),
            lab.root, source, Clock.systemUTC(), System::nanoTime);
    }

    private void verify(String[] args, String floor) throws Exception {
        var old = head(false, args[2], args[3]);
        var latest = head(true, args[4], args[5]);
        require(accepted(latest, floor));
        require(!accepted(latest, "0".repeat(64)));
        for (var stale : java.util.List.of(old, head(true, args[2], args[3]),
                head(true, args[2], args[5]), head(true, args[4], args[3]),
                new Head(old.trust(), 2, args[4], args[5]))) {
            require(!fresh(stale) && !accepted(stale, floor));
        }
        Path active = state.resolve("head");
        Path saved = fixture.resolve("witness-latest");
        Files.move(active, saved);
        try {
            // An authentic old witness can sign a fresh challenge. Verify this positive
            // control before attributing denial to the independent floor.
            Files.copy(fixture.resolve("witness-old"), active);
            require(fresh(old) && !accepted(old, floor) && !accepted(latest, floor));
        } finally {
            Files.deleteIfExists(active);
            Files.move(saved, active);
        }
        require(accepted(latest, floor));
        System.out.println("V111 TWO DB WITNESS RESTORE PASS: latest verified; stale, mixed and joint rollback denied; no PERMIT");
    }

    public static void main(String[] args) throws Exception {
        Path fixture = Path.of(args[1]);
        if (args.length == 4 && args[0].equals("publish-live")) {
            prepare(fixture, args);
            return;
        }
        require(!args[2].equals(args[4]) && !args[3].equals(args[5]));
        if (args.length == 6 && args[0].equals("prepare")) {
            prepare(fixture, args);
        } else {
            require(args.length == 9 && args[0].equals("verify") && args[8].matches("[0-9a-f]{64}"));
            new LabWitnessRestoreIT(fixture, args[6], args[7]).verify(args, args[8]);
        }
    }
}
