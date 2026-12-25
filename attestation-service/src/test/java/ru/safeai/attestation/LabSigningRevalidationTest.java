package ru.safeai.attestation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static ru.safeai.attestation.LabSigningRevalidation.Checkpoint.*;
import static ru.safeai.attestation.LabPersistentIntentTest.START;

/** Real signed lab commitments with deterministic independent source fixtures. */
final class LabSigningRevalidationTest {
    private static final Instant NOW = START.plusSeconds(240);
    private static int checks;
    private LabSigningRevalidationTest() { }

    private static void check(String label, boolean condition) {
        if (!condition) throw new AssertionError(label);
        checks++;
        System.out.println("PASS SIGNING REVALIDATION " + label);
    }

    private static LabSigningRevalidation attempt(LabTrustedSemanticEvidenceTest.Fixture f, AtomicLong tick) {
        return new LabSigningRevalidation(f.gate(f.crypto.clock, () -> 0), f.prepared, f.bundle,
            f.crypto.clock, tick::get);
    }

    private static void resetRound(LabTrustedSemanticEvidenceTest.Fixture f) {
        f.receipts = 0;
        f.clocks = 0;
        f.authorities = 0;
    }

    private static void orderAndBurn() throws Exception {
        var f = new LabTrustedSemanticEvidenceTest.Fixture();
        var a = attempt(f, new AtomicLong());
        int signatures = f.crypto.signs.get();
        int trustReads = f.crypto.reads.get();
        for (var stage : LabSigningRevalidation.Checkpoint.values()) {
            check("fresh " + stage, a.advance(stage));
        }
        check("four complete independent reads", f.receipts == 8 && f.authorities == 8 && f.clocks == 8
            && f.order.stream().filter("inventory"::equals).count() == 4 && f.crypto.reads.get() - trustReads == 12);
        check("no new proof or extended deadline", f.crypto.signs.get() == signatures
            && a.deadline().equals(f.prepared.expiresAt()));
        check("success is terminal", !a.advance(RESERVATION) && f.receipts == 8);

        for (var stage : new LabSigningRevalidation.Checkpoint[]{PRE_SIGN, POST_SIGN, OUTCOME_CONFIRMATION, null}) {
            var skipped = new LabTrustedSemanticEvidenceTest.Fixture();
            var invalid = attempt(skipped, new AtomicLong());
            check("invalid initial stage " + stage, !invalid.advance(stage) && skipped.order.isEmpty());
            check("invalid ordering burns attempt " + stage, !invalid.advance(RESERVATION) && skipped.order.isEmpty());
        }
        for (var stage : LabSigningRevalidation.Checkpoint.values()) {
            var repeated = new LabTrustedSemanticEvidenceTest.Fixture();
            var invalid = attempt(repeated, new AtomicLong());
            for (var prior : LabSigningRevalidation.Checkpoint.values()) {
                if (!invalid.advance(prior)) throw new AssertionError("Fixture denied");
                if (prior == stage) break;
            }
            int sourceReads = repeated.order.size();
            check("duplicate stage " + stage, !invalid.advance(stage) && repeated.order.size() == sourceReads);
        }
    }

    private static void independentFailures() throws Exception {
        for (var stage : LabSigningRevalidation.Checkpoint.values()) {
            var f = new LabTrustedSemanticEvidenceTest.Fixture();
            var a = attempt(f, new AtomicLong());
            for (var prior : LabSigningRevalidation.Checkpoint.values()) {
                if (prior == stage) break;
                if (!a.advance(prior)) throw new AssertionError("Fixture denied");
            }
            // Signature remains valid. The independent database probe alone fails.
            f.fault = "inventory";
            check("source failure at " + stage, !a.advance(stage));
            int sourceReads = f.order.size();
            f.fault = "";
            check("no resumed attempt after source recovery " + stage,
                !a.advance(stage) && f.order.size() == sourceReads);
        }
        var authority = new LabTrustedSemanticEvidenceTest.Fixture();
        var a = attempt(authority, new AtomicLong());
        check("authority initial", a.advance(RESERVATION));
        authority.authority = null;
        check("authority loss before signing", !a.advance(PRE_SIGN));

        var receipt = new LabTrustedSemanticEvidenceTest.Fixture();
        var r = attempt(receipt, new AtomicLong());
        check("receipt initial", r.advance(RESERVATION) && r.advance(PRE_SIGN));
        receipt.last = null;
        check("receipt loss after signing", !r.advance(POST_SIGN));

        var trust = new LabTrustedSemanticEvidenceTest.Fixture();
        var unavailable = new java.util.concurrent.atomic.AtomicBoolean();
        trust.trust = trust.crypto.reader(() -> {
            if (unavailable.get()) throw new IOException("fixture");
            return trust.crypto.signed;
        }, () -> (trust.crypto.pin.deploymentId() + "\n" + trust.crypto.pin.revision() + "\n"
            + trust.crypto.pin.snapshotSha256() + "\n").getBytes(StandardCharsets.US_ASCII));
        var t = attempt(trust, new AtomicLong());
        check("trust initial", t.advance(RESERVATION) && t.advance(PRE_SIGN) && t.advance(POST_SIGN));
        unavailable.set(true);
        check("loss of independent trust before confirmation", !t.advance(OUTCOME_CONFIRMATION));
    }

