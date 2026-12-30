package ru.safeai.attestation;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Disposable host-owned LAB ledger, not the independent production database.
 * A START burns all references before KMS. An incomplete START is never reusable.
 * Host replacement/rollback of the ledger is outside this lab's trust boundary.
 */
final class LabMessagePermitJournal implements LabMessagePermitIssuer.Journal {
    static final String HEADER = "SAFEAI_MESSAGE_PERMIT_LAB_V1\n";
    private static final int LIMIT = 1024 * 1024;
    private static final Object JVM_LOCK = new Object();
    private static final Set<PosixFilePermission> PRIVATE = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    enum State { VERIFIED, DENIED, UNKNOWN }

    record Attempt(List<UUID> refs, String frameDigest) {
        Attempt {
            refs = List.copyOf(refs);
            if (refs.size() != 7 || new HashSet<>(refs).size() != 7
                    || refs.contains(new UUID(0, 0)) || !hex(frameDigest)) {
                throw new IllegalArgumentException("Invalid lab reservation");
            }
        }
        UUID permit() { return refs.getFirst(); }
        String line() {
            return "START|" + String.join("|", refs.stream().map(UUID::toString).toList())
                    + "|" + frameDigest + "\n";
        }
    }

    private record Entry(Attempt attempt, State state, String commitment) {}
    private record Ledger(HashMap<UUID, Entry> entries, HashSet<UUID> refs) {}
    private final Path file;

    LabMessagePermitJournal(Path file) {
        this.file = Objects.requireNonNull(file).toAbsolutePath().normalize();
    }

    private static boolean hex(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static UUID uuid(String value) throws IOException {
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value) || id.equals(new UUID(0, 0))) {
            throw new IOException("Noncanonical lab reference");
        }
        return id;
    }

    private static Ledger read(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size < HEADER.length() || size > LIMIT) throw new IOException("Invalid lab journal size");
        ByteBuffer data = ByteBuffer.allocate((int) size);
        channel.position(0);
        while (data.hasRemaining()) {
            if (channel.read(data) < 0) throw new IOException("Incomplete lab journal");
        }
        String text = new String(data.array(), StandardCharsets.US_ASCII);
        if (!text.startsWith(HEADER) || !text.endsWith("\n")) throw new IOException("Invalid lab journal");
        Ledger ledger = new Ledger(new HashMap<>(), new HashSet<>());
        String records = text.substring(HEADER.length());
        if (records.isEmpty()) return ledger;
        for (String line : records.substring(0, records.length() - 1).split("\n", -1)) {
            String[] parts = line.split("\\|", -1);
            if (parts.length == 9 && parts[0].equals("START")) {
                var refs = new ArrayList<UUID>();
                for (int i = 1; i <= 7; i++) refs.add(uuid(parts[i]));
                var attempt = new Attempt(refs, parts[8]);
                if (!java.util.Collections.disjoint(ledger.refs(), refs)) {
                    throw new IOException("Duplicate lab reference");
                }
                ledger.refs().addAll(refs);
                ledger.entries().put(attempt.permit(), new Entry(attempt, null, null));
            } else if (parts.length == 5 && parts[0].equals("END")) {
                UUID permit = uuid(parts[1]);
                Entry prior = ledger.entries().get(permit);
                State state = State.valueOf(parts[3]);
                if (prior == null || prior.state() != null
                        || !prior.attempt().frameDigest().equals(parts[2])
                        || !(state == State.VERIFIED ? hex(parts[4]) : parts[4].equals("-"))) {
                    throw new IOException("Invalid lab outcome");
                }
                ledger.entries().put(permit, new Entry(prior.attempt(), state, parts[4]));
            } else {
                throw new IOException("Invalid lab journal record");
            }
        }
        return ledger;
    }

    private static void append(FileChannel channel, String record) throws IOException {
        byte[] bytes = record.getBytes(StandardCharsets.US_ASCII);
        if (channel.size() + bytes.length > LIMIT) throw new IOException("Lab journal limit");
        channel.position(channel.size());
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
        channel.force(true);
    }

    @FunctionalInterface
    private interface Operation<T> { T run(FileChannel channel, Ledger ledger) throws IOException; }

    private <T> T locked(Operation<T> operation) throws IOException {
        // Avoid overlapping channels to the same file within this JVM: some
        // operating systems release process locks when another channel closes.
        synchronized (JVM_LOCK) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || !Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).equals(PRIVATE)) {
                throw new IOException("Expected preprovisioned private lab ledger");
            }
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = channel.tryLock()) {
                if (lock == null || !lock.isValid()) throw new IOException("Lab journal busy");
                return operation.run(channel, read(channel));
            }
        }
    }

    @Override
    public boolean reserve(Attempt attempt, LabMessagePermitIssuer.Observation observation) throws IOException {
        Objects.requireNonNull(observation);
        return reserve(attempt);
    }

    boolean reserve(Attempt attempt) throws IOException {
        return locked((channel, ledger) -> {
            if (!java.util.Collections.disjoint(ledger.refs(), attempt.refs())) return false;
            append(channel, attempt.line());
            Entry stored = read(channel).entries().get(attempt.permit());
            if (stored == null || !stored.attempt().equals(attempt) || stored.state() != null) {
                throw new IOException("Reservation confirmation failed");
            }
            return true;
        });
    }

    @Override
    public void finish(Attempt attempt, State state, String commitment) throws IOException {
        if (!(state == State.VERIFIED ? hex(commitment) : "-".equals(commitment))) {
            throw new IOException("Invalid lab commitment");
        }
        locked((channel, ledger) -> {
            Entry prior = ledger.entries().get(attempt.permit());
            if (prior == null || !prior.attempt().equals(attempt) || prior.state() != null) {
                throw new IOException("Unconfirmed reservation");
            }
            append(channel, "END|" + attempt.permit() + "|" + attempt.frameDigest() + "|"
                    + state + "|" + commitment + "\n");
            if (!new Entry(attempt, state, commitment).equals(read(channel).entries().get(attempt.permit()))) {
                throw new IOException("Outcome confirmation failed");
            }
            return null;
        });
    }
}
