package ru.safeai.gateway.erasure;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

import static java.nio.file.StandardOpenOption.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.ExternalPin;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

/**
 * Disposable independent floor/attempt file. Assumes a trusted private test directory
 * outside both DB restore domains. No defence against rollback of the witness itself.
 */
final class MessageTrustLabLedger implements Ledger {
    private static final Object LOCK = new Object();
    private static final int LIMIT = 1 << 20;
    private static final String MAGIC = "SAFEAI_MESSAGE_TRUST_LAB_V1";
    private final Path file;
    private final Head initial;
    private static final class State {
        Head head;
        final Set<UUID> refs = new HashSet<>();
        final Set<Burn> burns = new HashSet<>();
        final Set<Burn> confirmed = new HashSet<>();
        String checksum = MAGIC;
    }

    MessageTrustLabLedger(Path file, Head initial) {
        this.file = file;
        this.initial = initial;
    }

    void provision() throws Exception {
        try (var c = FileChannel.open(file, CREATE_NEW, WRITE, LinkOption.NOFOLLOW_LINKS)) {
            append(c, new State(), encode(initial));
        }
    }

    private static String encode(Head h) {
        var p = h.pin();
        return String.join(" ", "H", String.valueOf(h.sequence()), p.deploymentId().toString(),
                String.valueOf(p.revision()), p.snapshotDigest(), p.rootPublicKeyHex(),
                h.journals().backend(), h.journals().issuer());
    }

    private static String encode(String op, Burn b) {
        return op + " " + b.commitment() + " " + String.join(" ", b.refs().stream().map(UUID::toString).toList());
    }

    private static String checksum(String prior, String line) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest((prior + " " + line).getBytes(StandardCharsets.US_ASCII)));
    }

    private static void append(FileChannel c, State s, String line) throws Exception {
        var bytes = StandardCharsets.US_ASCII.encode(line + "|" + checksum(s.checksum, line) + "\n");
        if (c.size() + bytes.remaining() > LIMIT) throw new IOException();
        c.position(c.size());
        while (bytes.hasRemaining()) if (c.write(bytes) <= 0) throw new IOException();
        c.force(true);
    }

    private State read(FileChannel c) throws Exception {
        if (c.size() <= 0 || c.size() > LIMIT) throw new IOException();
        c.position(0);
        ByteBuffer bytes = ByteBuffer.allocate(Math.toIntExact(c.size()));
        while (bytes.hasRemaining()) if (c.read(bytes) <= 0) throw new IOException();
        String data = StandardCharsets.US_ASCII.newDecoder().decode(bytes.flip()).toString();
        if (!data.endsWith("\n")) throw new IOException();
        var state = new State();
        for (String line : data.substring(0, data.length()-1).split("\n", -1)) {
            int sep = line.lastIndexOf('|');
            if (sep <= 0) throw new IOException();
            String body = line.substring(0, sep);
            state.checksum = checksum(state.checksum, body);
            if (!state.checksum.equals(line.substring(sep + 1))) throw new IOException();
            String[] parts = body.split(" ", -1);
            if (parts.length == 8 && parts[0].equals("H")) {
                var h = new Head(Long.parseLong(parts[1]), new ExternalPin(UUID.fromString(parts[2]),
                        Long.parseLong(parts[3]), parts[4], parts[5]), new Heads(parts[6], parts[7]));
                if (!encode(h).equals(body)
                        || !(state.head == null ? h.equals(initial) : h.succeeds(state.head))) throw new IOException();
                state.head = h;
            } else if (state.head != null && parts.length == 10) {
                var refs = new ArrayList<UUID>();
                for (int i = 2; i < parts.length; i++) refs.add(UUID.fromString(parts[i]));
                var b = new Burn(refs, parts[1]);
                if (!encode(parts[0], b).equals(body)) throw new IOException();
                if (parts[0].equals("R") && Collections.disjoint(state.refs, refs)) {
                    state.refs.addAll(refs);
                    state.burns.add(b);
                } else if (!parts[0].equals("C") || !state.burns.contains(b) || !state.confirmed.add(b)) {
                    throw new IOException();
                }
            } else throw new IOException();
        }
        return state;
    }

    private interface Operation { boolean apply(FileChannel c, State s) throws Exception; }

    private boolean locked(Operation op) throws Exception {
        synchronized (LOCK) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
            try (var c = FileChannel.open(file, READ, WRITE, LinkOption.NOFOLLOW_LINKS); var lock = c.tryLock()) {
                return lock != null && lock.isValid() && op.apply(c, read(c));
            }
        }
    }

    @Override public boolean retain(Head head) throws Exception {
        return locked((c,s) -> {
            if (!head.succeeds(s.head)) return false;
            if (!head.equals(s.head)) append(c, s, encode(head));
            return head.equals(read(c).head);
        });
    }

    @Override public boolean reserve(Head expected, Burn burn) throws Exception {
        return locked((c,s) -> {
            if (!expected.equals(s.head) || !Collections.disjoint(s.refs, burn.refs())) return false;
            append(c, s, encode("R", burn));
            return read(c).burns.contains(burn);
        });
    }

    @Override public boolean reserved(Burn burn) throws Exception {
        return locked((c,s) -> s.burns.contains(burn));
    }

    @Override public boolean markConfirmed(Head expected, Burn burn) throws Exception {
        return locked((c,s) -> {
            if (!expected.equals(s.head) || !s.burns.contains(burn)) return false;
            if (!s.confirmed.contains(burn)) append(c, s, encode("C", burn));
            return read(c).confirmed.contains(burn);
        });
    }
}
