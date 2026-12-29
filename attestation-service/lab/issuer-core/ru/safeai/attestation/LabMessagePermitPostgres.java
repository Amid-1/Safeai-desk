package ru.safeai.attestation;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/**
 * Independent disposable journal adapter. No runtime datasource or production credentials.
 * The publisher and expected observation provider MUST be independently trusted;
 * this adapter does not derive real message authority from the request.
 */
final class LabMessagePermitPostgres implements LabMessagePermitIssuer.Journal {
    private final DataSource reserve;
    private final DataSource writer;
    private final DataSource verifier;
    private final DataSource journalReader;

    LabMessagePermitPostgres(DataSource reserve, DataSource writer, DataSource verifier, DataSource journalReader) {
        this.reserve = Objects.requireNonNull(reserve);
        this.writer = Objects.requireNonNull(writer);
        this.verifier = Objects.requireNonNull(verifier);
        this.journalReader = Objects.requireNonNull(journalReader);
        var identities = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<DataSource, Boolean>());
        identities.addAll(List.of(reserve, writer, verifier, journalReader));
        if (identities.size() != 4) throw new IllegalArgumentException("Dedicated journal connections required");
    }

    /** Exact source commitment; distinct domain from all proof and permit bytes. */
    static String observationDigest(LabMessagePermitIssuer.Observation observation) throws Exception {
        var b = observation.binding();
        var v = b.versions();
        var p = observation.pin();
        var snapshot = observation.snapshot();
        if (observation.deadline().getNano() % 1000 != 0) throw new IllegalArgumentException("Source deadline precision");
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SAFEAI_MESSAGE_SOURCE_OBSERVATION_LAB_V1");
            for (UUID id : List.of(observation.permitId(), b.deploymentId(), b.operationId(), b.requestId(),
                    b.caseId(), b.tenantId(), b.ownerId(), b.chatId(), b.messageId(), b.reviewerId(), b.approverId(),
                    p.deploymentId())) {
                out.writeLong(id.getMostSignificantBits());
                out.writeLong(id.getLeastSignificantBits());
            }
            out.writeUTF(b.scope().name());
            for (long value : new long[]{v.caseVersion(), v.chatVersion(), v.reviewVersion(), v.ownerTokenVersion(),
                    v.reviewerTokenVersion(), v.approverTokenVersion(), v.authVersion(), v.policyVersion(),
                    v.authorityEpoch(), v.holdsEpoch(), p.revision()}) out.writeLong(value);
            for (String value : List.of(b.intakeDigest(), b.manifestDigest(), b.evidenceDigest(),
                    p.snapshotDigest(), p.rootPublicKeyHex(), snapshot.rootSignature())) out.writeUTF(value);
            byte[] trust = snapshotBytes(snapshot);
            out.writeInt(trust.length);
            out.write(trust);
            out.writeLong(observation.deadline().getEpochSecond());
            out.writeInt(observation.deadline().getNano());
        }
        return digest(buffer.toByteArray());
    }

    @FunctionalInterface
    private interface Bound { void bind(Connection c, PreparedStatement s) throws SQLException; }

    private static boolean query(DataSource source, boolean readOnly, String sql, Bound bound) throws SQLException {
        try (Connection c = source.getConnection()) {
            if (!c.getAutoCommit() || c.isReadOnly()
                    || c.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                throw new SQLException("Fresh READ COMMITTED connection required");
            }
            if (readOnly) {
                // In pgJDBC readOnly + autocommit alone need not create a read-only transaction.
                c.setReadOnly(true);
                c.setAutoCommit(false);
            }
            boolean result;
            try (PreparedStatement s = c.prepareStatement(sql)) {
                s.setQueryTimeout(4);
                bound.bind(c, s);
                try (var rows = s.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Missing journal result");
                    result = rows.getBoolean(1);
                    if (rows.wasNull() || rows.next()) throw new SQLException("Invalid journal result");
                }
            }
            // Write is autocommit and the statement/result set are closed. If commit or close
            // throws, no KMS call follows; a committed START remains burned.
            if (readOnly) c.commit();
            return result;
        }
    }

    private static void bindSource(PreparedStatement s, LabMessagePermitIssuer.Observation o, String hash)
            throws SQLException {
        s.setObject(1, o.binding().operationId());
        s.setObject(2, o.permitId());
        s.setString(3, hash);
        s.setObject(4, OffsetDateTime.ofInstant(o.deadline(), ZoneOffset.UTC));
    }

    /** Test publisher is never supplied to an issuer. No publication from an envelope. */
    static boolean publish(DataSource publisher, LabMessagePermitIssuer.Observation o) throws Exception {
        String hash = observationDigest(o);
        return query(publisher,false,"SELECT message_permit_lab.publish_source(?,?,?,?)",
                (c,s) -> bindSource(s,o,hash));
    }

    static boolean revoke(DataSource publisher, UUID operation) throws SQLException {
        return query(publisher,false,"SELECT message_permit_lab.revoke_source(?)",
                (c,s) -> s.setObject(1,operation));
    }

    /** Obtain expected values from an independent provider; separately confirm the committed witness. */
    static LabMessagePermitIssuer.Source source(DataSource sourceReader, LabMessagePermitIssuer.Source independent) {
        Objects.requireNonNull(sourceReader);
        Objects.requireNonNull(independent);
        return operation -> {
            var o = independent.read(operation);
            if (o == null || !operation.equals(o.binding().operationId())
                    || !query(sourceReader,true,"SELECT message_permit_lab.check_source(?,?,?,?)",
                        (c,s) -> {
                            // Digest computed outside SQL; encoding exceptions are fail-closed.
                            try { bindSource(s,o,observationDigest(o)); }
                            catch (Exception failure) { throw new SQLException("Invalid source commitment"); }
                        })) throw new SQLException("Independent source unavailable or revoked");
            return o;
        };
    }

    private static Bound startBinding(LabMessagePermitJournal.Attempt a, String sourceHash) {
        return (c,s) -> {
            // Statement/connection closure releases driver-side array resources.
            s.setArray(1, c.createArrayOf("uuid", a.refs().toArray(UUID[]::new)));
            s.setString(2,a.frameDigest());
            s.setString(3,sourceHash);
        };
    }

    @Override
    public boolean reserve(LabMessagePermitJournal.Attempt attempt, LabMessagePermitIssuer.Observation o) throws Exception {
        if (!attempt.permit().equals(o.permitId()) || !attempt.refs().get(1).equals(o.binding().operationId())
                || !attempt.refs().get(2).equals(o.binding().requestId())) return false;
        String hash = observationDigest(o);
        if (!query(reserve,false,"SELECT message_permit_lab.reserve_start(?,?,?)",startBinding(attempt,hash))) return false;
        return query(journalReader,true,"SELECT message_permit_lab.confirm_start(?,?,?)",startBinding(attempt,hash));
    }

    @Override
    public void finish(LabMessagePermitJournal.Attempt attempt, LabMessagePermitJournal.State state, String commitment)
            throws SQLException {
        Objects.requireNonNull(state);
        if (!(state == LabMessagePermitJournal.State.VERIFIED
                ? commitment != null && commitment.matches("[0-9a-f]{64}") : "-".equals(commitment))) {
            throw new IllegalArgumentException("Invalid terminal result");
        }
        Bound args = (c,s) -> {
            s.setObject(1,attempt.permit());
            s.setString(2,attempt.frameDigest());
            s.setString(3,state.name());
            s.setString(4,state == LabMessagePermitJournal.State.VERIFIED ? commitment : null);
        };
        DataSource actor = state == LabMessagePermitJournal.State.VERIFIED ? verifier : writer;
        if (!query(actor,false,"SELECT message_permit_lab.finish_start(?,?,?,?)",args)
                || !query(journalReader,true,"SELECT message_permit_lab.confirm_outcome(?,?,?,?)",args)) {
            throw new SQLException("Unconfirmed journal outcome");
        }
    }
}
