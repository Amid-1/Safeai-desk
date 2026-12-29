package ru.safeai.gateway.erasure;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageExecutionResourceReader.*;

/**
 * Coordinator without runtime registration. MessageWorkerJob owns a single request.
 * The SQL entry point is installed only in the disposable integration lab.
 * A reservation cannot be released. UNKNOWN permits observation only.
 */
final class MessageExecutionWorker {
    enum Outcome { DENIED, UNKNOWN, LOCAL_CONTENT_MASKED }

    interface Transaction extends AutoCloseable {
        boolean lock() throws Exception;
        boolean apply() throws Exception;
        void commit() throws Exception;
        @Override void close() throws java.sql.SQLException; // rollback unless commit acknowledged
    }

    @FunctionalInterface interface Transactions {
        Transaction open(Envelope envelope, List<Proof> proofs) throws Exception;
    }

    /** Fresh committed publisher and VERIFIED outcome, independent of the worker transaction. */
    @FunctionalInterface interface Issuance {
        boolean current(Envelope e, String frameDigest, String commitment) throws Exception;
    }

    private final Issuance issuance;
    private final UUID deployment;
    private final Clock clock;
    private final MessageTrustGuard trust;
    private final MessageIdentityAuthority identity;
    private final Function<UUID, Optional<MessageReviewReader.Observation>> reviews;
    private final Function<Selector, Optional<Observation>> resources;
    private final Transactions transactions;

    MessageExecutionWorker(UUID deployment, Clock clock, MessageTrustGuard trust,
                           MessageIdentityAuthority identity, Issuance issuance,
                           Function<UUID, Optional<MessageReviewReader.Observation>> reviews,
                           Function<Selector, Optional<Observation>> resources, Transactions transactions) {
        this.deployment = Objects.requireNonNull(deployment);
        this.clock = Objects.requireNonNull(clock);
        this.trust = Objects.requireNonNull(trust);
        this.identity = Objects.requireNonNull(identity);
        this.issuance = Objects.requireNonNull(issuance);
        this.reviews = Objects.requireNonNull(reviews);
        this.resources = Objects.requireNonNull(resources);
        this.transactions = Objects.requireNonNull(transactions);
    }

