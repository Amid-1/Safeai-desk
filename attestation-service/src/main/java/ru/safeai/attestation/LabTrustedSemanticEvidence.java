package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * 3d.4: public-key-only lab integration. A valid lab signature is insufficient:
 * independently read the committed receipt, identity, authority, inventory and
 * the externally pinned trust generation, then reconcile the exact original
 * diagnostic handoff. No new proof, signer, reservation, PERMIT or execution.
 */
final class LabTrustedSemanticEvidence {
    private final LabIndependentAdmission admission;
    private final IndependentTrustReader trust;
    private final Clock clock;
    private final LongSupplier ticks;

    // Deterministic contract-test seam, not a runtime source-selection interface.
    LabTrustedSemanticEvidence(LabIndependentAdmission admission, IndependentTrustReader trust,
                               Clock clock, LongSupplier ticks) {
        this.admission = Objects.requireNonNull(admission);
        this.trust = Objects.requireNonNull(trust);
        this.clock = Objects.requireNonNull(clock);
        this.ticks = Objects.requireNonNull(ticks);
    }

    /** Explicit disposable endpoints, distinct credentials and separately configured public trust. */
    static LabTrustedSemanticEvidence local(String receiptUrl, char[] receiptPassword, String backendUrl,
            char[] authorityPassword, char[] inventoryPassword, UUID deployment, String rootKeyHex,
            String rootFingerprint, Path snapshot, Path pin, Clock clock) {
        return new LabTrustedSemanticEvidence(
            LabIndependentAdmission.local(receiptUrl, receiptPassword, backendUrl, authorityPassword, inventoryPassword, clock),
            IndependentTrustReader.files(deployment, rootKeyHex, rootFingerprint, snapshot, pin, clock),
            clock, System::nanoTime);
    }

    /**
     * Internal immutable observation only. Retain the original objects and
     * narrowed window for subsequent orchestration; this is not a bearer
     * credential, signed output or automatic permission to sign.
     */
    record Observation(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle,
                       LabSourceAdmissionContract.Window window, Instant checkedAt, Instant deadline,
                       Instant receiptCheckedAt, Instant backendCheckedAt) { }

    Optional<Observation> verify(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle) {
        return verify(prepared, bundle, Instant.MAX);
    }

    /** Revalidation can only narrow the original admission window. */
    Optional<Observation> verify(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle,
                                 Instant ceiling) {
        try {
            long startedTick = ticks.getAsLong();
            Instant start = clock.instant();
            // Cheap/public-key-only rejection first. Never pass on an invalid lab
            // bundle or try to reinterpret it as a Backend proof.
            if (Thread.currentThread().isInterrupted()
                || !LabCryptographicEvidenceV3.verify(prepared, bundle, trust, clock)) return Optional.empty();
            Instant proofDeadline = earliest(bundle.proofs().getFirst().statement().expiresAt(), ceiling);
            Instant signatureChecked = clock.instant();
            if (signatureChecked.isBefore(start) || !signatureChecked.isBefore(proofDeadline)) return Optional.empty();

            long sourceTick = ticks.getAsLong();
            var observed = admission.observe(prepared).orElseThrow();
            Instant afterSources = clock.instant();
            if (observed.completedAt().isBefore(signatureChecked) || afterSources.isBefore(observed.completedAt())
                || !afterSources.isBefore(proofDeadline)) return Optional.empty();

            // Do not cache the trust observation from signature verification.
            // Reauthenticate the current external pin after the independent reads.
            var verifiedTrust = trust.read().orElseThrow();
            Instant checkedAt = clock.instant();
            var expected = prepared.intent().state();
            if (verifiedTrust.observedAt().isBefore(afterSources)
                || !verifiedTrust.matches(expected.deploymentId(), expected.trustRevision(), expected.trustDigest(), checkedAt)) {
                return Optional.empty();
            }
            var current = observedState(expected.binding(), observed, verifiedTrust);
            Instant sourceDeadline = earliest(proofDeadline, earliest(observed.deadline(), verifiedTrust.expiresAt()));
            var handoff = prepared.handoff();
            var window = LabSourceAdmissionContract.check(handoff, observed.receipt().receipt(), handoff.envelope(),
                current, sourceDeadline, checkedAt).orElseThrow();

            Instant end = clock.instant();
            long finishedTick = ticks.getAsLong();
            long elapsed = finishedTick - startedTick;
            long tail = finishedTick - sourceTick;
            Instant deadline = window.deadline();
            // Both DB samples were taken after sourceTick; conservatively include
            // the entire source/verification tail, not only time after return.
            // No cross-database wall-clock equivalence is assumed.
            if (end.isBefore(checkedAt) || Thread.currentThread().isInterrupted() || !end.isBefore(deadline)
                || tail < 0 || tail > elapsed || !start.plusNanos(elapsed).isBefore(deadline)
                || !observed.backendCheckedAt().plusNanos(tail).plusNanos(1_000).isBefore(deadline)
                || !observed.receipt().databaseCheckedAt().plusNanos(tail).plusNanos(1_000).isBefore(deadline)) {
                return Optional.empty();
            }
            return Optional.of(new Observation(prepared, bundle, window, end, deadline,
                observed.receipt().databaseCheckedAt(), observed.backendCheckedAt()));
        } catch (RuntimeException failure) {
            // Source readers already preserve an interruption; never clear it here.
            return Optional.empty();
        }
    }

    private static LabCandidateHandoff.State observedState(Binding expected, LabIndependentAdmission.Observation observed,
                                                           IndependentTrustReader.Observation trust) {
        var a = observed.authority();
        var manifest = observed.inventory().manifest(expected.manifestRef());
        // The three correlation references are registered in the committed
        // intent; they are not independent V110/V111 database fields. All other
        // binding fields below originate in observed metadata or computed inventory.
        var binding = new Binding(a.requestId(), a.organizationId(), a.ownerId(), a.chatId(), a.reviewerId(),
            a.approverId(), a.caseVersion(), a.resourceVersion(), a.reviewVersion(), a.ownerTokenVersion(),
            a.reviewerTokenVersion(), a.approverTokenVersion(), a.organizationAuthVersion(), a.policyVersion(),
            a.authorityEpoch(), a.allHoldsEpoch(), a.intakeDigest(), manifest.digest(),
            expected.identityProofRef(), expected.manifestRef(), expected.decisionRef());
        var pin = trust.pin();
        return new LabCandidateHandoff.State(binding, observed.receipt().identity(), a.holdRevision(),
            a.grantId(), a.grantRevision(), a.grantExpiresAt(), pin.deploymentId(), pin.revision(), pin.snapshotSha256());
    }

    private static Instant earliest(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }
}
