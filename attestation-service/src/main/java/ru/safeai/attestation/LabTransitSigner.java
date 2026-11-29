package ru.safeai.attestation;

import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Fixed identity key/version, independently supplied public pin. No generic signing endpoint. */
final class LabTransitSigner {
    private static final String SIGN = "http://127.0.0.1:18200/v1/transit/sign/lab-identity";
    private final PublicKey pin;
    private final Clock clock;

    LabTransitSigner(String publicKey, Clock clock) throws Exception {
        pin = LabEd25519.pinnedKey(publicKey);
        this.clock = Objects.requireNonNull(clock);
    }

    void signAndVerify(LabEvidence evidence, char[] token) throws Exception {
        if (token == null || token.length < 8 || token.length > 1024) {
            throw new IllegalArgumentException("Missing scoped token");
        }
        Instant start = clock.instant();
        if (outsideWindow(evidence, start, start)) throw new IllegalStateException("Signature window expired");
        String body = LabEd25519.requestBody(evidence.bytes());
        Map<?, ?> response = StrictJson.object(LabHttp.exchange(SIGN, body, "application/json", new String(token)));
        Instant after = clock.instant();
        if (outsideWindow(evidence, start, after)
            || !(response.get("data") instanceof Map<?, ?> data) || !(data.get("signature") instanceof String value)
            || !verify(evidence, value) || outsideWindow(evidence, after, clock.instant())) {
            throw new IllegalStateException("External signature rejected");
        }
    }

    boolean verify(LabEvidence evidence, String signature) throws Exception {
        Instant start = clock.instant();
        return !outsideWindow(evidence, start, start) && LabEd25519.verify(pin, evidence.bytes(), signature)
            && !outsideWindow(evidence, start, clock.instant());
    }

    private static boolean outsideWindow(LabEvidence evidence, Instant lower, Instant now) {
        return evidence == null || now.isBefore(lower) || now.isBefore(evidence.signedAt())
            || !now.isBefore(evidence.consumed().consumedAt().plusSeconds(15));
    }
}
