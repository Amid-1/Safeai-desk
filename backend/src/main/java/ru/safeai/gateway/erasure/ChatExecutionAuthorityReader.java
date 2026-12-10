// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionAuthorityReader.java
package ru.safeai.gateway.erasure;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * JDBC contract for the independent authority source, never the app datasource.
 * No Spring wiring, credential provisioning, signing or execution authorization.
 * A fresh read is necessary but not sufficient: the source must independently
 * authenticate the challenge, validate the IdP step-up and compare fresh inventory.
 */
public final class ChatExecutionAuthorityReader {
    private static final Duration MAX_OBSERVATION_AGE = Duration.ofSeconds(15);
    private static final Duration MAX_GRANT_WINDOW = Duration.ofHours(24);
    private static final UUID NIL = new UUID(0, 0);
    private final DataSource source;

    public ChatExecutionAuthorityReader(DataSource source) {
        this.source = Objects.requireNonNull(source);
    }

    public record Observation(UUID requestId, UUID organizationId, UUID approverId,
                              UUID grantId, long grantRevision, Instant grantExpiresAt, Instant observedAt,
                              UUID ownerId, UUID reviewerId, UUID chatId, long caseVersion,
                              long resourceVersion, long reviewVersion, long holdRevision,
                              long ownerTokenVersion, long reviewerTokenVersion, long approverTokenVersion,
                              long organizationAuthVersion, long policyVersion, long authorityEpoch,
                              long allHoldsEpoch, String intakeDigest) {
        /** Metadata comparison only, never a signature or a permit. */
        public boolean matches(Binding b, long expectedHoldRevision, Instant now) {
            return b != null && now != null && grantId != null && grantRevision > 0
                && !NIL.equals(grantId) && observedAt != null && grantExpiresAt != null && !now.isBefore(observedAt)
                && now.isBefore(observedAt.plus(MAX_OBSERVATION_AGE)) && now.isBefore(grantExpiresAt)
                && b.requestId().equals(requestId) && b.organizationId().equals(organizationId)
                && b.executionApproverId().equals(approverId) && b.ownerId().equals(ownerId)
                && b.reviewerId().equals(reviewerId) && b.chatId().equals(chatId)
                && b.caseVersion() == caseVersion && b.resourceVersion() == resourceVersion
                && b.reviewVersion() == reviewVersion && expectedHoldRevision == holdRevision
                && b.ownerTokenVersion() == ownerTokenVersion && b.reviewerTokenVersion() == reviewerTokenVersion
                && b.approverTokenVersion() == approverTokenVersion && b.organizationAuthVersion() == organizationAuthVersion
                && b.policyVersion() == policyVersion && b.authorityEpoch() == authorityEpoch
                && b.allHoldsEpoch() == allHoldsEpoch && b.intakeDigest().equals(intakeDigest);
        }
    }

    /** Requires a dedicated autocommit connection, not a reused caller transaction. */
    public Optional<Observation> observe(UUID request, UUID organization, UUID approver) throws SQLException {
        Objects.requireNonNull(request);
        Objects.requireNonNull(organization);
        Objects.requireNonNull(approver);
        try (var connection = source.getConnection()) {
            if (!connection.getAutoCommit()) throw new SQLException("Authority source requires a fresh autocommit connection");
            if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                throw new SQLException("Authority source requires READ COMMITTED");
            }
            try (var statement = connection.prepareStatement("""
                    SELECT * FROM public.observe_execution_authority_v109(?,?,?)
                    """)) {
                statement.setQueryTimeout(5);
                statement.setObject(1, request);
                statement.setObject(2, organization);
                statement.setObject(3, approver);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) return Optional.empty();
                    var observed = new Observation(request, organization, approver,
                        requiredId(rows, "grant_id"), requiredVersion(rows, "grant_revision"),
                        requiredTime(rows, "grant_expires_at"),
                        requiredTime(rows, "observed_at"),
                        requiredId(rows, "owner_id"), requiredId(rows, "reviewer_id"),
                        requiredId(rows, "chat_id"), requiredVersion(rows, "case_version"),
                        requiredVersion(rows, "resource_version"), requiredVersion(rows, "review_version"), requiredVersion(rows, "hold_revision"),
                        requiredVersion(rows, "owner_token_version"), requiredVersion(rows, "reviewer_token_version"),
                        requiredVersion(rows, "approver_token_version"), requiredVersion(rows, "organization_auth_version"),
                        requiredVersion(rows, "policy_version"), requiredVersion(rows, "authority_epoch"), requiredVersion(rows, "all_holds_epoch"),
                        requiredDigest(rows));
                    if (observed.grantRevision() == 0 || !observed.grantExpiresAt().isAfter(observed.observedAt())
                        || Duration.between(observed.observedAt(), observed.grantExpiresAt()).compareTo(MAX_GRANT_WINDOW) > 0
                        || observed.ownerId().equals(observed.reviewerId())
                        || observed.ownerId().equals(approver) || observed.reviewerId().equals(approver)) {
                        throw new SQLException("Invalid authority observation");
                    }
                    if (rows.next()) throw new SQLException("Non-unique authority observation");
                    return Optional.of(observed);
                }
            }
        }
    }

    private static long requiredVersion(ResultSet rows, String column) throws SQLException {
        long value = rows.getLong(column);
        if (rows.wasNull() || value < 0) throw new SQLException("Invalid authority version: " + column);
        return value;
    }

    private static UUID requiredId(ResultSet rows, String column) throws SQLException {
        UUID value = rows.getObject(column, UUID.class);
        if (value == null || NIL.equals(value)) throw new SQLException("Invalid authority identity: " + column);
        return value;
    }

    private static Instant requiredTime(ResultSet rows, String column) throws SQLException {
        OffsetDateTime value = rows.getObject(column, OffsetDateTime.class);
        if (value == null) throw new SQLException("Missing authority timestamp: " + column);
        return value.toInstant();
    }

    private static String requiredDigest(ResultSet rows) throws SQLException {
        String value = rows.getString("intake_digest");
        if (value == null || !value.matches("[a-f0-9]{64}")) throw new SQLException("Invalid authority digest");
        return value;
    }
}
