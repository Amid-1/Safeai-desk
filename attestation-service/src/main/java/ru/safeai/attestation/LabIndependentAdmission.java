package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * 3d.3: read-only, post-consumption authority/inventory admission in the disposable lab.
 * Neither the observation nor this class is a signer input, credential or execution permit.
 * All three lab sources are independent of writers; no trust/semantic evidence is assessed here.
 */
final class LabIndependentAdmission {
    private final Sources sources;
    private final Clock clock;
    private final LongSupplier ticks;

    /** Internal seam for deterministic contract tests only; never exposed through the CLI. */
    interface Sources {
        Optional<JdbcCommittedReceiptReader.Observation> receipt(LabSourceEvidenceV3.Prepared prepared) throws Exception;
        Optional<ChatExecutionAuthorityReader.Observation> authority(Binding binding) throws Exception;
        Optional<JdbcInventorySource.Observation> inventory(Binding binding) throws Exception;
        Instant backendNow() throws Exception;
    }

    LabIndependentAdmission(Sources sources, Clock clock, LongSupplier ticks) {
        this.sources = Objects.requireNonNull(sources);
        this.clock = Objects.requireNonNull(clock);
        this.ticks = Objects.requireNonNull(ticks);
    }

    static LabIndependentAdmission local(String receiptUrl, char[] receiptPassword, String backendUrl,
            char[] authorityPassword, char[] inventoryPassword, Clock clock) {
        if (LocalDataSource.port(receiptUrl) == LocalDataSource.port(backendUrl)
            || Arrays.equals(receiptPassword, authorityPassword) || Arrays.equals(receiptPassword, inventoryPassword)
            || Arrays.equals(authorityPassword, inventoryPassword)) {
            throw new IllegalArgumentException("Distinct disposable endpoints and credentials required");
        }
        var receipt = JdbcCommittedReceiptReader.local(receiptUrl, receiptPassword, clock);
        var authoritySource = LocalDataSource.backendReader(backendUrl, "safeai_erasure_authority_source", authorityPassword);
        var inventorySource = LocalDataSource.backendReader(backendUrl, "safeai_erasure_inventory_source", inventoryPassword);
        var authority = new ChatExecutionAuthorityReader(authoritySource);
        var inventory = new JdbcInventorySource(inventorySource);
        return new LabIndependentAdmission(new Sources() {
            @Override public Optional<JdbcCommittedReceiptReader.Observation> receipt(LabSourceEvidenceV3.Prepared p) {
                return receipt.observe(p);
            }
            @Override public Optional<ChatExecutionAuthorityReader.Observation> authority(Binding b) throws SQLException {
                return authority.observe(b.requestId(), b.organizationId(), b.executionApproverId());
            }
            @Override public Optional<JdbcInventorySource.Observation> inventory(Binding b) throws SQLException {
                return inventory.observe(b.requestId(), b.organizationId());
            }
            @Override public Instant backendNow() throws SQLException { return databaseNow(authoritySource); }
        }, clock, System::nanoTime);
    }

    /** Internal immutable snapshot only, not a proof of cross-database atomicity. */
    record Observation(JdbcCommittedReceiptReader.Observation receipt,
                       ChatExecutionAuthorityReader.Observation authority,
                       JdbcInventorySource.Observation inventory,
                       Instant backendCheckedAt, Instant completedAt, Instant deadline) { }

    Optional<Observation> observe(LabSourceEvidenceV3.Prepared prepared) {
        try {
            long startedTick = ticks.getAsLong();
            Instant started = clock.instant();
            if (prepared == null || !prepared.trustedContext() || started.isBefore(prepared.issuedAt())
                || !started.isBefore(prepared.expiresAt())) return Optional.empty();
            Instant deadline = prepared.expiresAt();
            var state = prepared.intent().state();
            var binding = state.binding();
            var first = sources.receipt(prepared).orElseThrow();
            if (receiptMismatch(first, prepared, started, clock.instant())) return Optional.empty();
            // V110 and V111 share one explicit Backend PostgreSQL endpoint. Their
            // server timestamps are checked in that domain, not against JVM or Attestation time.
            Instant before = sources.backendNow();
            if (!before.isBefore(deadline)) return Optional.empty();
            var authority = sources.authority(binding).orElseThrow();
            if (authorityMismatch(authority, state, before, authority.observedAt())) return Optional.empty();
            var inventory = sources.inventory(binding).orElseThrow();
            if (!inventory.matches(binding, before, inventory.observedAt())
                || inventory.observedAt().isBefore(authority.observedAt())) return Optional.empty();
            var confirmation = sources.authority(binding).orElseThrow();
            long postTick = ticks.getAsLong();
            Instant after = sources.backendNow();
            if (authorityMismatch(authority, state, before, after)
                || authorityMismatch(confirmation, state, inventory.observedAt(), after)
                || !inventory.matches(binding, before, after) || !after.isBefore(deadline)) return Optional.empty();
            Instant beforeFinal = clock.instant();
            if (beforeFinal.isBefore(first.completedAt()) || !beforeFinal.isBefore(deadline)) return Optional.empty();
            var last = sources.receipt(prepared).orElseThrow();
            Instant end = clock.instant();
            long finishedTick = ticks.getAsLong();
            if (receiptMismatch(last, prepared, beforeFinal, end)
                || last.observedAt().isBefore(first.databaseCheckedAt())
                || !last.registeredAt().equals(first.registeredAt())) return Optional.empty();
            long elapsed = finishedTick - startedTick;
            long tail = finishedTick - postTick;
            // A nonnegative tail bounded by elapsed also rules out a negative elapsed time.
            if (tail < 0 || tail > elapsed || !end.isBefore(deadline)
                || !started.plusNanos(elapsed).isBefore(deadline)
                || !after.plusNanos(tail).plusNanos(1_000).isBefore(deadline)) return Optional.empty();
            return Optional.of(new Observation(last, confirmation, inventory, after, end, deadline));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static boolean receiptMismatch(JdbcCommittedReceiptReader.Observation value,
            LabSourceEvidenceV3.Prepared prepared, Instant start, Instant end) {
        return !prepared.receipt().equals(value.receipt())
            || !prepared.intent().state().pair().equals(value.identity())
            || !prepared.expiresAt().equals(value.deadline())
            || value.completedAt().isBefore(start) || end.isBefore(value.completedAt())
            || !end.isBefore(value.deadline());
    }

    private static boolean authorityMismatch(ChatExecutionAuthorityReader.Observation value,
            LabCandidateHandoff.State state, Instant before, Instant after) {
        return value.observedAt().isBefore(before) || !value.matches(state.binding(), state.holdRevision(), after)
            || !state.grantId().equals(value.grantId()) || state.grantRevision() != value.grantRevision()
            || !state.grantExpiresAt().equals(value.grantExpiresAt());
    }

    // Each bounded sample is a fresh read-only connection to the same fixed
    // Backend endpoint. No cross-database snapshot equivalence is inferred.
    static Instant databaseNow(DataSource source) throws SQLException {
        try (var connection = source.getConnection()) {
            if (!connection.getAutoCommit() || !connection.isReadOnly()
                || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                throw new SQLException("Expected fresh read-only Backend connection");
            }
            try (var statement = connection.prepareStatement("SELECT pg_catalog.clock_timestamp() AS db_now")) {
                statement.setQueryTimeout(5);
                statement.setMaxRows(2);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Missing Backend clock");
                    var sample = rows.getObject("db_now", OffsetDateTime.class);
                    if (sample == null || rows.next()) throw new SQLException("Invalid Backend clock");
                    return sample.toInstant();
                }
            }
        }
    }
}
