package ru.safeai.attestation;

import ru.safeai.gateway.chat.service.ChatErasureLimits;
import ru.safeai.gateway.erasure.ChatExecutionFrozenManifest;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Independent metadata-only Inventory JDBC contract. The V111 SQL function and
 * isolated login must be provisioned separately; this class grants no privileges.
 * No fallback to the Spring application datasource, no signing or execution.
 */
final class JdbcInventorySource {
    private static final UUID NIL = new UUID(0, 0);
    private final DataSource source;

    JdbcInventorySource(DataSource source) {
        this.source = Objects.requireNonNull(source);
    }

    /** All scope fields and both lists are returned by the source, not the intent. */
    public record Observation(UUID requestId, UUID organizationId, UUID ownerId, UUID chatId,
                              long caseVersion, long resourceVersion, String intakeDigest,
                              Instant observedAt, List<UUID> messageIds, List<UUID> retrievalRunIds) {
        public Observation {
            for (UUID id : List.of(requestId, organizationId, ownerId, chatId)) {
                if (NIL.equals(id)) throw new IllegalArgumentException("Invalid inventory identity");
            }
            if (caseVersion < 0 || resourceVersion < 0 || intakeDigest == null
                || !intakeDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid inventory metadata");
            }
            Objects.requireNonNull(observedAt);
            messageIds = checkedIds(messageIds);
            retrievalRunIds = checkedIds(retrievalRunIds);
        }

        /** The manifest reference is a correlation ID, not an observed database field. */
        public ChatExecutionFrozenManifest manifest(UUID reference) {
            return new ChatExecutionFrozenManifest(new ChatExecutionFrozenManifest.Scope(reference,
                requestId, organizationId, ownerId, chatId, caseVersion, resourceVersion, intakeDigest),
                messageIds, retrievalRunIds);
        }

        /** Recompute the V1 digest from metadata and UUIDs, never trust a supplied digest. */
        public boolean matches(Binding expected, Instant startedAt, Instant now) {
            return expected != null && startedAt != null && now != null
                && !now.isBefore(startedAt) && !observedAt.isBefore(startedAt)
                && !now.isBefore(observedAt) && now.isBefore(startedAt.plusSeconds(15))
                && manifest(expected.manifestRef()).matchesBinding(expected);
        }
    }

    /** A separate connection per read; a single bounded, metadata-only SQL result. */
    public Optional<Observation> observe(UUID request, UUID organization) throws SQLException {
        if (request == null || organization == null || NIL.equals(request) || NIL.equals(organization)) {
            throw new SQLException("Invalid inventory request scope");
        }
        try (var connection = source.getConnection()) {
            if (!connection.getAutoCommit()
                || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                throw new SQLException("Inventory source requires fresh READ COMMITTED autocommit");
            }
            try (var statement = connection.prepareStatement("""
                    SELECT request_id, organization_id, owner_id, chat_id, case_version,
                        resource_version, intake_digest, observed_at, message_ids, retrieval_run_ids
                    FROM public.observe_execution_inventory_v111(?,?)
                    """)) {
                statement.setQueryTimeout(5);
                statement.setObject(1, request);
                statement.setObject(2, organization);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) return Optional.empty();
                    Observation observation;
                    try {
                        observation = new Observation(rows.getObject("request_id", UUID.class),
                            rows.getObject("organization_id", UUID.class), rows.getObject("owner_id", UUID.class),
                            rows.getObject("chat_id", UUID.class), version(rows, "case_version"),
                            version(rows, "resource_version"), rows.getString("intake_digest"),
                            timestamp(rows), ids(rows, "message_ids"), ids(rows, "retrieval_run_ids"));
                    } catch (IllegalArgumentException | NullPointerException failure) {
                        throw new SQLException("Invalid inventory observation", failure);
                    }
                    if (!request.equals(observation.requestId()) || !organization.equals(observation.organizationId())
                        || rows.next()) throw new SQLException("Inventory scope mismatch or non-unique result");
                    return Optional.of(observation);
                }
            }
        }
    }

    private static List<UUID> checkedIds(List<UUID> ids) {
        if (Objects.requireNonNull(ids).size() > ChatErasureLimits.MAX_ROWS_PER_KIND) {
            throw new IllegalArgumentException("Inventory row limit exceeded");
        }
        List<UUID> copy = List.copyOf(ids);
        if (copy.size() > ChatErasureLimits.MAX_ROWS_PER_KIND || copy.contains(NIL)
            || new HashSet<>(copy).size() != copy.size()) {
            throw new IllegalArgumentException("Invalid or duplicate inventory row");
        }
        return copy;
    }

    private static long version(ResultSet rows, String column) throws SQLException {
        long value = rows.getLong(column);
        if (rows.wasNull() || value < 0) throw new SQLException("Invalid inventory version: " + column);
        return value;
    }

    private static Instant timestamp(ResultSet rows) throws SQLException {
        OffsetDateTime value = rows.getObject("observed_at", OffsetDateTime.class);
        if (value == null) throw new SQLException("Missing inventory timestamp");
        return value.toInstant();
    }

    private static List<UUID> ids(ResultSet rows, String column) throws SQLException {
        Array array = rows.getArray(column);
        if (array == null) throw new SQLException("Missing inventory array: " + column);
        try {
            if (!"uuid".equals(array.getBaseTypeName())) throw new SQLException("Invalid inventory array type");
            List<UUID> result = new ArrayList<>();
            try (var items = array.getResultSet()) {
                while (items.next()) {
                    if (result.size() >= ChatErasureLimits.MAX_ROWS_PER_KIND) {
                        throw new SQLException("Inventory row limit exceeded");
                    }
                    long index = items.getLong(1);
                    if (items.wasNull() || index != result.size() + 1L) throw new SQLException("Invalid inventory array index");
                    UUID id = items.getObject(2, UUID.class);
                    if (id == null || NIL.equals(id)) throw new SQLException("Invalid inventory row identity");
                    result.add(id);
                }
            }
            return result;
        } finally {
            array.free();
        }
    }
}
