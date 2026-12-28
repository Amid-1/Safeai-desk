package ru.safeai.gateway.erasure;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;

/** Strict codec for the one permitted canonical LAB signing frame; no authorization. */
public final class LabCanonicalSigningFrame {
    private LabCanonicalSigningFrame() { }

    public static boolean valid(byte[] bytes) {
        return valid(bytes, ChatExecutionPermitVerifier.Profile.HISTORICAL);
    }

    public static boolean validChallengeBound(byte[] bytes) {
        return valid(bytes, ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND);
    }

    private static boolean valid(byte[] bytes, ChatExecutionPermitVerifier.Profile profile) {
        if (bytes == null || bytes.length > 8192) return false;
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            for (String expected : List.of(profile.domain,"CHAT","REDACT_CONTENT",
                    "FULL_CHAT_CONTENT","PERMIT","lab-issuer-core")) {
                if (!expected.equals(in.readUTF())) return false;
            }
            UUID nonce = uuid(in);
            Instant issued = instant(in), expires = instant(in);
            UUID permit = uuid(in);
            Instant from = instant(in), until = instant(in);
            if (until.isAfter(from.plusSeconds(120)) || !expires.equals(until)) return false;
            UUID request = uuid(in), org = uuid(in), owner = uuid(in), chat = uuid(in),
                reviewer = uuid(in), approver = uuid(in), identity = uuid(in), manifest = uuid(in), decision = uuid(in);
            if (new java.util.HashSet<>(List.of(nonce,permit,identity,manifest,decision)).size() != 5) return false;
            var binding = new Binding(request,org,owner,chat,reviewer,approver,
                in.readLong(),in.readLong(),in.readLong(),in.readLong(),in.readLong(),in.readLong(),
                in.readLong(),in.readLong(),in.readLong(),in.readLong(),in.readUTF(),in.readUTF(),identity,manifest,decision);
            // Match SigningRequest invariants without loading the issuer, Spring or JDBC in the worker.
            var envelope = new Envelope(permit, binding, from, until);
            var purpose = ChatExecutionPermitVerifier.Purpose.PERMIT;
            new ChatExecutionPermitVerifier.Proof(purpose, "lab-issuer-core", nonce, issued, expires, "00".repeat(64));
            if (issued.isBefore(from)) return false;
            byte[] canonical = ChatExecutionPermitVerifier.signingBytes(envelope, purpose, "lab-issuer-core",
                nonce, issued, expires, profile);
            // Reject trailing bytes and noncanonical modified UTF-8/time encoding.
            return in.read() == -1 && Arrays.equals(bytes, canonical);
        } catch (IOException | RuntimeException failure) { return false; }
    }

    private static UUID uuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(),in.readLong());
    }

    private static Instant instant(DataInputStream in) throws IOException {
        long seconds=in.readLong();
        int nanos=in.readInt();
        if(nanos<0 || nanos>=1_000_000_000) throw new IOException("Noncanonical time");
        return Instant.ofEpochSecond(seconds,nanos);
    }
}