    // The resource commitment already covers all IDs, content, policy, epochs and the
    // dependency graph. This distinct domain is specific to the no-dependency profile.
    static String manifest(Resource resource) {
        if (resource.dependencies().requiresDependencyReview()
                || resource.selector().scope() != Scope.MESSAGE_CONTENT) {
            throw new IllegalArgumentException("Unsupported dependency graph");
        }
        try {
            return digest(("SAFEAI_LOCAL_MESSAGE_NO_DEPENDENCIES_V1\n" + resource.privateDigest())
                    .getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    Outcome execute(Envelope envelope, List<Proof> evidence) {
        return attempt(envelope, evidence, false);
    }

    // The guard returns false on both a rejected reservation and a lost acknowledgement.
    // Isolated dispatch cannot promise that the external ledger remains untouched.
    Outcome dispatch(Envelope envelope, List<Proof> evidence) {
        return attempt(envelope, evidence, true);
    }

    private Outcome attempt(Envelope envelope, List<Proof> evidence, boolean isolated) {
        boolean commitStarted = false;
        try {
            var budget = new Budget(envelope);
            var proofs = List.copyOf(evidence);
            if (proofs.size() != Purpose.values().length) return Outcome.DENIED;
            var initial = validate(envelope, proofs, budget);
            var review = initial.review();
            if (!trust.reserve(envelope, review.permitId(), review.binding(), proofs)) {
                return isolated ? Outcome.UNKNOWN : Outcome.DENIED;
            }
            budget.now();
            try (Transaction tx = transactions.open(envelope, proofs)) {
                budget.now();
                if (!tx.lock()) return Outcome.DENIED;
                var locked = validate(envelope, proofs, budget);
                if (!locked.consistentWith(initial)) return Outcome.DENIED;
                budget.now();
                if (!tx.apply()) return Outcome.DENIED;
                // Separate connections still see the committed pre-image. Negative
                // predicates must be protected by the same transaction until COMMIT.
                if (!validate(envelope, proofs, budget).consistentWith(locked)) return Outcome.DENIED;
                budget.now();
                commitStarted = true;
                tx.commit();
            }
            budget.now();
            if (!trust.confirm(envelope, proofs)) return Outcome.UNKNOWN;
            budget.now();
            return Outcome.LOCAL_CONTENT_MASKED;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return commitStarted ? Outcome.UNKNOWN : Outcome.DENIED;
        }
    }

    Outcome reconcile(Envelope envelope, List<Proof> proofs) {
        if (envelope == null || !deployment.equals(envelope.binding().deploymentId())) return Outcome.UNKNOWN;
        return trust.reconcile(envelope, proofs) ? Outcome.LOCAL_CONTENT_MASKED : Outcome.UNKNOWN;
    }

    // A new observation can advance its read time, but may not silently replace the
    // approved interval, role catalog epoch or resource while the binding stays fixed.
    private record Check(MessageReviewReader.Observation review, Observation source) {
        boolean consistentWith(Check previous) {
            return review.approvedAt().equals(previous.review.approvedAt())
                    && review.expiresAt().equals(previous.review.expiresAt())
                    && review.roleCatalogEpoch() == previous.review.roleCatalogEpoch()
                    && source.resource().equals(previous.source.resource())
                    && !review.observedAt().isBefore(previous.review.observedAt())
                    && !source.observedAt().isBefore(previous.source.observedAt());
        }
    }

    private Check validate(Envelope e, List<Proof> proofs, Budget budget) throws Exception {
        budget.now();
        var decision = reviews.apply(e.binding().operationId()).orElseThrow();
        var b = decision.binding();
        if (!b.equals(e.binding()) || !decision.permitId().equals(e.permitId())
                || e.issuedAt().isBefore(decision.approvedAt())
                || e.expiresAt().isAfter(decision.expiresAt())) throw new IllegalStateException();
        var observed = resources.apply(new Selector(b.tenantId(), b.chatId(), b.messageId(), b.scope())).orElseThrow();
        if (!b.manifestDigest().equals(manifest(observed.resource()))
                || !identity.current(b, decision.permitId(), e.issuedAt(), e.expiresAt(), budget.now())
                || !trust.current(e, decision.permitId(), b, proofs)) throw new IllegalStateException();
        var permit = proofs.stream().filter(p -> p.purpose()==Purpose.PERMIT).findFirst().orElseThrow();
        var plan = new PermitPlan(permit.keyId(),permit.nonce(),permit.issuedAt(),permit.expiresAt());
        var evidence = proofs.stream().filter(p -> p.purpose()!=Purpose.PERMIT).toList();
        if (!issuance.current(e, digest(permitFrame(e,plan,evidence)), permitCommitment(e,proofs))) {
            throw new IllegalStateException();
        }
        Instant now = budget.now();
        if (!decision.matches(observed.resource(), now) || observed.observedAt().isAfter(now.plusSeconds(1))
                || !now.isBefore(observed.observedAt().plusSeconds(5))) throw new IllegalStateException();
        return new Check(decision, observed);
    }

    private final class Budget {
        private final long tick = System.nanoTime();
        private final Instant start = clock.instant();
        private final Instant deadline;
        private Instant last = start;

        Budget(Envelope e) {
            if (!deployment.equals(e.binding().deploymentId()) || start.isBefore(e.issuedAt())) {
                throw new IllegalStateException();
            }
            deadline = e.expiresAt();
        }

        Instant now() {
            Instant wall = clock.instant();
            long elapsed = System.nanoTime() - tick;
            if (Thread.currentThread().isInterrupted() || wall.isBefore(last)
                    || elapsed < 0 || elapsed >= 10_000_000_000L || !wall.isBefore(start.plusSeconds(10))
                    || !wall.isBefore(deadline) || !start.plusNanos(elapsed).isBefore(deadline)) {
                throw new IllegalStateException();
            }
            last = wall;
            return wall;
        }
    }
}
