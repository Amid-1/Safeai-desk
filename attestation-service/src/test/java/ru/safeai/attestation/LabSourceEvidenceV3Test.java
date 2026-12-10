package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader.Observation;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.sql.SQLException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.lang.reflect.InvocationHandler;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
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
    private static final String[] VERSIONS = {"grant_revision", "case_version", "resource_version",
        "review_version", "hold_revision", "owner_token_version", "reviewer_token_version",
        "approver_token_version", "organization_auth_version", "policy_version", "authority_epoch", "all_holds_epoch"};
    private static final String[] IDS = {"grant_id", "owner_id", "reviewer_id", "chat_id"};
    private static <T> T proxy(Class<T> type, InvocationHandler h) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},h));
    }
    /** Strict mock: an unexpected JDBC call is a test failure, not an invented success. */
    private static final class AuthorityJdbc {
        final Map<String,Object> values = new HashMap<>();
        final Map<Integer,Object> params = new HashMap<>();
        final Fixture f;
        int opens, closes, queries, statementCloses, rowCloses, rowCount=1, timeout;
        int isolation=Connection.TRANSACTION_READ_COMMITTED;
        boolean auto=true, connectError, queryError, closeError;
        AuthorityJdbc(Fixture f) {
            this.f=f;
            var o=f.observe(f.b.authorityEpoch(),f.s.holdRevision());
            long[] versions={o.grantRevision(),o.caseVersion(),o.resourceVersion(),o.reviewVersion(),o.holdRevision(),
                o.ownerTokenVersion(),o.reviewerTokenVersion(),o.approverTokenVersion(),o.organizationAuthVersion(),
                o.policyVersion(),o.authorityEpoch(),o.allHoldsEpoch()};
            for(int i=0;i<VERSIONS.length;i++) values.put(VERSIONS[i],versions[i]);
            values.put("grant_id",o.grantId()); values.put("owner_id",o.ownerId());
            values.put("reviewer_id",o.reviewerId()); values.put("chat_id",o.chatId());
            values.put("observed_at",o.observedAt().atOffset(ZoneOffset.UTC));
            values.put("grant_expires_at",o.grantExpiresAt().atOffset(ZoneOffset.UTC));
            values.put("intake_digest",o.intakeDigest());
        }
        DataSource source() {
            return proxy(DataSource.class,(o,m,a)-> {
                if(!m.getName().equals("getConnection") || m.getParameterCount()!=0) throw new AssertionError(m.getName());
                opens++;
                if(connectError) throw new SQLException("connect failure");
                return proxy(Connection.class,(c,cm,ca)->switch(cm.getName()) {
                    case "getAutoCommit" -> auto;
                    case "getTransactionIsolation" -> isolation;
                    case "prepareStatement" -> {
                        if(!((String)ca[0]).strip().equals("SELECT * FROM public.observe_execution_authority_v109(?,?,?)"))
                            throw new AssertionError("Unexpected authority SQL");
                        yield statement();
                    }
                    case "close" -> { closes++; if(closeError) throw new SQLException("close failure"); yield null; }
                    default -> throw new AssertionError(cm.getName());
                });
            });
        }
        private PreparedStatement statement() {
            return proxy(PreparedStatement.class,(o,m,a)->switch(m.getName()) {
                case "setQueryTimeout" -> {timeout=(Integer)a[0]; yield null;}
                case "setObject" -> {params.put((Integer)a[0],a[1]); yield null;}
                case "executeQuery" -> {queries++; if(queryError) throw new SQLException("query failure"); yield rows();}
                case "close" -> {statementCloses++; yield null;}
                default -> throw new AssertionError(m.getName());
            });
        }
        private ResultSet rows() {
            int[] cursor={0}; boolean[] wasNull={false};
            return proxy(ResultSet.class,(o,m,a)->switch(m.getName()) {
                case "next" -> ++cursor[0]<=rowCount;
                case "getObject", "getString", "getLong" -> {
                    if(!values.containsKey((String)a[0])) throw new AssertionError("Unknown column "+a[0]);
                    var value=values.get((String)a[0]); wasNull[0]=value==null;
                    yield m.getName().equals("getLong") && value==null?0L:value;
                }
                case "wasNull" -> wasNull[0];
                case "close" -> {rowCloses++; yield null;}
                default -> throw new AssertionError(m.getName());
            });
        }
        Optional<Observation> read() throws SQLException {
            return new ChatExecutionAuthorityReader(source()).observe(f.b.requestId(),f.b.organizationId(),f.b.executionApproverId());
        }
    }
    private static void deniedJdbc(String label, AuthorityJdbc j) throws Exception {
        try { j.read(); } catch(SQLException expected) {
            check(label,j.opens==1 && (j.connectError?j.closes==0:j.closes==1)); return;
        }
        throw new AssertionError(label+": expected SQL denial");
    }
    private static void authorityChecks() throws Exception {
        int beforeCount=count;
        var f=new Fixture(); var j=new AuthorityJdbc(f);
        check("authority exact result and fresh JDBC connections",j.read().orElseThrow().equals(f.observe(f.b.authorityEpoch(),f.s.holdRevision()))
            && j.read().isPresent() && j.opens==2 && j.closes==2 && j.statementCloses==2 && j.rowCloses==2
            && j.queries==2 && j.timeout==5 && j.params.equals(Map.of(1,f.b.requestId(),2,f.b.organizationId(),3,f.b.executionApproverId())));
        var empty=new AuthorityJdbc(f); empty.rowCount=0;
        check("authority missing row",empty.read().isEmpty() && empty.closes==1 && empty.rowCloses==1);
        var multi=new AuthorityJdbc(f); multi.rowCount=2; deniedJdbc("authority duplicate row",multi);
        for(String field:VERSIONS) {
            var x=new AuthorityJdbc(f); x.values.put(field,null); deniedJdbc("authority NULL "+field,x);
            var y=new AuthorityJdbc(f); y.values.put(field,-1L); deniedJdbc("authority negative "+field,y);
        }
        for(String field:IDS) {
            var x=new AuthorityJdbc(f); x.values.put(field,null); deniedJdbc("authority NULL "+field,x);
            var y=new AuthorityJdbc(f); y.values.put(field,new UUID(0,0)); deniedJdbc("authority nil "+field,y);
        }
        for(String field:new String[]{"observed_at","grant_expires_at","intake_digest"}) {
            var x=new AuthorityJdbc(f); x.values.put(field,null); deniedJdbc("authority NULL "+field,x);
        }
        var zero=new AuthorityJdbc(f); zero.values.put("grant_revision",0L); deniedJdbc("authority zero grant revision",zero);
        var digest=new AuthorityJdbc(f); digest.values.put("intake_digest","invalid"); deniedJdbc("authority malformed digest",digest);
        var expired=new AuthorityJdbc(f); expired.values.put("grant_expires_at",NOW.atOffset(ZoneOffset.UTC)); deniedJdbc("authority expired row",expired);
        var tooLong=new AuthorityJdbc(f); tooLong.values.put("grant_expires_at",NOW.plusSeconds(86401).atOffset(ZoneOffset.UTC)); deniedJdbc("authority overlong grant",tooLong);
        var zeroVersions=new AuthorityJdbc(f);
        for(String field:VERSIONS) if(!field.equals("grant_revision")) zeroVersions.values.put(field,0L);
        check("authority real zero versions are not NULL",zeroVersions.read().orElseThrow().authorityEpoch()==0);
        var same=new AuthorityJdbc(f); same.values.put("reviewer_id",f.b.ownerId()); deniedJdbc("authority owner equals reviewer",same);
        var same2=new AuthorityJdbc(f); same2.values.put("owner_id",f.b.executionApproverId()); deniedJdbc("authority owner equals approver",same2);
        var same3=new AuthorityJdbc(f); same3.values.put("reviewer_id",f.b.executionApproverId()); deniedJdbc("authority reviewer equals approver",same3);
        var auto=new AuthorityJdbc(f); auto.auto=false; deniedJdbc("authority non-autocommit",auto);
        var isolation=new AuthorityJdbc(f); isolation.isolation=Connection.TRANSACTION_REPEATABLE_READ; deniedJdbc("authority non-read-committed",isolation);
        var connect=new AuthorityJdbc(f); connect.connectError=true; deniedJdbc("authority connect failure",connect);
        var query=new AuthorityJdbc(f); query.queryError=true; deniedJdbc("authority query failure",query);
        var close=new AuthorityJdbc(f); close.closeError=true; deniedJdbc("authority close failure",close);
        var live=new Fixture(); var jdbc=new AuthorityJdbc(live);
        live.authority=new ChatExecutionAuthorityReader(jdbc.source())::observe;
        check("V3 uses four separate authority JDBC reads",live.run().isPresent() && jdbc.opens==4 && jdbc.closes==4 && live.db.opened==1);
        for(String field:new String[]{"grant_id","grant_revision","grant_expires_at","authority_epoch","hold_revision",
                "organization_auth_version","owner_token_version","reviewer_token_version","approver_token_version",
                "case_version","resource_version","review_version","policy_version","all_holds_epoch","intake_digest","observed_at"}) {
            for(int at:new int[]{2,4}) {
                var x=new Fixture(); var first=new AuthorityJdbc(x); var changed=new AuthorityJdbc(x);
                Object before=changed.values.get(field);
                Object after=before instanceof Long n?n+1:before instanceof UUID?UUID.randomUUID():
                    before instanceof OffsetDateTime t?(field.equals("observed_at")?t.minusSeconds(1):t.plusSeconds(1)):"f".repeat(64);
                changed.values.put(field,after);
                var reads=new AtomicInteger();
                x.authority=(r,o,a)->(reads.incrementAndGet()==at?changed:first).read();
                check("authority drift "+field+" read "+at,x.run().isEmpty() && x.db.opened==(at==2?0:1));
            }
        }
        for(int at:new int[]{2,4}) {
            var x=new Fixture(); var first=new AuthorityJdbc(x); var broken=new AuthorityJdbc(x); broken.queryError=true;
            var reads=new AtomicInteger();
            x.authority=(r,o,a)->(reads.incrementAndGet()==at?broken:first).read();
            check("authority unavailable on confirmation "+at,x.run().isEmpty() && x.db.opened==(at==2?0:1));
            var y=new Fixture(); var good=new AuthorityJdbc(y); var gone=new AuthorityJdbc(y); gone.rowCount=0;
            var calls=new AtomicInteger(); y.authority=(r,o,a)->(calls.incrementAndGet()==at?gone:good).read();
            check("authority revoked on confirmation "+at,y.run().isEmpty() && y.db.opened==(at==2?0:1));
        }
        var stale=new Fixture(); var staleJdbc=new AuthorityJdbc(stale);
        staleJdbc.values.put("observed_at",NOW.minusSeconds(15).atOffset(ZoneOffset.UTC));
        stale.authority=new ChatExecutionAuthorityReader(staleJdbc.source())::observe;
        check("authority stale at exact deadline",stale.run().isEmpty() && stale.db.opened==0);
        var future=new Fixture(); var good=new AuthorityJdbc(future); var futureJdbc=new AuthorityJdbc(future);
        futureJdbc.values.put("observed_at",NOW.plusSeconds(1).atOffset(ZoneOffset.UTC));
        var calls=new AtomicInteger(); future.authority=(r,o,a)->(calls.incrementAndGet()==2?futureJdbc:good).read();
        check("authority confirmation timestamp in future",future.run().isEmpty() && future.db.opened==0);
        var grantExpired=new Fixture(); var expiring=new AuthorityJdbc(grantExpired);
        expiring.values.put("grant_expires_at",NOW.plusSeconds(1).atOffset(ZoneOffset.UTC));
        grantExpired.authority=new ChatExecutionAuthorityReader(expiring.source())::observe;
        denyCurrent("grant expires at confirmation deadline",grantExpired,sequence(NOW,NOW,NOW.plusSeconds(1)));
        System.out.println("AUTHORITY JDBC HARDENING PASS: "+(count-beforeCount)+" checks; simulated JDBC");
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
        authorityChecks();
        System.out.println("SOURCE EVIDENCE V3 JAVA PASS: "+count+" checks; diagnostic only");
        return count;
    }
    public static void main(String[] args) throws Exception {
        if(runChecks()!=120) throw new AssertionError("Unexpected check count");
    }
}
