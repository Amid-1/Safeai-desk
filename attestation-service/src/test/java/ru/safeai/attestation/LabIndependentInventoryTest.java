package ru.safeai.attestation;

import ru.safeai.gateway.chat.service.ChatErasureLimits;
import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionFrozenManifest;
import ru.safeai.attestation.JdbcInventorySource.Observation;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.attestation.LabPersistentIntentTest.APPROVER;
import static ru.safeai.attestation.LabPersistentIntentTest.OWNER;
import static ru.safeai.attestation.LabPersistentIntentTest.START;

/** Independent inventory contract and JDBC decoder tests, no live V111 claim. */
final class LabIndependentInventoryTest {
    private static final Instant NOW = START.plusSeconds(240);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final UUID NIL = new UUID(0, 0);
    private static int checks;
    private LabIndependentInventoryTest() { }
    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void check(String name, boolean value) {
        if (!value) throw new AssertionError(name);
        checks++;
        System.out.println("PASS INVENTORY " + name);
    }
    private static void denied(String name, Checked call) throws Exception {
        try { call.run(); } catch (SQLException | IllegalArgumentException | NullPointerException expected) {
            check(name, true); return;
        }
        throw new AssertionError("Expected denial: " + name);
    }
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    static final class Fixture {
        final LabCandidateHandoff.Intent original = LabPersistentIntentTest.fixture();
        final List<UUID> messages = List.of(new UUID(-1, 1), new UUID(0, 5));
        final List<UUID> retrievals = List.of(new UUID(0, 6));
        final Binding originalBinding = original.state().binding();
        final Observation observation = observation(messages, retrievals);
        final Binding binding = binding(originalBinding, observation.manifest(originalBinding.manifestRef()).digest());
        final LabCandidateHandoff.State state = new LabCandidateHandoff.State(binding, original.state().pair(),
            original.state().holdRevision(), original.state().grantId(), original.state().grantRevision(),
            original.state().grantExpiresAt(), original.state().deploymentId(), original.state().trustRevision(),
            original.state().trustDigest());
        final LabCandidateHandoff.Intent intent = new LabCandidateHandoff.Intent(original.operation(), original.permitId(),
            state, original.createdAt(), original.expiresAt());
        final LabPersistentIntentTest.Jdbc receipt = new LabPersistentIntentTest.Jdbc();
        LabSourceEvidenceV3.ContextSource context = this::context;
        Fixture() throws Exception { receipt.fill(intent); }
        Observation observation(List<UUID> m, List<UUID> r) {
            var b = originalBinding;
            return new Observation(b.requestId(), b.organizationId(), b.ownerId(), b.chatId(), b.caseVersion(),
                b.resourceVersion(), b.intakeDigest(), NOW, m, r);
        }
        LabSourceEvidenceV3.Context context() {
            return new LabSourceEvidenceV3.Context(binding, state.holdRevision(), state.deploymentId(), state.trustRevision(), state.trustDigest());
        }
        ChatExecutionAuthorityReader.Observation authority() {
            var b = binding;
            return new ChatExecutionAuthorityReader.Observation(b.requestId(), b.organizationId(), b.executionApproverId(),
                state.grantId(), state.grantRevision(), state.grantExpiresAt(), NOW, b.ownerId(), b.reviewerId(), b.chatId(),
                b.caseVersion(), b.resourceVersion(), b.reviewVersion(), state.holdRevision(), b.ownerTokenVersion(),
                b.reviewerTokenVersion(), b.approverTokenVersion(), b.organizationAuthVersion(), b.policyVersion(),
                b.authorityEpoch(), b.allHoldsEpoch(), b.intakeDigest());
        }
        Optional<LabSourceEvidenceV3.Prepared> prepare(LabSourceEvidenceV3.InventorySource inventory) {
            return LabSourceEvidenceV3.prepareWithInventory(intent, OWNER, APPROVER,
                (a,b)->Optional.of(state.pair()), (r,o,a)->Optional.of(authority()), context, inventory,
                new JdbcPersistentIntentLab(new LabPersistentIntentTest.Jdbc().source(), receipt.source()), CLOCK);
        }
    }
    private static Binding binding(Binding b, String digest) {
        return new Binding(b.requestId(), b.organizationId(), b.ownerId(), b.chatId(), b.reviewerId(), b.executionApproverId(),
            b.caseVersion(), b.resourceVersion(), b.reviewVersion(), b.ownerTokenVersion(), b.reviewerTokenVersion(),
            b.approverTokenVersion(), b.organizationAuthVersion(), b.policyVersion(), b.authorityEpoch(), b.allHoldsEpoch(),
            b.intakeDigest(), digest, b.identityProofRef(), b.manifestRef(), b.decisionRef());
    }

