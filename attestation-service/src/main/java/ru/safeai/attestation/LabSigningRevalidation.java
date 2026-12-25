package ru.safeai.attestation;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * 3d.5: ordered, fail-closed lab revalidation of one retained candidate.
 * This is a read-only diagnostic gate, not a reservation, signer, durable
 * replay barrier, credential or permission to release an execution PERMIT.
 */
final class LabSigningRevalidation {
    enum Checkpoint { RESERVATION, PRE_SIGN, POST_SIGN, OUTCOME_CONFIRMATION }

    private final LabTrustedSemanticEvidence semantic;
    private final LabSourceEvidenceV3.Prepared prepared;
    private final LabCryptographicEvidenceV3.Bundle bundle;
    private final Clock clock;
    private final LongSupplier ticks;

    private Checkpoint next = Checkpoint.RESERVATION;
    private boolean terminal;
    private Instant deadline;
    private Instant startWall;
    private Instant lastWall;
    private Instant lastReceipt;
    private Instant lastBackend;
    private long startTick;
    private long lastTick;

    LabSigningRevalidation(LabTrustedSemanticEvidence semantic, LabSourceEvidenceV3.Prepared prepared,
                           LabCryptographicEvidenceV3.Bundle bundle, Clock clock, LongSupplier ticks) {
        this(semantic, prepared, bundle, clock, ticks, prepared.expiresAt());
    }

    LabSigningRevalidation(LabTrustedSemanticEvidence semantic, LabSourceEvidenceV3.Prepared prepared,
                           LabCryptographicEvidenceV3.Bundle bundle, Clock clock, LongSupplier ticks,
                           Instant ceiling) {
        this.semantic = Objects.requireNonNull(semantic);
        this.prepared = Objects.requireNonNull(prepared);
        this.bundle = Objects.requireNonNull(bundle);
        this.clock = Objects.requireNonNull(clock);
        this.ticks = Objects.requireNonNull(ticks);
        this.deadline = prepared.expiresAt().isBefore(Objects.requireNonNull(ceiling)) ? prepared.expiresAt() : ceiling;
    }

    /** Each checkpoint independently rereads all semantic sources. No cached success. */
    synchronized boolean advance(Checkpoint checkpoint) {
        if (terminal || checkpoint != next) return deny();
        try {
            long beforeTick = ticks.getAsLong();
            Instant before = clock.instant();
            if (startWall == null) {
                startWall = before;
                lastWall = before;
                startTick = beforeTick;
                lastTick = beforeTick;
            }
            if (!within(before, beforeTick)) return deny();

            var fresh = semantic.verify(prepared, bundle, deadline).orElseThrow();
            deadline = fresh.deadline(); // verify() applied the previous ceiling even to DB clocks.
            Instant end = clock.instant();
            long endTick = ticks.getAsLong();
            // The two database clock sequences are separate: compare each
            // only with its own previous sample, never with the other server.
            if (fresh.checkedAt().isBefore(before) || end.isBefore(fresh.checkedAt())
                || (lastReceipt != null && fresh.receiptCheckedAt().isBefore(lastReceipt))
                || (lastBackend != null && fresh.backendCheckedAt().isBefore(lastBackend))
                || endTick - beforeTick < 0 || !within(end, endTick)) return deny();
            long phaseElapsed = endTick - beforeTick;
            if (!fresh.receiptCheckedAt().plusNanos(phaseElapsed).plusNanos(1_000).isBefore(deadline)
                || !fresh.backendCheckedAt().plusNanos(phaseElapsed).plusNanos(1_000).isBefore(deadline)) return deny();

            lastWall = end;
            lastTick = endTick;
            lastReceipt = fresh.receiptCheckedAt();
            lastBackend = fresh.backendCheckedAt();
            switch (checkpoint) {
                case RESERVATION -> next = Checkpoint.PRE_SIGN;
                case PRE_SIGN -> next = Checkpoint.POST_SIGN;
                case POST_SIGN -> next = Checkpoint.OUTCOME_CONFIRMATION;
                case OUTCOME_CONFIRMATION -> terminal = true;
            }
            return true;
        } catch (RuntimeException failure) {
            return deny();
        }
    }

    synchronized Instant deadline() { return deadline; }

    private boolean within(Instant now, long tick) {
        long elapsed = tick - startTick;
        return !Thread.currentThread().isInterrupted() && !now.isBefore(lastWall)
            && !now.isBefore(prepared.issuedAt()) && now.isBefore(deadline)
            && elapsed >= 0 && tick - lastTick >= 0 && startWall.plusNanos(elapsed).isBefore(deadline);
    }

    private boolean deny() {
        terminal = true;
        return false;
    }
}
