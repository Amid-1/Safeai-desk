package ru.safeai.attestation;

import ru.safeai.attestation.LabCryptographicEvidenceV3.Bundle;
import ru.safeai.attestation.LabCryptographicEvidenceV3.Proof;
import ru.safeai.attestation.LabCryptographicEvidenceV3.Statement;
import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static ru.safeai.attestation.LabPersistentIntentTest.START;

/** Real Ed25519; deterministic independent source fixtures; no PERMIT. */
final class LabTrustedSemanticEvidenceTest {
    private static final Instant NOW = START.plusSeconds(240);
    private static final List<String> ORDER = List.of("receipt1", "clock1", "authority1",
        "inventory", "authority2", "clock2", "receipt2");
    private static int checks;
    private LabTrustedSemanticEvidenceTest() { }

    private static void check(String label, boolean condition) {
        if (!condition) throw new AssertionError(label);
        checks++;
        System.out.println("PASS TRUSTED SEMANTIC EVIDENCE " + label);
    }

    private static final class Fixture implements LabIndependentAdmission.Sources {
        final LabCryptographicEvidenceV3Test.Fixture crypto = new LabCryptographicEvidenceV3Test.Fixture();
        final LabSourceEvidenceV3.Prepared prepared = crypto.prepared();
        final Bundle bundle = crypto.collect(prepared, crypto.trust).orElseThrow();
        final JdbcCommittedReceiptReader.Observation receipt = new JdbcCommittedReceiptReader.Observation(
            prepared.receipt(), prepared.intent().state().pair(), START, NOW, NOW, NOW, prepared.expiresAt());
        final List<String> order = new ArrayList<>();
        IndependentTrustReader trust = crypto.trust;
        JdbcCommittedReceiptReader.Observation first = receipt, last = receipt;
        ChatExecutionAuthorityReader.Observation authority = crypto.data.authority();
        JdbcInventorySource.Observation inventory = crypto.data.observation;
        Instant after = NOW;
        String fault = "";
        boolean interrupt;
        int receipts, clocks, authorities;

        Fixture() throws Exception { }

        private void record(String name) throws Exception {
            order.add(name);
            if (name.equals(fault)) {
                if (interrupt) throw new InterruptedException("fixture");
                throw new SQLException("fixture");
            }
        }

        @Override public Optional<JdbcCommittedReceiptReader.Observation> receipt(LabSourceEvidenceV3.Prepared input) throws Exception {
            if (input != prepared) throw new AssertionError("Original candidate required");
            record("receipt" + ++receipts);
            return Optional.ofNullable(receipts == 1 ? first : last);
        }

        @Override public Optional<ChatExecutionAuthorityReader.Observation> authority(Binding b) throws Exception {
            if (!b.equals(prepared.intent().state().binding())) throw new AssertionError("Wrong authority scope");
            record("authority" + ++authorities);
            return Optional.ofNullable(authority);
        }

        @Override public Optional<JdbcInventorySource.Observation> inventory(Binding b) throws Exception {
            if (!b.equals(prepared.intent().state().binding())) throw new AssertionError("Wrong inventory scope");
            record("inventory");
            return Optional.ofNullable(inventory);
        }

        @Override public Instant backendNow() throws Exception {
            record("clock" + ++clocks);
            return clocks == 1 ? NOW : after;
        }

        LabTrustedSemanticEvidence gate(Clock clock, LongSupplier ticks) {
            return new LabTrustedSemanticEvidence(new LabIndependentAdmission(this, crypto.clock, () -> 0),
                trust, clock, ticks);
        }

        Optional<LabTrustedSemanticEvidence.Observation> verify(Bundle input) {
            return gate(crypto.clock, () -> 0).verify(prepared, input);
        }

        JdbcCommittedReceiptReader.Observation receiptAt(Instant dbTime) {
            return new JdbcCommittedReceiptReader.Observation(receipt.receipt(), receipt.identity(), receipt.registeredAt(),
                receipt.observedAt(), dbTime, receipt.completedAt(), receipt.deadline());
        }
    }

