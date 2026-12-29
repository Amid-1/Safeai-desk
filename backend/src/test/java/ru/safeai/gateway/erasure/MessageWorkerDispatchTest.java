package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageExecutionResourceReader.*;
import static ru.safeai.gateway.erasure.MessageExecutionWorker.Outcome.*;
import static ru.safeai.gateway.erasure.MessageIdentityChecks.id;

class MessageWorkerDispatchTest {
    @TempDir Path temp;
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");

    private static final class TestClock extends Clock {
        private Instant time = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(time, zone); }
        @Override public Instant instant() { return time; }
    }

    private final class Trial implements MessageExecutionWorker.Transaction {
        final TestClock clock = new TestClock();
        final MessageTrustChecks.Fixture fixture;
        final MessageExecutionWorker worker;
        final CountDownLatch locked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger measurements = new AtomicInteger();
        boolean waitForRelease, failReservationRead, refuse, loseCommit, interrupt, changeApproval;
        Instant onApply = NOW;
        int reads, opens, applies, commits, closes;

        Trial() throws Exception {
            Resource resource = new Resource(new Selector(id(5), id(7), id(8), Scope.MESSAGE_CONTENT), id(6),
                    new MessageExecutionResourceReader.Versions(2, 4, 7, 8, 9, 10, 11),
                    new Dependencies(null, 0, 0, 0, 0, 0, 0, false), "11".repeat(32));
            var binding = new Binding(id(1), id(2), id(3), id(4), id(5), id(6), id(7), id(8),
                    Scope.MESSAGE_CONTENT, id(9), id(10),
                    new MessageExecutionPermitVerifier.Versions(1, 2, 3, 4, 5, 6, 7, 8, 9, 10),
                    "22".repeat(32), MessageExecutionWorker.manifest(resource), "33".repeat(32));
            fixture = new MessageTrustChecks.Fixture(temp, binding, id(20), NOW);
            var e = fixture.envelope;
            var identity = MessageIdentityChecks.fixture(binding, e.permitId(), e.issuedAt(), e.expiresAt(), NOW);
            var trust = fixture.guard(operation -> fixture.receipt, () -> {
                // Initial validation, then the two reads on either side of the durable reserve.
                if (measurements.incrementAndGet() == 3 && failReservationRead) throw new SQLException();
                return fixture.measured;
            });
            worker = new MessageExecutionWorker(binding.deploymentId(), clock, trust, identity,
                    (candidate, digest, commitment) -> candidate.equals(e)
                            && commitment.equals(permitCommitment(e, fixture.proofs)),
                    operation -> {
                        assertEquals(binding.operationId(), operation);
                        reads++;
                        Instant approved = NOW.minusSeconds(changeApproval && reads == 3 ? 3 : 2);
                        return Optional.of(new MessageReviewReader.Observation(binding, e.permitId(),
                                resource.privateDigest(), 11, approved, NOW, NOW.plusSeconds(60)));
                    }, key -> {
                        assertEquals(resource.selector(), key);
                        return Optional.of(new Observation(resource, NOW));
                    }, (envelope, evidence) -> {
                        assertEquals(fixture.proofs, evidence);
                        opens++;
                        return this;
                    });
        }

        MessageWorkerJob job() {
            return MessageWorkerJob.execute(worker, fixture.envelope, fixture.proofs);
        }

        @Override public boolean lock() throws InterruptedException {
            locked.countDown();
            if (waitForRelease) assertTrue(release.await(5, TimeUnit.SECONDS));
            return !refuse;
        }

        @Override public boolean apply() throws InterruptedException {
            applies++;
            if (interrupt) throw new InterruptedException();
            clock.time = onApply;
            return true;
        }

        @Override public void commit() throws Exception {
            commits++;
            fixture.committed();
            if (loseCommit) throw new SQLException();
        }

        @Override public void close() {
            closes++;
        }
    }

    @Test void concurrentDispatchUsesOneTransaction() throws Exception {
        var t = new Trial();
        t.waitForRelease = true;
        var evidence = new ArrayList<>(t.fixture.proofs);
        var job = MessageWorkerJob.execute(t.worker, t.fixture.envelope, evidence);
        evidence.clear();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var owner = pool.submit(job::run);
            try {
                assertTrue(t.locked.await(5, TimeUnit.SECONDS));
                assertEquals(UNKNOWN, pool.submit(job::run).get(3, TimeUnit.SECONDS));
            } finally {
                t.release.countDown();
            }
            assertEquals(LOCAL_CONTENT_MASKED, owner.get(5, TimeUnit.SECONDS));
        }
        assertEquals(UNKNOWN, job.run());
        assertEquals(3, t.reads);
        assertEquals(1, t.opens);
        assertEquals(1, t.applies);
        assertEquals(1, t.commits);
        assertEquals(1, t.closes);
    }

    @Test void ambiguousReservationDoesNotRetry() throws Exception {
        var t = new Trial();
        t.failReservationRead = true;
        var job = t.job();
        assertEquals(UNKNOWN, job.run());
        assertEquals(3, t.measurements.get());
        t.failReservationRead = false;
        assertEquals(UNKNOWN, job.run());
        assertEquals(3, t.measurements.get());
        assertFalse(t.fixture.reserve());
        assertEquals(UNKNOWN, t.job().run());
        assertEquals(0, t.opens);
    }

    @Test void clockRollbackAndInterruptBlockCommit() throws Exception {
        for (var now : List.of(NOW.minusNanos(1), NOW.plusSeconds(10), NOW)) {
            var t = new Trial();
            t.onApply = now;
            t.interrupt = now.equals(NOW);
            try {
                assertEquals(DENIED, t.job().run());
                assertEquals(t.interrupt, Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertEquals(1, t.applies);
            assertEquals(0, t.commits);
            assertEquals(1, t.closes);
            assertFalse(t.fixture.reserve());
        }
    }

    @Test void recoveryUsesOnlyHistoricalEvidence() throws Exception {
        var t = new Trial();
        t.loseCommit = true;
        var f = t.fixture;
        assertEquals(UNKNOWN, t.job().run());
        f.revoke();
        var receipt = f.receipt;
        f.receipt = null;
        var recovery = MessageWorkerJob.reconcile(f.guard(), f.envelope, f.proofs);
        assertEquals(UNKNOWN, recovery.run());
        f.receipt = receipt;
        assertEquals(UNKNOWN, recovery.run());
        assertEquals(LOCAL_CONTENT_MASKED, MessageWorkerJob.reconcile(f.guard(), f.envelope, f.proofs).run());
        assertEquals(3, t.reads);
        assertEquals(1, t.opens);
        assertEquals(1, t.commits);
    }

    @Test void invalidInputAndRefusalConsumeJob() throws Exception {
        var t = new Trial();
        var bad = MessageWorkerJob.execute(t.worker, t.fixture.envelope, List.of());
        assertEquals(DENIED, bad.run());
        assertEquals(UNKNOWN, bad.run());
        assertEquals(0, t.reads);
        t.refuse = true;
        var denied = t.job();
        assertEquals(DENIED, denied.run());
        t.refuse = false;
        assertEquals(UNKNOWN, denied.run());
        assertEquals(1, t.opens);
        assertEquals(0, t.applies);
        assertEquals(1, t.closes);

        var changed = new Trial();
        changed.changeApproval = true;
        assertEquals(DENIED, changed.job().run());
        assertEquals(1, changed.applies);
        assertEquals(0, changed.commits);
        assertEquals(1, changed.closes);
    }
}
