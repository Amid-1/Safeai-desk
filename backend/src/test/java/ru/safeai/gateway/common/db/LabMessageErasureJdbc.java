// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/common/db/LabMessageErasureJdbc.java
// R3b.5d — лабораторный JDBC-вызов в явной транзакции исполнителя.
package ru.safeai.gateway.common.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

/** Disposable database only. The caller owns the transaction and must never retry an uncertain commit. */
final class LabMessageErasureJdbc {
    private LabMessageErasureJdbc() {
    }

    static boolean apply(Connection worker, UUID operation) throws SQLException {
        Objects.requireNonNull(operation);
        if (worker.getAutoCommit()) {
            throw new IllegalStateException("Explicit transaction required");
        }
        try (var check = worker.prepareStatement("""
                SELECT current_database() = 'safeai_v106_disposable'
                    AND session_user = 'safeai_chat_erasure_worker' AND current_user = session_user
                """); var rows = check.executeQuery()) {
            if (!rows.next() || !rows.getBoolean(1)) {
                throw new SQLException("Unexpected worker context", "42501");
            }
        }
        try (var call = worker.prepareStatement("SELECT public.apply_message_r3b(?)")) {
            call.setQueryTimeout(5);
            call.setObject(1, operation);
            try (var rows = call.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Missing worker result");
                }
                boolean applied = rows.getBoolean(1);
                if (rows.wasNull() || rows.next()) {
                    throw new SQLException("Invalid worker result");
                }
                return applied;
            }
        }
    }
}
