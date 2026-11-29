package ru.safeai.attestation;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;

/** Every mutation is committed independently, including consumption before external signing. */
final class JdbcStepUpLab {
    private final DataSource source;
    JdbcStepUpLab(DataSource source) { this.source = Objects.requireNonNull(source); }

    Instant start(UUID id, UUID operation, String digest, IdentityBindingService.Pair pair,
                  String actor, String nonceDigest) throws SQLException {
        try (var c = source.getConnection()) {
            if (!c.getAutoCommit()) throw new SQLException("Fresh autocommit required");
            try (var p = c.prepareStatement("SELECT step_up_lab.start_challenge(?,?,?,?,?,?,?,?)")) {
                p.setQueryTimeout(5);
                p.setObject(1, id); p.setObject(2, operation); p.setString(3, digest);
                p.setObject(4, pair.owner().reference().bindingId());
                p.setObject(5, pair.approver().reference().bindingId());
                p.setString(6, actor); p.setString(7, nonceDigest); p.setLong(8, pair.registryEpoch());
                try (var r = p.executeQuery()) {
                    if (!r.next()) throw new SQLException("Missing challenge");
                    Instant result = time(r, 1);
                    if (r.next()) throw new SQLException("Unexpected challenge rows");
                    return result;
                }
            }
        }
    }

    void record(UUID id, StepUpOidc.Verified verified) throws SQLException {
        try (var c = source.getConnection()) {
            if (!c.getAutoCommit()) throw new SQLException("Fresh autocommit required");
            try (var p = c.prepareStatement("SELECT step_up_lab.record_event(?,?,?,?,?)")) {
                p.setQueryTimeout(5);
                p.setObject(1, id); p.setObject(2, verified.subject());
                p.setString(3, verified.nonceDigest()); p.setString(4, verified.tokenDigest());
                p.setObject(5, verified.authenticatedAt().atOffset(ZoneOffset.UTC));
                try (var r = p.executeQuery()) {
                    if (!r.next() || r.next()) throw new SQLException("Unexpected event result");
                }
            }
        }
    }

    private static Instant time(ResultSet rows, int column) throws SQLException {
        var value = rows.getObject(column, OffsetDateTime.class);
        if (value == null) throw new SQLException("Missing timestamp");
        return value.toInstant();
    }

    record Consumed(long epoch, Instant ownerAuth, Instant approverAuth, Instant consumedAt) { }

    Consumed consume(UUID operation, String digest, UUID owner, UUID approver) throws SQLException {
        try (var c = source.getConnection()) {
            if (!c.getAutoCommit()) throw new SQLException("Fresh autocommit required");
            try (var p = c.prepareStatement("SELECT * FROM step_up_lab.consume_pair(?,?,?,?)")) {
                p.setQueryTimeout(5);
                p.setObject(1, operation); p.setString(2, digest); p.setObject(3, owner); p.setObject(4, approver);
                try (var r = p.executeQuery()) {
                    if (!r.next()) throw new SQLException("Missing consumption");
                    long epoch = r.getLong(1);
                    if (r.wasNull()) throw new SQLException("Missing epoch");
                    var result = new Consumed(epoch, time(r, 2), time(r, 3), time(r, 4));
                    if (epoch <= 0 || result.ownerAuth().isAfter(result.approverAuth())
                        || result.approverAuth().isAfter(result.consumedAt())) {
                        throw new SQLException("Invalid consumption chronology");
                    }
                    if (r.next()) throw new SQLException("Unexpected consumption rows");
                    return result;
                }
            }
        }
    }
}
