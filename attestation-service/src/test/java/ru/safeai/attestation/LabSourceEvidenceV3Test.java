package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader.Observation;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.attestation.LabPersistentIntentTest.*;

/** Offline contract tests with simulated independent readers and JDBC, not a live DB. */
final class LabSourceEvidenceV3Test {
    private static final Instant NOW = START.plusSeconds(240);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static int count;
    private LabSourceEvidenceV3Test() { }
    private static void check(String label, boolean condition) {
        if (!condition) throw new AssertionError(label);
        count++;
        System.out.println("PASS V3 " + label);
    }
    private static final class Fixture {
        final LabCandidateHandoff.Intent intent = fixture();
        final LabCandidateHandoff.State s = intent.state();
        final Binding b = s.binding();
        final LabPersistentIntentTest.Jdbc db = new LabPersistentIntentTest.Jdbc();
        IdentityBindingService.Registry registry = (a,z) -> Optional.of(s.pair());
        IdentityBindingService.Authority authority = (r,o,a) -> Optional.of(observe(b.authorityEpoch(), s.holdRevision()));
        LabSourceEvidenceV3.ContextSource context = this::context;
        Clock clock = CLOCK;
        Fixture() throws Exception { db.fill(intent); }
        Observation observe(long epoch, long hold) {
            return new Observation(b.requestId(), b.organizationId(), b.executionApproverId(), s.grantId(),
                s.grantRevision(), s.grantExpiresAt(), NOW, b.ownerId(), b.reviewerId(), b.chatId(),
                b.caseVersion(), b.resourceVersion(), b.reviewVersion(), hold, b.ownerTokenVersion(),
                b.reviewerTokenVersion(), b.approverTokenVersion(), b.organizationAuthVersion(),
                b.policyVersion(), epoch, b.allHoldsEpoch(), b.intakeDigest());
        }
        LabSourceEvidenceV3.Context context() {
            return new LabSourceEvidenceV3.Context(b,s.holdRevision(),s.deploymentId(),s.trustRevision(),s.trustDigest());
        }
        Optional<LabSourceEvidenceV3.Prepared> run() {
            return LabSourceEvidenceV3.prepare(intent,OWNER,APPROVER,registry,authority,context,
                new JdbcPersistentIntentLab(new LabPersistentIntentTest.Jdbc().source(),db.source()),clock);
        }
        Binding changed(int field) {
            return new Binding(b.requestId(),field==0?UUID.randomUUID():b.organizationId(),
                field==1?UUID.randomUUID():b.ownerId(),b.chatId(),b.reviewerId(),
                field==2?UUID.randomUUID():b.executionApproverId(),b.caseVersion()+(field==3?1:0),
                b.resourceVersion(),b.reviewVersion(),b.ownerTokenVersion(),b.reviewerTokenVersion(),
                b.approverTokenVersion(),b.organizationAuthVersion(),b.policyVersion(),b.authorityEpoch(),
                b.allHoldsEpoch(),b.intakeDigest(),field==4?"f".repeat(64):b.manifestDigest(),
                b.identityProofRef(),b.manifestRef(),b.decisionRef());
        }
    }
    private static Clock sequence(Instant... times) {
        var cursor = new AtomicInteger();
        return new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) {
                if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException("UTC fixture only");
                return this;
            }
            @Override public Instant instant() { return times[Math.min(cursor.getAndIncrement(), times.length-1)]; }
        };
    }
    private static void denyCurrent(String label, Fixture f, Clock clock) throws Exception {
        try {
            LabSourceEvidenceV3.current(f.intent,f.registry,f.authority,f.context,clock).read();
        } catch (IllegalStateException expected) {
            check(label,true);
            return;
        }
        throw new AssertionError(label+": expected refusal");
    }
    static int runChecks() throws Exception {
        count=0;
        var f=new Fixture(); var p=f.run().orElseThrow();
        check("valid receipt and fresh context",f.db.opened==1 && f.db.closed==1);
        check("source deadline",p.expiresAt().equals(NOW.plusSeconds(15)));
        byte[] bytes=p.bytes();
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            check("isolated diagnostic domain",in.readUTF().equals("SAFEAI_LAB_SOURCE_EVIDENCE_V3_CANDIDATE"));
        }
        bytes[0]^=1; check("canonical bytes defensive and stable",!Arrays.equals(bytes,p.bytes()) && Arrays.equals(p.bytes(),p.bytes()));
        check("replay missing DB receipt denied",f.run().isEmpty());
        for(int field=0;field<5;field++) {
            var x=new Fixture(); var b=x.changed(field);
            x.context=()->new LabSourceEvidenceV3.Context(b,x.s.holdRevision(),x.s.deploymentId(),x.s.trustRevision(),x.s.trustDigest());
            check("binding substitution "+field,x.run().isEmpty() && x.db.opened==0);
        }
        var hold=new Fixture(); hold.authority=(r,o,a)->Optional.of(hold.observe(hold.b.authorityEpoch(),hold.s.holdRevision()+1));
        check("hold changed",hold.run().isEmpty() && hold.db.opened==0);
        var epoch=new Fixture(); epoch.authority=(r,o,a)->Optional.of(epoch.observe(epoch.b.authorityEpoch()+1,epoch.s.holdRevision()));
        check("authority epoch changed",epoch.run().isEmpty() && epoch.db.opened==0);
        var revoked=new Fixture(); revoked.registry=(a,z)->Optional.empty();
        check("revoked binding",revoked.run().isEmpty() && revoked.db.opened==0);
        var after=new Fixture(); var calls=new AtomicInteger();
        after.registry=(a,z)->calls.incrementAndGet()>2?Optional.empty():Optional.of(after.s.pair());
        check("revoked after consumption",after.run().isEmpty() && after.db.opened==1);
        var unavailable=new Fixture(); unavailable.authority=(r,o,a)->{throw new SQLException("unavailable");};
        check("authority unavailable",unavailable.run().isEmpty() && unavailable.db.opened==0);
        var trust=new Fixture(); trust.context=()->new LabSourceEvidenceV3.Context(trust.b,trust.s.holdRevision(),trust.s.deploymentId(),trust.s.trustRevision()+1,trust.s.trustDigest());
        check("trust revision changed",trust.run().isEmpty() && trust.db.opened==0);
        var expired=new Fixture(); expired.clock=Clock.fixed(expired.intent.expiresAt(),ZoneOffset.UTC);
        check("expired intent",expired.run().isEmpty() && expired.db.opened==0);
        var ambiguous=new Fixture(); ambiguous.db.failClose=true;
        check("ambiguous JDBC close denies without retry",ambiguous.run().isEmpty() && ambiguous.db.opened==1);
        for(String field:new String[]{"operation_id","permit_id","owner_event","approver_event"}) {
            var x=new Fixture(); x.db.receipt.put(field,UUID.randomUUID());
            check("receipt substitution "+field,x.run().isEmpty() && x.db.opened==1);
        }
        var missing=new Fixture(); missing.db.rows=0;
        check("missing receipt",missing.run().isEmpty() && missing.db.opened==1);
        var changed=new Fixture(); var c=new AtomicInteger();
        changed.context=()->c.incrementAndGet()>2?new LabSourceEvidenceV3.Context(changed.b,changed.s.holdRevision()+1,changed.s.deploymentId(),changed.s.trustRevision(),changed.s.trustDigest()):changed.context();
        check("context changed after consumption",changed.run().isEmpty() && changed.db.opened==1);
        var rollbackDuringRead=new Fixture();
        denyCurrent("clock rolls back during authority read",rollbackDuringRead,sequence(NOW.plusSeconds(1),NOW,NOW));
        var rollbackAfterRead=new Fixture();
        denyCurrent("clock rolls back after authority read",rollbackAfterRead,sequence(NOW,NOW.plusSeconds(1),NOW));
        var timeout=new Fixture();
        denyCurrent("independent observation expires at exact deadline",timeout,sequence(NOW,NOW,NOW.plusSeconds(15)));
        var pairDrift=new Fixture(); var reads=new AtomicInteger();
        pairDrift.registry=(a,z)->Optional.of(reads.incrementAndGet()==1?pairDrift.s.pair():
            new IdentityBindingService.Pair(pairDrift.s.pair().owner(),pairDrift.s.pair().approver(),pairDrift.s.pair().registryEpoch()+1));
        denyCurrent("registry changes between independent reads",pairDrift,CLOCK);
        var contextDrift=new Fixture(); var reads2=new AtomicInteger();
        var stable=contextDrift.context();
        contextDrift.context=()->reads2.incrementAndGet()==1?stable:new LabSourceEvidenceV3.Context(
            contextDrift.b,stable.holdRevision(),stable.deploymentId(),stable.trustRevision()+1,stable.trustDigest());
        denyCurrent("trust changes between independent reads",contextDrift,CLOCK);
        System.out.println("SOURCE EVIDENCE V3 JAVA PASS: "+count+" checks; diagnostic only");
        return count;
    }
    public static void main(String[] args) throws Exception {
        if(runChecks()!=29) throw new AssertionError("Unexpected check count");
    }
}
