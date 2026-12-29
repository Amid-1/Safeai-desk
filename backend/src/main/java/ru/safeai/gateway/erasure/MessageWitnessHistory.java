package ru.safeai.gateway.erasure;

import org.jspecify.annotations.Nullable;

import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Objects;

import static ru.safeai.gateway.erasure.MessageAuthorityPolicy.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Snapshot;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

/**
 * Independent PostgreSQL witness history. The provisioning authority supplies the original
 * public pins and signed snapshot. No automatic seeding, database repair or signing here.
 * Each query uses a new primary connection. Callers must bound connection and pool waits.
 */
public final class MessageWitnessHistory {
    private static final String DB = "safeai_message_witness";
    private static final String SELECT = """
            SELECT sequence, accepted_at, payload, cursor_hash
            FROM message_witness.history ORDER BY sequence LIMIT 4097
            """;
    private static final String APPEND = "SELECT message_witness.append_next(?,?,?,?,?)";
    private static final Instant PG_EPOCH = Instant.parse("2000-01-01T00:00:00Z");
    private final DataSource reader;
    private final MessageAuthorityPolicy policy;
    private final State genesis;
    private final byte[] anchor;
    private final Clock clock;

    public MessageWitnessHistory(DataSource reader, MessageAuthorityPolicy policy, Snapshot initial, Clock clock)
            throws Exception {
        this.reader = Objects.requireNonNull(reader);
        this.policy = Objects.requireNonNull(policy);
        this.clock = Objects.requireNonNull(clock);
        genesis = policy.initial(initial);
        anchor = MessageWitnessCodec.anchor(policy, genesis.head());
    }

    /** For offline owner provisioning only. */
    public byte[] genesisDigest() { return anchor.clone(); }

    private record Tip(State state, byte[] cursor, Instant accepted, byte[] last, @Nullable Head prior) { }

    private static void require(boolean valid) throws SQLException {
        if (!valid) throw new SQLException("Independent witness history unavailable");
    }

    private static void configure(Connection c, String role, boolean readOnly) throws SQLException {
        c.setNetworkTimeout(Runnable::run, 4000);
        require(c.getAutoCommit() && !c.isReadOnly() && DB.equals(c.getCatalog())
                && c.getTransactionIsolation() == Connection.TRANSACTION_READ_COMMITTED);
        c.setReadOnly(readOnly);
        c.setAutoCommit(false);
        try (var s = c.createStatement()) {
            s.setQueryTimeout(3);
            s.execute("SET LOCAL search_path=pg_catalog,pg_temp");
            s.execute("SET LOCAL lock_timeout='1s'");
            try (var r = s.executeQuery("SELECT current_user, message_witness.check_session()")) {
                require(r.next() && role.equals(r.getString(1)) && !r.next());
            }
        }
    }

    private Tip load() throws Exception {
        try (var c = reader.getConnection()) {
            configure(c, "safeai_message_witness_reader", true);
            try (var query = c.prepareStatement(SELECT)) {
                query.setQueryTimeout(3);
                try (var rows = query.executeQuery()) {
                    require(rows.next() && rows.getLong(1) == 1 && Arrays.equals(rows.getBytes(3), anchor)
                            && Arrays.equals(rows.getBytes(4), anchor));
                    var tip = new Tip(genesis, anchor, rows.getObject(2, OffsetDateTime.class).toInstant(), anchor, null);
                    var hash = MessageDigest.getInstance("SHA-256");
                    while (rows.next()) {
                        long seq = rows.getLong(1);
                        var at = rows.getObject(2, OffsetDateTime.class).toInstant();
                        byte[] payload = rows.getBytes(3);
                        require(seq <= 4096 && seq == tip.state().head().sequence() + 1 && !at.isBefore(tip.accepted()));
                        // PostgreSQL timestamptz_send uses signed, big-endian microseconds since 2000.
                        hash.update(tip.cursor());
                        hash.update(payload);
                        byte[] cursor = hash.digest(ByteBuffer.allocate(8).putLong(PG_EPOCH.until(at, ChronoUnit.MICROS)).array());
                        require(Arrays.equals(cursor, rows.getBytes(4)));
                        Transition change = MessageWitnessCodec.decode(payload);
                        require(change.next().sequence() == seq);
                        tip = new Tip(policy.advance(tip.state(), change, at), cursor, at, payload, tip.state().head());
                    }
                    require(!tip.accepted().isAfter(clock.instant()));
                    return tip;
                }
            } finally { c.rollback(); }
        }
    }

    State verified() throws Exception { return load().state(); }
    MessageAuthorityPolicy policy() { return policy; }

    /**
     * Publish one already approved change. A committed append and the independent floor
     * are separate transactions. A disagreement blocks the witness until explicit reconciliation.
     */
    public void publish(DataSource publisher, MessageAuthorityLedger ledger, Measurement measured,
                        Transition change) throws Exception {
        var before = load();
        Head prior = before.state().head();
        policy.advance(before.state(), change, clock.instant());
        require(ledger.matches(prior) && change.next().journals().equals(measured.read()));
        byte[] entry = MessageWitnessCodec.encode(change);
        try (var c = publisher.getConnection()) {
            configure(c, "safeai_message_witness_publisher", false);
            try (var s = c.prepareStatement(APPEND)) {
                s.setQueryTimeout(3);
                s.setLong(1, prior.sequence());
                s.setBytes(2, before.cursor());
                s.setBytes(3, entry);
                s.setObject(4, change.issuedAt().atOffset(ZoneOffset.UTC));
                var end = change.expiresAt().isBefore(change.snapshot().expiresAt())
                        ? change.expiresAt() : change.snapshot().expiresAt();
                s.setObject(5, end.atOffset(ZoneOffset.UTC));
                try (var rows = s.executeQuery()) {
                    require(rows.next() && rows.getBoolean(1) && !rows.next());
                }
            } catch (Exception failure) {
                c.rollback();
                throw failure;
            }
            c.commit();
        }
        reconcile(ledger, measured, change);
    }

    /** Reconcile an exact previously approved and committed entry. Never append or execute here. */
    public void reconcile(MessageAuthorityLedger ledger, Measurement measured, Transition expected) throws Exception {
        var tip = load();
        var head = tip.state().head();
        require(head.equals(expected.next()) && Arrays.equals(tip.last(), MessageWitnessCodec.encode(expected))
                && tip.prior() != null && head.journals().equals(measured.read())
                && (ledger.matches(head) || (ledger.matches(tip.prior()) && ledger.retain(head)))
                && ledger.matches(head));
    }
}