    private static void clockBounds() throws Exception {
        var prior = new LabTrustedSemanticEvidenceTest.Fixture();
        var limited = new LabSigningRevalidation(prior.gate(prior.crypto.clock, () -> 0), prior.prepared,
            prior.bundle, prior.crypto.clock, () -> 0, NOW.plusSeconds(1));
        check("prior admission deadline retained", limited.advance(RESERVATION) && limited.deadline().equals(NOW.plusSeconds(1)));
        prior.crypto.clock.now = NOW.plusSeconds(1);
        check("prior admission cannot be renewed", !limited.advance(PRE_SIGN));
        var oversized = new LabTrustedSemanticEvidenceTest.Fixture();
        var bounded = new LabSigningRevalidation(oversized.gate(oversized.crypto.clock, () -> 0), oversized.prepared,
            oversized.bundle, oversized.crypto.clock, () -> 0, Instant.MAX);
        check("external ceiling cannot extend prepared expiry", bounded.advance(RESERVATION)
            && bounded.deadline().equals(oversized.prepared.expiresAt()));

        var f = new LabTrustedSemanticEvidenceTest.Fixture();
        var shortened = LabTrustedSemanticEvidenceTest.shorten(f, NOW.plusSeconds(1));
        var a = new LabSigningRevalidation(f.gate(f.crypto.clock, () -> 0), f.prepared, shortened,
            f.crypto.clock, () -> 0);
        check("shorter signed window retained", a.advance(RESERVATION) && a.deadline().equals(NOW.plusSeconds(1)));
        f.last = f.receiptAt(NOW.plusSeconds(1));
        check("receipt server cannot overrun retained deadline", !a.advance(PRE_SIGN));

        var backend = new LabTrustedSemanticEvidenceTest.Fixture();
        var b = new LabSigningRevalidation(backend.gate(backend.crypto.clock, () -> 0), backend.prepared,
            LabTrustedSemanticEvidenceTest.shorten(backend, NOW.plusSeconds(1)), backend.crypto.clock, () -> 0);
        check("Backend shorter window retained", b.advance(RESERVATION));
        resetRound(backend);
        backend.after = NOW.plusSeconds(1);
        check("Backend server cannot overrun retained deadline", !b.advance(PRE_SIGN));

        var dbReceipt = new LabTrustedSemanticEvidenceTest.Fixture();
        dbReceipt.last = dbReceipt.receiptAt(NOW.plusSeconds(2));
        var c = attempt(dbReceipt, new AtomicLong());
        check("first receipt server sample", c.advance(RESERVATION));
        resetRound(dbReceipt);
        dbReceipt.last = dbReceipt.receiptAt(NOW.plusSeconds(1));
        check("receipt server rollback between checks", !c.advance(PRE_SIGN));

        var dbBackend = new LabTrustedSemanticEvidenceTest.Fixture();
        dbBackend.after = NOW.plusSeconds(2);
        var d = attempt(dbBackend, new AtomicLong());
        check("first Backend server sample", d.advance(RESERVATION));
        resetRound(dbBackend);
        dbBackend.after = NOW.plusSeconds(1);
        check("Backend server rollback between checks", !d.advance(PRE_SIGN));

        var wall = new LabTrustedSemanticEvidenceTest.Fixture();
        var e = attempt(wall, new AtomicLong());
        check("initial wall clock", e.advance(RESERVATION));
        wall.crypto.clock.now = NOW.minusNanos(1);
        check("wall rollback denied", !e.advance(PRE_SIGN));

        var expiry = new LabTrustedSemanticEvidenceTest.Fixture();
        var g = attempt(expiry, new AtomicLong());
        check("initial expiry", g.advance(RESERVATION));
        expiry.crypto.clock.now = g.deadline();
        check("deadline equality denied", !g.advance(PRE_SIGN));

        var negativeTick = new LabTrustedSemanticEvidenceTest.Fixture();
        var tick = new AtomicLong(100);
        var h = attempt(negativeTick, tick);
        check("initial monotonic tick", h.advance(RESERVATION));
        tick.decrementAndGet();
        check("monotonic rollback denied", !h.advance(PRE_SIGN));

        var elapsed = new LabTrustedSemanticEvidenceTest.Fixture();
        var monotonic = new AtomicLong();
        var i = attempt(elapsed, monotonic);
        check("initial monotonic window", i.advance(RESERVATION));
        monotonic.set(java.time.Duration.between(NOW, i.deadline()).toNanos());
        check("frozen wall clock cannot extend elapsed deadline", !i.advance(PRE_SIGN));

        var interrupted = new LabTrustedSemanticEvidenceTest.Fixture();
        var j = attempt(interrupted, new AtomicLong());
        try {
            Thread.currentThread().interrupt();
            check("interruption preserved", !j.advance(RESERVATION) && Thread.currentThread().isInterrupted());
        } finally {
            check("interruption cleared", Thread.interrupted());
        }
        check("interrupted attempt remains burned", !j.advance(RESERVATION));
    }

