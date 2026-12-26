package ru.safeai.attestation;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Independent V6 snapshot, lab only. No consume, reservation, signer, or runtime entry point.
 * The configured datasource must be trusted, unpooled and separate from every writer.
 */
final class JdbcCommittedReceiptReader {
    private static final String SQL = "SELECT * FROM persistent_intent_lab.read_committed_receipt(?,?,?,?,?)";
    private static final String CLOCK_SQL = "SELECT pg_catalog.clock_timestamp() AS db_now";
    private final DataSource source;
    private final Clock clock;
    private final LongSupplier monotonic;

    static JdbcCommittedReceiptReader local(String url, char[] password, Clock clock) {
        return new JdbcCommittedReceiptReader(LocalDataSource.receiptReader(url, password), clock);
    }

    // Package-private seam for JDBC contract tests, not an external input boundary.
    JdbcCommittedReceiptReader(DataSource source, Clock clock) {
        this(source, clock, System::nanoTime);
    }

    // Deterministic elapsed-time seam for the lab contract tests.
    JdbcCommittedReceiptReader(DataSource source, Clock clock, LongSupplier monotonic) {
        this.source = Objects.requireNonNull(source);
        this.clock = Objects.requireNonNull(clock);
        this.monotonic = Objects.requireNonNull(monotonic);
    }

    /** Snapshot only: authority, inventory, trust and subsequent freshness remain separate gates. */
    record Observation(JdbcPersistentIntentLab.Receipt receipt, IdentityBindingService.Pair identity,
                       Instant registeredAt, Instant observedAt, Instant databaseCheckedAt,
                       Instant completedAt, Instant deadline) { }

    /** Lab-only denial classification: fixed labels and SQLSTATE, never raw driver messages or row data. */
    record ReadAttempt(Optional<Observation> observation, String denial) { }

    private static ReadAttempt denied(String reason) {
        return new ReadAttempt(Optional.empty(), reason);
    }

    /**
     * Requires the original in-memory Prepared from a successful consume acknowledgement.
     * Never reconstructs Prepared, extends its deadline, or retries on any failure.
     * A returned snapshot is not a bearer credential and does not authorize KMS.
     */
    Optional<Observation> observe(LabSourceEvidenceV3.Prepared prepared) {
        return attempt(prepared).observation();
    }

