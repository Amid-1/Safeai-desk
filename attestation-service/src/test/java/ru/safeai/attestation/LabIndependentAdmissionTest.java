package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static ru.safeai.attestation.LabPersistentIntentTest.*;

/** Deterministic admission contract, no real database or signing claim. */
final class LabIndependentAdmissionTest {
    private static final Instant NOW = START.plusSeconds(240);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String RECEIPT_URL = "jdbc:postgresql://127.0.0.1:5432/safeai_attestation_lab";
    private static final String BACKEND_URL = "jdbc:postgresql://127.0.0.1:5433/safeai_v106_disposable";
    private static int checks;

    private static void check(String label, boolean condition) {
        if (!condition) throw new AssertionError(label);
        checks++;
        System.out.println("PASS INDEPENDENT ADMISSION " + label);
    }

    private static LabSourceEvidenceV3.Prepared prepared(LabIndependentInventoryTest.Fixture data) throws Exception {
        var material = LabTrustFixture.create(NOW, NOW.plusSeconds(60));
        var pin = material.pin();
        var s = data.state;
        var state = new LabCandidateHandoff.State(s.binding(), s.pair(), s.holdRevision(), s.grantId(),
            s.grantRevision(), s.grantExpiresAt(), pin.deploymentId(), pin.revision(), pin.snapshotSha256());
        var intent = new LabCandidateHandoff.Intent(data.intent.operation(), data.intent.permitId(), state,
            data.intent.createdAt(), data.intent.expiresAt());
        data.receipt.fill(intent);
        var trust = new IndependentTrustReader(pin.deploymentId(), material.root(), material.fingerprint(),
            material::snapshot, material::pinBytes, CLOCK);
        return LabSourceEvidenceV3.prepareTrusted(intent, OWNER, APPROVER, (a,b)->Optional.of(state.pair()),
            (r,o,a)->Optional.of(data.authority()), trust, (r,o)->Optional.of(data.observation),
            new JdbcPersistentIntentLab(new LabPersistentIntentTest.Jdbc().source(), data.receipt.source()), CLOCK).orElseThrow();
    }

    private static final class Fixture implements LabIndependentAdmission.Sources {
        final LabIndependentInventoryTest.Fixture data = new LabIndependentInventoryTest.Fixture();
        final LabSourceEvidenceV3.Prepared prepared = prepared(data);
        final JdbcCommittedReceiptReader.Observation receipt = new JdbcCommittedReceiptReader.Observation(
            prepared.receipt(), prepared.intent().state().pair(), START, NOW, NOW, NOW, prepared.expiresAt());
        JdbcCommittedReceiptReader.Observation first = receipt, last = receipt;
        ChatExecutionAuthorityReader.Observation authority = data.authority(), confirmation = authority;
        JdbcInventorySource.Observation inventory = data.observation;
        Instant before = NOW, after = NOW;
        int receipts, authorities, clocks;
        String failure = "";
        boolean interrupt;
        final List<String> order = new ArrayList<>();
        Fixture() throws Exception { }
        private void record(String name) throws Exception {
            order.add(name);
            if (name.equals(failure)) {
                if (interrupt) throw new InterruptedException("fixture");
                throw new SQLException("fixture");
            }
        }
        @Override public Optional<JdbcCommittedReceiptReader.Observation> receipt(LabSourceEvidenceV3.Prepared input) throws Exception {
            if (input != prepared) throw new AssertionError("Expected original Prepared instance");
            record("receipt" + ++receipts);
            return Optional.ofNullable(receipts == 1 ? first : last);
        }
        @Override public Optional<ChatExecutionAuthorityReader.Observation> authority(Binding b) throws Exception {
            if (!b.equals(prepared.intent().state().binding())) throw new AssertionError("Wrong authority query scope");
            record("authority" + ++authorities);
            return Optional.ofNullable(authorities == 1 ? authority : confirmation);
        }
        @Override public Optional<JdbcInventorySource.Observation> inventory(Binding b) throws Exception {
            if (!b.equals(prepared.intent().state().binding())) throw new AssertionError("Wrong inventory query scope");
            record("inventory");
            return Optional.ofNullable(inventory);
        }
        @Override public Instant backendNow() throws Exception {
            record("clock" + ++clocks);
            return clocks == 1 ? before : after;
        }
        Optional<LabIndependentAdmission.Observation> observe() { return observe(CLOCK, ()->0L); }
        Optional<LabIndependentAdmission.Observation> observe(Clock clock, LongSupplier ticks) {
            return new LabIndependentAdmission(this, clock, ticks).observe(prepared);
        }
    }

