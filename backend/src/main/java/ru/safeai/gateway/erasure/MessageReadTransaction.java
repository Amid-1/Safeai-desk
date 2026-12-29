package ru.safeai.gateway.erasure;

import java.sql.Connection;
import java.sql.SQLException;

/** Configure a fresh connection. Each independent reader owns its connection and transaction. */
final class MessageReadTransaction {
    private MessageReadTransaction() {}

    static void begin(Connection connection) throws SQLException {
        if (!connection.getAutoCommit() || connection.isReadOnly()
                || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
            throw new SQLException("Unexpected initial message reader connection state");
        }
        connection.setNetworkTimeout(Runnable::run, 5000);
        connection.setReadOnly(true);
        connection.setAutoCommit(false);
        if (!connection.isReadOnly() || connection.getAutoCommit()
                || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
            throw new SQLException("Message reader requires a read-only READ COMMITTED transaction");
        }
    }
}
