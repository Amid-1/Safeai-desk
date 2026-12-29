package ru.safeai.gateway.erasure;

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

import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Scope;

/**
 * Read-only resource observation candidate, NOT an approval, manifest signer,
 * admission writer, Spring bean or executor. Only the disposable lab presently
 * provisions the matching SQL endpoint. Never fall back to an application pool.
 */
public final class MessageExecutionResourceReader {
    private static final UUID NIL = new UUID(0, 0);
    private static final String SQL = """
            SELECT tenant_id,owner_id,chat_id,message_id,scope,chat_version,owner_token_version,
                auth_version,policy_version,authority_epoch,holds_epoch,role_catalog_epoch,
                reply_to,replies,turns,retrievals,unmasked_queries,passports,citations,
                provider_reference,resource_digest,observed_at
            FROM public.observe_message_resource_lab(?,?,?,?)
            """;
    private final DataSource source;
    private final Clock clock;

    public MessageExecutionResourceReader(DataSource source, Clock clock) {
        this.source = Objects.requireNonNull(source);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Correlation selector only. Owner and versions are never asserted by callers. */
    public record Selector(UUID tenant, UUID chat, UUID message, Scope scope) {
        public Selector {
            id(tenant); id(chat); id(message);
            Objects.requireNonNull(scope);
        }
    }

    public record Versions(long chat, long ownerToken, long auth, long policy,
                           long authorityEpoch, long holdsEpoch, long roleCatalogEpoch) {
        public Versions {
            if (chat < 0 || ownerToken < 0 || auth < 0 || policy < 0 || authorityEpoch < 0
                    || holdsEpoch < 0 || roleCatalogEpoch <= 0) throw new IllegalArgumentException("Invalid resource versions");
        }
    }

    public record Dependencies(UUID replyTo, long replies, long turns, long retrievals,
                               long unmaskedQueries, long passports, long citations, boolean providerReference) {
        public Dependencies {
            if (replyTo != null) id(replyTo);
            for (long value : new long[]{replies, turns, retrievals, unmaskedQueries, passports, citations}) {
                if (value < 0 || value > 10000) throw new IllegalArgumentException("Invalid dependency count");
            }
            if (unmaskedQueries > retrievals) throw new IllegalArgumentException("Invalid retrieval counts");
        }
        public boolean requiresDependencyReview() {
            return replyTo != null || replies > 0 || turns > 0 || retrievals > 0 || passports > 0
                    || citations > 0 || providerReference;
        }
    }

    /** Exact resource data, independent of the observation time. No raw message content. */
    public record Resource(Selector selector, UUID owner, Versions versions, Dependencies dependencies,
                           String privateDigest) {
        public Resource {
            Objects.requireNonNull(selector); id(owner);
            Objects.requireNonNull(versions); Objects.requireNonNull(dependencies);
            if (privateDigest == null || !privateDigest.matches("[0-9a-f]{64}")
                    || (selector.scope() == Scope.MESSAGE_CONTENT) != (dependencies.replyTo() == null)) {
                throw new IllegalArgumentException("Invalid resource commitment");
            }
        }
        @Override public String toString() { return "Resource[private observation]"; }
    }
    public record Observation(Resource resource, Instant observedAt) {
        public Observation {
            Objects.requireNonNull(resource); Objects.requireNonNull(observedAt);
        }
        @Override public String toString() { return "Observation[private observation]"; }
    }

    /**
     * Fresh, dedicated connection each time, real READ ONLY transaction.
     * Return empty on missing/duplicate/invalid rows, DB failure or exhausted time.
     * No consumer may treat success as proof of approval or absence of external copies.
     */
    public Optional<Observation> observe(Selector selector) {
        if (selector == null || Thread.currentThread().isInterrupted()) return Optional.empty();
        Instant started = clock.instant();
        long tick = System.nanoTime();
        try {
            Observation observation;
            try (Connection c = source.getConnection()) {
                if (!c.getAutoCommit() || c.isReadOnly()
                        || c.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) return Optional.empty();
                c.setNetworkTimeout(Runnable::run, 5000);
                c.setReadOnly(true);
                c.setAutoCommit(false);
                if (!c.isReadOnly()) return Optional.empty();
                try (var s = c.prepareStatement(SQL)) {
                    s.setQueryTimeout(5);
                    s.setMaxRows(2);
                    s.setObject(1, selector.tenant());
                    s.setObject(2, selector.chat());
                    s.setObject(3, selector.message());
                    s.setString(4, selector.scope().name());
                    try (var rows = s.executeQuery()) {
                        if (!rows.next()) return Optional.empty();
                        var actual = new Selector(uuid(rows,"tenant_id"), uuid(rows,"chat_id"),
                                uuid(rows,"message_id"), Scope.valueOf(rows.getString("scope")));
                        if (!selector.equals(actual)) return Optional.empty();
                        var versions = new Versions(version(rows,"chat_version"), version(rows,"owner_token_version"),
                                version(rows,"auth_version"), version(rows,"policy_version"), version(rows,"authority_epoch"),
                                version(rows,"holds_epoch"), version(rows,"role_catalog_epoch"));
                        var dependencies = new Dependencies(rows.getObject("reply_to",UUID.class),
                                version(rows,"replies"),version(rows,"turns"),version(rows,"retrievals"),
                                version(rows,"unmasked_queries"),version(rows,"passports"),version(rows,"citations"),
                                bool(rows,"provider_reference"));
                        OffsetDateTime dbTime = rows.getObject("observed_at",OffsetDateTime.class);
                        var resource = new Resource(actual, uuid(rows,"owner_id"), versions, dependencies,
                                rows.getString("resource_digest"));
                        if (dbTime == null || dbTime.equals(OffsetDateTime.MIN)
                                || dbTime.equals(OffsetDateTime.MAX) || rows.next()) return Optional.empty();
                        observation = new Observation(resource, dbTime.toInstant());
                    }
                }
                c.commit();
            }
            Instant end = clock.instant();
            long elapsed = System.nanoTime() - tick;
            if (Thread.currentThread().isInterrupted() || end.isBefore(started) || elapsed < 0
                    || elapsed >= 5_000_000_000L || !end.isBefore(started.plusSeconds(5))
                    || observation.observedAt().isBefore(started.minusSeconds(1))
                    || observation.observedAt().isAfter(end.plusSeconds(1))) return Optional.empty();
            return Optional.of(observation);
        } catch (SQLException | RuntimeException failure) {
            return Optional.empty();
        }
    }

    private static UUID uuid(ResultSet row, String name) throws SQLException {
        UUID value = row.getObject(name, UUID.class);
        id(value);
        return value;
    }
    private static void id(UUID value) {
        if (value == null || NIL.equals(value)) throw new IllegalArgumentException("Invalid resource identity");
    }
    private static long version(ResultSet row, String name) throws SQLException {
        long value = row.getLong(name);
        if (row.wasNull() || value < 0) throw new SQLException("Invalid resource version/count");
        return value;
    }
    private static boolean bool(ResultSet row, String name) throws SQLException {
        boolean value = row.getBoolean(name);
        if (row.wasNull()) throw new SQLException("Missing resource flag");
        return value;
    }
}
