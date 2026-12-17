package ru.safeai.gateway.erasure;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

/** JDBC adapter only for the isolated lab schema; never use the application datasource. */
final class ChatExecutionPermitJournalLab implements ChatExecutionPermitIssuer.Journal {
    private final DataSource source;

    ChatExecutionPermitJournalLab(DataSource source) {
        this.source = Objects.requireNonNull(source);
    }

    @Override
    public boolean reserve(ChatExecutionPermitIssuer.Reservation reservation) throws SQLException {
        Objects.requireNonNull(reservation);
        try (var connection = source.getConnection()) {
            if (!connection.getAutoCommit()) throw new SQLException("Autocommit required");
            var refs = connection.createArrayOf("uuid", reservation.references().toArray());
            // The function belongs to the isolated DDL model in attestation-service/sql.
            // Configure SQL Resolution Scopes in the IDE; never add it to application Flyway.
            try (var statement = connection.prepareStatement("SELECT permit_issuance_lab.reserve(?,?,?,?)")) {
                statement.setQueryTimeout(5);
                statement.setObject(1, reservation.permitId());
                statement.setString(2, reservation.digest());
                statement.setArray(3, refs);
                statement.setObject(4, OffsetDateTime.ofInstant(reservation.deadline(), ZoneOffset.UTC));
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) return false;
                    boolean reserved = rows.getBoolean(1);
                    if (rows.wasNull() || !reserved || rows.next()) return false;
                }
            } finally {
                refs.free();
            }
            return true;
        }
    }
}
