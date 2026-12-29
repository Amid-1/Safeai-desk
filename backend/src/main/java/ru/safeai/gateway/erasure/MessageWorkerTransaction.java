package ru.safeai.gateway.erasure;

import javax.sql.DataSource;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/**
 * JDBC candidate for a single reserved operation. There is no matching routine in
 * the deployed V113 schema. Only the disposable integration fixture supplies one.
 * The deployment must pin the reviewed source independently, exclude concurrent
 * DDL and supply a dedicated primary connection with verified transport, bounded
 * acquisition and no reconnects or retries. Never use an application or V86 pool.
 */
final class MessageWorkerTransaction implements MessageExecutionWorker.Transactions {
    private static final String STEP = """
            SELECT public.message_worker_step_r3b(?::boolean,
                ROW(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ::public.message_admission_r3b)
            """;

    // Reject a privileged caller, any other callable user routine, altered function
    // metadata or source, and even a single direct column grant. Repeat after each
    // external observation, including the final one before the COMMIT attempt.
    private static final String CHECK = """
            SELECT pg_current_xact_id()::text
            FROM pg_proc p
            WHERE current_database()=? AND NOT pg_is_in_recovery()
              AND current_setting('server_version_num')::int BETWEEN 160000 AND 169999
              AND current_setting('transaction_isolation')='read committed'
              AND current_setting('transaction_read_only')='off'
              AND current_setting('session_replication_role')='origin'
              AND current_setting('fsync')='on' AND current_setting('full_page_writes')='on'
              AND current_setting('synchronous_commit')='on'
              AND session_user='safeai_message_worker' AND current_user=session_user
              AND (SELECT count(*) FROM pg_roles r
                   WHERE r.rolname IN (session_user,'safeai_migrator')
                     AND r.rolcanlogin AND (r.rolvaliduntil IS NULL OR r.rolvaliduntil>clock_timestamp())
                     AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication
                          OR r.rolbypassrls OR r.rolinherit)
                     AND NOT EXISTS (SELECT FROM pg_auth_members m
                                     WHERE m.member=r.oid OR m.roleid=r.oid))=2
              AND has_database_privilege(session_user,current_database(),'CONNECT')
              AND NOT has_database_privilege(session_user,current_database(),'CREATE,TEMP,CONNECT WITH GRANT OPTION')
              AND has_schema_privilege(session_user,'public','USAGE')
              AND NOT has_schema_privilege(session_user,'public','CREATE,USAGE WITH GRANT OPTION')
              AND NOT EXISTS (SELECT FROM pg_namespace n WHERE n.nspname NOT IN
                    ('pg_catalog','information_schema','pg_toast','public')
                  AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
                  AND has_schema_privilege(session_user,n.oid,'USAGE,CREATE'))
              AND NOT EXISTS (SELECT FROM pg_shdepend d WHERE d.refclassid='pg_authid'::regclass
                  AND d.refobjid=session_user::regrole AND d.deptype='o')
              AND NOT EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
                  WHERE a.grantee=session_user::regrole)
              AND NOT EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                  WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast')
                  AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                   has_table_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
                   OR has_any_column_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,REFERENCES')
                   WHEN c.relkind='S' THEN has_sequence_privilege(session_user,c.oid,'USAGE,SELECT,UPDATE')
                   ELSE false END)
              AND p.oid='public.message_worker_step_r3b(boolean,public.message_admission_r3b)'::regprocedure
              AND p.proowner='safeai_migrator'::regrole AND p.prosecdef AND p.prokind='f'
              AND p.prorettype='boolean'::regtype AND NOT p.proretset AND p.provolatile='v'
              AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
              AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp','lock_timeout=1s']
              AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')=?
              AND has_function_privilege(session_user,p.oid,'EXECUTE')
              AND NOT EXISTS (SELECT FROM aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
                  WHERE a.grantee<>p.proowner AND (a.grantee<>session_user::regrole OR a.is_grantable))
              AND NOT EXISTS (SELECT FROM pg_proc f JOIN pg_namespace n ON n.oid=f.pronamespace
                  WHERE f.oid<>p.oid AND n.nspname NOT IN ('pg_catalog','information_schema','pg_toast')
                  AND (has_function_privilege(session_user,f.oid,'EXECUTE')
                       OR (f.pronamespace=p.pronamespace AND f.proname=p.proname)))
              AND clock_timestamp()>=? AND clock_timestamp()<?
            """;

    private final DataSource writer;
    private final String database;
    private final String sourceSha256;

    MessageWorkerTransaction(DataSource writer, String database, String sourceSha256) {
        this.writer = Objects.requireNonNull(writer);
        if (!database.matches("[a-z][a-z0-9_]{0,62}") || !sourceSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid worker configuration");
        }
        this.database = database;
        this.sourceSha256 = sourceSha256;
    }

