package ru.safeai.attestation;

import ru.safeai.attestation.LabExternalTrustWitness.Challenge;
import ru.safeai.attestation.LabExternalTrustWitness.Head;
import ru.safeai.attestation.LabExternalTrustWitness.Reply;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** One command per lab JVM. Paths and key pins belong to the trusted launcher. */
final class LabPersistentWitness {
    private static final HexFormat HEX = HexFormat.of();
    private static final int SIZE = 16 + 8 + 8 + 3 * 32;
    private static final int UPDATE = 2 * SIZE + 64;
    private final Path directory;
    private final UUID deployment;
    private final PublicKey publisher;
    private final PublicKey witness;
    private final PrivateKey secret;

    private LabPersistentWitness(String[] args) throws Exception {
        directory = Path.of(args[1]);
        deployment = UUID.fromString(args[2]);
        var factory = KeyFactory.getInstance("Ed25519");
        publisher = factory.generatePublic(new X509EncodedKeySpec(HEX.parseHex(args[3])));
        witness = factory.generatePublic(new X509EncodedKeySpec(HEX.parseHex(args[4])));
        require(!Arrays.equals(publisher.getEncoded(), witness.getEncoded()));
        Path key = Path.of(args[5]);
        require(Files.getPosixFilePermissions(key, NOFOLLOW_LINKS)
            .equals(PosixFilePermissions.fromString("rw-------")));
        secret = factory.generatePrivate(new PKCS8EncodedKeySpec(load(key, 48)));
        byte[] proof = context("KEY");
        verify(witness, proof, sign(secret, proof));
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Witness denied");
    }

    private static byte[] load(Path file, int length) throws IOException {
        require(Files.isRegularFile(file, NOFOLLOW_LINKS));
        try (var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(length + 1);
            require(data.length == length);
            return data;
        }
    }

    private static byte[] join(byte[]... parts) {
        var out = new java.io.ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    private static byte[] context(String purpose) {
        return ("SAFEAI_LAB_WITNESS_" + purpose + "_V1").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] sign(PrivateKey key, byte[] body) throws Exception {
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key);
        signer.update(body);
        return signer.sign();
    }

    private static void verify(PublicKey key, byte[] body, byte[] signature) throws Exception {
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(body);
        require(verifier.verify(signature));
    }

    private static byte[] encode(Head head) {
        UUID id = head.trust().deploymentId();
        return ByteBuffer.allocate(SIZE).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits())
            .putLong(head.sequence()).putLong(head.trust().revision())
            .put(HEX.parseHex(head.trust().snapshotSha256())).put(HEX.parseHex(head.backendDigest()))
            .put(HEX.parseHex(head.attestationDigest())).array();
    }

    private Head decode(byte[] data) throws IOException {
        var in = ByteBuffer.wrap(data);
        require(deployment.equals(new UUID(in.getLong(), in.getLong())));
        long sequence = in.getLong();
        var pin = new ExternalPin(deployment, in.getLong(), HEX.formatHex(data, 32, 64));
        return new Head(pin, sequence, HEX.formatHex(data, 64, 96), HEX.formatHex(data, 96, SIZE));
    }

    // Publisher-side encoding. The witness process never receives this private key.
    static byte[] publication(PrivateKey publisherKey, PublicKey target, Head previous, Head next) throws Exception {
        byte[] body = join(previous == null ? new byte[SIZE] : encode(previous), encode(next));
        return join(body, sign(publisherKey, join(context("ADVANCE"), target.getEncoded(), body)));
    }

    private byte[] sealInput(byte[] update) {
        return join(context("STATE"), publisher.getEncoded(), update);
    }

    private Head authenticate(byte[] update) throws Exception {
        require(update.length == UPDATE);
        verify(publisher, join(context("ADVANCE"), witness.getEncoded(), Arrays.copyOf(update, SIZE * 2)),
            Arrays.copyOfRange(update, SIZE * 2, UPDATE));
        return decode(Arrays.copyOfRange(update, SIZE, SIZE * 2));
    }

    private Head current() throws Exception {
        byte[] state = load(directory.resolve("head"), UPDATE + 64);
        byte[] update = Arrays.copyOf(state, UPDATE);
        verify(witness, sealInput(update), Arrays.copyOfRange(state, UPDATE, state.length));
        return authenticate(update);
    }

    private static void sync(Path dir) throws IOException {
        try (var channel = FileChannel.open(dir, READ, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private void commit(byte[] update) throws Exception {
        var data = ByteBuffer.wrap(join(update, sign(secret, sealInput(update))));
        Path temporary = Files.createTempFile(directory, ".pending-", ".bin");
        try {
            try (var out = FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS)) {
                while (data.hasRemaining()) out.write(data);
                out.force(true);
            }
            Files.move(temporary, directory.resolve("head"), ATOMIC_MOVE);
            sync(directory);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private byte[] respond(Head head, byte[] request) throws Exception {
        require(request.length == 48);
        var input = ByteBuffer.wrap(request);
        require(deployment.equals(new UUID(input.getLong(), input.getLong())));
        Instant now = Instant.now();
        byte[] body = LabExternalTrustWitness.canonical(
            new Reply(head, HEX.formatHex(request, 16, 48), now, now.plusSeconds(15)));
        return join(body, sign(secret, body));
    }

    static byte[] request(Challenge challenge) {
        UUID id = challenge.deployment();
        return ByteBuffer.allocate(48).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits())
            .put(HEX.parseHex(challenge.nonce())).array();
    }

    private byte[] execute(String command, byte[] input) throws Exception {
        boolean init = command.equals("init");
        Path lockPath = directory.resolve("lock");
        if (init) {
            Head first = authenticate(input);
            require(first.sequence() == 1 && Arrays.equals(Arrays.copyOf(input, SIZE), new byte[SIZE]));
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
            Files.createFile(lockPath);
            sync(directory.toAbsolutePath().getParent());
        }
        require(Files.isDirectory(directory, NOFOLLOW_LINKS)
            && Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------"))
            && Files.isRegularFile(lockPath, NOFOLLOW_LINKS));
        try (var channel = FileChannel.open(lockPath, WRITE, NOFOLLOW_LINKS);
             var lock = channel.lock()) {
            require(lock.isValid());
            if (!init) {
                Head old = current();
                if (command.equals("read")) return respond(old, input);
                require(command.equals("advance"));
                Head next = authenticate(input);
                require(Arrays.equals(encode(old), Arrays.copyOf(input, SIZE)));
                require(next.sequence() == Math.incrementExact(old.sequence()));
                require(next.trust().revision() > old.trust().revision() || next.trust().equals(old.trust()));
            }
            commit(input);
            return new byte[]{1};
        }
    }

    public static void main(String[] args) {
        try {
            require(args.length == 6);
            byte[] input = System.in.readNBytes(UPDATE + 1);
            byte[] output = new LabPersistentWitness(args).execute(args[0], input);
            System.out.write(output);
            System.out.flush();
            require(!System.out.checkError());
        } catch (Exception denied) {
            System.err.println("Persistent lab witness denied");
            System.exit(1);
        }
    }
}
