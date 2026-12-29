package ru.safeai.gateway.erasure;

import org.jspecify.annotations.NonNull;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Scope;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Versions;
import ru.safeai.gateway.erasure.MessageExecutionResourceReader.Resource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Independent PG16 message decision observation. A selector locates a case, never supplies its binding.
 * No bearer claims, application datasource, grants or Spring wiring. The endpoint exists only in
 * the isolated disposable lab. Always compare with fresh independent resource and identity reads.
 */
public final class MessageReviewReader {
    private static final UUID NIL = new UUID(0, 0);
    private static final String SQL = """
            SELECT deployment_id,operation_id,request_id,case_id,tenant_id,owner_id,chat_id,message_id,
                   scope,reviewer_id,approver_id,case_version,chat_version,review_version,owner_token_version,
                   reviewer_token_version,approver_token_version,auth_version,policy_version,authority_epoch,
                   holds_epoch,intake_digest,manifest_digest,evidence_digest,permit_id,resource_digest,
                   role_catalog_epoch,approved_at,observed_at,expires_at
            FROM public.observe_message_review_lab(?)
            """;
    private final DataSource source;
    private final Clock clock;

    public MessageReviewReader(DataSource source, Clock clock) {
        this.source = Objects.requireNonNull(source);
        this.clock = Objects.requireNonNull(clock);
    }

    /** The resource digest is a separate private commitment, not interchangeable with manifestDigest. */
    public record Observation(Binding binding, UUID permitId, String resourceDigest, long roleCatalogEpoch,
                              Instant approvedAt, Instant observedAt, Instant expiresAt) {
        public Observation {
            Objects.requireNonNull(binding);
            if (permitId == null || NIL.equals(permitId) || roleCatalogEpoch <= 0
                    || resourceDigest == null || !resourceDigest.matches("[a-f0-9]{64}")
                    || approvedAt == null || observedAt == null || expiresAt == null
                    || approvedAt.isAfter(observedAt) || !observedAt.isBefore(expiresAt)
                    || expiresAt.isAfter(approvedAt.plusSeconds(300))) {
                throw new IllegalArgumentException("Invalid decision observation");
            }
        }

        public boolean matches(Resource resource, Instant now) {
            if (resource == null || now == null || now.isBefore(approvedAt) || now.isBefore(observedAt.minusSeconds(1))
                    || !now.isBefore(observedAt.plusSeconds(5)) || !now.isBefore(expiresAt)) return false;
            var key = resource.selector();
            var versions = resource.versions();
            var expected = binding.versions();
            return key.tenant().equals(binding.tenantId()) && key.chat().equals(binding.chatId())
                    && key.message().equals(binding.messageId()) && key.scope() == binding.scope()
                    && resource.owner().equals(binding.ownerId()) && resourceDigest.equals(resource.privateDigest())
                    && versions.chat() == expected.chatVersion() && versions.ownerToken() == expected.ownerTokenVersion()
                    && versions.auth() == expected.authVersion() && versions.policy() == expected.policyVersion()
                    && versions.authorityEpoch() == expected.authorityEpoch() && versions.holdsEpoch() == expected.holdsEpoch()
                    && versions.roleCatalogEpoch() == roleCatalogEpoch;
        }

        @Override public @NonNull String toString() { return "Observation[private message decision]"; }
    }

    public Optional<Observation> observe(UUID operationId) {
        if (operationId == null || NIL.equals(operationId) || Thread.currentThread().isInterrupted()) {
            return Optional.empty();
        }
        try {
            Instant started = clock.instant();
            long tick = System.nanoTime();
            Observation value;
            try (Connection c = source.getConnection()) {
                MessageReadTransaction.begin(c);
                try (var stmt = c.prepareStatement(SQL)) {
                    stmt.setQueryTimeout(5);
                    stmt.setMaxRows(2);
                    stmt.setObject(1, operationId);
                    try (var r = stmt.executeQuery()) {
                        if (!r.next()) return Optional.empty();
                        value = decode(r);
                        if (!operationId.equals(value.binding().operationId()) || r.next()) return Optional.empty();
                    }
                }
                c.commit();
            }
            Instant end = clock.instant();
            long elapsed = System.nanoTime() - tick;
            if (Thread.currentThread().isInterrupted() || end.isBefore(started) || elapsed < 0
                    || elapsed >= 5_000_000_000L || !end.isBefore(started.plusSeconds(5))
                    || value.observedAt().isBefore(started.minusSeconds(1))
                    || value.observedAt().isAfter(end.plusSeconds(1)) || !end.isBefore(value.expiresAt())) {
                return Optional.empty();
            }
            return Optional.of(value);
        } catch (SQLException | RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private static Observation decode(ResultSet row) throws SQLException {
        var versions = new Versions(number(row, "case_version"), number(row, "chat_version"),
                number(row, "review_version"), number(row, "owner_token_version"),
                number(row, "reviewer_token_version"), number(row, "approver_token_version"),
                number(row, "auth_version"), number(row, "policy_version"),
                number(row, "authority_epoch"), number(row, "holds_epoch"));
        var binding = new Binding(row.getObject("deployment_id", UUID.class), row.getObject("operation_id", UUID.class),
                row.getObject("request_id", UUID.class), row.getObject("case_id", UUID.class),
                row.getObject("tenant_id", UUID.class), row.getObject("owner_id", UUID.class),
                row.getObject("chat_id", UUID.class), row.getObject("message_id", UUID.class),
                Scope.valueOf(row.getString("scope")), row.getObject("reviewer_id", UUID.class),
                row.getObject("approver_id", UUID.class), versions, row.getString("intake_digest"),
                row.getString("manifest_digest"), row.getString("evidence_digest"));
        return new Observation(binding, row.getObject("permit_id", UUID.class), row.getString("resource_digest"),
                number(row, "role_catalog_epoch"), row.getObject("approved_at", OffsetDateTime.class).toInstant(),
                row.getObject("observed_at", OffsetDateTime.class).toInstant(),
                row.getObject("expires_at", OffsetDateTime.class).toInstant());
    }

    private static long number(ResultSet row, String name) throws SQLException {
        long value = row.getLong(name);
        if (row.wasNull()) throw new SQLException("Incomplete message review");
        return value;
    }
}
