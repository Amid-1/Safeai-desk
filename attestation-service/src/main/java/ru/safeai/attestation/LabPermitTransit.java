package ru.safeai.attestation;

import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Unwired diagnostic adapter. Never signs the production PERMIT domain. */
final class LabPermitTransit {
    private static final String ENDPOINT = "http://127.0.0.1:18200/v1/transit/sign/lab-permit";
    private final PublicKey pin;
    private final Clock clock;

    LabPermitTransit(String rawPin, Clock clock) throws Exception {
        this.pin = LabEd25519.pinnedKey(rawPin);
        this.clock = Objects.requireNonNull(clock);
    }

    // True means rejected. No HTTP endpoint or production credentials are provisioned.
    boolean isSigningRejected(LabCandidateHandoff.Diagnostic handoff, char[] scopedToken,
                              LabCandidateHandoff.Current current) {
        try {
            Instant start = clock.instant();
            if (scopedToken == null || scopedToken.length < 8 || scopedToken.length > 1024
                || outsideWindow(handoff, start, start) || !handoff.intent().state().equals(current.read())) {
                return true;
            }
            Instant before = clock.instant();
            if (outsideWindow(handoff, start, before)) return true;
            String body = LabEd25519.requestBody(handoff.bytes());
            Map<?, ?> response = StrictJson.object(LabHttp.exchange(ENDPOINT, body,
                "application/json", new String(scopedToken)));
            Instant after = clock.instant();
            return outsideWindow(handoff, before, after)
                || !(response.get("data") instanceof Map<?, ?> data)
                || !(data.get("signature") instanceof String value) || !verify(handoff, value)
                || !handoff.intent().state().equals(current.read())
                || outsideWindow(handoff, after, clock.instant());
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return true;
        }
    }

    boolean verify(LabCandidateHandoff.Diagnostic handoff, String signature) {
        try {
            Instant start = clock.instant();
            return !outsideWindow(handoff, start, start) && LabEd25519.verify(pin, handoff.bytes(), signature)
                && !outsideWindow(handoff, start, clock.instant());
        } catch (Exception failure) {
            return false;
        }
    }

    private static boolean outsideWindow(LabCandidateHandoff.Diagnostic handoff, Instant lower, Instant now) {
        return handoff == null || now.isBefore(lower) || now.isBefore(handoff.envelope().issuedAt())
            || !now.isBefore(handoff.sourceDeadline()) || !now.isBefore(handoff.envelope().expiresAt());
    }
}
