// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/LabDurableTrustFloor.java
package ru.safeai.attestation;

import ru.safeai.attestation.LabExternalTrustWitness.Head;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * Disposable lab restart anchor, outside Backend/Attestation restore trees. The
 * independently administered directory and initial head are explicit trust inputs.
 * No auto-bootstrap, private key, DB restore, or production provisioning here.
 */
final class LabDurableTrustFloor implements LabExternalTrustWitness.DurableFloor {
    private static final HexFormat HEX = HexFormat.of();
    private static final int SIZE = 16 + 8 + 8 + 3 * 32;
    private final Path directory;
    private final UUID deployment;

    LabDurableTrustFloor(Path directory, UUID deployment) {
        this.directory = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        this.deployment = Objects.requireNonNull(deployment);
    }

    /** Access is serialized across JVMs; the old head must already exist and be valid. */
    @Override public boolean retain(Head head) throws IOException {
        if (head == null || !deployment.equals(head.trust().deploymentId())) return false;
        require(Files.isDirectory(directory, NOFOLLOW_LINKS)
            && Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS)
                .equals(PosixFilePermissions.fromString("rwx------")));
        Path lockPath = directory.resolve("lock"), state = directory.resolve("floor");
        require(privateFile(lockPath));
        try (var lockChannel = FileChannel.open(lockPath, WRITE, NOFOLLOW_LINKS);
             var lock = lockChannel.tryLock()) {
            require(lock != null && lock.isValid() && privateFile(state));
            Head previous;
            try (var in = Files.newInputStream(state, NOFOLLOW_LINKS)) {
                previous = decode(in.readNBytes(SIZE + 1));
            }
            if (!deployment.equals(previous.trust().deploymentId()) || head.sequence() < previous.sequence()
                || head.trust().revision() < previous.trust().revision()
                || (head.sequence() == previous.sequence() && !head.equals(previous))
                || (head.trust().revision() == previous.trust().revision() && !head.trust().equals(previous.trust()))) {
                return false;
            }
            if (!head.equals(previous)) {
                Path pending = Files.createTempFile(directory, ".floor-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try {
                    try (var channel = FileChannel.open(pending, WRITE, NOFOLLOW_LINKS)) {
                        ByteBuffer data = ByteBuffer.wrap(encode(head));
                        writeFully(channel, data);
                        channel.force(true);
                    }
                    Files.move(pending, state, ATOMIC_MOVE, REPLACE_EXISTING);
                } finally { Files.deleteIfExists(pending); }
            }
            // Even an equal head may have followed an ambiguous previous directory sync.
            try (var channel = FileChannel.open(directory, READ, NOFOLLOW_LINKS)) {
                channel.force(true);
            }
            return true;
        }
    }

    /** Complete the staged write or fail before fsync and atomic replacement. */
    static void writeFully(WritableByteChannel channel, ByteBuffer data) throws IOException {
        while (data.hasRemaining()) {
            if (channel.write(data) <= 0) throw new IOException("External floor write made no progress");
        }
    }

    private static boolean privateFile(Path path) throws IOException {
        return Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.getPosixFilePermissions(path, NOFOLLOW_LINKS)
            .equals(PosixFilePermissions.fromString("rw-------"));
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("External floor unavailable or invalid");
    }

    /** Used by a separately authorized lab provisioner, never by retain(). */
    static byte[] encode(Head head) {
        UUID id = head.trust().deploymentId();
        return ByteBuffer.allocate(SIZE).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits())
            .putLong(head.sequence()).putLong(head.trust().revision()).put(HEX.parseHex(head.trust().snapshotSha256()))
            .put(HEX.parseHex(head.backendDigest())).put(HEX.parseHex(head.attestationDigest())).array();
    }

    private static Head decode(byte[] data) throws IOException {
        require(data.length == SIZE);
        try {
            var in = ByteBuffer.wrap(data);
            UUID id = new UUID(in.getLong(), in.getLong());
            long sequence = in.getLong(), revision = in.getLong();
            return new Head(new ExternalPin(id, revision, HEX.formatHex(data, 32, 64)), sequence,
                HEX.formatHex(data, 64, 96), HEX.formatHex(data, 96, SIZE));
        } catch (IllegalArgumentException failure) {
            throw new IOException("External floor unavailable or invalid");
        }
    }
}
