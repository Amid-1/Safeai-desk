// SafeAI-Desk/attestation-service/src/main/java/ru/safeai/attestation/JdbcMfaEventReader.java
package ru.safeai.attestation;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Independent V8 projection, lab only. Source is a fresh, unpooled, dedicated reader. */
final class JdbcMfaEventReader {
    private static final String SQL = "SELECT * FROM persistent_intent_lab.read_committed_mfa_events(?,?,?,?)";
    private static final String CLOCK_SQL = "SELECT pg_catalog.clock_timestamp() AS db_now";
    private static final UUID NIL = new UUID(0, 0);
    private final DataSource source;
    private final Clock clock;
    private final LongSupplier monotonic;

    static JdbcMfaEventReader local(String url, char[] password, Clock clock) {
        return new JdbcMfaEventReader(LocalDataSource.mfaEventReader(url, password), clock, System::nanoTime);
    }

    // Only the package-local contract tests may supply an alternate JDBC boundary.
    JdbcMfaEventReader(DataSource source, Clock clock, LongSupplier monotonic) {
        this.source = Objects.requireNonNull(source);
        this.clock = Objects.requireNonNull(clock);
        this.monotonic = Objects.requireNonNull(monotonic);
    }

    record Event(UUID event, UUID subject, String nonceDigest, String tokenDigest, Instant authenticatedAt) {
        Event {
            if (invalidUuid(event) || invalidUuid(subject) || invalidDigest(nonceDigest) || invalidDigest(tokenDigest)
                || authenticatedAt == null || authenticatedAt.getNano() != 0) {
                throw new IllegalArgumentException("Invalid MFA event projection");
            }
        }
    }

    /** Local observation clock, conservative deadline, never a bearer credential. */
    record Rows(Event owner, Event approver, Instant observedAt, Instant deadline) { }

    Optional<Rows> read(UUID operation, String intentDigest, UUID owner, UUID approver) {
        try {
            if (invalidUuid(operation) || invalidUuid(owner) || invalidUuid(approver) || owner.equals(approver)
                || invalidDigest(intentDigest) || Thread.currentThread().isInterrupted()) return Optional.empty();
            long startedTick = monotonic.getAsLong();
            Instant start = clock.instant();
            Event first, second;
            Instant serverObserved, serverDeadline, dbAfter, beforeQuery;
            long postSampleTick;
            try (var connection = source.getConnection()) {
                if (!connection.getAutoCommit()
                    || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) return Optional.empty();
                connection.setNetworkTimeout(Runnable::run, 5000);
                connection.setReadOnly(true);
                if (!connection.isReadOnly()) return Optional.empty();
                beforeQuery = clock.instant();
                if (beforeQuery.isBefore(start)) return Optional.empty();
                Instant dbBefore = databaseNow(connection);
                try (var statement = connection.prepareStatement(SQL)) {
                    statement.setQueryTimeout(5);
                    statement.setMaxRows(2);
                    statement.setObject(1, operation);
                    statement.setString(2, intentDigest);
                    statement.setObject(3, owner);
                    statement.setObject(4, approver);
                    try (var row = statement.executeQuery()) {
                        if (!row.next() || !operation.equals(uuid(row, "operation_id"))
                            || !intentDigest.equals(row.getString("intent_digest"))) return Optional.empty();
                        first = event(row, "owner");
                        second = event(row, "approver");
                        Instant consumed = time(row, "consumed_at");
                        Instant expiry = time(row, "intent_expires_at");
                        serverObserved = time(row, "observed_at");
                        serverDeadline = time(row, "source_deadline");
                        if (!owner.equals(first.event()) || !approver.equals(second.event())
                            || first.subject().equals(second.subject()) || first.nonceDigest().equals(second.nonceDigest())
                            || first.tokenDigest().equals(second.tokenDigest())
                            || second.authenticatedAt().isBefore(first.authenticatedAt())
                            || consumed.isBefore(second.authenticatedAt()) || serverObserved.isBefore(consumed)
                            || serverObserved.isBefore(dbBefore) || !serverObserved.isBefore(serverDeadline)
                            || !serverDeadline.equals(earliest(expiry, consumed.plusSeconds(15)))
                            || row.next()) return Optional.empty();
                    }
                }
                postSampleTick = monotonic.getAsLong();
                dbAfter = databaseNow(connection);
                if (dbAfter.isBefore(serverObserved)) return Optional.empty();
            }
            // No success until all JDBC resources close; do not extend the server deadline
            // under clock skew. Project remaining server time onto the local start, not end.
            Instant end = clock.instant();
            long finishedTick = monotonic.getAsLong();
            long elapsed = finishedTick - startedTick;
            long tail = finishedTick - postSampleTick;
            if (tail < 0 || tail > elapsed || end.isBefore(beforeQuery)
                || Thread.currentThread().isInterrupted()) return Optional.empty();
            Instant conservativeDbNow = dbAfter.plusNanos(tail).plusNanos(1_000);
            if (!conservativeDbNow.isBefore(serverDeadline)) return Optional.empty();
            Duration remaining = Duration.between(conservativeDbNow, serverDeadline);
            Instant deadline = earliest(serverDeadline, start.plus(remaining));
            if (!end.isBefore(deadline) || !start.plusNanos(elapsed).isBefore(deadline)) return Optional.empty();
            return Optional.of(new Rows(first, second, end, deadline));
        } catch (SQLException | RuntimeException failure) {
            return Optional.empty();
        }
    }

    private static Event event(ResultSet row, String prefix) throws SQLException {
        return new Event(uuid(row, prefix + "_event"), uuid(row, prefix + "_subject"),
            row.getString(prefix + "_nonce_digest"), row.getString(prefix + "_token_digest"),
            time(row, prefix + "_authenticated_at"));
    }

    private static Instant databaseNow(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement(CLOCK_SQL)) {
            statement.setQueryTimeout(5);
            statement.setMaxRows(2);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("Missing database clock");
                Instant now = time(rows, "db_now");
                if (rows.next()) throw new SQLException("Duplicate database clock");
                return now;
            }
        }
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException {
        UUID value = row.getObject(column, UUID.class);
        if (invalidUuid(value)) throw new SQLException("Invalid projected UUID");
        return value;
    }

    private static Instant time(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        if (value == null || value.equals(OffsetDateTime.MIN) || value.equals(OffsetDateTime.MAX)) {
            throw new SQLException("Invalid projected time");
        }
        return value.toInstant();
    }

    private static boolean invalidUuid(UUID value) { return value == null || NIL.equals(value); }
    private static boolean invalidDigest(String value) { return value == null || !value.matches("[0-9a-f]{64}"); }
    private static Instant earliest(Instant a, Instant b) { return a.isBefore(b) ? a : b; }
}