    // Same single read path; test callers may inspect the reason for a closed denial.
    ReadAttempt attempt(LabSourceEvidenceV3.Prepared prepared) {
        String phase = "START";
        try {
            long startedTick = monotonic.getAsLong();
            Instant start = clock.instant();
            if (prepared == null) return denied("MISSING_PREPARED");
            if (start.isBefore(prepared.issuedAt())) return denied("CLOCK_BEFORE_ISSUANCE");
            if (!start.isBefore(prepared.expiresAt())) return denied("START_DEADLINE");
            var intent = prepared.intent();
            var expected = prepared.receipt();
            var state = intent.state();
            byte[] canonicalIntent = intent.canonicalBytes();
            byte[] canonicalContext = LabEvidence.contextBytes(intent.operation(), state.pair(),
                state.binding(), state.holdRevision());

            JdbcPersistentIntentLab.Receipt receipt;
            IdentityBindingService.Pair pair;
            Instant registered, observed, sourceDeadline, beforeQuery, dbAfter;
            long postSampleTick;
            phase = "CONNECT";
            try (var connection = source.getConnection()) {
                phase = "SESSION_MODE";
                if (!connection.getAutoCommit()
                    || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                    return denied("WRONG_SESSION_MODE");
                }
                connection.setNetworkTimeout(Runnable::run, 5000);
                connection.setReadOnly(true);
                if (!connection.isReadOnly()) return denied("READ_ONLY_NOT_ENABLED");
                beforeQuery = clock.instant();
                if (beforeQuery.isBefore(start)) return denied("CLOCK_ROLLBACK_BEFORE_QUERY");
                if (!beforeQuery.isBefore(prepared.expiresAt())) return denied("PRE_QUERY_DEADLINE");
                // PostgreSQL and JVM wall clocks need not agree. Bracket the single receipt
                // statement with server samples on the same fresh read-only connection.
                phase = "DB_CLOCK_PRE";
                Instant dbBefore = databaseNow(connection);
                if (dbBefore.isBefore(expected.consumed().consumedAt())) return denied("DB_CLOCK_BEFORE_CONSUMPTION");
                if (!dbBefore.isBefore(prepared.expiresAt())) return denied("DB_PRE_QUERY_DEADLINE");
                phase = "QUERY";
                try (var statement = connection.prepareStatement(SQL)) {
                    statement.setQueryTimeout(5);
                    statement.setMaxRows(2); // Never hide a duplicate row.
                    statement.setObject(1, expected.operation());
                    statement.setObject(2, expected.permit());
                    statement.setString(3, expected.digest());
                    statement.setObject(4, expected.owner());
                    statement.setObject(5, expected.approver());
                    try (var rows = statement.executeQuery()) {
                        if (!rows.next()) return denied("NO_VISIBLE_RECEIPT");
                        phase = "ROW_DECODE";
                        long epoch = number(rows, "registry_epoch");
                        receipt = new JdbcPersistentIntentLab.Receipt(uuid(rows, "operation_id"),
                            uuid(rows, "permit_id"), rows.getString("intent_digest"),
                            uuid(rows, "owner_event"), uuid(rows, "approver_event"),
                            new JdbcStepUpLab.Consumed(epoch, time(rows, "owner_authenticated_at"),
                                time(rows, "approver_authenticated_at"), time(rows, "consumed_at")));
                        pair = new IdentityBindingService.Pair(actor(rows, "owner"), actor(rows, "approver"), epoch);
                        registered = time(rows, "registered_at");
                        observed = time(rows, "observed_at");
                        sourceDeadline = time(rows, "source_deadline");
                        if (!expected.equals(receipt)) return denied("RECEIPT_MISMATCH");
                        if (!state.pair().equals(pair)) return denied("IDENTITY_MISMATCH");
                        if (!intent.createdAt().equals(time(rows, "created_at"))
                            || !intent.expiresAt().equals(time(rows, "expires_at"))) return denied("INTENT_TIME_MISMATCH");
                        if (!Arrays.equals(canonicalIntent, rows.getBytes("canonical_intent"))
                            || !Arrays.equals(canonicalContext, rows.getBytes("canonical_context"))) return denied("CANONICAL_MISMATCH");
                        if (registered.isBefore(intent.createdAt())
                            || registered.isAfter(receipt.consumed().consumedAt())) return denied("REGISTRATION_TIME_MISMATCH");
                        if (observed.isBefore(dbBefore)) return denied("DB_CLOCK_BEFORE_QUERY");
                        if (!sourceDeadline.equals(earliest(intent.expiresAt(),
                            receipt.consumed().consumedAt().plusSeconds(15)))) return denied("SOURCE_DEADLINE_MISMATCH");
                        if (!observed.isBefore(sourceDeadline)) return denied("DB_DEADLINE");
                        if (rows.next()) return denied("DUPLICATE_RECEIPT");
                        phase = "CLOSE";
                    }
                }
                phase = "DB_CLOCK_POST";
                postSampleTick = monotonic.getAsLong();
                dbAfter = databaseNow(connection);
                if (dbAfter.isBefore(observed)) return denied("DB_CLOCK_ROLLBACK_AFTER_QUERY");
                phase = "CLOSE";
            }
            // Success only after all resources have closed, including the connection.
            phase = "FINISH";
            Instant end = clock.instant();
            long finishedTick = monotonic.getAsLong();
            long elapsed = finishedTick - startedTick;
            long tail = finishedTick - postSampleTick;
            if (elapsed < 0 || tail < 0 || tail > elapsed) return denied("MONOTONIC_CLOCK_ROLLBACK");
            Instant deadline = earliest(prepared.expiresAt(), sourceDeadline);
            if (end.isBefore(beforeQuery)) return denied("CLOCK_ROLLBACK_AFTER_QUERY");
            if (!end.isBefore(deadline) || !start.plusNanos(elapsed).isBefore(deadline)) return denied("FINAL_DEADLINE");
            // Include the complete final clock round trip, resource-close time, and
            // PostgreSQL microsecond precision conservatively; no skew grace or extension.
            if (!dbAfter.plusNanos(tail).plusNanos(1_000).isBefore(deadline)) return denied("DB_FINAL_DEADLINE");
            return new ReadAttempt(Optional.of(new Observation(receipt, pair, registered, observed, dbAfter, end, deadline)), "");
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return denied(phase + "_INTERRUPTED");
            }
            if (failure instanceof SQLException sql) {
                String state = sql.getSQLState();
                String code = state != null && state.matches("[0-9A-Z]{5}") ? state : "UNKNOWN";
                String message = sql.getMessage();
                // These two fixed server errors distinguish SQL role drift from reader ACL/session rejection.
                String detail = message != null && message.contains("UNSAFE_RECEIPT_READER")
                    ? "_UNSAFE_RECEIPT_READER" : message != null && message.contains("UNSAFE_IDENTITY_REGISTRY_ACTOR")
                    ? "_UNSAFE_IDENTITY_REGISTRY_ACTOR" : "";
                return denied(phase + "_SQLSTATE_" + code + detail);
            }
            return denied(phase + "_EXCEPTION");
        }
    }

    private static Instant databaseNow(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement(CLOCK_SQL)) {
            statement.setQueryTimeout(5);
            statement.setMaxRows(2);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("Missing database clock sample");
                Instant now = time(rows, "db_now");
                if (rows.next()) throw new SQLException("Duplicate database clock sample");
                return now;
            }
        }
    }

    private static IdentityBindingService.Active actor(ResultSet rows, String prefix) throws SQLException {
        var reference = new IdentityBindingService.Reference(uuid(rows, prefix + "_binding"),
            rows.getString(prefix + "_issuer"), uuid(rows, prefix + "_subject").toString(),
            number(rows, prefix + "_enrolled_epoch"));
        return new IdentityBindingService.Active(reference, uuid(rows, prefix + "_organization"),
            uuid(rows, prefix + "_user"));
    }

    private static long number(ResultSet rows, String column) throws SQLException {
        long value = rows.getLong(column);
        if (rows.wasNull() || value <= 0) throw new SQLException("Invalid receipt revision");
        return value;
    }

    private static UUID uuid(ResultSet rows, String column) throws SQLException {
        UUID value = rows.getObject(column, UUID.class);
        if (value == null || new UUID(0, 0).equals(value)) throw new SQLException("Invalid receipt UUID");
        return value;
    }

    private static Instant time(ResultSet rows, String column) throws SQLException {
        OffsetDateTime value = rows.getObject(column, OffsetDateTime.class);
        if (value == null) throw new SQLException("Missing receipt timestamp");
        return value.toInstant();
    }

    private static Instant earliest(Instant a, Instant b) { return a.isBefore(b) ? a : b; }
}
