package ru.safeai.attestation;

import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/** Synthetic-source LAB only. No Spring, HTTP endpoint, admission writer or executor. */
final class LabMessagePermitIssuer {
    private static final Duration MAX_ATTEMPT = Duration.ofSeconds(15);

    record Observation(UUID permitId, Binding binding, Snapshot snapshot, ExternalPin pin,
                       Instant deadline) {
        Observation {
            Objects.requireNonNull(permitId);
            Objects.requireNonNull(binding);
            Objects.requireNonNull(snapshot);
            Objects.requireNonNull(pin);
            Objects.requireNonNull(deadline);
        }
    }
    @FunctionalInterface
    interface Source { Observation read(UUID operationId) throws Exception; }
    @FunctionalInterface
    interface Signer { String sign(Envelope envelope, PermitPlan plan, List<Proof> evidence) throws Exception; }

    interface Journal {
        boolean reserve(LabMessagePermitJournal.Attempt attempt, Observation observation) throws Exception;
        void finish(LabMessagePermitJournal.Attempt attempt, LabMessagePermitJournal.State state,
                    String commitment) throws Exception;
    }

    /** Verification evidence within the test process only; never exported as an execution permit. */
    record Candidate(Envelope envelope, List<Proof> proofs, String commitment) {
        Candidate { proofs = List.copyOf(proofs); }
    }

    private final Clock clock;
    private final Source source;
    private final Journal journal;
    private final Signer signer;
    private final MessageExecutionPermitVerifier verifier;

    LabMessagePermitIssuer(Clock clock, Source source, Journal journal, Signer signer) {
        this.clock = Objects.requireNonNull(clock);
        this.source = Objects.requireNonNull(source);
        this.journal = Objects.requireNonNull(journal);
        this.signer = Objects.requireNonNull(signer);
        verifier = new MessageExecutionPermitVerifier(clock);
    }

    private final class Budget {
        private final long started = System.nanoTime();
        private final Instant end;
        private Instant last;
        Budget() {
            last = clock.instant();
            end = last.plus(MAX_ATTEMPT);
        }
        void check(Observation observation) {
            Instant now = clock.instant();
            if (Thread.currentThread().isInterrupted() || now.isBefore(last)
                    || !now.isBefore(end) || !now.isBefore(observation.deadline())
                    || System.nanoTime() - started >= MAX_ATTEMPT.toNanos()) {
                throw new IllegalStateException("Lab deadline exceeded");
            }
            last = now;
        }
    }

    private Observation observe(Budget budget, Envelope envelope, PermitPlan plan, List<Proof> evidence,
                                Observation original) throws Exception {
        Observation actual = source.read(envelope.binding().operationId());
        budget.check(actual);
        if (original != null && !original.equals(actual)) throw new IllegalStateException("Lab source changed");
        if (!verifier.verifyBeforeSigning(envelope, actual.permitId(), actual.binding(), actual.snapshot(),
                actual.pin(), evidence, plan)) throw new IllegalStateException("Lab evidence denied");
        budget.check(actual);
        return actual;
    }

    Optional<Candidate> issue(Envelope envelope, PermitPlan plan, List<Proof> supplied) {
        LabMessagePermitJournal.Attempt reservation = null;
        boolean reserved = false;
        boolean contacted = false;
        boolean finished = false;
        try {
            var budget = new Budget();
            List<Proof> evidence = List.copyOf(supplied);
            Observation original = observe(budget, envelope, plan, evidence, null);
            var refs = new ArrayList<>(List.of(envelope.permitId(), envelope.binding().operationId(),
                    envelope.binding().requestId(), plan.nonce()));
            for (Purpose purpose : List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION)) {
                refs.add(evidence.stream().filter(proof -> proof.purpose() == purpose).findFirst().orElseThrow().nonce());
            }
            reservation = new LabMessagePermitJournal.Attempt(refs, digest(permitFrame(envelope, plan, evidence)));
            if (!journal.reserve(reservation, original)) return Optional.empty();
            reserved = true;
            observe(budget, envelope, plan, evidence, original);
            contacted = true;
            String signature = signer.sign(envelope, plan, evidence); // one call; never retry
            var proofs = new ArrayList<>(evidence);
            proofs.add(new Proof(Purpose.PERMIT, plan.keyId(), plan.nonce(), plan.issuedAt(), plan.expiresAt(), signature));
            Observation after = observe(budget, envelope, plan, evidence, original);
            if (verifier.verify(envelope, after.permitId(), after.binding(), after.snapshot(), after.pin(), proofs)
                    != Result.VERIFIED_ENVELOPE_ONLY) throw new IllegalStateException("Lab signature denied");
            String commitment = permitCommitment(envelope, proofs);
            budget.check(original);
            // VERIFIED means verified envelope, NOT a committed admission or release.
            journal.finish(reservation, LabMessagePermitJournal.State.VERIFIED, commitment);
            finished = true;
            observe(budget, envelope, plan, evidence, original);
            return Optional.of(new Candidate(envelope, proofs, commitment));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (reserved && !finished) {
                // Even if terminal confirmation fails, the durable START blocks retries.
                try {
                    journal.finish(reservation, contacted ? LabMessagePermitJournal.State.UNKNOWN
                            : LabMessagePermitJournal.State.DENIED, "-");
                } catch (Exception ignored) {
                    // Fail closed; do not retry KMS or expose raw exception details.
                }
            }
            return Optional.empty();
        }
    }
}
