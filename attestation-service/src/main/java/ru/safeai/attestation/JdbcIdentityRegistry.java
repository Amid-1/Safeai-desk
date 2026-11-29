package ru.safeai.attestation;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.ResultSet;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Only the dedicated registry reader credential is accepted by the SQL function. */
public final class JdbcIdentityRegistry implements IdentityBindingService.Registry {
    private final DataSource source;

    public JdbcIdentityRegistry(DataSource source) {
        this.source = Objects.requireNonNull(source);
    }

    @Override
    public Optional<IdentityBindingService.Pair> readPair(UUID owner, UUID approver) throws SQLException {
        if (owner == null || approver == null || owner.equals(approver)
            || new UUID(0, 0).equals(owner) || new UUID(0, 0).equals(approver)) return Optional.empty();
        try (var connection = source.getConnection()) {
            if (!connection.getAutoCommit()) throw new SQLException("Fresh autocommit connection required");
            try (var statement = connection.prepareStatement("SELECT * FROM identity_binding.read_pair(?,?)")) {
                statement.setQueryTimeout(5);
                statement.setObject(1, owner);
                statement.setObject(2, approver);
                try (var rows = statement.executeQuery()) {
                    IdentityBindingService.Active a = null;
                    IdentityBindingService.Active b = null;
                    long epoch = -1;
                    while (rows.next()) {
                        var active = active(rows);
                        long observed = rows.getLong("registry_epoch");
                        if (rows.wasNull() || observed < 0 || (epoch >= 0 && observed != epoch)) {
                            throw new SQLException("Invalid registry epoch");
                        }
                        epoch = observed;
                        UUID id = active.reference().bindingId();
                        if (id.equals(owner) && a == null) a = active;
                        else if (id.equals(approver) && b == null) b = active;
                        else throw new SQLException("Unexpected registry row");
                    }
                    if (a == null || b == null) return Optional.empty();
                    try {
                        return Optional.of(new IdentityBindingService.Pair(a, b, epoch));
                    } catch (IllegalArgumentException invalid) {
                        throw new SQLException("Invalid registry pair");
                    }
                }
            }
        }
    }

    private static IdentityBindingService.Active active(ResultSet rows) throws SQLException {
        long revision = rows.getLong("enrolled_epoch");
        if (rows.wasNull()) throw new SQLException("Missing binding revision");
        UUID subject = rows.getObject("subject", UUID.class);
        if (subject == null) throw new SQLException("Missing binding subject");
        try {
            var ref = new IdentityBindingService.Reference(rows.getObject("binding_id", UUID.class),
                rows.getString("issuer"), subject.toString(), revision);
            return new IdentityBindingService.Active(ref, rows.getObject("organization_id", UUID.class),
                rows.getObject("user_id", UUID.class));
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new SQLException("Invalid registry binding");
        }
    }
}
