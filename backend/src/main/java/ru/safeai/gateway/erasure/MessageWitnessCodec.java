package ru.safeai.gateway.erasure;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

import static ru.safeai.gateway.erasure.MessageAuthorityPolicy.Transition;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

/** Bounded records. Persist the original canonical signed bytes, never Java serialization. */
final class MessageWitnessCodec {
    private static final HexFormat HEX = HexFormat.of();
    static final int LIMIT = 4096;

    private MessageWitnessCodec() { }

    static byte[] anchor(MessageAuthorityPolicy policy, Head genesis) throws IOException, GeneralSecurityException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SAFEAI_MESSAGE_WITNESS_ANCHOR_V1");
            writeHead(out, genesis);
            out.write(HEX.parseHex(policy.witness()));
            out.write(HEX.parseHex(policy.proposer()));
            out.write(HEX.parseHex(policy.approver()));
        }
        return HEX.parseHex(digest(buffer.toByteArray()));
    }

    static void writeHead(DataOutputStream out, Head head) throws IOException {
        var pin = head.pin();
        out.writeLong(head.sequence());
        out.writeLong(pin.deploymentId().getMostSignificantBits());
        out.writeLong(pin.deploymentId().getLeastSignificantBits());
        out.writeLong(pin.revision());
        out.write(HEX.parseHex(pin.snapshotDigest()));
        out.write(HEX.parseHex(pin.rootPublicKeyHex()));
        out.write(HEX.parseHex(head.journals().backend()));
        out.write(HEX.parseHex(head.journals().issuer()));
    }

    static Head readHead(DataInputStream in) throws IOException {
        return new Head(in.readLong(), new ExternalPin(new UUID(in.readLong(), in.readLong()), in.readLong(),
                hex(in, 32), hex(in, 44)), new Heads(hex(in, 32), hex(in, 32)));
    }

    static String hex(DataInputStream in, int bytes) throws IOException {
        byte[] raw = new byte[bytes];
        in.readFully(raw);
        return HEX.formatHex(raw);
    }

    static void time(DataOutputStream out, Instant value) throws IOException {
        out.writeLong(value.getEpochSecond());
        out.writeInt(value.getNano());
    }

    static Instant time(DataInputStream in) throws IOException {
        long seconds = in.readLong();
        int nanos = in.readInt();
        if (nanos < 0 || nanos >= 1_000_000_000) throw new IOException("Invalid witness timestamp");
        return Instant.ofEpochSecond(seconds, nanos);
    }

    static void writeSnapshot(DataOutputStream out, Snapshot snapshot) throws IOException {
        out.write(snapshotBytes(snapshot));
        out.write(HEX.parseHex(snapshot.rootSignature()));
    }

    static Snapshot readSnapshot(DataInputStream in) throws IOException {
        if (!"SAFEAI_MESSAGE_ERASURE_TRUST_V1".equals(in.readUTF())) throw new IOException("Invalid trust domain");
        UUID deployment = new UUID(in.readLong(), in.readLong());
        long revision = in.readLong();
        Instant start = time(in);
        Instant end = time(in);
        var keys = new ArrayList<TrustedKey>();
        for (var purpose : Purpose.values()) {
            if (!purpose.name().equals(in.readUTF())) throw new IOException("Invalid key order");
            keys.add(new TrustedKey(purpose, in.readUTF(), hex(in, 44), time(in), time(in), in.readBoolean()));
        }
        return new Snapshot(deployment, revision, start, end, keys, hex(in, 64));
    }

    static byte[] encode(Transition change) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SAFEAI_MESSAGE_WITNESS_ENTRY_V1");
            writeHead(out, change.next());
            writeSnapshot(out, change.snapshot());
            time(out, change.issuedAt());
            time(out, change.expiresAt());
            out.write(HEX.parseHex(change.proposal()));
            out.write(HEX.parseHex(change.approval()));
        }
        return buffer.toByteArray();
    }

    static Transition decode(byte[] payload) throws IOException {
        if (payload.length > LIMIT) throw new IOException("Oversized witness entry");
        var in = new DataInputStream(new ByteArrayInputStream(payload));
        if (!"SAFEAI_MESSAGE_WITNESS_ENTRY_V1".equals(in.readUTF())) throw new IOException("Invalid witness domain");
        var change = new Transition(readHead(in), readSnapshot(in), time(in), time(in), hex(in, 64), hex(in, 64));
        if (!Arrays.equals(encode(change), payload)) throw new IOException("Noncanonical witness entry");
        return change;
    }
}