    /** Each record field is changed independently, not merely a whole invalid fixture. */
    private static <T extends Record> T replace(T original, String name, Object replacement) throws Exception {
        var components = original.getClass().getRecordComponents();
        var types = new Class<?>[components.length];
        var args = new Object[components.length];
        for (int i=0;i<components.length;i++) {
            types[i] = components[i].getType();
            args[i] = components[i].getName().equals(name) ? replacement : components[i].getAccessor().invoke(original);
        }
        @SuppressWarnings("unchecked") T value = (T) original.getClass().getDeclaredConstructor(types).newInstance(args);
        return value;
    }

    private static Object changed(Object value) {
        return switch (value) {
            case UUID ignored -> UUID.randomUUID();
            case Long number -> number + 1;
            case Instant time -> time.plusSeconds(1);
            case String ignored -> "f".repeat(64);
            case List<?> ignored -> List.of(UUID.randomUUID());
            default -> throw new AssertionError("Unrecognized field");
        };
    }

    private static void observations() throws Exception {
        var f = new Fixture();
        var observed = f.observe().orElseThrow();
        var order = List.of("receipt1","clock1","authority1","inventory","authority2","clock2","receipt2");
        check("exact read order and scopes", f.order.equals(order));
        check("preserves original deadline and confirmed fields", observed.deadline().equals(f.prepared.expiresAt())
            && observed.receipt().equals(f.last) && observed.authority().equals(f.confirmation)
            && observed.inventory().equals(f.inventory) && observed.backendCheckedAt().equals(NOW)
            && observed.completedAt().equals(NOW));
        for (String stage : order) {
            var fault = new Fixture(); fault.failure = stage;
            check("no fallback after " + stage, fault.observe().isEmpty()
                && fault.order.equals(order.subList(0, order.indexOf(stage)+1)));
        }
        var interrupted = new Fixture(); interrupted.failure = "inventory"; interrupted.interrupt = true;
        check("interruption denied and preserved", interrupted.observe().isEmpty() && Thread.currentThread().isInterrupted());
        check("clear test thread interrupt", Thread.interrupted());
        for (int i=0;i<5;i++) {
            var missing = new Fixture();
            switch (i) {
                case 0 -> missing.first=null;
                case 1 -> missing.authority=null;
                case 2 -> missing.inventory=null;
                case 3 -> missing.confirmation=null;
                case 4 -> missing.last=null;
                default -> throw new AssertionError();
            }
            check("absent source " + i, missing.observe().isEmpty());
        }
        var missing = new Fixture();
        check("missing Prepared", new LabIndependentAdmission(missing,CLOCK,()->0).observe(null).isEmpty()
            && missing.order.isEmpty());
        var diagnostic = new LabIndependentInventoryTest.Fixture();
        check("non-strict Prepared denied before source access", new LabIndependentAdmission(missing,CLOCK,()->0)
            .observe(diagnostic.prepare((r,o)->Optional.of(diagnostic.observation)).orElseThrow()).isEmpty()
            && missing.order.isEmpty());
        for (var component : f.authority.getClass().getRecordComponents()) {
            if (component.getName().equals("observedAt")) continue;
            for (boolean second : List.of(false,true)) {
                var drift = new Fixture();
                var value = drift.authority;
                var modified = replace(value,component.getName(),changed(component.getAccessor().invoke(value)));
                if (second) drift.confirmation=modified; else drift.authority=modified;
                check("authority drift " + component.getName() + " second=" + second, drift.observe().isEmpty());
            }
        }
        for (var component : f.inventory.getClass().getRecordComponents()) {
            if (component.getName().equals("observedAt")) continue;
            var drift = new Fixture(); var value=drift.inventory;
            drift.inventory=replace(value,component.getName(),changed(component.getAccessor().invoke(value)));
            check("inventory drift " + component.getName(), drift.observe().isEmpty());
        }
        for (String field : List.of("receipt","identity","deadline","completedAt")) {
            var drift = new Fixture(); var other = new Fixture();
            Object altered = switch(field) {
                case "receipt" -> other.receipt.receipt();
                case "identity" -> other.receipt.identity();
                case "deadline" -> drift.prepared.expiresAt().plusSeconds(1);
                case "completedAt" -> NOW.minusNanos(1);
                default -> throw new AssertionError();
            };
            drift.first=replace(drift.first,field,altered);
            check("first receipt substitution " + field, drift.observe().isEmpty());
        }
        var futureReceipt = new Fixture(); futureReceipt.last=replace(futureReceipt.last,"completedAt",NOW.plusSeconds(1));
        check("receipt completion in future", futureReceipt.observe().isEmpty());
        var changedRegistration=new Fixture(); changedRegistration.last=replace(changedRegistration.last,"registeredAt",START.plusSeconds(1));
        check("changed registration denied", changedRegistration.observe().isEmpty());
        var oldReceipt=new Fixture(); oldReceipt.last=replace(oldReceipt.last,"observedAt",NOW.minusNanos(1));
        check("receipt server rollback", oldReceipt.observe().isEmpty());
    }

