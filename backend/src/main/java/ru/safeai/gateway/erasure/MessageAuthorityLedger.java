package ru.safeai.gateway.erasure;

import org.jspecify.annotations.Nullable;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Objects;
import java.util.UUID;

import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

/**
 * Independent PostgreSQL 16 floor and durable replay ledger. The caller provisions
 * a dedicated primary with a verified endpoint, bounded acquisition and no
 * transparent retries. The floor is an externally pinned, already installed head.
 * A lost commit acknowledgement is ambiguous. Never retry a reservation.
 */
public final class MessageAuthorityLedger implements Ledger {
    private static final String SQL = """
            SELECT message_authority.transition(?,?,?,
                ROW(?,?,?,?,?)::message_authority.heads,
                ROW(?,?,?,?,?)::message_authority.heads,?::uuid[],?)
            """;
    private final DataSource source;
    private final Head floor;

    public MessageAuthorityLedger(DataSource source, Head floor) {
        this.source = Objects.requireNonNull(source);
        this.floor = Objects.requireNonNull(floor);
    }

    /** Compare only, without advancing the floor or creating any state. */
    public boolean matches(Head head) throws SQLException {
        return transition("matches", head, null, true);
    }

    @Override public boolean retain(Head head) throws SQLException {
        return transition("retain", head, null, false);
    }

    @Override public boolean reserve(Head expected, Burn burn) throws SQLException {
        return transition("reserve", expected, Objects.requireNonNull(burn), false);
    }

    @Override public boolean reserved(Burn burn) throws SQLException {
        return transition("reserved", floor, Objects.requireNonNull(burn), true);
    }

    @Override public boolean markConfirmed(Head expected, Burn burn) throws SQLException {
        return transition("confirm", expected, Objects.requireNonNull(burn), false);
    }

    private static void bind(PreparedStatement s, int start, Head head) throws SQLException {
        s.setLong(start, head.sequence());
        s.setLong(start + 1, head.pin().revision());
        s.setString(start + 2, head.pin().snapshotDigest());
        s.setString(start + 3, head.journals().backend());
        s.setString(start + 4, head.journals().issuer());
    }

    private boolean transition(String action, Head head, @Nullable Burn burn, boolean readOnly) throws SQLException {
        if (!head.succeeds(floor) || Thread.currentThread().isInterrupted()) return false;
        try (Connection c = source.getConnection()) {
            c.setNetworkTimeout(Runnable::run, 4000);
            if (!c.getAutoCommit() || c.isReadOnly() || !"safeai_message_authority".equals(c.getCatalog())
                    || c.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                throw new SQLException("Unexpected authority connection");
            }
            c.setReadOnly(readOnly);
            c.setAutoCommit(false);
            boolean accepted;
            try {
                accepted = execute(c, action, head, burn);
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
            if (!accepted || Thread.currentThread().isInterrupted()) {
                c.rollback();
                return false;
            }
            c.commit();
            return !Thread.currentThread().isInterrupted();
        }
    }

    private boolean execute(Connection c, String action, Head head, @Nullable Burn burn) throws SQLException {
        try (var setup = c.createStatement()) {
            setup.setQueryTimeout(3);
            setup.execute("SET LOCAL search_path=pg_catalog,pg_temp");
            try (var r = setup.executeQuery("SELECT current_user WHERE current_user=session_user")) {
                if (!r.next()) throw new SQLException("Missing authority role");
                String role = r.getString(1);
                boolean observer = action.equals("matches") && "safeai_message_authority_reader".equals(role);
                if ((!observer && !"safeai_message_authority_ledger".equals(role)) || r.next()) {
                    throw new SQLException("Unexpected authority role");
                }
            }
        }
        try (var s = c.prepareStatement(SQL)) {
            s.setQueryTimeout(3);
            s.setString(1, action);
            s.setObject(2, floor.pin().deploymentId());
            s.setString(3, floor.pin().rootPublicKeyHex());
            bind(s, 4, floor);
            bind(s, 9, head);
            if (burn == null) {
                s.setNull(14, Types.ARRAY);
                s.setNull(15, Types.VARCHAR);
                return acknowledged(s);
            }
            var refs = c.createArrayOf("uuid", burn.refs().toArray(UUID[]::new));
            try {
                s.setArray(14, refs);
                s.setString(15, burn.commitment());
                return acknowledged(s);
            } finally {
                refs.free();
            }
        }
    }

    private static boolean acknowledged(PreparedStatement s) throws SQLException {
        try (var result = s.executeQuery()) {
            if (!result.next()) throw new SQLException("Missing authority acknowledgement");
            boolean accepted = result.getBoolean(1);
            if (result.wasNull() || result.next()) throw new SQLException("Invalid authority acknowledgement");
            return accepted;
        }
    }
}
