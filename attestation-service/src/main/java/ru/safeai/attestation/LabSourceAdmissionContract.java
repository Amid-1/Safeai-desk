package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * 3d.1: diagnostic semantic contract only. Inputs can be manufactured by a caller.
 * A matching window is NOT proof of provenance, an admission credential, a signature,
 * or permission to call KMS. No source I/O, signing, consumption, or runtime wiring.
 * Independent receipt reads and source provenance are mandatory later gates.
 */
final class LabSourceAdmissionContract {
    private LabSourceAdmissionContract() { }

    /**
     * Initial consistency check. The future trusted caller must supply the original
     * Prepared deadline, keep the resulting window, and never reconstruct it on retry.
     * This pure function cannot establish that the input was read from a trusted source.
     */
    static Optional<Window> check(LabCandidateHandoff.Diagnostic handoff,
            JdbcPersistentIntentLab.Receipt receipt, Envelope candidate,
            LabCandidateHandoff.State observed, Instant sourceDeadline, Instant now) {
        try {
            Objects.requireNonNull(handoff);
            Objects.requireNonNull(sourceDeadline);
            Objects.requireNonNull(now);
            var intent = handoff.intent();
            if (!handoff.envelope().equals(candidate) || !intent.state().equals(observed)
                || !receipt.checked(intent, handoff.ownerEvent(), handoff.approverEvent())
                    .equals(handoff.consumed())) return Optional.empty();
            // Preserve the registered identifiers and human chronology checked by Diagnostic.
            // The source deadline supplied by the existing preparation path may be earlier.
            Instant deadline = earliest(handoff.sourceDeadline(), sourceDeadline);
            deadline = earliest(deadline, candidate.expiresAt());
            deadline = earliest(deadline, observed.grantExpiresAt());
            if (now.isBefore(candidate.issuedAt()) || !now.isBefore(deadline)) return Optional.empty();
            return Optional.of(new Window(handoff, receipt, now, deadline));
        } catch (Exception failure) {
            return Optional.empty();
        }
    }

    /** Immutable diagnostic window, not a trusted observation or a bearer token. */
    static final class Window {
        private final LabCandidateHandoff.Diagnostic handoff;
        private final JdbcPersistentIntentLab.Receipt receipt;
        private final Instant checkedAt;
        private final Instant deadline;

        private Window(LabCandidateHandoff.Diagnostic handoff, JdbcPersistentIntentLab.Receipt receipt,
                       Instant checkedAt, Instant deadline) {
            this.handoff = handoff;
            this.receipt = receipt;
            this.checkedAt = checkedAt;
            this.deadline = deadline;
        }

        Instant deadline() { return deadline; }

        /**
         * Validate one proposed query against the original deadline. This does not read
         * sources or prove monotonicity between separate calls. The future orchestrator
         * must retain its previous observation time and fail closed on rollback.
         */
        boolean matchesQuery(Envelope candidate, JdbcPersistentIntentLab.Receipt currentReceipt,
                LabCandidateHandoff.State currentState, Instant queryIssuedAt,
                Instant queryExpiresAt, Instant now) {
            return handoff.envelope().equals(candidate) && receipt.equals(currentReceipt)
                && handoff.intent().state().equals(currentState)
                && queryIssuedAt != null && queryExpiresAt != null && now != null
                && !queryIssuedAt.isBefore(checkedAt) && queryIssuedAt.isBefore(queryExpiresAt)
                && !queryExpiresAt.isAfter(deadline) && !now.isBefore(queryIssuedAt)
                && now.isBefore(queryExpiresAt);
        }
    }

    private static Instant earliest(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }
}