    private static void phaseBounds() throws Exception {
        var before = new LabTrustedSemanticEvidenceTest.Fixture();
        var a = new LabSigningRevalidation(before.gate(before.crypto.clock, () -> 0), before.prepared,
            before.bundle, java.time.Clock.fixed(before.prepared.issuedAt().minusNanos(1), java.time.ZoneOffset.UTC), () -> 0);
        check("before issuance denied", !a.advance(RESERVATION));
        var clock = new LabTrustedSemanticEvidenceTest.Fixture();
        var b = new LabSigningRevalidation(clock.gate(clock.crypto.clock, () -> 0), clock.prepared, clock.bundle,
            java.time.Clock.fixed(NOW.minusNanos(1), java.time.ZoneOffset.UTC), () -> 0);
        check("observation later than checkpoint completion denied", !b.advance(RESERVATION));
        var reversed = new LabTrustedSemanticEvidenceTest.Fixture();
        var c = new LabSigningRevalidation(reversed.gate(reversed.crypto.clock, () -> 0), reversed.prepared,
            reversed.bundle, java.time.Clock.fixed(NOW.plusNanos(1), java.time.ZoneOffset.UTC), () -> 0);
        check("observation predates checkpoint denied", !c.advance(RESERVATION));
        var ticks = new LabTrustedSemanticEvidenceTest.Fixture();
        var counter = new AtomicLong();
        var d = new LabSigningRevalidation(ticks.gate(ticks.crypto.clock, () -> 0), ticks.prepared,
            ticks.bundle, ticks.crypto.clock, counter::getAndDecrement);
        check("negative duration within checkpoint denied", !d.advance(RESERVATION));
        for (boolean receipt : new boolean[]{true, false}) {
            var f = new LabTrustedSemanticEvidenceTest.Fixture();
            Instant ceiling = NOW.plusSeconds(1);
            if (receipt) f.last = f.receiptAt(ceiling.minusNanos(2_000));
            else f.after = ceiling.minusNanos(2_000);
            var phased = new AtomicLong();
            var e = new LabSigningRevalidation(f.gate(f.crypto.clock, () -> 0), f.prepared,
                LabTrustedSemanticEvidenceTest.shorten(f, ceiling), f.crypto.clock, () -> phased.getAndAdd(1_000));
            check("checkpoint tail reaches " + (receipt ? "receipt" : "Backend") + " deadline", !e.advance(RESERVATION));
        }
    }

    private static void signingBoundary() throws Exception {
        var before = new LabTrustedSemanticEvidenceTest.Fixture();
        var a = attempt(before, new AtomicLong());
        check("pre-sign probe reserved", a.advance(RESERVATION));
        before.fault = "inventory";
        var signer = java.security.Signature.getInstance("Ed25519");
        var key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] challenge = "SAFEAI_LAB_REVALIDATION_FIXTURE_V1".getBytes(StandardCharsets.US_ASCII);
        int calls = 0;
        if (a.advance(PRE_SIGN)) {
            signer.initSign(key.getPrivate());
            signer.update(challenge);
            signer.sign();
            calls++;
        }
        check("pre-sign denial prevents diagnostic signature", calls == 0);
        var after = new LabTrustedSemanticEvidenceTest.Fixture();
        var b = attempt(after, new AtomicLong());
        check("diagnostic signing prerequisites", b.advance(RESERVATION) && b.advance(PRE_SIGN));
        signer.initSign(key.getPrivate());
        signer.update(challenge);
        byte[] signature = signer.sign();
        calls++;
        signer.initVerify(key.getPublic());
        signer.update(challenge);
        check("diagnostic signature verified locally", calls == 1 && signer.verify(signature));
        after.fault = "inventory";
        check("post-sign loss prevents confirmation despite valid signature",
            !b.advance(POST_SIGN) && !b.advance(OUTCOME_CONFIRMATION) && calls == 1);
    }

    private static void concurrentStage() throws Exception {
        var f = new LabTrustedSemanticEvidenceTest.Fixture();
        var a = attempt(f, new AtomicLong());
        var start = new CountDownLatch(1);
        var acceptances = new AtomicInteger();
        Runnable task = () -> {
            try {
                start.await();
                if (a.advance(RESERVATION)) acceptances.incrementAndGet();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        };
        var first = Thread.ofVirtual().start(task);
        var second = Thread.ofVirtual().start(task);
        start.countDown();
        first.join();
        second.join();
        check("exactly one concurrent stage", acceptances.get() == 1 && f.receipts == 2);
        check("duplicate race burns attempt before signing", !a.advance(PRE_SIGN) && f.receipts == 2);
    }

    static int runChecks() throws Exception {
        checks = 0;
        orderAndBurn();
        independentFailures();
        clockBounds();
        phaseBounds();
        signingBoundary();
        concurrentStage();
        System.out.println("SIGNING REVALIDATION JAVA PASS: " + checks + " checks; ordered fresh sources; no PERMIT");
        return checks;
    }

    public static void main(String[] args) throws Exception { runChecks(); }
}
