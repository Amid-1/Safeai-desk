// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionAuthorityReader.java
package ru.safeai.gateway.erasure;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import javax.sql.DataSource;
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
                && observedAt != null && grantExpiresAt != null && !now.isBefore(observedAt)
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
                        rows.getObject("grant_id", UUID.class), rows.getLong("grant_revision"),
                        rows.getObject("grant_expires_at", OffsetDateTime.class).toInstant(),
                        rows.getObject("observed_at", OffsetDateTime.class).toInstant(),
                        rows.getObject("owner_id", UUID.class), rows.getObject("reviewer_id", UUID.class),
                        rows.getObject("chat_id", UUID.class), rows.getLong("case_version"),
                        rows.getLong("resource_version"), rows.getLong("review_version"), rows.getLong("hold_revision"),
                        rows.getLong("owner_token_version"), rows.getLong("reviewer_token_version"),
                        rows.getLong("approver_token_version"), rows.getLong("organization_auth_version"),
                        rows.getLong("policy_version"), rows.getLong("authority_epoch"), rows.getLong("all_holds_epoch"),
                        rows.getString("intake_digest"));
                    if (rows.next()) throw new SQLException("Non-unique authority observation");
                    return Optional.of(observed);
                }
            }
        }
    }
}
