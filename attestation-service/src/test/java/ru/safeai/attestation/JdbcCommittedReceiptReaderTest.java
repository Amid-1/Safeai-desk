package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader.Observation;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.LongSupplier;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.attestation.LabPersistentIntentTest.*;

final class JdbcCommittedReceiptReaderTest {
    private static final Instant ISSUED = START.plusSeconds(240);
    private static final Instant NOW = ISSUED.plusSeconds(1);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static int count;

    private static void check(String label, boolean condition) {
        if (!condition) throw new AssertionError(label);
        count++;
        System.out.println("PASS RECEIPT JDBC " + label);
    }

    private static void checkFactory(String label, boolean expected, Supplier<JdbcCommittedReceiptReader> factory) {
        boolean accepted;
        try {
            Objects.requireNonNull(factory.get());
            accepted = true;
        } catch (IllegalArgumentException rejected) {
            accepted = false;
        }
        check(label, accepted == expected);
    }

    private static LabSourceEvidenceV3.Prepared prepared() throws Exception {
        var i = fixture();
        var s = i.state();
        var b = s.binding();
        var db = new Jdbc();
        db.fill(i);
        return LabSourceEvidenceV3.prepare(i, OWNER, APPROVER, (a,z) -> Optional.of(s.pair()),
            (r,o,a) -> Optional.of(new Observation(b.requestId(), b.organizationId(), b.executionApproverId(),
                s.grantId(), s.grantRevision(), s.grantExpiresAt(), ISSUED, b.ownerId(), b.reviewerId(),
                b.chatId(), b.caseVersion(), b.resourceVersion(), b.reviewVersion(), s.holdRevision(),
                b.ownerTokenVersion(), b.reviewerTokenVersion(), b.approverTokenVersion(),
                b.organizationAuthVersion(), b.policyVersion(), b.authorityEpoch(), b.allHoldsEpoch(), b.intakeDigest())),
            () -> new LabSourceEvidenceV3.Context(b,s.holdRevision(),s.deploymentId(),s.trustRevision(),s.trustDigest()),
            new JdbcPersistentIntentLab(new Jdbc().source(),db.source()),
            Clock.fixed(ISSUED,ZoneOffset.UTC)).orElseThrow();
    }

    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler h) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, h));
    }

    private static final class Reader {
        final Map<String,Object> fields = new HashMap<>();
        final Map<Integer,Object> parameters = new HashMap<>();
        int opens, closes, queries, rowCloses, statementCloses, rows=1, timeout, network, maxRows;
        int clockQueries, clockStatementCloses, clockRowCloses, clockFaultAt, clockRows=1;
        Instant databaseBefore=NOW, databaseAfter=NOW;
        int isolation=Connection.TRANSACTION_READ_COMMITTED;
        boolean auto=true, readOnly, refuseReadOnly, connectFault, closeFault, statementFault, rowFault;
        SQLException queryFailure;
        String sql;
        Object last;
        Reader(LabSourceEvidenceV3.Prepared p) throws Exception {
            var i=p.intent(); var s=i.state(); var r=p.receipt(); var c=r.consumed();
            fields.put("operation_id",r.operation()); fields.put("permit_id",r.permit());
            fields.put("intent_digest",r.digest()); fields.put("owner_event",r.owner()); fields.put("approver_event",r.approver());
            fields.put("registry_epoch",c.epoch());
            date("owner_authenticated_at",c.ownerAuth()); date("approver_authenticated_at",c.approverAuth());
            date("consumed_at",c.consumedAt()); date("created_at",i.createdAt());
            date("registered_at",i.createdAt().plusSeconds(1)); date("expires_at",i.expiresAt());
            date("observed_at",NOW);
            date("source_deadline",i.expiresAt().isBefore(c.consumedAt().plusSeconds(15))
                ? i.expiresAt() : c.consumedAt().plusSeconds(15));
            fields.put("canonical_intent",i.canonicalBytes());
            fields.put("canonical_context",LabEvidence.contextBytes(i.operation(),s.pair(),s.binding(),s.holdRevision()));
            actor("owner",s.pair().owner()); actor("approver",s.pair().approver());
        }
        void date(String k,Instant t) { fields.put(k,t.atOffset(ZoneOffset.UTC)); }
        void actor(String k, IdentityBindingService.Active a) {
            var r=a.reference();
            fields.put(k+"_binding",r.bindingId()); fields.put(k+"_issuer",r.issuer());
            fields.put(k+"_subject",UUID.fromString(r.subject())); fields.put(k+"_organization",a.organizationId());
            fields.put(k+"_user",a.userId()); fields.put(k+"_enrolled_epoch",r.enrolledEpoch());
        }
        DataSource source() {
            return proxy(DataSource.class,(o,m,a)-> {
                if (!m.getName().equals("getConnection") || m.getParameterCount()!=0) throw new AssertionError(m.getName());
                opens++;
                if (connectFault) throw new SQLException("injected connection");
                return proxy(Connection.class,(c,cm,ca)->switch(cm.getName()) {
                    case "getAutoCommit" -> auto;
                    case "getTransactionIsolation" -> isolation;
                    case "setNetworkTimeout" -> { network=(Integer)ca[1]; yield null; }
                    case "setReadOnly" -> { readOnly=(Boolean)ca[0] && !refuseReadOnly; yield null; }
                    case "isReadOnly" -> readOnly;
                    case "prepareStatement" -> {
                        String query=(String)ca[0];
                        if ("SELECT pg_catalog.clock_timestamp() AS db_now".equals(query)) yield clockStatement();
                        sql=query;
                        yield statement();
                    }
                    case "close" -> { closes++; if(closeFault) throw new SQLException("injected close"); yield null; }
                    default -> throw new AssertionError(cm.getName());
                });
            });
        }
        PreparedStatement clockStatement() {
            return proxy(PreparedStatement.class,(o,m,a)->switch(m.getName()) {
                case "setQueryTimeout" -> {
                    if (!Integer.valueOf(5).equals(a[0])) throw new AssertionError("Clock query timeout");
                    yield null;
                }
                case "setMaxRows" -> {
                    if (!Integer.valueOf(2).equals(a[0])) throw new AssertionError("Clock row bound");
                    yield null;
                }
                case "executeQuery" -> {
                    int number=++clockQueries;
                    if (number==clockFaultAt) throw new SQLException("injected clock sample failure","08006");
                    Instant sample=number%2==1?databaseBefore:databaseAfter;
                    var cursor=new AtomicInteger();
                    yield proxy(ResultSet.class,(result,rm,ra)->switch(rm.getName()) {
                        case "next" -> cursor.incrementAndGet()<=clockRows;
                        case "getObject" -> {
                            if (!"db_now".equals(ra[0])) throw new AssertionError("Unexpected clock column");
                            yield sample==null?null:sample.atOffset(ZoneOffset.UTC);
                        }
                        case "close" -> { clockRowCloses++; yield null; }
                        default -> throw new AssertionError(rm.getName());
                    });
                }
                case "close" -> { clockStatementCloses++; yield null; }
                default -> throw new AssertionError(m.getName());
            });
        }
        PreparedStatement statement() {
            return proxy(PreparedStatement.class,(o,m,a)->switch(m.getName()) {
                case "setQueryTimeout" -> { timeout=(Integer)a[0]; yield null; }
                case "setMaxRows" -> { maxRows=(Integer)a[0]; yield null; }
                case "setObject","setString" -> { parameters.put((Integer)a[0],a[1]); yield null; }
                case "executeQuery" -> { queries++; if(queryFailure!=null) throw queryFailure; yield result(); }
                case "close" -> { statementCloses++; if(statementFault) throw new SQLException("injected statement close"); yield null; }
                default -> throw new AssertionError(m.getName());
            });
        }
        ResultSet result() {
            var cursor=new AtomicInteger();
            return proxy(ResultSet.class,(o,m,a)->switch(m.getName()) {
                case "next" -> cursor.incrementAndGet()<=rows;
                case "getObject","getString","getBytes" -> fields.get((String)a[0]);
                case "getLong" -> { last=fields.get((String)a[0]); yield last==null?0L:(Long)last; }
                case "wasNull" -> last==null;
                case "close" -> { rowCloses++; if(rowFault) throw new SQLException("injected row close"); yield null; }
                default -> throw new AssertionError(m.getName());
            });
        }
    }

    private static Clock sequence(Instant... times) {
        var cursor=new AtomicInteger();
        return new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { throw new UnsupportedOperationException(); }
            @Override public Instant instant() { return times[Math.min(cursor.getAndIncrement(),times.length-1)]; }
        };
    }

    private static JdbcCommittedReceiptReader simulated(Reader r,Clock clock) {
        return new JdbcCommittedReceiptReader(r.source(),clock,()->0L);
    }

    private static LongSupplier ticks(long... values) {
        var cursor=new AtomicInteger();
        return () -> values[Math.min(cursor.getAndIncrement(),values.length-1)];
    }

    private static boolean denied(Reader r,LabSourceEvidenceV3.Prepared p,Clock clock) {
        return simulated(r,clock).observe(p).isEmpty();
    }

    private static boolean classifiedDenial(Reader r,LabSourceEvidenceV3.Prepared p,Clock clock,String code) {
        return classifiedDenial(simulated(r,clock),p,code);
    }

    private static boolean classifiedDenial(JdbcCommittedReceiptReader adapter,LabSourceEvidenceV3.Prepared p,String code) {
        var attempt=adapter.attempt(p);
        return attempt.observation().isEmpty() && code.equals(attempt.denial());
    }

    private static boolean queryDenied(LabSourceEvidenceV3.Prepared p,SQLException failure,String code) throws Exception {
        var fixture=new Reader(p);
        fixture.queryFailure=failure;
        return classifiedDenial(fixture,p,CLOCK,code) && fixture.opens==1 && fixture.queries==1
            && fixture.clockQueries==1 && fixture.statementCloses==1 && fixture.closes==1;
    }

    static int runChecks() throws Exception {
        count=0;
        var p=prepared(); var r=new Reader(p);
        var adapter=simulated(r,CLOCK);
        var observed=adapter.observe(p).orElseThrow();
        check("exact snapshot and original deadline", observed.receipt().equals(p.receipt())
            && observed.identity().equals(p.intent().state().pair()) && observed.observedAt().equals(NOW)
            && observed.databaseCheckedAt().equals(NOW)
            && observed.completedAt().equals(NOW) && observed.deadline().equals(p.expiresAt()));
        var receipt=p.receipt();
        check("one receipt query and two bounded clock samples; exact parameter binding; close all",
            r.opens==1 && r.closes==1 && r.queries==1 && r.rowCloses==1 && r.statementCloses==1
                && r.clockQueries==2 && r.clockStatementCloses==2 && r.clockRowCloses==2
                && r.timeout==5 && r.network==5000 && r.maxRows==2 && r.readOnly
                && r.sql.equals("SELECT * FROM persistent_intent_lab.read_committed_receipt(?,?,?,?,?)")
                && r.parameters.equals(Map.of(1,receipt.operation(),2,receipt.permit(),3,receipt.digest(),4,receipt.owner(),5,receipt.approver())));
        check("second explicit read opens a fresh connection",adapter.observe(p).isPresent()
            && r.opens==2 && r.closes==2 && r.queries==2 && r.clockQueries==4);
        // Every returned column is mandatory and every substitution is denied.
        for (String field : r.fields.keySet().stream().sorted().toList()) {
            var missing=new Reader(p); missing.fields.remove(field);
            check("NULL "+field, denied(missing,p,CLOCK));
            var changed=new Reader(p); Object old=changed.fields.get(field);
            Object wrong=switch(old) {
                case UUID ignored -> UUID.randomUUID();
                case Long n -> n+100;
                case String ignored -> "forged";
                case byte[] bytes -> { byte[] copy=bytes.clone(); copy[0]^=1; yield copy; }
                // registered_at may vary legitimately within the chronology; move all dates past deadline.
                case java.time.OffsetDateTime ignored -> p.expiresAt().plusSeconds(1).atOffset(ZoneOffset.UTC);
                default -> throw new AssertionError(field);
            };
            changed.fields.put(field,wrong);
            check("substitution "+field,denied(changed,p,CLOCK));
        }
        for (String field : new String[]{"registry_epoch","owner_enrolled_epoch","approver_enrolled_epoch"}) {
            var bad=new Reader(p); bad.fields.put(field,0L);
            check("zero "+field,denied(bad,p,CLOCK));
        }
        var nil=new Reader(p); nil.fields.put("operation_id",new UUID(0,0));
        check("nil UUID denied",denied(nil,p,CLOCK));
        var early=new Reader(p); early.date("registered_at",p.intent().createdAt().minusSeconds(1));
        check("registration before creation denied",denied(early,p,CLOCK));
        var stale=new Reader(p); stale.date("observed_at",NOW.minusNanos(1));
        check("stale snapshot denied",classifiedDenial(stale,p,CLOCK,"DB_CLOCK_BEFORE_QUERY"));
        // Actual regression: a fresh read may be earlier than the host's wall clock.
        var behind=new Reader(p);
        behind.databaseBefore=NOW.minusMillis(30);
        behind.date("observed_at",NOW.minusMillis(20));
        behind.databaseAfter=NOW.minusMillis(10);
        var behindResult=simulated(behind,CLOCK).observe(p).orElseThrow();
        check("fresh PostgreSQL clock behind JVM accepted without extending deadline",
            behindResult.observedAt().equals(NOW.minusMillis(20)) && behindResult.deadline().equals(p.expiresAt()));
        var ahead=new Reader(p);
        ahead.databaseBefore=NOW.plusMillis(10);
        ahead.date("observed_at",NOW.plusMillis(20));
        ahead.databaseAfter=NOW.plusMillis(30);
        var aheadResult=simulated(ahead,CLOCK).observe(p).orElseThrow();
        check("fresh PostgreSQL clock ahead of JVM accepted without extending deadline",
            aheadResult.databaseCheckedAt().equals(NOW.plusMillis(30)) && aheadResult.deadline().equals(p.expiresAt()));
        var beforeConsumption=new Reader(p);
        beforeConsumption.databaseBefore=p.receipt().consumed().consumedAt().minusNanos(1);
        check("database rollback before known consumption denied",
            classifiedDenial(beforeConsumption,p,CLOCK,"DB_CLOCK_BEFORE_CONSUMPTION") && beforeConsumption.queries==0);
        var preExpired=new Reader(p); preExpired.databaseBefore=p.expiresAt();
        check("database pre-query deadline equality denied without receipt read",
            classifiedDenial(preExpired,p,CLOCK,"DB_PRE_QUERY_DEADLINE") && preExpired.queries==0);
        var afterRollback=new Reader(p); afterRollback.databaseAfter=NOW.minusNanos(1);
        check("database rollback after receipt denied",classifiedDenial(afterRollback,p,CLOCK,"DB_CLOCK_ROLLBACK_AFTER_QUERY"));
        var postExpired=new Reader(p); postExpired.databaseAfter=p.expiresAt();
        check("database post-query deadline equality denied",classifiedDenial(postExpired,p,CLOCK,"DB_FINAL_DEADLINE"));
        var clockNull=new Reader(p); clockNull.databaseBefore=null;
        check("NULL database clock sample denied without receipt read",denied(clockNull,p,CLOCK) && clockNull.queries==0);
        var clockMissing=new Reader(p); clockMissing.clockRows=0;
        check("missing database clock sample denied without receipt read",denied(clockMissing,p,CLOCK) && clockMissing.queries==0);
        var clockDuplicate=new Reader(p); clockDuplicate.clockRows=2;
        check("duplicate database clock sample denied without receipt read",denied(clockDuplicate,p,CLOCK) && clockDuplicate.queries==0);
        var clockPreFault=new Reader(p); clockPreFault.clockFaultAt=1;
        check("database pre-sample failure denies without receipt read",
            classifiedDenial(clockPreFault,p,CLOCK,"DB_CLOCK_PRE_SQLSTATE_08006") && clockPreFault.queries==0);
        var clockPostFault=new Reader(p); clockPostFault.clockFaultAt=2;
        check("database post-sample failure denies without retry",
            classifiedDenial(clockPostFault,p,CLOCK,"DB_CLOCK_POST_SQLSTATE_08006")
                && clockPostFault.queries==1 && clockPostFault.closes==1);
        var monotonicRollback=new Reader(p);
        check("monotonic clock rollback denied",classifiedDenial(
            new JdbcCommittedReceiptReader(monotonicRollback.source(),CLOCK,ticks(100,200,150)),p,"MONOTONIC_CLOCK_ROLLBACK"));
        var monotonicStartRollback=new Reader(p);
        check("monotonic clock rollback before post-sample denied",classifiedDenial(
            new JdbcCommittedReceiptReader(monotonicStartRollback.source(),CLOCK,ticks(100,50,150)),p,"MONOTONIC_CLOCK_ROLLBACK"));
        var elapsedRollback=new Reader(p);
        check("monotonic final tick before start denied",classifiedDenial(
            new JdbcCommittedReceiptReader(elapsedRollback.source(),CLOCK,ticks(100,125,99)),p,"MONOTONIC_CLOCK_ROLLBACK"));
        var elapsedExpired=new Reader(p);
        long remaining=Duration.between(NOW,p.expiresAt()).toNanos();
        check("monotonic elapsed deadline denies despite unchanged wall clock",classifiedDenial(
            new JdbcCommittedReceiptReader(elapsedExpired.source(),CLOCK,ticks(0,1,remaining)),p,"FINAL_DEADLINE"));
        var closeExpired=new Reader(p);
        closeExpired.databaseBefore=p.expiresAt().minusMillis(3);
        closeExpired.date("observed_at",p.expiresAt().minusMillis(2));
        closeExpired.databaseAfter=p.expiresAt().minusMillis(1);
        check("database clock roundtrip and close time cannot extend deadline",classifiedDenial(
            new JdbcCommittedReceiptReader(closeExpired.source(),CLOCK,ticks(0,1_000_000,2_000_000)),p,"DB_FINAL_DEADLINE"));
        var deadline=new Reader(p); deadline.date("observed_at",p.expiresAt());
        check("DB deadline equality denied",denied(deadline,p,CLOCK));
        var noRows=new Reader(p); noRows.rows=0;
        check("zero rows denied",classifiedDenial(noRows,p,CLOCK,"NO_VISIBLE_RECEIPT"));
        var duplicate=new Reader(p); duplicate.rows=2;
        check("duplicate rows denied",denied(duplicate,p,CLOCK));
        var auto=new Reader(p); auto.auto=false;
        check("nonautocommit denied before query",denied(auto,p,CLOCK) && auto.queries==0 && auto.closes==1);
        var isolation=new Reader(p); isolation.isolation=Connection.TRANSACTION_REPEATABLE_READ;
        check("wrong isolation denied",denied(isolation,p,CLOCK) && isolation.queries==0);
        var rw=new Reader(p); rw.refuseReadOnly=true;
        check("read-write driver denied",denied(rw,p,CLOCK) && rw.queries==0);
        var connect=new Reader(p); connect.connectFault=true;
        check("connect failure no retry",denied(connect,p,CLOCK) && connect.opens==1);
        check("query failure no retry",queryDenied(p,
            new SQLException("injected query with private fixture detail","42501"),"QUERY_SQLSTATE_42501"));
        // Verify closed denials and exact sanitized diagnostics, not raw server text.
        check("unsafe receipt reader SQL rejection classified without data leak",queryDenied(p,
            new SQLException("UNSAFE_RECEIPT_READER private fixture detail","42501"),
            "QUERY_SQLSTATE_42501_UNSAFE_RECEIPT_READER"));
        check("unsafe identity registry actor SQL rejection classified without data leak",queryDenied(p,
            new SQLException("UNSAFE_IDENTITY_REGISTRY_ACTOR private fixture detail","42501"),
            "QUERY_SQLSTATE_42501_UNSAFE_IDENTITY_REGISTRY_ACTOR"));
        check("SQL rejection without message stays closed",queryDenied(p,
            new SQLException(null,"42501"),"QUERY_SQLSTATE_42501"));
        check("malformed SQLSTATE not leaked",queryDenied(p,
            new SQLException("private fixture detail","not-a-sqlstate"),"QUERY_SQLSTATE_UNKNOWN"));
        var close=new Reader(p);close.closeFault=true;
        check("connection close failure denies",denied(close,p,CLOCK) && close.opens==1);
        var statement=new Reader(p);statement.statementFault=true;
        check("statement close failure denies",denied(statement,p,CLOCK) && statement.closes==1);
        var row=new Reader(p);row.rowFault=true;
        check("result close failure denies",denied(row,p,CLOCK) && row.closes==1);
        var missing=new Reader(p);
        check("no Prepared no read",denied(missing,null,CLOCK) && missing.opens==0);
        var expired=new Reader(p);
        check("original deadline equality before connect",denied(expired,p,Clock.fixed(p.expiresAt(),ZoneOffset.UTC)) && expired.opens==0);
        var before=new Reader(p);
        check("before issuance denied",denied(before,p,Clock.fixed(p.issuedAt().minusNanos(1),ZoneOffset.UTC)) && before.opens==0);
        var connectLate=new Reader(p);
        check("connect crossed deadline",denied(connectLate,p,sequence(NOW,p.expiresAt())) && connectLate.queries==0);
        var rollback=new Reader(p);
        check("clock rollback during connect",denied(rollback,p,sequence(NOW,NOW.minusNanos(1))) && rollback.queries==0);
        check("clock rollback after close",denied(new Reader(p),p,sequence(NOW,NOW,NOW.minusNanos(1))));
        check("close crossed original deadline",denied(new Reader(p),p,sequence(NOW,NOW,p.expiresAt())));
        checkFactory("dedicated local factory",true,()->JdbcCommittedReceiptReader.local(
            "jdbc:postgresql://127.0.0.1:5432/safeai_attestation_lab","synthetic".toCharArray(),CLOCK));
        checkFactory("non-lab database denied",false,()->JdbcCommittedReceiptReader.local(
            "jdbc:postgresql://127.0.0.1:5432/safeai","synthetic".toCharArray(),CLOCK));
        var shorter=LabTrustedContextTest.shortReceiptFixture();
        check("short trusted preparation deadline retained",simulated(new Reader(shorter),CLOCK)
            .observe(shorter).orElseThrow().deadline().equals(shorter.expiresAt()));
        var shortExpired=new Reader(shorter);
        check("DB deadline cannot reopen expired Prepared",denied(shortExpired,shorter,
            Clock.fixed(shorter.expiresAt(),ZoneOffset.UTC)) && shortExpired.opens==0);
        check("close after shortened trusted deadline denied",denied(new Reader(shorter),shorter,
            sequence(NOW,NOW,shorter.expiresAt())));
        var shortDbExpiry=new Reader(shorter); shortDbExpiry.databaseAfter=shorter.expiresAt();
        check("database clock cannot extend shortened trusted deadline",
            classifiedDenial(shortDbExpiry,shorter,CLOCK,"DB_FINAL_DEADLINE"));
        System.out.println("COMMITTED RECEIPT JDBC JAVA PASS: "+count+" checks; simulated JDBC; no PERMIT");
        return count;
    }

    public static void main(String[] args) throws Exception {
        if (runChecks()!=109) throw new AssertionError("Unexpected check count");
    }
}