    private static String pinBytes(ExternalPin p) {
        return p.deploymentId() + "\n" + p.revision() + "\n" + p.snapshotSha256() + "\n";
    }

    /** Exercise a legitimate narrower signed window without changing the registered candidate. */
    private static Bundle shorten(Fixture f, Instant expiry) throws Exception {
        var proofs = new ArrayList<Proof>();
        String previous = "0".repeat(64);
        for (var original : f.bundle.proofs()) {
            var s = original.statement();
            var statement = new Statement(s.purpose(), s.keyId(), s.operation(), s.reference(), s.pin(),
                s.candidateDigest(), previous, s.issuedAt(), expiry);
            String signature = f.crypto.signer(s.purpose()).sign(statement);
            proofs.add(new Proof(statement, signature));
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                byte[] canonical = statement.bytes();
                out.writeUTF("SAFEAI_LAB_SOURCE_EVIDENCE_V3_CHAIN_LINK_V1");
                out.writeInt(canonical.length);
                out.write(canonical);
                out.write(HexFormat.of().parseHex(signature));
            }
            previous = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(buffer.toByteArray()));
        }
        return new Bundle(proofs);
    }

    private static Bundle damaged(Bundle bundle, int index) {
        var proofs = new ArrayList<>(bundle.proofs());
        var proof = proofs.get(index);
        String signature = proof.signatureHex();
        proofs.set(index, new Proof(proof.statement(), (signature.startsWith("0") ? "1" : "0") + signature.substring(1)));
        return new Bundle(proofs);
    }

    private static void validAndInvalidProofs() throws Exception {
        var f = new Fixture();
        int reads = f.crypto.reads.get(), pins = f.crypto.pinReads.get(), signs = f.crypto.signs.get();
        var result = f.verify(f.bundle).orElseThrow();
        check("exact original candidate and bundle retained", result.prepared() == f.prepared && result.bundle() == f.bundle);
        check("fresh database source order", f.order.equals(ORDER));
        check("fresh trust after cryptographic and source checks", f.crypto.reads.get() - reads == 3
            && f.crypto.pinReads.get() - pins == 6);
        check("no signing or permit purpose", f.crypto.signs.get() == signs && f.bundle.proofs().stream()
            .map(p -> p.statement().purpose()).toList().equals(List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION)));
        check("original window and exact receipt", result.checkedAt().equals(NOW)
            && result.deadline().equals(f.prepared.expiresAt()) && result.window().deadline().equals(result.deadline())
            && result.window().matchesQuery(f.prepared.handoff().envelope(), f.prepared.receipt(),
                f.prepared.intent().state(), NOW, result.deadline(), NOW));
        check("retained window cannot reopen", !result.window().matchesQuery(f.prepared.handoff().envelope(),
            f.prepared.receipt(), f.prepared.intent().state(), NOW, result.deadline().plusNanos(1), NOW));

        var shorter = new Fixture();
        Instant expiry = NOW.plusSeconds(5);
        var shortBundle = shorten(shorter, expiry);
        var narrow = shorter.verify(shortBundle).orElseThrow();
        check("valid shorter proof deadline retained", narrow.deadline().equals(expiry) && narrow.window().deadline().equals(expiry));
        check("shorter proof deadline cannot be widened", !narrow.window().matchesQuery(shorter.prepared.handoff().envelope(),
            shorter.prepared.receipt(), shorter.prepared.intent().state(), NOW, expiry.plusNanos(1), NOW));

        for (int i = 0; i < 3; i++) {
            var tamper = new Fixture();
            check("tampered role " + i + " denied before database reads",
                tamper.verify(damaged(tamper.bundle, i)).isEmpty() && tamper.order.isEmpty());
        }
        var missing = new Fixture();
        check("missing proof denied before database reads", missing.verify(new Bundle(missing.bundle.proofs().subList(0, 2))).isEmpty()
            && missing.order.isEmpty());
        var reordered = new Fixture();
        var p = reordered.bundle.proofs();
        check("reordered chain denied", reordered.verify(new Bundle(List.of(p.get(1), p.get(0), p.get(2)))).isEmpty()
            && reordered.order.isEmpty());
        var other = new Fixture();
        check("foreign valid bundle denied", other.verify(f.bundle).isEmpty() && other.order.isEmpty());
        var sameContext = new Fixture();
        var originalIntent = sameContext.prepared.intent();
        var differentIntent = new LabCandidateHandoff.Intent(UUID.randomUUID(), UUID.randomUUID(),
            originalIntent.state(), originalIntent.createdAt(), originalIntent.expiresAt());
        var differentPrepared = sameContext.crypto.prepared(differentIntent, LabPersistentIntentTest.OWNER, LabPersistentIntentTest.APPROVER);
        var differentBundle = sameContext.crypto.collect(differentPrepared, sameContext.crypto.trust).orElseThrow();
        check("same trust and binding cannot substitute another registered intent",
            sameContext.crypto.verify(differentPrepared, differentBundle)
                && sameContext.verify(differentBundle).isEmpty() && sameContext.order.isEmpty());
        var nulls = new Fixture();
        check("missing prepared denied", nulls.gate(nulls.crypto.clock, () -> 0).verify(null, nulls.bundle).isEmpty());
        check("missing bundle denied", nulls.verify(null).isEmpty() && nulls.order.isEmpty());
        var expired = new Fixture();
        expired.crypto.clock.now = expired.prepared.expiresAt();
        check("expired candidate denied", expired.verify(expired.bundle).isEmpty() && expired.order.isEmpty());
    }

    private static void sourceFailures() throws Exception {
        for (String stage : ORDER) {
            var f = new Fixture();
            f.fault = stage;
            check("valid crypto cannot replace " + stage, f.crypto.verify(f.prepared, f.bundle)
                && f.verify(f.bundle).isEmpty() && f.order.equals(ORDER.subList(0, ORDER.indexOf(stage) + 1)));
        }
        var receipt = new Fixture();
        receipt.last = null;
        check("missing committed confirmation denied", receipt.verify(receipt.bundle).isEmpty());
        var authority = new Fixture();
        authority.authority = null;
        check("absent authority denied", authority.verify(authority.bundle).isEmpty());
        var changedReceipt = new Fixture();
        var r = changedReceipt.receipt;
        var original = r.receipt();
        var substituted = new JdbcPersistentIntentLab.Receipt(original.operation(), original.permit(),
            "f".repeat(64), original.owner(), original.approver(), original.consumed());
        changedReceipt.last = new JdbcCommittedReceiptReader.Observation(substituted, r.identity(), r.registeredAt(),
            r.observedAt(), r.databaseCheckedAt(), r.completedAt(), r.deadline());
        check("substituted committed receipt with intact signatures denied", changedReceipt.verify(changedReceipt.bundle).isEmpty());

        var changedAuthority = new Fixture();
        var a = changedAuthority.authority;
        changedAuthority.authority = new ChatExecutionAuthorityReader.Observation(a.requestId(), a.organizationId(), a.approverId(),
            a.grantId(), a.grantRevision() + 1, a.grantExpiresAt(), a.observedAt(), a.ownerId(), a.reviewerId(), a.chatId(),
            a.caseVersion(), a.resourceVersion(), a.reviewVersion(), a.holdRevision(), a.ownerTokenVersion(), a.reviewerTokenVersion(),
            a.approverTokenVersion(), a.organizationAuthVersion(), a.policyVersion(), a.authorityEpoch(), a.allHoldsEpoch(), a.intakeDigest());
        check("changed grant revision with intact signatures denied", changedAuthority.verify(changedAuthority.bundle).isEmpty());
        var inventory = new Fixture();
        var i = inventory.inventory;
        inventory.inventory = new JdbcInventorySource.Observation(i.requestId(), i.organizationId(), i.ownerId(),
            i.chatId(), i.caseVersion(), i.resourceVersion(), i.intakeDigest(), i.observedAt(),
            List.of(UUID.randomUUID()), i.retrievalRunIds());
        check("changed inventory with intact signatures denied", inventory.verify(inventory.bundle).isEmpty());

        var interrupt = new Fixture();
        interrupt.fault = "inventory";
        interrupt.interrupt = true;
        try {
            check("source interruption denied and preserved", interrupt.verify(interrupt.bundle).isEmpty()
                && Thread.currentThread().isInterrupted());
        } finally {
            check("clear source interruption", Thread.interrupted());
        }
        var preInterrupted = new Fixture();
        Thread.currentThread().interrupt();
        try {
            check("pre-interrupted attempt denied before reads", preInterrupted.verify(preInterrupted.bundle).isEmpty()
                && preInterrupted.order.isEmpty() && Thread.currentThread().isInterrupted());
        } finally {
            check("clear entry interruption", Thread.interrupted());
        }
        var lateInterrupt = new Fixture();
        var ticks = new AtomicInteger();
        try {
            check("interrupt before release of observation denied", lateInterrupt.gate(lateInterrupt.crypto.clock, () -> {
                if (ticks.incrementAndGet() == 3) Thread.currentThread().interrupt();
                return 0;
            }).verify(lateInterrupt.prepared, lateInterrupt.bundle).isEmpty() && Thread.currentThread().isInterrupted());
        } finally {
            check("clear final interruption", Thread.interrupted());
        }
    }

    private static void trustFailures() throws Exception {
        var noTrust = new Fixture();
        noTrust.trust = noTrust.crypto.reader(() -> null, () -> pinBytes(noTrust.crypto.pin).getBytes(StandardCharsets.US_ASCII));
        check("unavailable initial trust denied", noTrust.verify(noTrust.bundle).isEmpty() && noTrust.order.isEmpty());

        var unavailable = new Fixture();
        var reads = new AtomicInteger();
        unavailable.trust = unavailable.crypto.reader(() -> reads.incrementAndGet() == 3 ? null : unavailable.crypto.signed,
            () -> pinBytes(unavailable.crypto.pin).getBytes(StandardCharsets.US_ASCII));
        check("unavailable final trust denied after independent reads", unavailable.verify(unavailable.bundle).isEmpty()
            && unavailable.order.equals(ORDER) && reads.get() == 3);

        var rotated = new Fixture();
        var next = rotated.crypto.changed(Purpose.MANIFEST, false);
        var nextPin = new ExternalPin(next.deploymentId(), next.revision(), ChatExecutionTrustStore.snapshotDigest(next));
        byte[] nextSigned = rotated.crypto.signed(next);
        var observations = new AtomicInteger();
        rotated.trust = rotated.crypto.reader(() -> rotated.order.equals(ORDER) ? nextSigned : rotated.crypto.signed,
            () -> {
                observations.incrementAndGet();
                return pinBytes(rotated.order.equals(ORDER) ? nextPin : rotated.crypto.pin).getBytes(StandardCharsets.US_ASCII);
            });
        check("authentic rotation after source reads denies prior bundle", rotated.verify(rotated.bundle).isEmpty()
            && rotated.order.equals(ORDER) && observations.get() == 6);
    }

    private static Clock changedSample(int index, Instant changed) {
        var count = new AtomicInteger();
        return new Clock() {
            @Override public Instant instant() { return count.incrementAndGet() == index ? changed : NOW; }
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        };
    }

    private static LongSupplier ticks(long... values) {
        var index = new AtomicInteger();
        return () -> values[index.getAndIncrement()];
    }

    private static void timeBounds() throws Exception {
        // Outer clock samples include the four existing signature verifier samples.
        for (int sample : new int[]{6, 7, 8, 9}) {
            for (boolean expired : new boolean[]{false, true}) {
                var f = new Fixture();
                Instant value = expired ? f.prepared.expiresAt() : NOW.minusNanos(1);
                check("wall clock sample " + sample + " expiry " + expired,
                    f.gate(changedSample(sample, value), () -> 0).verify(f.prepared, f.bundle).isEmpty());
            }
        }
        for (int sample : new int[]{6, 7}) {
            var f = new Fixture();
            check("stale cross-stage observation sample " + sample,
                f.gate(changedSample(sample, NOW.plusNanos(1)), () -> 0).verify(f.prepared, f.bundle).isEmpty());
        }
        for (long[] values : List.of(new long[]{10, 8, 9}, new long[]{0, 10, 9},
            new long[]{10, 0, 20}, new long[]{0, 1, 15_000_000_000L})) {
            var f = new Fixture();
            check("invalid elapsed or tail " + java.util.Arrays.toString(values),
                f.gate(f.crypto.clock, ticks(values)).verify(f.prepared, f.bundle).isEmpty());
        }
        var skew = new Fixture();
        skew.after = NOW.plusSeconds(1);
        skew.last = skew.receiptAt(NOW.plusSeconds(2));
        check("different database clock domains allowed within original deadline", skew.verify(skew.bundle).isPresent());
        var shortProof = new Fixture();
        var shortened = shorten(shortProof, NOW.plusSeconds(1));
        shortProof.after = NOW.plusSeconds(1);
        check("Backend sample cannot overrun shorter signed deadline", shortProof.verify(shortened).isEmpty());
        var shortReceipt = new Fixture();
        var shortReceiptBundle = shorten(shortReceipt, NOW.plusSeconds(1));
        shortReceipt.last = shortReceipt.receiptAt(NOW.plusSeconds(1));
        check("Attestation sample cannot overrun shorter signed deadline", shortReceipt.verify(shortReceiptBundle).isEmpty());
        var backend = new Fixture();
        backend.after = backend.prepared.expiresAt().minusNanos(2_000);
        check("Backend sample plus verification tail at deadline", backend.gate(backend.crypto.clock, ticks(0, 0, 1_000))
            .verify(backend.prepared, backend.bundle).isEmpty());
        var receipt = new Fixture();
        receipt.last = receipt.receiptAt(receipt.prepared.expiresAt().minusNanos(2_000));
        check("Attestation sample plus verification tail at deadline", receipt.gate(receipt.crypto.clock, ticks(0, 0, 1_000))
            .verify(receipt.prepared, receipt.bundle).isEmpty());
    }

    private static void factory() throws Exception {
        var f = new Fixture();
        var config = f.crypto;
        String receipt = "jdbc:postgresql://127.0.0.1:5432/safeai_attestation_lab";
        String backend = "jdbc:postgresql://127.0.0.1:5433/safeai_v106_disposable";
        String root = HexFormat.of().formatHex(config.root.getPublic().getEncoded());
        String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(config.root.getPublic().getEncoded()));
        var gate = LabTrustedSemanticEvidence.local(receipt, new char[]{'r'}, backend, new char[]{'a'}, new char[]{'i'},
            config.pin.deploymentId(), root, fingerprint, Path.of("snapshot-fixture"), Path.of("pin-fixture"), config.clock);
        check("local factory does not admit missing candidate", gate.verify(null, f.bundle).isEmpty());
        Path sameFixture = Path.of("same-fixture");
        boolean denied = false;
        try {
            LabTrustedSemanticEvidence.local(receipt, new char[]{'r'}, backend, new char[]{'a'}, new char[]{'i'},
                config.pin.deploymentId(), root, fingerprint, sameFixture, sameFixture, config.clock);
        } catch (IllegalArgumentException expected) {
            denied = true;
        }
        check("local factory refuses shared trust and pin file", denied);
    }

    static int runChecks() throws Exception {
        checks = 0;
        validAndInvalidProofs();
        sourceFailures();
        trustFailures();
        timeBounds();
        factory();
        System.out.println("TRUSTED SEMANTIC EVIDENCE JAVA PASS: " + checks + " checks; verified lab commitments and independent sources; no PERMIT");
        return checks;
    }

    public static void main(String[] args) throws Exception { runChecks(); }
}