    /** JDBC strict doubles: every unexpected call fails rather than silently succeeding. */
    private static final class Jdbc {
        final Map<String,Object> fields = new HashMap<>();
        final Map<Integer,Object> args = new HashMap<>();
        int rows = 1, opened, closed, freed, arraysClosed, timeout;
        boolean autoCommit = true, connectError, queryError, closeError, wrongType, wrongIndex, nullIndex, freeError;
        int isolation = Connection.TRANSACTION_READ_COMMITTED;
        String sql;
        Jdbc(Observation o) {
            fields.put("request_id", o.requestId()); fields.put("organization_id", o.organizationId());
            fields.put("owner_id", o.ownerId()); fields.put("chat_id", o.chatId());
            fields.put("case_version", o.caseVersion()); fields.put("resource_version", o.resourceVersion());
            fields.put("intake_digest", o.intakeDigest()); fields.put("observed_at", o.observedAt().atOffset(ZoneOffset.UTC));
            fields.put("message_ids", o.messageIds()); fields.put("retrieval_run_ids", o.retrievalRunIds());
        }
        DataSource source() {
            return proxy(DataSource.class, (o,m,a)-> {
                if (!m.getName().equals("getConnection")) throw new AssertionError(m.getName());
                opened++;
                if (connectError) throw new SQLException("fixture unavailable");
                return proxy(Connection.class,(c,cm,ca)->switch(cm.getName()) {
                    case "getAutoCommit" -> autoCommit;
                    case "getTransactionIsolation" -> isolation;
                    case "prepareStatement" -> { sql=(String)ca[0]; yield statement(); }
                    case "close" -> { closed++; if (closeError) throw new SQLException("fixture close"); yield null; }
                    default -> throw new AssertionError(cm.getName());
                });
            });
        }
        PreparedStatement statement() {
            return proxy(PreparedStatement.class,(o,m,a)->switch(m.getName()) {
                case "setObject" -> { args.put((Integer)a[0],a[1]); yield null; }
                case "setQueryTimeout" -> { timeout=(Integer)a[0]; yield null; }
                case "executeQuery" -> { if (queryError) throw new SQLException("fixture query"); yield result(); }
                case "close" -> null;
                default -> throw new AssertionError(m.getName());
            });
        }
        ResultSet result() {
            var next = new AtomicInteger(); var last = new Object[1];
            return proxy(ResultSet.class,(o,m,a)->switch(m.getName()) {
                case "next" -> next.incrementAndGet() <= rows;
                case "getObject", "getString" -> fields.get((String)a[0]);
                case "getLong" -> { last[0] = fields.get((String)a[0]); yield last[0] == null ? 0L : last[0]; }
                case "wasNull" -> last[0] == null;
                case "getArray" -> { Object v = fields.get((String)a[0]); yield v == null ? null : array((List<?>)v); }
                case "close" -> null;
                default -> throw new AssertionError(m.getName());
            });
        }
        Array array(List<?> values) {
            return proxy(Array.class,(o,m,a)->switch(m.getName()) {
                case "getBaseTypeName" -> wrongType ? "text" : "uuid";
                case "getResultSet" -> {
                    var next = new AtomicInteger();
                    yield proxy(ResultSet.class,(r,rm,ra)->switch(rm.getName()) {
                        case "next" -> next.incrementAndGet() <= values.size();
                        case "getLong" -> wrongIndex ? 0L : (long)next.get();
                        case "wasNull" -> nullIndex;
                        case "getObject" -> values.get(next.get()-1);
                        case "close" -> { arraysClosed++; yield null; }
                        default -> throw new AssertionError(rm.getName());
                    });
                }
                case "free" -> { freed++; if (freeError) throw new SQLException("fixture array free"); yield null; }
                default -> throw new AssertionError(m.getName());
            });
        }
        Optional<Observation> observe(Fixture f) throws SQLException {
            return new JdbcInventorySource(source()).observe(f.binding.requestId(), f.binding.organizationId());
        }
    }