    @Override public MessageExecutionWorker.Transaction open(Envelope envelope, List<Proof> proofs)
            throws SQLException, GeneralSecurityException {
        require(envelope.binding().scope() == Scope.MESSAGE_CONTENT && !Thread.currentThread().isInterrupted());
        var values = admission(envelope, List.copyOf(proofs));
        var connection = writer.getConnection();
        boolean started = false;
        try {
            connection.setNetworkTimeout(Runnable::run, 5000);
            require(connection.getAutoCommit() && !connection.isReadOnly() && database.equals(connection.getCatalog())
                    && connection.getTransactionIsolation() == Connection.TRANSACTION_READ_COMMITTED);
            connection.setAutoCommit(false);
            started = true;
            try (var setup = connection.createStatement()) {
                setup.setQueryTimeout(3);
                setup.execute("SET LOCAL search_path=pg_catalog,pg_temp");
                setup.execute("SET LOCAL synchronous_commit=on");
                setup.execute("SET LOCAL idle_in_transaction_session_timeout='8s'");
                setup.execute("SET LOCAL lock_timeout='1s'");
                setup.execute("SET LOCAL statement_timeout='4s'");
            }
            return new Attempt(connection, envelope, values);
        } catch (SQLException | RuntimeException | Error failure) {
            try (connection) {
                if (started) connection.rollback();
            } catch (SQLException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    // Materialize the exact V113 column order once. Both calls bind the same immutable
    // evidence, including all four nonces and the commitment to the signed permit.
    private static List<Object> admission(Envelope e, List<Proof> proofs) throws GeneralSecurityException {
        var b = e.binding();
        var v = b.versions();
        var hex = HexFormat.of();
        var commitment = permitCommitment(e, proofs);
        var byPurpose = new EnumMap<Purpose, Proof>(Purpose.class);
        for (var proof : proofs) byPurpose.put(proof.purpose(), proof);
        var permit = byPurpose.get(Purpose.PERMIT);
        return List.of(b.operationId(), e.permitId(), b.tenantId(), b.ownerId(), b.chatId(), b.messageId(),
                b.scope().name(), v.chatVersion(), v.ownerTokenVersion(), v.authVersion(), v.policyVersion(),
                v.authorityEpoch(), v.holdsEpoch(), e.issuedAt().atOffset(ZoneOffset.UTC),
                e.expiresAt().atOffset(ZoneOffset.UTC), false, b.deploymentId(), b.requestId(), b.caseId(),
                b.reviewerId(), b.approverId(), v.caseVersion(), v.reviewVersion(), v.reviewerTokenVersion(),
                v.approverTokenVersion(), hex.parseHex(b.intakeDigest()), hex.parseHex(b.manifestDigest()),
                hex.parseHex(b.evidenceDigest()), e.trustRevision(), hex.parseHex(e.trustDigest()), permit.keyId(),
                byPurpose.get(Purpose.IDENTITY).nonce(), byPurpose.get(Purpose.MANIFEST).nonce(),
                byPurpose.get(Purpose.INDEPENDENT_DECISION).nonce(), permit.nonce(), hex.parseHex(permit.signature()),
                hex.parseHex(commitment));
    }

    private static void require(boolean valid) throws SQLException {
        if (!valid) throw new SQLException("Message worker transaction refused");
    }

    private enum Phase { OPEN, LOCKED, APPLIED, FAILED, COMMIT_SENT, CLOSED }

    private final class Attempt implements MessageExecutionWorker.Transaction {
        private final Connection connection;
        private final Envelope envelope;
        private final List<Object> values;
        private final String transactionId;
        private final Thread owner = Thread.currentThread();
        private Phase phase = Phase.OPEN;

        Attempt(Connection connection, Envelope envelope, List<Object> values) throws SQLException {
            this.connection = connection;
            this.envelope = envelope;
            this.values = values;
            transactionId = checkedTransaction();
        }

        private String checkedTransaction() throws SQLException {
            require(!connection.getAutoCommit() && !connection.isReadOnly() && !owner.isInterrupted());
            try (var stmt = connection.prepareStatement(CHECK)) {
                stmt.setQueryTimeout(3);
                stmt.setString(1, database);
                stmt.setString(2, sourceSha256);
                stmt.setObject(3, envelope.issuedAt().atOffset(ZoneOffset.UTC));
                stmt.setObject(4, envelope.expiresAt().atOffset(ZoneOffset.UTC));
                try (var rows = stmt.executeQuery()) {
                    require(rows.next());
                    String xid = rows.getString(1);
                    require(xid != null && !rows.next() && !owner.isInterrupted());
                    return xid;
                }
            }
        }

        // Any invalid order, negative reply, interruption or SQL error is terminal.
        private void enter(Phase expected) throws SQLException {
            Phase prior = phase;
            if (prior != Phase.CLOSED && prior != Phase.COMMIT_SENT) phase = Phase.FAILED;
            require(prior == expected && Thread.currentThread() == owner && transactionId.equals(checkedTransaction()));
        }

        @Override public synchronized boolean lock() throws SQLException {
            return step(false);
        }

        @Override public synchronized boolean apply() throws SQLException {
            return step(true);
        }

        private boolean step(boolean apply) throws SQLException {
            enter(apply ? Phase.LOCKED : Phase.OPEN);
            try (var stmt = connection.prepareStatement(STEP)) {
                stmt.setQueryTimeout(4);
                stmt.setBoolean(1, apply);
                int i = 2;
                for (Object value : values) stmt.setObject(i++, value);
                try (var rows = stmt.executeQuery()) {
                    require(rows.next());
                    boolean accepted = rows.getBoolean(1);
                    require(!rows.wasNull() && !rows.next() && !owner.isInterrupted());
                    if (!accepted) return false;
                }
            }
            phase = apply ? Phase.APPLIED : Phase.LOCKED;
            return true;
        }

        @Override public synchronized void commit() throws SQLException {
            enter(Phase.APPLIED);
            phase = Phase.COMMIT_SENT;
            connection.commit();
        }

        @Override public synchronized void close() throws SQLException {
            Phase prior = phase;
            if (prior == Phase.CLOSED) return;
            phase = Phase.CLOSED;
            try (connection) {
                if (prior != Phase.COMMIT_SENT) connection.rollback();
            }
        }
    }
}
