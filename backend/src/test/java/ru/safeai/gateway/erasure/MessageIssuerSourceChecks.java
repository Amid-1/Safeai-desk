package ru.safeai.gateway.erasure;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.UUID;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/** Test harness only. All six principals are scoped to one disposable issuer cluster. */
final class MessageIssuerSourceChecks implements AutoCloseable {
    private static final String IMAGE = "pgvector/pgvector:0.8.7-pg16-trixie@sha256:"
            + "9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a";
    private static final String DB = "safeai_message_permit_lab";
    private static final String FINISH = "SELECT message_permit_lab.finish_start(?,?,?,?)";
    private static final String CONFIRM = "SELECT message_permit_lab.confirm_outcome(?,?,?,?)";
    private final PostgreSQLContainer container;
    private final DataSource fixtureObserver;
    private final DataSource publisher;
    private final Accounts accounts;

    static MessageIssuerSourceChecks start() throws Exception {
        var pg = new PostgreSQLContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DB).withUsername("message_issuer_root").withPassword(UUID.randomUUID().toString())
                .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on");
        try {
            pg.start();
            return new MessageIssuerSourceChecks(
                    new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()),pg);
        } catch (Exception | Error failure) {
            pg.close();
            throw failure;
        }
    }

    private MessageIssuerSourceChecks(DriverManagerDataSource root, PostgreSQLContainer pg) throws Exception {
        container = pg;
        fixtureObserver = root;
        var ddl = Files.readString(Path.of(
                "../attestation-service/sql/message-permit-lab/0001__isolated_message_journal.sql"));
        try (var c = root.getConnection(); var s = c.createStatement()) {
            if (!DB.equals(c.getCatalog())) throw new SQLException("Unexpected issuer fixture target");
            c.setAutoCommit(false);
            s.execute(ddl);
            String url = root.getUrl();
            if (url == null || url.isBlank()) throw new SQLException("Missing issuer fixture URL");
            publisher = login(c, url, "safeai_message_source_publisher");
            accounts = new Accounts(
                    login(c, url, "safeai_message_source_reader"),
                    login(c, url, "safeai_message_reserver"),
                    login(c, url, "safeai_message_outcome_writer"),
                    login(c, url, "safeai_message_outcome_verifier"),
                    login(c, url, "safeai_message_journal_reader"));
            c.commit();
        }
        // The negative-outcome writer must never be able to attest VERIFIED.
        try {
            query(accounts().writer(), false,FINISH,UUID.randomUUID(),"00".repeat(32),"VERIFIED","11".repeat(32));
            throw new AssertionError("Unexpected writer authority");
        } catch (SQLException failure) {
            if (!"42501".equals(failure.getSQLState())) throw failure;
        }
    }

    private static DataSource login(Connection root, String url, String role) throws SQLException {
        String password = UUID.randomUUID().toString();
        try (var s = root.createStatement()) {
            s.execute("ALTER ROLE " + role + " LOGIN PASSWORD '" + password + "'");
        } catch (SQLException failure) {
            throw new SQLException("Issuer fixture login provisioning failed",failure.getSQLState());
        }
        return new DriverManagerDataSource(url,role,password);
    }

    // Read-only measurement by the disposable test orchestrator. Never a worker credential.
    String measure() throws SQLException {
        try (var c = fixtureObserver.getConnection()) {
            c.setNetworkTimeout(Runnable::run,5000);
            c.setReadOnly(true);
            c.setAutoCommit(false);
            try (var s = c.prepareStatement("""
                    SELECT encode(sha256(convert_to(jsonb_build_array('MESSAGE_ISSUER_LAB_V1',
                        (SELECT jsonb_agg(x ORDER BY operation_id) FROM message_permit_lab.sources x),
                        (SELECT jsonb_agg(x ORDER BY operation_id) FROM message_permit_lab.revocations x),
                        (SELECT jsonb_agg(x ORDER BY permit_id) FROM message_permit_lab.starts x),
                        (SELECT jsonb_agg(x ORDER BY ref) FROM message_permit_lab.used_refs x),
                        (SELECT jsonb_agg(x ORDER BY permit_id) FROM message_permit_lab.outcomes x))::text,'UTF8')),'hex')
                    """)) {
                s.setQueryTimeout(4);
                try (var rows = s.executeQuery()) {
                    require(rows.next());
                    String result = rows.getString(1);
                    require(result != null && !rows.next());
                    return result;
                }
            } finally { c.rollback(); }
        }
    }

    record Accounts(DataSource source, DataSource reserver, DataSource writer, DataSource verifier,
                    DataSource journal) { }

    Accounts accounts() {
        return accounts;
    }

    void publish(Envelope e, String sourceHash) throws SQLException {
        require(query(publisher,false,"SELECT message_permit_lab.publish_source(?,?,?,?)",
                e.binding().operationId(),e.permitId(),sourceHash,e.expiresAt().atOffset(ZoneOffset.UTC))
                && published(e,sourceHash));
    }

    private boolean published(Envelope e, String sourceHash) throws SQLException {
        return published(accounts().source(), e, sourceHash);
    }

    private static boolean published(DataSource source, Envelope e, String sourceHash) throws SQLException {
        return query(source, true,"SELECT message_permit_lab.check_source(?,?,?,?)",
                e.binding().operationId(),e.permitId(),sourceHash,e.expiresAt().atOffset(ZoneOffset.UTC));
    }

    void reserve(Envelope e, List<Proof> evidence, PermitPlan plan, String sourceHash, String frameHash)
            throws SQLException {
        var nonces = new EnumMap<Purpose,UUID>(Purpose.class);
        for (Proof proof : List.copyOf(evidence)) {
            require(proof.purpose() != Purpose.PERMIT && nonces.put(proof.purpose(),proof.nonce()) == null);
        }
        require(nonces.size() == 3);
        UUID[] refs = {e.permitId(), e.binding().operationId(), e.binding().requestId(), plan.nonce(),
                nonces.get(Purpose.IDENTITY), nonces.get(Purpose.MANIFEST), nonces.get(Purpose.INDEPENDENT_DECISION)};
        require(published(e,sourceHash)
                && query(accounts().reserver(), false,"SELECT message_permit_lab.reserve_start(?,?,?)",refs,frameHash,sourceHash)
                && query(accounts().journal(), true,"SELECT message_permit_lab.confirm_start(?,?,?)",refs,frameHash,sourceHash));
    }

    void finish(Envelope e, String frameHash, String commitment) throws SQLException {
        require(query(accounts().verifier(), false,FINISH,e.permitId(),frameHash,"VERIFIED",commitment)
                && query(accounts().journal(), true,CONFIRM,e.permitId(),frameHash,"VERIFIED",commitment));
    }

    boolean current(Envelope e, String sourceHash, String frameHash, String commitment) {
        return current(accounts().source(), accounts().journal(), e, sourceHash, frameHash, commitment);
    }

    static boolean current(DataSource source, DataSource journal, Envelope e, String sourceHash,
                           String frameHash, String commitment) {
        try {
            return published(source, e, sourceHash)
                    && query(journal, true, CONFIRM, e.permitId(), frameHash, "VERIFIED", commitment);
        } catch (SQLException failure) {
            return false;
        }
    }

    void revoke(Envelope e) throws SQLException {
        require(query(publisher,false,"SELECT message_permit_lab.revoke_source(?)",e.binding().operationId()));
    }

    private static void require(boolean valid) throws SQLException {
        if (!valid) throw new SQLException("Issuer evidence not confirmed");
    }

    /** Writes autocommit. Each confirmation uses a new read-only transaction and a separate reader. */
    private static boolean query(DataSource actor, boolean readOnly, String sql, Object... args) throws SQLException {
        try (var c = actor.getConnection()) {
            require(c.getAutoCommit() && !c.isReadOnly() && DB.equals(c.getCatalog())
                    && c.getTransactionIsolation() == Connection.TRANSACTION_READ_COMMITTED);
            c.setNetworkTimeout(Runnable::run,5000);
            if (readOnly) {
                c.setReadOnly(true);
                c.setAutoCommit(false);
            }
            boolean accepted;
            try (var s = c.prepareStatement(sql)) {
                s.setQueryTimeout(4);
                for (int i = 0; i < args.length; i++) {
                    if (args[i] instanceof UUID[] refs) s.setArray(i+1,c.createArrayOf("uuid",refs));
                    else s.setObject(i+1,args[i]);
                }
                try (var rows = s.executeQuery()) {
                    require(rows.next());
                    accepted = rows.getBoolean(1);
                    require(!rows.wasNull() && !rows.next());
                }
            }
            if (readOnly) c.commit();
            return accepted;
        }
    }

    @Override public void close() {
        container.close();
    }
}