    private static void rejectManifestBinding(String label, ChatExecutionFrozenManifest manifest, Binding binding) {
        check(label, !manifest.matchesBinding(binding));
    }

    private record MatchCase(String label, Binding binding, Instant start, Instant now, boolean expected) { }

    static int runChecks() throws Exception {
        checks=0;
        var f = new Fixture(); var b=f.binding; var o=f.observation;
        check("valid manifest", o.matches(b, NOW, NOW));
        var golden = new Observation(new UUID(0,2),new UUID(0,3),new UUID(0,4),new UUID(0,5),6,7,
            "ab".repeat(32),NOW,List.of(new UUID(0,20),new UUID(0,10)),List.of(new UUID(0,30)));
        check("unchanged Backend Frozen Manifest V1 golden vector",golden.manifest(new UUID(0,1)).digest()
            .equals("00d0afeb3b460cc819d5c0e8c0ea307f0adc5732ca138030d614eb4c4518a8e6"));
        denied("null observation timestamp",()->new Observation(b.requestId(),b.organizationId(),b.ownerId(),b.chatId(),0,0,
            b.intakeDigest(),null,List.of(),List.of()));
        denied("null manifest reference",()->o.manifest(null));
        denied("nil manifest reference",()->o.manifest(NIL));
        var manifest=o.manifest(b.manifestRef());
        check("unchanged redaction rules",ChatExecutionFrozenManifest.redactionRules().size()==3);
        check("unchanged preservation rules",ChatExecutionFrozenManifest.preservationRules().contains("AUDIT_AND_REQUIRED_HISTORY"));
        check("unchanged obligation rules",ChatExecutionFrozenManifest.externalObligations().size()==3);
        byte[] canonical=manifest.canonicalBytes(); canonical[0]^=1;
        check("canonical bytes defensive",!Arrays.equals(canonical,manifest.canonicalBytes()));
        rejectManifestBinding("manifest null binding",manifest,null);
        var scope=manifest.scope();
        for(var changed:List.of(
            new ChatExecutionFrozenManifest.Scope(UUID.randomUUID(),scope.requestId(),scope.organizationId(),scope.ownerId(),scope.chatId(),scope.caseVersion(),scope.resourceVersion(),scope.intakeDigest()),
            new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),UUID.randomUUID(),scope.organizationId(),scope.ownerId(),scope.chatId(),scope.caseVersion(),scope.resourceVersion(),scope.intakeDigest()),
            new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),UUID.randomUUID(),scope.ownerId(),scope.chatId(),scope.caseVersion(),scope.resourceVersion(),scope.intakeDigest()),
            new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),scope.organizationId(),UUID.randomUUID(),scope.chatId(),scope.caseVersion(),scope.resourceVersion(),scope.intakeDigest()),
            new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),scope.organizationId(),scope.ownerId(),UUID.randomUUID(),scope.caseVersion(),scope.resourceVersion(),scope.intakeDigest()),
            new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),scope.organizationId(),scope.ownerId(),scope.chatId(),scope.caseVersion()+1,scope.resourceVersion(),scope.intakeDigest()),
            new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),scope.organizationId(),scope.ownerId(),scope.chatId(),scope.caseVersion(),scope.resourceVersion()+1,scope.intakeDigest()),
            new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),scope.organizationId(),scope.ownerId(),scope.chatId(),scope.caseVersion(),scope.resourceVersion(),"f".repeat(64)))) {
            rejectManifestBinding("manifest scope drift",new ChatExecutionFrozenManifest(changed,f.messages,f.retrievals),b);
        }
        denied("manifest null scope",()->new ChatExecutionFrozenManifest(null,List.of(),List.of()));
        denied("manifest null rows",()->new ChatExecutionFrozenManifest(scope,null,List.of()));
        denied("manifest duplicate rows",()->new ChatExecutionFrozenManifest(scope,List.of(NIL,NIL),List.of()));
        denied("manifest duplicate valid rows",()->new ChatExecutionFrozenManifest(scope,List.of(f.messages.getFirst(),f.messages.getFirst()),List.of()));
        denied("manifest null row",()->new ChatExecutionFrozenManifest(scope,Collections.singletonList(null),List.of()));
        denied("manifest overflow",()->new ChatExecutionFrozenManifest(scope,Collections.nCopies(ChatErasureLimits.MAX_ROWS_PER_KIND+1,UUID.randomUUID()),List.of()));
        denied("manifest negative case version",()->new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),scope.organizationId(),scope.ownerId(),scope.chatId(),-1,scope.resourceVersion(),scope.intakeDigest()));
        denied("manifest negative resource version",()->new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),scope.organizationId(),scope.ownerId(),scope.chatId(),scope.caseVersion(),-1,scope.intakeDigest()));
        denied("manifest null intake",()->new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),scope.organizationId(),scope.ownerId(),scope.chatId(),scope.caseVersion(),scope.resourceVersion(),null));
        denied("manifest invalid intake",()->new ChatExecutionFrozenManifest.Scope(scope.manifestRef(),scope.requestId(),scope.organizationId(),scope.ownerId(),scope.chatId(),scope.caseVersion(),scope.resourceVersion(),"F".repeat(64)));
        check("canonical order independent", f.observation(List.of(f.messages.getLast(),f.messages.getFirst()),f.retrievals).matches(b,NOW,NOW));
        check("canonical order unsigned UUID", o.manifest(b.manifestRef()).messageIds().getFirst().equals(f.messages.getLast()));
        for (var test : List.of(
            new MatchCase("digest mismatch",binding(b,"f".repeat(64)),NOW,NOW,false),
            new MatchCase("null binding",null,NOW,NOW,false),
            new MatchCase("null start",b,null,NOW,false),
            new MatchCase("null now",b,NOW,null,false),
            new MatchCase("clock rollback",b,NOW,NOW.minusNanos(1),false),
            new MatchCase("stale observation",b,NOW.plusNanos(1),NOW.plusNanos(1),false),
            new MatchCase("future observation",b,NOW.minusSeconds(1),NOW.minusNanos(1),false),
            new MatchCase("exact deadline",b,NOW,NOW.plusSeconds(15),false),
            new MatchCase("before deadline",b,NOW,NOW.plusSeconds(15).minusNanos(1),true))) {
            check(test.label(),o.matches(test.binding(),test.start(),test.now())==test.expected());
        }
        check("missing message", !f.observation(List.of(),f.retrievals).matches(b,NOW,NOW));
        check("extra message", !f.observation(List.of(f.messages.getFirst(),f.messages.getLast(),UUID.randomUUID()),f.retrievals).matches(b,NOW,NOW));
        check("missing retrieval", !f.observation(f.messages,List.of()).matches(b,NOW,NOW));
        check("extra retrieval", !f.observation(f.messages,List.of(f.retrievals.getFirst(),UUID.randomUUID())).matches(b,NOW,NOW));
        check("kind substitution", !f.observation(f.retrievals,f.messages).matches(b,NOW,NOW));
        check("empty lists legitimate if exact digest", f.observation(List.of(),List.of()).matches(binding(b,f.observation(List.of(),List.of()).manifest(b.manifestRef()).digest()),NOW,NOW));
        var mutable = new ArrayList<>(f.messages); var copied = f.observation(mutable,f.retrievals); mutable.clear();
        check("defensive row copy", copied.matches(b,NOW,NOW));
        try { copied.messageIds().clear(); throw new AssertionError("mutable rows"); } catch (UnsupportedOperationException expected) { check("immutable rows",true); }
        denied("duplicate IDs",()->f.observation(List.of(f.messages.getFirst(),f.messages.getFirst()),f.retrievals));
        denied("nil ID",()->f.observation(List.of(NIL),f.retrievals));
        denied("null ID",()->f.observation(Collections.singletonList(null),f.retrievals));
        denied("null list",()->f.observation(null,f.retrievals));
        denied("overflow",()->f.observation(Collections.nCopies(ChatErasureLimits.MAX_ROWS_PER_KIND+1,UUID.randomUUID()),f.retrievals));
        var max = new ArrayList<UUID>(); for(int i=1;i<=ChatErasureLimits.MAX_ROWS_PER_KIND;i++) max.add(new UUID(0,i));
        check("exact row limit", f.observation(max,max).manifest(b.manifestRef()).messageIds().size()==ChatErasureLimits.MAX_ROWS_PER_KIND);
        for (String column : List.of("request_id","organization_id","owner_id","chat_id")) {
            for (Object invalid : Arrays.asList(null,NIL)) {
                var j=new Jdbc(o); j.fields.put(column,invalid);
                denied(column+" invalid "+invalid,()->j.observe(f));
            }
            var j=new Jdbc(o); j.fields.put(column,UUID.randomUUID());
            if (column.equals("request_id") || column.equals("organization_id")) denied(column+" substitution",()->j.observe(f));
            else check(column+" substitution",!j.observe(f).orElseThrow().matches(b,NOW,NOW));
        }
        for (String column : List.of("case_version","resource_version")) {
            for(Object invalid: Arrays.asList(null,-1L)) { var j=new Jdbc(o); j.fields.put(column,invalid); denied(column+" invalid "+invalid,()->j.observe(f)); }
            var j=new Jdbc(o); j.fields.put(column,0L); check(column+" zero decodes but mismatch",!j.observe(f).orElseThrow().matches(b,NOW,NOW));
        }
        for(String invalid:Arrays.asList(null,"F".repeat(64),"a","x".repeat(64))) { var j=new Jdbc(o);j.fields.put("intake_digest",invalid);denied("invalid intake digest "+invalid,()->j.observe(f)); }
        var changedDigest=new Jdbc(o);changedDigest.fields.put("intake_digest","f".repeat(64));check("intake drift",!changedDigest.observe(f).orElseThrow().matches(b,NOW,NOW));
        var missingTime=new Jdbc(o);missingTime.fields.put("observed_at",null);denied("missing timestamp",()->missingTime.observe(f));
        for(String col:List.of("message_ids","retrieval_run_ids")) {
            for (List<?> invalid : Arrays.asList(null,List.of(NIL),Collections.singletonList(null),List.of(f.messages.getFirst(),f.messages.getFirst()),Collections.nCopies(ChatErasureLimits.MAX_ROWS_PER_KIND+1,UUID.randomUUID()))) {
                var j=new Jdbc(o);j.fields.put(col,invalid);denied("invalid array "+col+" "+(invalid==null?"null":invalid.size()),()->j.observe(f));
            }
        }
        var good=new Jdbc(o);check("valid JDBC",good.observe(f).orElseThrow().matches(b,NOW,NOW));
        check("JDBC scope parameters",good.args.equals(Map.of(1,b.requestId(),2,b.organizationId())) && good.timeout==5 && good.sql.contains("public.observe_execution_inventory_v111(?,?)"));
        check("JDBC resources closed",good.opened==1 && good.closed==1 && good.freed==2 && good.arraysClosed==2);
        check("fresh connection second call",good.observe(f).isPresent() && good.opened==2 && good.closed==2);
        var missing=new Jdbc(o);missing.rows=0;check("absent row",missing.observe(f).isEmpty() && missing.closed==1);
        var multiple=new Jdbc(o);multiple.rows=2;denied("multiple rows",()->multiple.observe(f));
        var transaction=new Jdbc(o);transaction.autoCommit=false;denied("nonautocommit",()->transaction.observe(f));
        var isolation=new Jdbc(o);isolation.isolation=Connection.TRANSACTION_REPEATABLE_READ;denied("wrong isolation",()->isolation.observe(f));
        var connect=new Jdbc(o);connect.connectError=true;denied("connection error",()->connect.observe(f));
        var query=new Jdbc(o);query.queryError=true;denied("query error",()->query.observe(f));
        var close=new Jdbc(o);close.closeError=true;denied("close error",()->close.observe(f));
        var type=new Jdbc(o);type.wrongType=true;denied("wrong array type",()->type.observe(f));
        var idx=new Jdbc(o);idx.wrongIndex=true;denied("wrong array index",()->idx.observe(f));
        var nullIdx=new Jdbc(o);nullIdx.nullIndex=true;denied("null array index",()->nullIdx.observe(f));
        var free=new Jdbc(o);free.freeError=true;denied("array free failure",()->free.observe(f));
        denied("null datasource",()->new JdbcInventorySource(null));
        for(UUID bad:Arrays.asList(null,NIL)) {
            denied("bad request "+bad,()->new JdbcInventorySource(good.source()).observe(bad,b.organizationId()));
            denied("bad organization "+bad,()->new JdbcInventorySource(good.source()).observe(b.requestId(),bad));
        }
        var valid=new Fixture(); var realCalls=new Jdbc(valid.observation); var reader=new JdbcInventorySource(realCalls.source());
        check("four independent inventory reads",valid.prepare(reader::observe).isPresent() && realCalls.opened==4 && realCalls.closed==4 && valid.receipt.opened==1);
        for(int at=1;at<=4;at++) {
            final int target=at;
            for(int fault=0;fault<4;fault++) {
                final int mode=fault; var x=new Fixture(); var reads=new AtomicInteger();
                var candidate=x.prepare((r,org)->{
                    if (reads.incrementAndGet()!=target) return Optional.of(x.observation);
                    return switch(mode) {
                        case 0 -> Optional.empty();
                        case 1 -> throw new SQLException("unavailable");
                        case 2 -> Optional.of(x.observation(List.of(),x.retrievals));
                        default -> Optional.of(x.observation(x.messages,List.of()));
                    };
                });
                check("fail closed read "+at+" fault "+fault,candidate.isEmpty() && reads.get()==at && x.receipt.opened==(at<=2?0:1));
            }
        }
        var invalidContext=new Fixture();invalidContext.context=()->new LabSourceEvidenceV3.Context(binding(invalidContext.binding,"f".repeat(64)),invalidContext.state.holdRevision(),invalidContext.state.deploymentId(),invalidContext.state.trustRevision(),invalidContext.state.trustDigest());
        check("context cannot substitute digest",invalidContext.prepare((r,org)->{throw new AssertionError("must reject first");}).isEmpty() && invalidContext.receipt.opened==0);
        var noSource=new Fixture();check("no inventory source denies",noSource.prepare(null).isEmpty() && noSource.receipt.opened==0);
        var nullContext=new Fixture();nullContext.context=()->null;check("null context denies",nullContext.prepare((r,org)->Optional.of(nullContext.observation)).isEmpty() && nullContext.receipt.opened==0);
        var interrupted=new Fixture();
        boolean interruptDenied;
        boolean interruptPreserved;
        try {
            interruptDenied=interrupted.prepare((r,org)->{throw new InterruptedException("fixture");}).isEmpty();
        } finally {
            interruptPreserved=Thread.interrupted();
        }
        check("interrupt denies without consuming",interruptDenied && interruptPreserved && interrupted.receipt.opened==0);
        // An already consumed event is never restored or retried by the new path.
        var replay=new Fixture();check("first candidate",replay.prepare((r,org)->Optional.of(replay.observation)).isPresent());
        check("replay denied",replay.prepare((r,org)->Optional.of(replay.observation)).isEmpty());
        System.out.println("INDEPENDENT INVENTORY JAVA PASS: "+checks+" checks; simulated JDBC, V111 not provisioned");
        return checks;
    }
    public static void main(String[] args) throws Exception {
        if (runChecks()!=130) throw new AssertionError("Unexpected inventory check count");
    }
}
