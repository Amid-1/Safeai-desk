package ru.safeai.gateway.erasure;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageExecutionWorker.Outcome;

/**
 * One dispatch, with the operation and its evidence fixed at construction. A second
 * caller cannot infer the first caller's outcome. Only the durable ledger prevents
 * replay from another job or process. Recovery has no execution capability.
 */
final class MessageWorkerJob {
    private final AtomicReference<Supplier<Outcome>> pending;

    private MessageWorkerJob(Supplier<Outcome> action) {
        pending = new AtomicReference<>(action);
    }

    static MessageWorkerJob execute(MessageExecutionWorker worker, Envelope envelope, List<Proof> proofs) {
        Objects.requireNonNull(worker);
        Objects.requireNonNull(envelope);
        var evidence = List.copyOf(proofs);
        return new MessageWorkerJob(() -> worker.dispatch(envelope, evidence));
    }

    static MessageWorkerJob reconcile(MessageTrustGuard trust, Envelope envelope, List<Proof> proofs) {
        Objects.requireNonNull(trust);
        Objects.requireNonNull(envelope);
        var evidence = List.copyOf(proofs);
        return new MessageWorkerJob(() -> trust.reconcile(envelope, evidence)
                ? Outcome.LOCAL_CONTENT_MASKED : Outcome.UNKNOWN);
    }

    Outcome run() {
        var action = pending.getAndSet(null);
        if (action == null || Thread.currentThread().isInterrupted()) return Outcome.UNKNOWN;
        return action.get();
    }
}
