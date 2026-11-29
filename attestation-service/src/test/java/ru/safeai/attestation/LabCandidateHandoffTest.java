package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Autonomous fixtures: no real DB, IdP, KMS, source trust or PERMIT credential. */
final class LabCandidateHandoffTest {
    private static final Instant START = Instant.parse("2026-11-28T12:00:00Z");
    private static final Instant NOW = START.plusSeconds(240);
    private static final UUID OWNER_EVENT = UUID.randomUUID();
    private static final UUID APPROVER_EVENT = UUID.randomUUID();
    private static int count;
    private static LabCandidateHandoff.Intent intent;
    private static LabCandidateHandoff.State state;

    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void check(boolean result) { if (!result) throw new AssertionError("Check failed"); }
    private static void pass(String name, Checked body) throws Exception {
        body.run(); count++; System.out.println("PASS " + name);
    }
    private static void deny(String name, Checked body) throws Exception {
        try { body.run(); }
        catch (IllegalArgumentException expected) { count++; System.out.println("PASS DENIED " + name); return; }
        throw new AssertionError("Expected denial: " + name);
    }
    private static final class MutableClock extends Clock {
        private Instant instant = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant, zone); }
        @Override public Instant instant() { return instant; }
    }
    private static JdbcStepUpLab.Consumed consumption() {
        return new JdbcStepUpLab.Consumed(2, START.plusSeconds(90), START.plusSeconds(230), NOW);
    }
    private static LabCandidateHandoff.Consume consumeOnce(AtomicInteger calls) {
        return (op, digest, a, b) -> {
            check(op.equals(intent.operation()) && digest.equals(intent.digest()));
            check(a.equals(OWNER_EVENT) && b.equals(APPROVER_EVENT));
            if (calls.incrementAndGet() != 1) throw new IllegalStateException("Already consumed");
            return consumption();
        };
    }
    private static LabCandidateHandoff.State changed(long hold, long revision, String digest) {
        return new LabCandidateHandoff.State(state.binding(), state.pair(), hold, state.grantId(),
            revision, state.grantExpiresAt(), state.deploymentId(), state.trustRevision(), digest);
    }
    private static boolean deniedHandoff(LabCandidateHandoff.Current current, LabCandidateHandoff.Consume consume,
                                    Clock clock) {
        return LabCandidateHandoff.handoff(intent, OWNER_EVENT, APPROVER_EVENT, current, consume, clock).isEmpty();
    }
    private static String sign(KeyPair pair, byte[] bytes) throws Exception {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(pair.getPrivate()); signature.update(bytes);
        return "vault:v1:" + Base64.getEncoder().encodeToString(signature.sign());
    }
    private static String pin(KeyPair key) {
        byte[] encoded = key.getPublic().getEncoded();
        return Base64.getEncoder().encodeToString(Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length));
    }
    public static void main(String[] args) throws Exception {
        if (runChecks() != 31) throw new AssertionError("Unexpected check count");
    }

    static int runChecks() throws Exception {
        count = 0;
        UUID org = UUID.randomUUID();
        var owner = new IdentityBindingService.Active(new IdentityBindingService.Reference(UUID.randomUUID(),
            StepUpOidc.ISSUER, UUID.randomUUID().toString(), 1), org, UUID.randomUUID());
        var approver = new IdentityBindingService.Active(new IdentityBindingService.Reference(UUID.randomUUID(),
            StepUpOidc.ISSUER, UUID.randomUUID().toString(), 2), org, UUID.randomUUID());
        var pair = new IdentityBindingService.Pair(owner, approver, 2);
        var binding = new Binding(UUID.randomUUID(), org, owner.userId(), UUID.randomUUID(),
            UUID.randomUUID(), approver.userId(), 1,2,3,4,5,6,7,8,9,10,
            "a".repeat(64), "b".repeat(64), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        state = new LabCandidateHandoff.State(binding, pair, 1, UUID.randomUUID(), 1, START.plusSeconds(600),
            UUID.randomUUID(), 1, "c".repeat(64));
        intent = new LabCandidateHandoff.Intent(UUID.randomUUID(), UUID.randomUUID(), state, START, START.plusSeconds(300));
        var calls = new AtomicInteger();
        var consume = consumeOnce(calls);
        var clock = new MutableClock();
        var handoff = LabCandidateHandoff.handoff(intent, OWNER_EVENT, APPROVER_EVENT, () -> state, consume, clock).orElseThrow();
        pass("four-minute human flow before short candidate", () -> check(handoff.envelope().issuedAt().equals(NOW)
            && handoff.consumed().ownerAuth().isBefore(handoff.envelope().issuedAt())));
        pass("candidate expiry capped by intent", () -> check(handoff.envelope().expiresAt().equals(intent.expiresAt())));
        pass("machine window remains 15 seconds", () -> check(handoff.sourceDeadline().equals(NOW.plusSeconds(15))));
        pass("full context deterministic", () -> check(intent.digest().equals(handoff.intentDigest())));
        pass("hold changes digest", () -> check(!intent.digest().equals(new LabCandidateHandoff.Intent(intent.operation(),
            intent.permitId(), changed(2,1,state.trustDigest()), START,intent.expiresAt()).digest())));
        pass("grant revision changes digest", () -> check(!intent.digest().equals(new LabCandidateHandoff.Intent(intent.operation(),
            intent.permitId(), changed(1,2,state.trustDigest()), START,intent.expiresAt()).digest())));
        pass("trust pin changes digest", () -> check(!intent.digest().equals(new LabCandidateHandoff.Intent(intent.operation(),
            intent.permitId(), changed(1,1,"d".repeat(64)), START,intent.expiresAt()).digest())));
        pass("consumption replay denied", () -> check(deniedHandoff(() -> state, consume, clock)));
        pass("stale state before consumption", () -> {
            var n = new AtomicInteger(); check(deniedHandoff(() -> changed(2,1,state.trustDigest()),consumeOnce(n),clock)); check(n.get()==0);
        });
        pass("state change after consumption burns events", () -> {
            var n = new AtomicInteger(); var reads = new AtomicInteger();
            check(deniedHandoff(() -> reads.incrementAndGet()==1?state:changed(1,2,state.trustDigest()),consumeOnce(n),clock));
            check(n.get()==1);
        });
        pass("trust drift rejected", () -> check(deniedHandoff(() -> changed(1,1,"d".repeat(64)),consumeOnce(new AtomicInteger()),clock)));
        pass("expired intent rejected", () -> check(deniedHandoff(() -> state,consumeOnce(new AtomicInteger()),Clock.fixed(intent.expiresAt(),ZoneOffset.UTC))));
        pass("pre-intent authentication rejected", () -> check(deniedHandoff(() -> state,(o,d,a,b) -> new JdbcStepUpLab.Consumed(2,
            START.minusSeconds(1), START.plusSeconds(230), NOW),clock)));
        pass("reversed authentication rejected", () -> check(deniedHandoff(() -> state,(o,d,a,b) -> new JdbcStepUpLab.Consumed(2,
            START.plusSeconds(235), START.plusSeconds(230), NOW),clock)));
        pass("future consumption rejected", () -> check(deniedHandoff(() -> state,(o,d,a,b) -> new JdbcStepUpLab.Consumed(2,
            START.plusSeconds(90), START.plusSeconds(230), NOW.plusSeconds(1)),clock)));
        pass("wrong registry epoch rejected", () -> check(deniedHandoff(() -> state,(o,d,a,b) -> new JdbcStepUpLab.Consumed(3,
            START.plusSeconds(90), START.plusSeconds(230), NOW),clock)));
        pass("duplicate event rejected before consumption", () -> check(LabCandidateHandoff.handoff(intent,OWNER_EVENT,
            OWNER_EVENT, () -> state,consumeOnce(new AtomicInteger()),clock).isEmpty()));
        pass("event and permit collision rejected", () -> check(LabCandidateHandoff.handoff(intent,intent.permitId(),
            APPROVER_EVENT, () -> state,consumeOnce(new AtomicInteger()),clock).isEmpty()));
        pass("late handoff denied after commit", () -> {
            var n = new AtomicInteger(); var c = new MutableClock();
            check(deniedHandoff(() -> state,(o,d,a,b) -> {n.incrementAndGet();c.instant=NOW.plusSeconds(15);return consumption();},c));
            check(n.get()==1);
        });
        pass("clock rollback denied", () -> {
            var c = new MutableClock(); check(deniedHandoff(() -> state,(o,d,a,b) -> {c.instant=NOW.minusSeconds(1);return consumption();},c));
        });
        pass("unavailable source denied", () -> check(deniedHandoff(() -> {throw new IllegalStateException();},consume,clock)));
        deny("intent longer than 5 minutes", () -> new LabCandidateHandoff.Intent(intent.operation(),intent.permitId(),state,START,START.plusSeconds(301)));
        deny("forged envelope digest", () -> new LabCandidateHandoff.Diagnostic(intent,"0".repeat(64),OWNER_EVENT,APPROVER_EVENT,
            consumption(),handoff.envelope(),handoff.sourceDeadline()));
        deny("changed candidate ID", () -> new LabCandidateHandoff.Diagnostic(intent,intent.digest(),OWNER_EVENT,APPROVER_EVENT,
            consumption(),new Envelope(UUID.randomUUID(),binding,NOW,intent.expiresAt()),handoff.sourceDeadline()));
        var ed = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signer = new LabPermitTransit(pin(ed),clock);
        String signature = sign(ed,handoff.bytes());
        pass("diagnostic PERMIT signature verified", () -> check(signer.verify(handoff,signature)));
        pass("wrong key denied", () -> check(!new LabPermitTransit(pin(other),clock).verify(handoff,signature)));
        pass("wrong version denied", () -> check(!signer.verify(handoff,signature.replace("v1:","v2:"))));
        pass("identity domain cannot substitute permit diagnostic", () -> check(!signer.verify(handoff,
            sign(ed,new LabEvidence(intent.operation(),intent.digest(),OWNER_EVENT,APPROVER_EVENT,consumption(),NOW).bytes()))));
        pass("signature expired at machine deadline", () -> check(!new LabPermitTransit(pin(ed),Clock.fixed(handoff.sourceDeadline(),ZoneOffset.UTC)).verify(handoff,signature)));
        pass("empty signing token rejected without network", () -> check(signer.isSigningRejected(handoff,new char[0],() -> state)));
        pass("state drift rejected before network", () -> check(signer.isSigningRejected(handoff,"test-only".toCharArray(),() -> changed(2,1,state.trustDigest()))));
        System.out.println("CANDIDATE HANDOFF JAVA PASS: " + count + " checks; diagnostic only");
        return count;
    }
}
