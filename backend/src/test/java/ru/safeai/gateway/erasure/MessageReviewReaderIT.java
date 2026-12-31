package ru.safeai.gateway.erasure;

import org.flywaydb.core.Flyway;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import ru.safeai.gateway.testsupport.PostgresTestMigrationBootstrap;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Scope.*;
import static ru.safeai.gateway.erasure.MessageExecutionResourceReader.Selector;

/** Actual PostgreSQL 16, V1-V119, committed live fixture rows; never a production DB. */
@Tag("integration")
class MessageReviewReaderIT {
    private static final String IMAGE = "pgvector/pgvector:0.8.7-pg16-trixie@sha256:"
            + "9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a";
    private static final String DB = "safeai_message_source_disposable";

    @Test
    void messageReviewRequiresCurrentAuthorityAndNoLegalHold() throws Exception {
        scenario(null);
    }

    @Test
    void workerCombinesIndependentMessageObservations() throws Exception {
        scenario(MessageWorkerJdbcChecks::run);
    }

    @FunctionalInterface
    interface Trial {
        void run(PostgreSQLContainer pg, Connection root, Connection migrator, MessageReviewReader reader,
                 MessageExecutionResourceReader resources, MessageReviewReader.Observation decision,
                 MessageExecutionResourceReader.Resource resource) throws Exception;
    }

    record Readers(DriverManagerDataSource reviews, DriverManagerDataSource resources) { }

    static void scenario(Trial worker) throws Exception {
        scenario(worker, ignored -> { });
    }