    private static Clock sequence(Instant... times) {
        var index = new AtomicInteger();
        return new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return Clock.fixed(instant(),zone); }
            @Override public Instant instant() { return times[Math.min(index.getAndIncrement(),times.length-1)]; }
        };
    }
    private static LongSupplier ticks(long... values) {
        var index=new AtomicInteger(); return ()->values[Math.min(index.getAndIncrement(),values.length-1)];
    }
    private static void timeBounds() throws Exception {
        var early = new Fixture(); check("before issuance", early.observe(Clock.fixed(NOW.minusSeconds(1),ZoneOffset.UTC),()->0).isEmpty());
        var expired = new Fixture(); check("expiry equality", expired.observe(Clock.fixed(expired.prepared.expiresAt(),ZoneOffset.UTC),()->0).isEmpty());
        var dbExpired = new Fixture(); dbExpired.before=dbExpired.prepared.expiresAt();
        check("backend deadline", dbExpired.observe().isEmpty());
        var dbRollback=new Fixture(); dbRollback.after=NOW.minusNanos(1);
        check("backend rollback", dbRollback.observe().isEmpty());
        var authorityOld=new Fixture(); authorityOld.authority=replace(authorityOld.authority,"observedAt",NOW.minusNanos(1));
        check("old authority", authorityOld.observe().isEmpty());
        var inventoryOld=new Fixture(); inventoryOld.inventory=replace(inventoryOld.inventory,"observedAt",NOW.minusNanos(1));
        check("old inventory", inventoryOld.observe().isEmpty());
        var ordering=new Fixture(); ordering.authority=replace(ordering.authority,"observedAt",NOW.plusNanos(1));
        check("inventory predates authority", ordering.observe().isEmpty());
        var staleConfirmation=new Fixture(); staleConfirmation.confirmation=replace(staleConfirmation.confirmation,"observedAt",NOW.minusNanos(1));
        check("old authority confirmation", staleConfirmation.observe().isEmpty());
        var futureConfirmation=new Fixture(); futureConfirmation.confirmation=replace(futureConfirmation.confirmation,"observedAt",NOW.plusNanos(1));
        check("future authority confirmation", futureConfirmation.observe().isEmpty());
        var lateDb=new Fixture(); lateDb.after=lateDb.prepared.expiresAt();
        check("post-query backend expiry", lateDb.observe().isEmpty());
        var rollback=new Fixture(); check("JVM rollback before final receipt",rollback.observe(sequence(NOW,NOW,NOW.minusNanos(1)),()->0).isEmpty());
        var lateStart=new Fixture(); check("JVM expiry before final receipt",lateStart.observe(sequence(NOW,NOW,lateStart.prepared.expiresAt()),()->0).isEmpty());
        var lateEnd=new Fixture(); check("JVM expiry after final read",lateEnd.observe(sequence(NOW,NOW,NOW,lateEnd.prepared.expiresAt()),()->0).isEmpty());
        for (long[] values : List.of(new long[]{10,8,9},new long[]{0,10,9},new long[]{10,0,20},new long[]{0,1,15_000_000_000L})) {
            var elapsed=new Fixture(); check("monotonic denial " + java.util.Arrays.toString(values),elapsed.observe(CLOCK,ticks(values)).isEmpty());
        }
        var tail=new Fixture(); tail.after=tail.prepared.expiresAt().minusNanos(1000);
        check("backend tail precision guard",tail.observe().isEmpty());
        var skew=new Fixture(); skew.before=NOW.minusSeconds(1); skew.after=NOW.minusMillis(500);
        skew.authority=replace(skew.authority,"observedAt",skew.before); skew.confirmation=skew.authority;
        skew.inventory=replace(skew.inventory,"observedAt",skew.before);
        check("Backend clocks compared only in Backend domain",skew.observe().isPresent());
    }

    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler h) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},h));
    }
    private static DataSource dbClock(boolean auto, boolean readOnly, int isolation, int rows, boolean nullClock, boolean closeFault) {
        return proxy(DataSource.class,(o,m,a)-> {
            if (!m.getName().equals("getConnection")) throw new AssertionError(m.getName());
            return proxy(Connection.class,(c,cm,ca)->switch(cm.getName()) {
                case "getAutoCommit" -> auto;
                case "isReadOnly" -> readOnly;
                case "getTransactionIsolation" -> isolation;
                case "prepareStatement" -> {
                    if (!"SELECT pg_catalog.clock_timestamp() AS db_now".equals(ca[0])) throw new AssertionError("Unexpected SQL");
                    yield proxy(PreparedStatement.class,(p,pm,pa)->switch(pm.getName()) {
                        case "setQueryTimeout" -> { if (!Integer.valueOf(5).equals(pa[0])) throw new AssertionError("Timeout"); yield null; }
                        case "setMaxRows" -> { if (!Integer.valueOf(2).equals(pa[0])) throw new AssertionError("Limit"); yield null; }
                        case "executeQuery" -> {
                            var row=new AtomicInteger();
                            yield proxy(ResultSet.class,(r,rm,ra)->switch(rm.getName()) {
                                case "next" -> row.incrementAndGet()<=rows;
                                case "getObject" -> { if (!"db_now".equals(ra[0])) throw new AssertionError("Column"); yield nullClock?null:NOW.atOffset(ZoneOffset.UTC); }
                                case "close" -> null;
                                default -> throw new AssertionError(rm.getName());
                            });
                        }
                        case "close" -> null;
                        default -> throw new AssertionError(pm.getName());
                    });
                }
                case "close" -> { if (closeFault) throw new SQLException("close fixture"); yield null; }
                default -> throw new AssertionError(cm.getName());
            });
        });
    }
    private static void factories() throws Exception {
        char[] r={'r'}, a={'a'}, i={'i'};
        var configured = LabIndependentAdmission.local(RECEIPT_URL,r,BACKEND_URL,a,i,CLOCK);
        check("valid explicit disposable factory denies missing prepared candidate",configured.observe(null).isEmpty());
        int rc=Connection.TRANSACTION_READ_COMMITTED;
        check("exact bounded SQL clock",LabIndependentAdmission.databaseNow(dbClock(true,true,rc,1,false,false)).equals(NOW));
        for (DataSource bad : List.of(dbClock(false,true,rc,1,false,false),dbClock(true,false,rc,1,false,false),
            dbClock(true,true,Connection.TRANSACTION_REPEATABLE_READ,1,false,false),dbClock(true,true,rc,0,false,false),
            dbClock(true,true,rc,2,false,false),dbClock(true,true,rc,1,true,false),dbClock(true,true,rc,1,false,true))) {
            boolean denied=false;
            try { LabIndependentAdmission.databaseNow(bad); } catch(SQLException expected) { denied=true; }
            check("invalid clock result or connection",denied);
        }
        for (Runnable invalid : List.<Runnable>of(
            ()->LabIndependentAdmission.local(RECEIPT_URL,r,RECEIPT_URL,a,i,CLOCK),
            ()->LabIndependentAdmission.local(RECEIPT_URL,r,BACKEND_URL,r,i,CLOCK),
            ()->LabIndependentAdmission.local(RECEIPT_URL,r,BACKEND_URL,a,r,CLOCK),
            ()->LabIndependentAdmission.local(RECEIPT_URL,r,BACKEND_URL,a,a,CLOCK),
            ()->LocalDataSource.backendReader(BACKEND_URL,"postgres",r),
            ()->LocalDataSource.backendReader(RECEIPT_URL,"safeai_erasure_authority_source",r),
            ()->LocalDataSource.backendReader(BACKEND_URL,"safeai_erasure_inventory_source",null))) {
            boolean denied=false;
            try { invalid.run(); } catch(IllegalArgumentException expected) { denied=true; }
            check("invalid endpoint, role or credential",denied);
        }
    }
    static int runChecks() throws Exception {
        checks=0;
        observations(); timeBounds(); factories();
        System.out.println("INDEPENDENT ADMISSION JAVA PASS: " + checks + " checks; simulated sources; no PERMIT");
        return checks;
    }
    public static void main(String[] args) throws Exception { runChecks(); }
}
