// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/JdbcMfaEventReaderTest.java
package ru.safeai.attestation;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** Adversarial JDBC contract; actual PostgreSQL is tested by JdbcMfaEventReaderIT. */
final class JdbcMfaEventReaderTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:05Z");
    private static final UUID OP = id(1), OWNER = id(2), APPROVER = id(3);
    private static final String DIGEST = "a".repeat(64);
    private static final String URL = "jdbc:postgresql://127.0.0.1:12345/safeai_attestation_lab";
    private static final String SQL = "SELECT * FROM persistent_intent_lab.read_committed_mfa_events(?,?,?,?)";
    private static final String CLOCK_SQL = "SELECT pg_catalog.clock_timestamp() AS db_now";

    private JdbcMfaEventReaderTest() { }
    private static UUID id(long n) { return new UUID(0, n); }
    private static OffsetDateTime time(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }

    @FunctionalInterface
    private interface Method { Object call(String name, Object[] args) throws Throwable; }

    private static <T> T proxy(Class<T> type, Method method) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (obj, m, args) -> method.call(m.getName(), args)));
    }

    private static final class Fixture {
        final Map<String, Object> row = new HashMap<>();
        final List<Object> bindings = new ArrayList<>();
        final List<String> queries = new ArrayList<>();
        final AtomicLong tick = new AtomicLong();
        boolean autocommit = true, readOnly = true, failConnect, failQuery, failClose, noRow, duplicate,
            noClock, duplicateClock, failReadOnly, failNetwork, failStatementClose, failResultClose, rollbackTick,
            failPrepare, failBind, failQueryTimeout, failMaxRows, failConnectionState, failClockQuery,
            failClockStatementClose, failClockResultClose, runtimeQuery, interruptOnClose,
            noPostClock, duplicatePostClock, failPostClockQuery, nullBeforeClock, nullAfterClock,
            infiniteBeforeClock, infiniteAfterClock, wrongAfterClockType, failPostClockStatementClose, failPostClockResultClose;
        int isolation = Connection.TRANSACTION_READ_COMMITTED, connections, closes, reads;
        int openedStatements, closedStatements, openedResults, closedResults, eventQueries;
        Instant local = NOW, connectClock = NOW, dbBefore = NOW.minusMillis(2), dbAfter = NOW.plusMillis(2);
        Instant closeClock = NOW.plusMillis(5);
        long closeTick = 5_000_000, eventCloseTick;
        boolean networkSet, modeSet;

        Fixture() {
            row.put("operation_id", OP); row.put("intent_digest", DIGEST);
            row.put("owner_event", OWNER); row.put("approver_event", APPROVER);
            row.put("owner_subject", id(4)); row.put("approver_subject", id(5));
            row.put("owner_nonce_digest", "b".repeat(64)); row.put("approver_nonce_digest", "c".repeat(64));
            row.put("owner_token_digest", "d".repeat(64)); row.put("approver_token_digest", "e".repeat(64));
            row.put("owner_authenticated_at", time(NOW.minusSeconds(4)));
            row.put("approver_authenticated_at", time(NOW.minusSeconds(3)));
            row.put("consumed_at", time(NOW.minusSeconds(1))); row.put("intent_expires_at", time(NOW.plusSeconds(60)));
            row.put("observed_at", time(NOW)); row.put("source_deadline", time(NOW.plusSeconds(14)));
        }

        JdbcMfaEventReader reader() {
            Clock clock = new Clock() {
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) {
                    if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException("Only UTC fixture");
                    return this;
                }
                @Override public Instant instant() { return local; }
            };
            return new JdbcMfaEventReader(proxy(DataSource.class, (name, args) -> {
                require("getConnection".equals(name) && (args == null || args.length == 0), "fresh connection");
                connections++;
                if (failConnect) throw new SQLException("closed");
                local = connectClock;
                boolean[] closed = {false};
                return proxy(Connection.class, (method, parameters) -> {
                    require(!closed[0], "connection used/closed twice");
                    return switch (method) {
                        case "getAutoCommit" -> {
                            if (failConnectionState) throw new SQLException("connection state");
                            yield autocommit;
                        }
                        case "getTransactionIsolation" -> isolation;
                        case "setNetworkTimeout" -> {
                            require(!networkSet && parameters[1].equals(5000), "network timeout");
                            if (failNetwork) throw new SQLException("network");
                            networkSet = true;
                            yield null;
                        }
                        case "setReadOnly" -> {
                            require(networkSet && !modeSet && parameters[0].equals(true), "read-only setup");
                            if (failReadOnly) throw new SQLException("mode");
                            modeSet = true;
                            yield null;
                        }
                        case "isReadOnly" -> {
                            require(modeSet, "verify read-only state");
                            yield readOnly;
                        }
                        case "prepareStatement" -> {
                            require(networkSet && modeSet && readOnly, "SQL only after safe connection setup");
                            String query = (String) parameters[0];
                            if (failPrepare && SQL.equals(query)) throw new SQLException("prepare");
                            yield statement(query);
                        }
                        case "close" -> {
                            closed[0] = true; closes++;
                            local = closeClock;
                            tick.set(rollbackTick ? -1 : closeTick);
                            if (interruptOnClose) Thread.currentThread().interrupt();
                            if (failClose) throw new SQLException("close");
                            yield null;
                        }
                        default -> throw new AssertionError("Unexpected Connection method: " + method);
                    };
                });
            }), clock, tick::get);
        }

        private PreparedStatement statement(String query) {
            boolean db = CLOCK_SQL.equals(query);
            var expected = List.of(CLOCK_SQL, SQL, CLOCK_SQL);
            require(queries.size() < expected.size() && expected.get(queries.size()).equals(query), "exact SQL order");
            queries.add(query);
            openedStatements++;
            boolean[] configured = {false, false, false};
            boolean[] closed = {false};
            return proxy(PreparedStatement.class, (name, args) -> {
                require(!closed[0], "statement used/closed twice");
                return switch (name) {
                    case "setQueryTimeout" -> {
                        require(!configured[0] && args[0].equals(5), "query timeout");
                        if (failQueryTimeout && !db) throw new SQLException("query timeout setup");
                        configured[0] = true; yield null;
                    }
                    case "setMaxRows" -> {
                        require(configured[0] && !configured[1] && args[0].equals(2), "max rows");
                        if (failMaxRows && !db) throw new SQLException("max rows setup");
                        configured[1] = true; yield null;
                    }
                    case "setObject", "setString" -> {
                        require(!db && configured[0] && configured[1] && !configured[2]
                            && args[0].equals(bindings.size() + 1), "parameter order");
                        int n = (Integer) args[0];
                        require(n >= 1 && n <= 4 && (n == 2 ? "setString".equals(name) && args[1] instanceof String
                            : "setObject".equals(name) && args[1] instanceof UUID), "parameter type");
                        if (failBind) throw new SQLException("bind");
                        bindings.add(args[1]); yield null;
                    }
                    case "executeQuery" -> {
                        require(configured[0] && configured[1] && !configured[2], "execute exactly once");
                        configured[2] = true;
                        if (db) {
                            reads++;
                            if (failClockQuery || (reads == 2 && failPostClockQuery)) throw new SQLException("clock query");
                            int count = (noClock || (reads == 2 && noPostClock)) ? 0
                                : (duplicateClock || (reads == 2 && duplicatePostClock)) ? 2 : 1;
                            Map<String, Object> clockRow = new HashMap<>();
                            boolean before = reads == 1;
                            Object clockValue = before ? time(dbBefore) : time(dbAfter);
                            if (before ? nullBeforeClock : nullAfterClock) clockValue = null;
                            if (before ? infiniteBeforeClock : infiniteAfterClock) clockValue = OffsetDateTime.MAX;
                            if (!before && wrongAfterClockType) clockValue = "not a timestamptz";
                            clockRow.put("db_now", clockValue);
                            yield result(clockRow, count, false);
                        }
                        eventQueries++;
                        require(bindings.equals(List.of(OP, DIGEST, OWNER, APPROVER)), "exact bound input");
                        if (failQuery) throw new SQLException("query");
                        if (runtimeQuery) throw new IllegalStateException("driver runtime failure");
                        yield result(row, noRow ? 0 : duplicate ? 2 : 1, true);
                    }
                    case "close" -> {
                        closed[0] = true; closedStatements++;
                        if ((!db && failStatementClose) || (db && (failClockStatementClose || (reads == 2 && failPostClockStatementClose))))
                            throw new SQLException("statement close");
                        yield null;
                    }
                    default -> throw new AssertionError("Unexpected PreparedStatement method: " + name);
                };
            });
        }

        private ResultSet result(Map<String, Object> values, int count, boolean eventRows) {
            openedResults++;
            int[] n = {0};
            boolean[] closed = {false};
            return proxy(ResultSet.class, (name, args) -> {
                require(!closed[0], "result set used/closed twice");
                return switch (name) {
                    case "next" -> ++n[0] <= count;
                    case "getObject", "getString" -> {
                        if (n[0] < 1 || n[0] > count || !(args[0] instanceof String column)
                            || !values.containsKey(column)) throw new AssertionError("Invalid column read");
                        Object value = values.get(column);
                        Class<?> expected = column.endsWith("_at") || column.equals("source_deadline") || column.equals("db_now")
                            ? OffsetDateTime.class
                            : column.endsWith("_event") || column.endsWith("_subject") || column.equals("operation_id")
                                ? UUID.class : String.class;
                        require("getString".equals(name) ? expected == String.class && args.length == 1
                            : expected != String.class && args.length == 2 && expected.equals(args[1]), "typed JDBC getter");
                        if (value != null && !expected.isInstance(value)) throw new SQLException("column type");
                        yield value;
                    }
                    case "close" -> {
                        closed[0] = true; closedResults++;
                        if (eventRows) tick.set(eventCloseTick);
                        if ((eventRows && failResultClose) || (!eventRows && (failClockResultClose || (reads == 2 && failPostClockResultClose))))
                            throw new SQLException("result close");
                        yield null;
                    }
                    default -> throw new AssertionError("Unexpected ResultSet method: " + name);
                };
            });
        }

        void assertClosed(String label) {
            require(connections == 1 && closes == (failConnect ? 0 : 1), label + ": connection cleanup");
            require(openedStatements == closedStatements && openedResults == closedResults, label + ": resource cleanup");
            require(eventQueries <= 1 && reads <= 2, label + ": no retry");
        }
    }

    @FunctionalInterface
    private interface Change { void apply(Fixture fixture); }

    private record Case(String label, Change change) { }

    private static Case fault(String label, Change change) { return new Case(label, change); }

    private static Case field(String name, Object value) {
        return fault("invalid " + name + " (" + (value == null ? "null" : value.getClass().getSimpleName()) + ")",
            f -> f.row.put(name, value));
    }

    private static void denied(Case test) {
        var f = new Fixture();
        test.change().apply(f);
        require(f.reader().read(OP, DIGEST, OWNER, APPROVER).isEmpty(), test.label() + ": expected denial");
        f.assertClosed(test.label());
    }

    private static void require(boolean value, String label) {
        if (!value) throw new AssertionError("MFA event projection: " + label);
    }

    private static void assertHappy(Fixture f, Instant deadline) {
        var rows = f.reader().read(OP, DIGEST, OWNER, APPROVER).orElseThrow();
        require(rows.owner().equals(new JdbcMfaEventReader.Event(OWNER, id(4), "b".repeat(64), "d".repeat(64),
                NOW.minusSeconds(4)))
            && rows.approver().equals(new JdbcMfaEventReader.Event(APPROVER, id(5), "c".repeat(64), "e".repeat(64),
                NOW.minusSeconds(3)))
            && rows.observedAt().equals(f.closeClock) && rows.deadline().equals(deadline)
            && f.bindings.equals(List.of(OP, DIGEST, OWNER, APPROVER)) && f.reads == 2 && f.eventQueries == 1
            && f.queries.equals(List.of(CLOCK_SQL, SQL, CLOCK_SQL)), "exact projection, deadline and JDBC order");
        f.assertClosed("positive");
        require(f.openedStatements == 3 && f.openedResults == 3, "all three results closed");
    }

    private static void assertInvalidInput(UUID op, String digest, UUID owner, UUID approver) {
        var f = new Fixture();
        require(f.reader().read(op, digest, owner, approver).isEmpty() && f.connections == 0,
            "invalid input must not open JDBC");
    }

    private static void assertInterrupted(Fixture f, boolean alreadyInterrupted, String label) {
        require(!Thread.currentThread().isInterrupted(), "test begins un-interrupted");
        if (alreadyInterrupted) Thread.currentThread().interrupt();
        boolean preserved;
        try {
            require(f.reader().read(OP, DIGEST, OWNER, APPROVER).isEmpty(), label + ": expected denial");
            if (alreadyInterrupted) require(f.connections == 0, label + ": no connection");
            else f.assertClosed(label);
        } finally {
            preserved = Thread.interrupted(); // clear this test's interrupt for subsequent cases
        }
        require(preserved, label + ": interrupt flag must survive read");
    }

    private static void invalidFactory(String url, char[] password, Clock clock, Class<? extends RuntimeException> errorType) {
        try {
            JdbcMfaEventReader.local(url, password, clock);
            throw new AssertionError("Invalid local reader configuration accepted");
        } catch (RuntimeException expected) {
            require(expected.getClass().equals(errorType), "specific factory rejection");
        }
    }

    static int runChecks() {
        int count = 0;
        assertHappy(new Fixture(), NOW.plusNanos(13_992_999_000L)); count++;
        var shortIntent = new Fixture();
        shortIntent.row.put("intent_expires_at", time(NOW.plusSeconds(3)));
        shortIntent.row.put("source_deadline", time(NOW.plusSeconds(3)));
        assertHappy(shortIntent, NOW.plusNanos(2_992_999_000L)); count++;
        var ahead = new Fixture();
        ahead.local = ahead.connectClock = NOW.plusSeconds(2);
        ahead.closeClock = ahead.connectClock.plusMillis(5);
        assertHappy(ahead, NOW.plusSeconds(14)); count++;
        var behind = new Fixture();
        behind.local = behind.connectClock = NOW.minusSeconds(2);
        behind.closeClock = behind.connectClock.plusMillis(5);
        assertHappy(behind, NOW.plusNanos(11_992_999_000L)); count++;

        for (Case test : List.of(
            fault("autocommit disabled", f -> f.autocommit = false),
            fault("repeatable read", f -> f.isolation = Connection.TRANSACTION_REPEATABLE_READ),
            fault("serializable", f -> f.isolation = Connection.TRANSACTION_SERIALIZABLE),
            fault("read uncommitted", f -> f.isolation = Connection.TRANSACTION_READ_UNCOMMITTED),
            fault("read-only not honored", f -> f.readOnly = false),
            fault("connection refused", f -> f.failConnect = true),
            fault("connection state unavailable", f -> f.failConnectionState = true),
            fault("query failure", f -> f.failQuery = true),
            fault("driver runtime exception", f -> f.runtimeQuery = true),
            fault("connection close failure", f -> f.failClose = true),
            fault("no committed row", f -> f.noRow = true),
            fault("duplicate projection", f -> f.duplicate = true),
            fault("missing first clock", f -> f.noClock = true),
            fault("duplicate first clock", f -> f.duplicateClock = true),
            fault("missing post clock", f -> f.noPostClock = true),
            fault("duplicate post clock", f -> f.duplicatePostClock = true),
            fault("clock query failure", f -> f.failClockQuery = true),
            fault("post clock query failure", f -> f.failPostClockQuery = true),
            fault("null first database time", f -> f.nullBeforeClock = true),
            fault("null post database time", f -> f.nullAfterClock = true),
            fault("infinite first database time", f -> f.infiniteBeforeClock = true),
            fault("infinite post database time", f -> f.infiniteAfterClock = true),
            fault("wrong post database time type", f -> f.wrongAfterClockType = true),
            fault("post clock statement close failure", f -> f.failPostClockStatementClose = true),
            fault("post clock cursor close failure", f -> f.failPostClockResultClose = true),
            fault("read-only setup failure", f -> f.failReadOnly = true),
            fault("network setup failure", f -> f.failNetwork = true),
            fault("event prepare failure", f -> f.failPrepare = true),
            fault("parameter bind failure", f -> f.failBind = true),
            fault("query timeout setup failure", f -> f.failQueryTimeout = true),
            fault("max rows setup failure", f -> f.failMaxRows = true),
            fault("event statement close failure", f -> f.failStatementClose = true),
            fault("event cursor close failure", f -> f.failResultClose = true),
            fault("clock statement close failure", f -> f.failClockStatementClose = true),
            fault("clock cursor close failure", f -> f.failClockResultClose = true),
            field("operation_id", id(99)), field("operation_id", id(0)), field("operation_id", null),
            field("operation_id", OP.toString()), field("intent_digest", "f".repeat(64)), field("intent_digest", null),
            field("owner_event", APPROVER), field("owner_event", null), field("owner_event", id(0)),
            field("approver_event", OWNER), field("approver_event", id(0)), field("approver_event", null),
            field("owner_subject", id(0)), field("owner_subject", null), field("owner_subject", id(5)),
            field("approver_subject", id(0)), field("approver_subject", null), field("approver_subject", id(4)),
            field("owner_nonce_digest", null), field("owner_nonce_digest", "B".repeat(64)),
            field("owner_nonce_digest", "b".repeat(63)), field("approver_nonce_digest", "b".repeat(64)),
            field("approver_nonce_digest", null), field("approver_nonce_digest", "c".repeat(65)),
            field("owner_token_digest", null), field("owner_token_digest", "bad"),
            field("approver_token_digest", "d".repeat(64)), field("approver_token_digest", null),
            field("approver_token_digest", "E".repeat(64)), field("owner_token_digest", 123),
            field("owner_authenticated_at", null), field("owner_authenticated_at", time(NOW.minusMillis(3))),
            field("owner_authenticated_at", OffsetDateTime.MAX), field("owner_authenticated_at", OffsetDateTime.MIN),
            field("approver_authenticated_at", null), field("approver_authenticated_at", OffsetDateTime.MAX),
            field("approver_authenticated_at", time(NOW.minusMillis(2))),
            field("approver_authenticated_at", time(NOW.minusSeconds(5))),
            field("consumed_at", null), field("consumed_at", OffsetDateTime.MAX),
            field("consumed_at", time(NOW.minusSeconds(4))), field("observed_at", null),
            field("observed_at", OffsetDateTime.MIN), field("observed_at", time(NOW.minusSeconds(2))),
            field("intent_expires_at", null), field("intent_expires_at", OffsetDateTime.MAX),
            field("intent_expires_at", time(NOW.plusSeconds(3))), field("source_deadline", null),
            field("source_deadline", OffsetDateTime.MAX), field("source_deadline", time(NOW.plusSeconds(15))),
            field("source_deadline", time(NOW)), field("source_deadline", time(NOW.plusSeconds(13))),
            fault("database before later than observed", f -> f.dbBefore = NOW.plusSeconds(1)),
            fault("database after earlier than observed", f -> f.dbAfter = NOW.minusMillis(1)),
            fault("database after reaches deadline", f -> f.dbAfter = NOW.plusSeconds(14)),
            fault("database after plus tail expires", f -> f.dbAfter = NOW.plusSeconds(14).minusMillis(1)),
            fault("wall rollback on connection", f -> f.connectClock = NOW.minusMillis(1)),
            fault("wall rollback at close", f -> f.closeClock = NOW.minusMillis(1)),
            fault("wall deadline elapsed", f -> f.closeClock = NOW.plusSeconds(15)),
            fault("monotonic deadline elapsed", f -> f.closeTick = 15_000_000_000L),
            fault("monotonic rollback", f -> f.rollbackTick = true),
            fault("negative monotonic tail", f -> f.eventCloseTick = 8_000_000L),
            fault("monotonic sample before start", f -> f.eventCloseTick = -1_000_000L)
        )) { denied(test); count++; }

        for (UUID bad : new UUID[]{null, id(0)}) {
            assertInvalidInput(bad, DIGEST, OWNER, APPROVER); count++;
            assertInvalidInput(OP, DIGEST, bad, APPROVER); count++;
            assertInvalidInput(OP, DIGEST, OWNER, bad); count++;
        }
        for (String bad : new String[]{null, "", "bad", "A".repeat(64), "a".repeat(63), "a".repeat(65)}) {
            assertInvalidInput(OP, bad, OWNER, APPROVER); count++;
        }
        assertInvalidInput(OP, DIGEST, OWNER, OWNER); count++;

        assertInterrupted(new Fixture(), true, "preexisting interrupt"); count++;
        var interrupted = new Fixture();
        interrupted.interruptOnClose = true;
        assertInterrupted(interrupted, false, "interrupt while reading"); count++;
        var interruptedFailure = new Fixture();
        interruptedFailure.interruptOnClose = interruptedFailure.failClose = true;
        assertInterrupted(interruptedFailure, false, "interrupt and SQL close failure"); count++;

        // The real IT proves the positive local factory connects and reads.
        // This offline check only validates safe construction and preflight.
        var local = JdbcMfaEventReader.local(URL, "test-only".toCharArray(), Clock.systemUTC());
        require(local.read(null, DIGEST, OWNER, APPROVER).isEmpty(), "local factory input preflight"); count++;
        for (String url : new String[]{null, "jdbc:postgresql://example.invalid:5432/safeai_attestation_lab",
            "jdbc:postgresql://localhost:5432/safeai_attestation_lab",
            "jdbc:postgresql://[::1]:5432/safeai_attestation_lab",
            "jdbc:postgresql://127.0.0.1:5432/production",
            "jdbc:postgresql://127.0.0.1:5432/safeai_attestation_lab?user=foo",
            "jdbc:postgresql://127.0.0.1:0/safeai_attestation_lab",
            "jdbc:postgresql://127.0.0.1:65536/safeai_attestation_lab"}) {
            invalidFactory(url, "test-only".toCharArray(), Clock.systemUTC(), IllegalArgumentException.class); count++;
        }
        for (char[] password : new char[][]{null, new char[0], new char[]{'a', 0}, new char[4097]}) {
            invalidFactory(URL, password, Clock.systemUTC(), IllegalArgumentException.class); count++;
        }
        invalidFactory(URL, "test-only".toCharArray(), null, NullPointerException.class); count++;

        System.out.println("MFA EVENT READER JDBC JAVA PASS: " + count + " checks; simulated JDBC; no PERMIT");
        return count;
    }

    public static void main(String[] args) { runChecks(); }
}