    static void scenario(Trial worker, java.util.function.Consumer<Readers> capture) throws Exception {
        try (var pg = new PostgreSQLContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DB).withUsername("message_source_root").withPassword(UUID.randomUUID().toString())
                .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on")) {
            pg.start();
            PostgresTestMigrationBootstrap.prepare(pg);
            var ds = PostgresTestMigrationBootstrap.migrationDataSource(pg);
            var cfg = Flyway.configure().dataSource(ds)
                    .locations(PostgresTestMigrationBootstrap.productionLocation()).defaultSchema("public")
                    .cleanDisabled(true).baselineOnMigrate(false).validateOnMigrate(true);
            cfg.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
            var flyway = cfg.load();
            assertEquals(119, flyway.migrate().migrationsExecuted);
            flyway.validate();
            PostgresTestMigrationBootstrap.verifyMigratedSchema(new JdbcTemplate(ds), false);
            var rootSource = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
            try (var root = rootSource.getConnection(); var migrator = ds.getConnection()) {
                var resourceSource = login(pg, root, "safeai_message_resource_reader_lab");
                var readerSource = login(pg, root, "safeai_message_review_reader_lab");
                migrator.setAutoCommit(false);
                try {
                    for (String file : new String[]{"message-resource-source.sql", "message-review-source.sql"}) {
                        try (var input = MessageReviewReaderIT.class.getResourceAsStream("/erasure-pending/" + file)) {
                            assertNotNull(input);
                            execute(migrator, new String(input.readAllBytes(), StandardCharsets.UTF_8));
                        }
                    }
                    migrator.commit();
                } finally {
                    migrator.rollback();
                    migrator.setAutoCommit(true);
                }
                UUID tenant = UUID.randomUUID(), owner = UUID.randomUUID(), chat = UUID.randomUUID();
                UUID message = UUID.randomUUID(), reviewer = UUID.randomUUID(), approver = UUID.randomUUID();
                UUID op = UUID.randomUUID();
                // Deferred role-presence checks require each user and role to commit together.
                migrator.setAutoCommit(false);
                try {
                    fixture(migrator, tenant, owner, chat, message, reviewer, approver);
                    migrator.commit();
                } finally {
                    migrator.rollback();
                    migrator.setAutoCommit(true);
                }
                capture.accept(new Readers(readerSource, resourceSource));
                var reader = new MessageReviewReader(readerSource, Clock.systemUTC());
                var resourceReader = new MessageExecutionResourceReader(resourceSource, Clock.systemUTC());
                var selector = new Selector(tenant, chat, message, MESSAGE_CONTENT);
                var resource = resourceReader.observe(selector).orElseThrow().resource();
                assertTrue(reader.observe(op).isEmpty());
                seedReview(migrator, op, resource, reviewer, approver);
                assertTrue(reader.observe(op).isEmpty(), "Review alone must not qualify");
                approve(migrator, op, approver);
                var initial = reader.observe(op).orElseThrow();
                assertTrue(initial.matches(resource, Clock.systemUTC().instant()));
                assertEquals(op, initial.binding().operationId());
                assertEquals(reviewer, initial.binding().reviewerId());
                assertEquals(approver, initial.binding().approverId());
                if (worker != null) {
                    worker.run(pg, root, migrator, reader, resourceReader, initial, resource);
                    return;
                }
                assertTrue(reader.observe(UUID.randomUUID()).isEmpty());
                try (var c = readerSource.getConnection()) {
                    denied(c, "SELECT * FROM public.message_review_cases_lab");
                    denied(c, "SELECT * FROM public.message_review_grants_lab");
                    denied(c, "SELECT * FROM public.message_review_decisions_lab");
                    denied(c, "SELECT * FROM public.message_review_revocations_lab");
                    denied(c, "SELECT * FROM public.observe_message_review_lab(gen_random_uuid())");
                }
                assertEquals("23514", assertThrows(SQLException.class, () -> execute(migrator,
                        "UPDATE public.message_review_decisions_lab SET accepted=false WHERE operation_id=?", op))
                        .getSQLState());
                assertEquals("23505", assertThrows(SQLException.class, () -> approve(migrator, op, approver))
                        .getSQLState());
                execute(migrator,"GRANT SELECT(actor_id) ON public.message_review_decisions_lab TO safeai_message_review_reader_lab");
                assertTrue(reader.observe(op).isEmpty());
                execute(migrator,"REVOKE SELECT(actor_id) ON public.message_review_decisions_lab FROM safeai_message_review_reader_lab");
                assertTrue(reader.observe(op).isPresent());
                UUID revoked = UUID.randomUUID();
                seedReview(migrator, revoked, resource, reviewer, approver);
                approve(migrator, revoked, approver);
                assertTrue(reader.observe(revoked).isPresent());
                execute(migrator,"INSERT INTO public.message_review_revocations_lab(operation_id) VALUES (?)", revoked);
                assertTrue(reader.observe(revoked).isEmpty());
                assertTrue(reader.observe(op).isPresent());
                UUID rejected = UUID.randomUUID();
                seedReview(migrator, rejected, resource, reviewer, approver);
                execute(migrator,"INSERT INTO public.message_review_decisions_lab(operation_id,purpose,actor_id,proof_id,accepted)"
                        + " VALUES(?,'APPROVAL',?,gen_random_uuid(),false)", rejected, approver);
                assertTrue(reader.observe(rejected).isEmpty());
                UUID wrongActor = UUID.randomUUID();
                seedReview(migrator, wrongActor, resource, reviewer, approver);
                approve(migrator, wrongActor, owner);
                assertTrue(reader.observe(wrongActor).isEmpty());
                String authority = "UPDATE public.erasure_review_authorities_v105 SET enabled=?"
                        + " WHERE organization_id=? AND user_id=? AND authority='REVIEW'";
                execute(migrator, authority, false, tenant, reviewer);
                assertTrue(reader.observe(op).isEmpty());
                execute(migrator, authority, true, tenant, reviewer);
                assertTrue(reader.observe(op).isEmpty(), "Regrant must not revive the stale decision");
                UUID fresh = UUID.randomUUID();
                var current = resourceReader.observe(selector).orElseThrow().resource();
                assertTrue(current.versions().authorityEpoch()>resource.versions().authorityEpoch());
                seedReview(migrator, fresh, current, reviewer, approver);
                approve(migrator, fresh, approver);
                assertTrue(reader.observe(fresh).isPresent());
                String hold = "INSERT INTO public.chat_retention_holds_v86(id,chat_id,organization_id,reason_code)"
                        + " VALUES(gen_random_uuid(),?,?,'LEGAL_REQUEST')";
                migrator.setAutoCommit(false);
                try {
                    execute(migrator, hold, chat, tenant);
                    assertTrue(reader.observe(fresh).isPresent());
                    migrator.rollback();
                    assertTrue(reader.observe(fresh).isPresent());
                    execute(migrator, hold, chat, tenant);
                    migrator.commit();
                } finally {
                    migrator.rollback();
                    migrator.setAutoCommit(true);
                }
                assertTrue(reader.observe(fresh).isEmpty());
                assertTrue(resourceReader.observe(selector).isEmpty());
            }
        }
    }

    static DriverManagerDataSource login(PostgreSQLContainer pg, Connection root, String role)
            throws SQLException {
        UUID password = UUID.randomUUID();
        execute(root, "CREATE ROLE " + role + " LOGIN PASSWORD '" + password
                + "' NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
        execute(root, "GRANT CONNECT ON DATABASE " + DB + " TO " + role);
        execute(root, "GRANT USAGE ON SCHEMA public TO " + role);
        return new DriverManagerDataSource(pg.getJdbcUrl(), role, password.toString());
    }

    private static void fixture(Connection c, UUID tenant, UUID owner, UUID chat, UUID message,
                                UUID reviewer, UUID approver) throws SQLException {
        execute(c, "INSERT INTO public.organizations(id,name,enabled,created_at,updated_at)"
                + " VALUES(?,'Message decision fixture',true,now(),now())", tenant);
        for (UUID actor : new UUID[]{owner, reviewer, approver}) {
            execute(c,"INSERT INTO public.users(id,organization_id,email,password_hash,enabled,token_version,created_at,updated_at)"
                    + " VALUES(?,?,?,'encoded-password',true,1,now(),now())", actor,tenant,actor+"@example.test");
            execute(c,"INSERT INTO public.user_roles(user_id,role_id) SELECT ?,id FROM public.roles WHERE name='ADMIN'", actor);
        }
        execute(c,"INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled)"
                + " VALUES(?,?,'REVIEW',true)", tenant, reviewer);
        execute(c,"INSERT INTO public.chat_sessions(id,organization_id,user_id,title,title_source,created_at,updated_at,version)"
                + " VALUES(?,?,?,'Message fixture','USER',now(),now(),0)",chat,tenant,owner);
        execute(c,"INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,client_request_id,"
                + "created_at,status,usage_status,pricing_status) VALUES(?,?,?,'USER','fixture text',gen_random_uuid(),"
                + "now(),'COMPLETED','NOT_APPLICABLE','NOT_APPLICABLE')",message,chat,tenant);
    }

    private static void seedReview(Connection c, UUID operation, MessageExecutionResourceReader.Resource resource,
                                   UUID reviewer, UUID approver) throws SQLException {
        var key = resource.selector();
        var v = resource.versions();
        execute(c, """
                INSERT INTO public.message_review_cases_lab(operation_id,deployment_id,request_id,case_id,permit_id,
                    tenant_id,owner_id,chat_id,message_id,scope,reviewer_id,approver_id,case_version,chat_version,
                    review_version,owner_token_version,reviewer_token_version,approver_token_version,auth_version,
                    policy_version,authority_epoch,holds_epoch,role_catalog_epoch,
                    intake_digest,manifest_digest,evidence_digest,resource_digest)
                VALUES (?,gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),
                    ?,?,?,?,?,?,?,1,?,1,?,1,1,?,?,?,?,?,repeat('1',64),?,repeat('2',64),?)
                """,operation,key.tenant(),resource.owner(),key.chat(),key.message(),key.scope().name(),reviewer,
                approver,v.chat(),v.ownerToken(),v.auth(),v.policy(),v.authorityEpoch(),v.holdsEpoch(),
                v.roleCatalogEpoch(),MessageExecutionWorker.manifest(resource),resource.privateDigest());
        execute(c,"INSERT INTO public.message_review_grants_lab(operation_id,grant_id,approver_id,operator_id,expires_at)"
                + " VALUES(?,gen_random_uuid(),?,gen_random_uuid(),clock_timestamp()+interval '4 minutes')",
                operation,approver);
        execute(c,"INSERT INTO public.message_review_decisions_lab(operation_id,purpose,actor_id,proof_id,accepted)"
                + " VALUES(?,'REVIEW',?,gen_random_uuid(),true)",operation,reviewer);
    }

    private static void approve(Connection c, UUID operation, UUID approver) throws SQLException {
        execute(c,"INSERT INTO public.message_review_decisions_lab(operation_id,purpose,actor_id,proof_id,accepted)"
                + " VALUES(?,'APPROVAL',?,gen_random_uuid(),true)",operation,approver);
    }

    private static void execute(Connection c, String sql, Object... args) throws SQLException {
        // The script contains PostgreSQL operators and PL/pgSQL bodies. Parse only parameterized DML as JDBC.
        if (args.length == 0) {
            try (var stmt = c.createStatement()) {
                stmt.setQueryTimeout(30);
                stmt.execute(sql);
            }
            return;
        }
        try (var stmt = c.prepareStatement(sql)) {
            stmt.setQueryTimeout(10);
            for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
            stmt.execute();
        }
    }

    private static void denied(Connection c, String sql) {
        assertEquals("42501", assertThrows(SQLException.class, () -> execute(c, sql)).getSQLState());
    }
}
