package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Binding;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageIdentityAuthority.*;
import static ru.safeai.gateway.erasure.MessageIdentityChecks.*;

/** Actual Attestation V1 and V2. Simulated external IdP, verifier and signing key. */
@Tag("integration")
class MessageIdentitySourceIT {
    private static final String IMAGE = "pgvector/pgvector:0.8.7-pg16-trixie@sha256:"
            + "9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a";
    private static final String READER = "safeai_message_mfa_reader_lab";

    static Service start() throws Exception {
        var pg = new PostgreSQLContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("safeai_attestation_lab").withUsername("message_identity_root")
                .withPassword(UUID.randomUUID().toString())
                .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on");
        try {
            pg.start();
            return new Service(new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()), pg);
        } catch (Exception | Error failure) {
            pg.close();
            throw failure;
        }
    }

    static final class Service implements AutoCloseable {
        private final PostgreSQLContainer container;
        private final DriverManagerDataSource root;
        private final DataSource reader;
        private final DataSource proposer;
        private final DataSource approver;
        private final DataSource stepUp;

        private Service(DriverManagerDataSource root, PostgreSQLContainer container) throws Exception {
            this.root = root;
            this.container = container;
            Path service = Path.of("../attestation-service");
            Path migrations = service.resolve("src/main/resources/db/migration");
            script(root, Files.readString(service.resolve("sql/bootstrap/bootstrap-roles.sql")));
            script(root, "CREATE ROLE safeai_message_mfa_reader_lab NOLOGIN NOINHERIT;"
                    + "GRANT CONNECT ON DATABASE safeai_attestation_lab TO safeai_message_mfa_reader_lab;");
            var migrator = login(root, "safeai_attestation_migrator");
            script(migrator, Files.readString(migrations.resolve("V1__identity_binding.sql")));
            script(migrator, Files.readString(migrations.resolve("V2__step_up.sql")));
            script(migrator, Files.readString(Path.of("src/test/resources/erasure-pending/message-identity-source.sql")));
            reader = login(root, READER);
            proposer = login(root, "safeai_idbind_proposer");
            approver = login(root, "safeai_idbind_approver");
            stepUp = login(root, "safeai_stepup_lab");
        }

        Receipt prepare(Binding b, UUID permit) throws Exception {
            String digest = context(b, permit);
            for (int n : new int[]{13,16}) {
                query(proposer, "SELECT identity_binding.propose(?,?,?,?,?,?)", Long.class,
                        id(n), ISSUER, id(n-1), b.tenantId(), n == 13 ? b.ownerId() : b.approverId(), UUID.randomUUID());
                query(approver, "SELECT identity_binding.approve(?,?)", Long.class, id(n), UUID.randomUUID());
            }
            Event first = event(stepUp, b.operationId(), digest, true);
            Event second = event(stepUp, b.operationId(), digest, false);
            String consume = "SELECT consumed_at FROM step_up_lab.consume_pair(?,?,?,?)";
            Instant issued = query(stepUp, consume, OffsetDateTime.class, b.operationId(), digest,
                    first.event(), second.event()).toInstant();
            return new Receipt(digest,b.tenantId(),b.ownerId(),b.approverId(),ISSUER,2,first,second,issued);
        }

        MessageIdentityAuthority current(Binding b, Receipt receipt, Instant issued, Instant expires) throws Exception {
            return current(b, receipt, issued, expires, Clock.systemUTC());
        }

        MessageIdentityAuthority current(Binding b, Receipt receipt, Instant issued, Instant expires,
                                         Clock clock) throws Exception {
            var proof = sign(b, receipt, issued, expires);
            return new MessageIdentityAuthority(proof, proof::policy, reader, clock);
        }

        void revokeOwner() throws SQLException {
            query(proposer, "SELECT identity_binding.revoke(?,?)", Long.class, id(13), UUID.randomUUID());
        }

        @Override public void close() {
            container.close();
        }
    }

    @Test
    void committedMfaPairRejectsReplayAclDriftAndRevocation() throws Exception {
        try (var service = start()) {
            exercise(service);
        }
    }

    private static void exercise(Service service) throws Exception {
        var b = binding();
        UUID permit = id(20);
        var receipt = service.prepare(b,permit);
        Instant issued = receipt.consumedAt();
        Instant expires = issued.plusSeconds(14);
        var verifier = service.current(b,receipt,issued,expires);
        String consume = "SELECT consumed_at FROM step_up_lab.consume_pair(?,?,?,?)";
        assertTrue(verifier.current(b,permit,issued,expires,Instant.now()));
        assertEquals("42501", assertThrows(SQLException.class,
                () -> query(service.reader, "SELECT count(*) FROM step_up_lab.events", Long.class)).getSQLState());
        assertEquals("23505", assertThrows(SQLException.class, () -> query(service.stepUp, consume, OffsetDateTime.class,
                b.operationId(),receipt.context(),receipt.first().event(),receipt.second().event())).getSQLState());
        script(service.root,"GRANT SELECT ON step_up_lab.events TO safeai_message_mfa_reader_lab");
        assertFalse(verifier.current(b,permit,issued,expires,Instant.now()));
        script(service.root,"REVOKE SELECT ON step_up_lab.events FROM safeai_message_mfa_reader_lab");
        assertTrue(verifier.current(b,permit,issued,expires,Instant.now()));
        service.revokeOwner();
        assertFalse(verifier.current(b,permit,issued,expires,Instant.now()));
    }

    private static Event event(DataSource source, UUID operation, String context, boolean owner) throws SQLException {
        int n = owner ? 11 : 14;
        String nonce = owner ? A : C;
        String token = owner ? B : D;
        OffsetDateTime auth = query(source, "SELECT step_up_lab.start_challenge(?,?,?,?,?,?,?,?)",
                OffsetDateTime.class,id(n),operation,context,id(13),id(16),owner ? "OWNER" : "APPROVER",
                nonce,2L).truncatedTo(ChronoUnit.SECONDS);
        query(source,"SELECT step_up_lab.record_event(?,?,?,?,?)::text",String.class,id(n),id(n+1),nonce,token,auth);
        return new Event(id(n),id(n+1),id(n+2),nonce,token,auth.toInstant());
    }

    private static DataSource login(DriverManagerDataSource root, String role) throws SQLException {
        String url = Objects.requireNonNull(root.getUrl(), "Missing identity lab JDBC URL");
        String password = UUID.randomUUID().toString();
        script(root, "ALTER ROLE " + role + " LOGIN PASSWORD '" + password + "'");
        return new DriverManagerDataSource(url, role, password);
    }

    private static void script(DataSource source, String script) throws SQLException {
        try (var c = source.getConnection(); var s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute(script);
            c.commit();
        }
    }
    private static <T> T query(DataSource source, String sql, Class<T> type, Object... args) throws SQLException {
        try (var c = source.getConnection(); var s = c.prepareStatement(sql)) {
            for (int i=0; i<args.length; i++) s.setObject(i+1,args[i]);
            try (var r = s.executeQuery()) {
                assertTrue(r.next());
                T result = r.getObject(1,type);
                assertFalse(r.next());
                return result;
            }
        }
    }
}
