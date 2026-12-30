package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LabCanonicalAdmission;
import ru.safeai.attestation.LabCanonicalMfaAdmission;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Checkpoint;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.IssuedCandidate;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.SigningContext;
import ru.safeai.gateway.erasure.LabSigningOutcomeJournal.Attempt;

import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.sql.SQLException;
import java.util.Objects;
import java.util.List;
import java.util.Optional;

/** Internal, single-attempt bridge to V3/V7 journal and independently read admission. */
final class LabConfirmedPermitLifecycle implements ChatExecutionPermitIssuer.ConfirmedLifecycle {
    private final LabCanonicalAdmission admission;
    private final LabCanonicalMfaAdmission strictMfa;
    private final LabSigningOutcomeJournal.Sink journal;
    private final ChatExecutionTrustStore store;
    private final PublicKey permitKey;
    private Checkpoint next = Checkpoint.RESERVATION;
    private SigningContext retained;
    private boolean started;
    private boolean terminal;

    LabConfirmedPermitLifecycle(LabCanonicalAdmission admission, LabSigningOutcomeJournal.Sink journal,
                                ChatExecutionTrustStore store, PublicKey permitKey) {
        this(admission, journal, store, permitKey, null);
    }

    /** Explicit strict LAB path: no fallback to diagnostic-only gate. */
    static LabConfirmedPermitLifecycle strict(LabCanonicalAdmission admission, LabSigningOutcomeJournal.Sink journal,
                                             ChatExecutionTrustStore store, PublicKey permitKey,
                                             LabCanonicalMfaAdmission mfa) {
        return new LabConfirmedPermitLifecycle(admission,journal,store,permitKey,Objects.requireNonNull(mfa));
    }

    private LabConfirmedPermitLifecycle(LabCanonicalAdmission admission, LabSigningOutcomeJournal.Sink journal,
                                        ChatExecutionTrustStore store, PublicKey permitKey, LabCanonicalMfaAdmission mfa) {
        this.admission = Objects.requireNonNull(admission);
        this.strictMfa = mfa;
        this.journal = Objects.requireNonNull(journal);
        this.store = Objects.requireNonNull(store);
        this.permitKey = Objects.requireNonNull(permitKey);
    }

    /** The single canonical entry: candidate and ceiling come from retained admission. */
    Optional<IssuedCandidate> issue(ChatExecutionPermitIssuer issuer, List<ChatExecutionPermitVerifier.Proof> preProofs) {
        return issuer.issueConfirmed(new ChatExecutionIndependentEvidence.Candidate(admission.envelope(),
            admission.holdRevision()), preProofs, admission.deadline(), this);
    }

    @Override public synchronized boolean check(Checkpoint phase, SigningContext context) {
        if (phase != next || context == null || (retained != null && retained != context)
            || (phase != Checkpoint.RESERVATION && !started)
            || terminal != (phase == Checkpoint.OUTCOME_CONFIRMATION)) return false;
        retained = context;
        var query = context.source().query();
        var identity = context.source().response().identity();
        var authority = context.source().response().authority();
        if (context.request().profile() != ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND
            || !strictMfaMatches(query,identity)
            || !admission.proofsAfterReceipt(context.preProofs())
            || !admission.check(new LabCanonicalAdmission.SourceBinding(query.candidate().envelope(),
            query.candidate().holdRevision(), query.pin(), context.trust().snapshot(), identity.ownerEvent(),
            identity.ownerAuthenticatedAt(), identity.approverEvent(), identity.approverAuthenticatedAt(),
            authority.grantId(), authority.grantRevision(), authority.grantExpiresAt(), query.issuedAt(), query.expiresAt()))) {
            next = null;
            return false;
        }
        next = switch (phase) {
            case RESERVATION -> Checkpoint.PRE_SIGN;
            case PRE_SIGN -> Checkpoint.POST_SIGN;
            case POST_SIGN -> Checkpoint.OUTCOME_CONFIRMATION;
            case OUTCOME_CONFIRMATION -> null;
        };
        return true;
    }

    private boolean strictMfaMatches(ChatExecutionSourceEvidence.Query query,ChatExecutionSourceEvidence.Identity identity) {
        // The historical constructor is retained solely for old LAB diagnostics.
        if (strictMfa==null) return true;
        return strictMfa.observe(query.candidate().envelope(),query.candidate().holdRevision(),query.pin(),query.expiresAt())
            .filter(observed -> !observed.deadline().isBefore(query.expiresAt())
                && observed.ownerEvent().equals(identity.ownerEvent()) && observed.ownerAuth().equals(identity.ownerAuthenticatedAt())
                && observed.approverEvent().equals(identity.approverEvent()) && observed.approverAuth().equals(identity.approverAuthenticatedAt()))
            .isPresent();
    }

    @Override public synchronized void begin(SigningContext context) throws SQLException {
        require(retained == context && next == Checkpoint.PRE_SIGN && !started && !terminal);
        // A failed/ambiguous start burns this lifecycle, even if externally retried.
        started = true;
        try {
            journal.begin(attempt(context));
        } catch (SQLException | RuntimeException failure) {
            next = null;
            throw failure;
        }
    }

    @Override public synchronized void verified(SigningContext context, IssuedCandidate candidate) throws SQLException {
        require(retained == context && started && !terminal && next == Checkpoint.OUTCOME_CONFIRMATION);
        terminal = true;
        try {
            var attempt = attempt(context);
            var proof = LabSigningOutcomeJournal.verify(attempt, context.request(), candidate,
                context.trust(), store, permitKey);
            journal.finish(attempt, LabSigningOutcomeJournal.State.VERIFIED, proof);
        } catch (GeneralSecurityException | RuntimeException failure) {
            next = null;
            throw new SQLException("Canonical verification denied", failure);
        } catch (SQLException failure) {
            next = null;
            throw failure;
        }
    }

    @Override public synchronized void rejected(SigningContext context, boolean responseObserved) throws SQLException {
        require(retained == context && started && !terminal);
        terminal = true;
        next = null;
        journal.finish(attempt(context), responseObserved ? LabSigningOutcomeJournal.State.DENIED
            : LabSigningOutcomeJournal.State.UNKNOWN, null);
    }

    private static Attempt attempt(SigningContext context) {
        return Attempt.from(context.reservation(), context.request());
    }

    private static void require(boolean valid) throws SQLException {
        if (!valid) throw new SQLException("Canonical lifecycle denied");
    }
}
