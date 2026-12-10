package ru.safeai.attestation;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;

/** Separate lab credentials; no HTTP, production trust or signing authority. */
final class JdbcPersistentIntentLab {
    private final DataSource author;
    private final DataSource verifier;

    JdbcPersistentIntentLab(DataSource author, DataSource verifier) {
        this.author = Objects.requireNonNull(author);
        this.verifier = Objects.requireNonNull(verifier);
    }

    /** Use whole-second creation time to match OIDC auth_time precision. */
    boolean register(LabCandidateHandoff.Intent intent) throws Exception {
        if (intent.createdAt().getNano() != 0 || intent.expiresAt().getNano() != 0) {
            throw new IllegalArgumentException("Unsupported intent timestamp precision");
        }
        var state = intent.state();
        byte[] context = LabEvidence.contextBytes(intent.operation(), state.pair(), state.binding(), state.holdRevision());
        try (var c = author.getConnection()) {
            if (!c.getAutoCommit()) throw new SQLException("Fresh autocommit required");
            try (var p = c.prepareStatement("SELECT persistent_intent_lab.register_intent(?,?,?,?,?,?,?,?,?,?)")) {
                p.setQueryTimeout(5);
                p.setObject(1, intent.operation()); p.setObject(2, intent.permitId());
                p.setString(3, intent.digest()); p.setBytes(4, intent.canonicalBytes()); p.setBytes(5, context);
                p.setObject(6, state.pair().owner().reference().bindingId());
                p.setObject(7, state.pair().approver().reference().bindingId());
                p.setLong(8, state.pair().registryEpoch());
                p.setObject(9, intent.createdAt().atOffset(ZoneOffset.UTC));
                p.setObject(10, intent.expiresAt().atOffset(ZoneOffset.UTC));
                try (var rows = p.executeQuery()) {
                    if (!rows.next()) return false;
                    boolean registered = rows.getBoolean(1);
                    return !rows.wasNull() && registered && !rows.next();
                }
            }
        }
    }

    /** Receipt metadata, not a signed production Source Evidence. Never use as bearer credentials. */
    record Receipt(UUID operation, UUID permit, String digest, UUID owner, UUID approver,
                   JdbcStepUpLab.Consumed consumed) {
        JdbcStepUpLab.Consumed checked(LabCandidateHandoff.Intent intent, UUID expectedOwner,
                                       UUID expectedApprover) throws Exception {
            if (!intent.operation().equals(operation) || !intent.permitId().equals(permit)
                || !intent.digest().equals(digest) || !expectedOwner.equals(owner)
                || !expectedApprover.equals(approver) || owner.equals(approver) || consumed == null
                || consumed.epoch() != intent.state().pair().registryEpoch()
                || consumed.ownerAuth() == null || consumed.approverAuth() == null || consumed.consumedAt() == null
                || consumed.ownerAuth().isBefore(intent.createdAt())
                || consumed.approverAuth().isBefore(consumed.ownerAuth())
                || consumed.consumedAt().isBefore(consumed.approverAuth())
                || !consumed.consumedAt().isBefore(intent.expiresAt())) {
                throw new SQLException("Persistent intent receipt mismatch");
            }
            return consumed;
        }
    }

    LabCandidateHandoff.Consume consumer(LabCandidateHandoff.Intent intent) {
        Objects.requireNonNull(intent);
        return (operation, digest, owner, approver) -> {
            if (!intent.operation().equals(operation) || !intent.digest().equals(digest)
                || owner == null || approver == null || owner.equals(approver)
                || new UUID(0, 0).equals(owner) || new UUID(0, 0).equals(approver)) {
                throw new SQLException("Persistent intent request mismatch");
            }
            return consumeReceipt(intent, digest, owner, approver).consumed();
        };
    }

    /** Returns the exact database receipt after all JDBC resources have closed successfully.
     * Never retry automatically after a connection/commit failure. */
    Receipt consumeReceipt(LabCandidateHandoff.Intent intent, String digest,
                           UUID owner, UUID approver) throws Exception {
        Objects.requireNonNull(intent);
        if (!intent.digest().equals(digest) || owner == null || approver == null
            || owner.equals(approver) || new UUID(0, 0).equals(owner) || new UUID(0, 0).equals(approver)) {
            throw new SQLException("Persistent intent request mismatch");
        }
        try (var c = verifier.getConnection()) {
            if (!c.getAutoCommit()) throw new SQLException("Fresh autocommit required");
            try (var p = c.prepareStatement("SELECT * FROM persistent_intent_lab.consume(?,?,?,?,?)")) {
                p.setQueryTimeout(5);
                p.setObject(1, intent.operation()); p.setObject(2, intent.permitId());
                p.setString(3, digest); p.setObject(4, owner); p.setObject(5, approver);
                try (var rows = p.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Missing persistent intent receipt");
                    long epoch = rows.getLong("registry_epoch");
                    if (rows.wasNull()) throw new SQLException("Missing receipt epoch");
                    var receipt = new Receipt(rows.getObject("operation_id", UUID.class),
                        rows.getObject("permit_id", UUID.class), rows.getString("intent_digest"),
                        rows.getObject("owner_event", UUID.class), rows.getObject("approver_event", UUID.class),
                        new JdbcStepUpLab.Consumed(epoch, time(rows, "owner_authenticated_at"),
                            time(rows, "approver_authenticated_at"), time(rows, "consumed_at")));
                    if (rows.next()) throw new SQLException("Unexpected receipt rows");
                    receipt.checked(intent, owner, approver);
                    return receipt;
                }
            }
        }
    }

    private static Instant time(ResultSet rows, String name) throws SQLException {
        var value = rows.getObject(name, OffsetDateTime.class);
        if (value == null) throw new SQLException("Missing receipt time");
        return value.toInstant();
    }
}
