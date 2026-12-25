package ru.safeai.attestation;

import ru.safeai.attestation.LabExternalTrustWitness.Head;
import ru.safeai.attestation.LabSigningRevalidation.Checkpoint;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

/** Single attempt, lab-only. No SQL passwords, KMS token or private witness key in the protocol. */
final class LabLiveWitnessIT {
    private final Head expected;
    private final LabExternalTrustWitness reader;
    private final IndependentTrustReader trust;
    private int stage;
    private boolean closed;

    static String receiveAnchor() throws IOException {
        System.out.write(0);
        System.out.flush();
        byte[] line = System.in.readNBytes(242);
        if (line.length != 242) throw new IOException("Missing pre-consumption anchor");
        return new String(line, StandardCharsets.US_ASCII);
    }

    LabLiveWitnessIT(Path directory, String anchor, ExternalPin pin, String manifest,
                     String intent, String kmsPin, IndependentTrustReader trustReader) throws Exception {
        trust = trustReader;
        LabEd25519.pinnedKey(kmsPin);
        String scope = "SAFEAI_LAB_SIGNING_SCOPE_V1\n" + manifest + "\n" + kmsPin;
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(scope.getBytes(StandardCharsets.US_ASCII)));
        expected = new Head(pin, 1, digest, intent);
        reader = LabWitnessRestoreIT.liveReader(directory, expected, anchor, challenge -> {
            System.out.write(stage);
            System.out.write(LabPersistentWitness.request(challenge));
            System.out.flush();
            int size = new DataInputStream(System.in).readUnsignedShort();
            if (size == 0 || size > 512) throw new IOException("Bad witness frame");
            return System.in.readNBytes(size);
        });
    }

    boolean check(Checkpoint checkpoint, Instant deadline) {
        if (closed || stage >= Checkpoint.values().length || checkpoint != Checkpoint.values()[stage]) {
            closed = true;
            throw new IllegalStateException("Out-of-order witness challenge");
        }
        stage++;
        closed = true;
        // A transport failure or bad signature cannot satisfy a rotation negative test.
        if (!reader.matches(expected, deadline)) throw new IllegalStateException("Live witness unavailable or stale");
        var observed = trust.read().orElseThrow();
        if (!Instant.now().isBefore(deadline)) throw new IllegalStateException("Witness window closed");
        if (!expected.trust().equals(observed.pin())) return false;
        closed = checkpoint == Checkpoint.OUTCOME_CONFIRMATION;
        return true;
    }

    void requireComplete(String mode) {
        int count = switch (mode) {
            case "full-success" -> 4;
            case "full-pre-sign-denied" -> 2;
            case "full-post-sign-denied" -> 3;
            default -> throw new IllegalArgumentException("Invalid case");
        };
        if (!closed || stage != count) throw new IllegalStateException("Incomplete witness trace");
    }
}
