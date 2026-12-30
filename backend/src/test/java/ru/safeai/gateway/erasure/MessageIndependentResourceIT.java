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

/** Actual PostgreSQL 16, V1-V116, committed live fixture rows; never a production DB. */
@Tag("integration")
class MessageIndependentResourceIT {
    private static final String IMAGE = "pgvector/pgvector:0.8.7-pg16-trixie@sha256:"
            + "9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a";
    private static final String DB = "safeai_message_source_disposable";
    private static final String ROLE = "safeai_message_resource_reader_lab";
    private static final String FUNCTION = "public.observe_message_resource_lab(uuid,uuid,uuid,text)";

    @Test
    void independentMessageSourceRejectsScopeDriftAclAndCommittedHolds() throws Exception {
        try (var pg = new PostgreSQLContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DB).withUsername("message_source_root").withPassword(UUID.randomUUID().toString())) {
            pg.start();
            PostgresTestMigrationBootstrap.prepare(pg);
            var ds = PostgresTestMigrationBootstrap.migrationDataSource(pg);
            var cfg = Flyway.configure().dataSource(ds)
                    .locations(PostgresTestMigrationBootstrap.productionLocation()).defaultSchema("public")
                    .cleanDisabled(true).baselineOnMigrate(false).validateOnMigrate(true);
            cfg.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
            var flyway = cfg.load();
            assertEquals(116, flyway.migrate().migrationsExecuted);
            flyway.validate();
            PostgresTestMigrationBootstrap.verifyMigratedSchema(new JdbcTemplate(ds), false);
            var rootSource = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
            String password = UUID.randomUUID().toString();
            UUID tenant = UUID.randomUUID(), owner = UUID.randomUUID(), chat = UUID.randomUUID();
            UUID message = UUID.randomUUID(), neighbor = UUID.randomUUID(), reply = UUID.randomUUID();
            try (var root = rootSource.getConnection(); var migrator = ds.getConnection()) {
                execute(root, "CREATE ROLE " + ROLE + " LOGIN PASSWORD '" + password
                        + "' NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
                execute(root, "GRANT CONNECT ON DATABASE " + DB + " TO " + ROLE);
                execute(root, "GRANT USAGE ON SCHEMA public TO " + ROLE);
                // Install the lab-only function and its grants atomically, after real migrations.
                migrator.setAutoCommit(false);
                try (var input = getClass().getResourceAsStream("/erasure-pending/message-resource-source.sql")) {
                    assertNotNull(input);
                    execute(migrator, new String(input.readAllBytes(), StandardCharsets.UTF_8));
                    migrator.commit();
                } finally {
                    migrator.rollback();
                    migrator.setAutoCommit(true);
                }
                seed(migrator, tenant, owner, chat, message, neighbor);
                var readerSource = new DriverManagerDataSource(pg.getJdbcUrl(), ROLE, password);
                var reader = new MessageExecutionResourceReader(readerSource, Clock.systemUTC());
                var selector = new Selector(tenant,chat,message,MESSAGE_CONTENT);
                var initial = reader.observe(selector).orElseThrow().resource();
                assertEquals(owner, initial.owner());
                assertEquals(selector, initial.selector());
                assertFalse(initial.dependencies().requiresDependencyReview());
                assertEquals(initial, reader.observe(selector).orElseThrow().resource());
                assertEquals(0, initial.versions().chat());
                for (var foreign : new Selector[]{
                        new Selector(UUID.randomUUID(),chat,message,MESSAGE_CONTENT),
                        new Selector(tenant,UUID.randomUUID(),message,MESSAGE_CONTENT),
                        new Selector(tenant,chat,UUID.randomUUID(),MESSAGE_CONTENT),
                        new Selector(tenant,chat,message,AI_RESPONSE_CONTENT)}) {
                    assertTrue(reader.observe(foreign).isEmpty());
                }
                assertNotEquals(initial.privateDigest(),reader.observe(new Selector(tenant,chat,neighbor,MESSAGE_CONTENT))
                        .orElseThrow().resource().privateDigest());
                // Source contains exact parent chat and target, not a full-chat manifest.
                addReply(migrator, tenant, chat, message, reply);
                var withReply = reader.observe(selector).orElseThrow().resource();
                assertEquals(1, withReply.dependencies().replies());
                assertNotEquals(initial.privateDigest(), withReply.privateDigest());
                var answer = reader.observe(new Selector(tenant,chat,reply,AI_RESPONSE_CONTENT)).orElseThrow().resource();
                assertEquals(message, answer.dependencies().replyTo());
                assertTrue(answer.dependencies().providerReference());
                assertTrue(answer.dependencies().requiresDependencyReview());
                assertNotEquals(withReply.privateDigest(), answer.privateDigest());
                assertTrue(reader.observe(new Selector(tenant,chat,reply,MESSAGE_CONTENT)).isEmpty());

                // No raw metadata or content rights, cross-role execution, writes or writable session.
                String call = "SELECT * FROM public.observe_message_resource_lab(" + lit(tenant) + ","
                        + lit(chat) + "," + lit(message) + ",'MESSAGE_CONTENT')";
                try (var source = readerSource.getConnection()) {
                    denied(source,"SELECT content FROM public.chat_messages");
                    denied(source,"UPDATE public.chat_messages SET content='invalid'");
                    denied(source,"SELECT * FROM public.erasure_execution_epochs_v106");
                    denied(source,call);
                    source.setReadOnly(true);
                    source.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                    source.setAutoCommit(false);
                    denied(source,call);
                    source.rollback();
                }
                assertTrue(flag(root,"SELECT NOT has_function_privilege('safeai_app','" + FUNCTION + "','EXECUTE')"));
                assertTrue(flag(root,"SELECT NOT has_function_privilege('safeai_erasure_authority_source','"
                        + FUNCTION + "','EXECUTE')"));
                execute(migrator,"GRANT SELECT(content) ON public.chat_messages TO " + ROLE);
                try {
                    assertTrue(reader.observe(selector).isEmpty(),"Column ACL drift must block the source");
                } finally {
                    execute(migrator,"REVOKE SELECT(content) ON public.chat_messages FROM " + ROLE);
                }
                assertEquals(withReply,reader.observe(selector).orElseThrow().resource());

                // Policy change not visible until commit; rollback must preserve exact observation.
                migrator.setAutoCommit(false);
                try {
                    execute(migrator,"UPDATE public.platform_erasure_policy_v102 SET chat_allowed=false,version=version+1 WHERE singleton");
                    assertEquals(withReply,reader.observe(selector).orElseThrow().resource());
                    migrator.rollback();
                    assertEquals(withReply,reader.observe(selector).orElseThrow().resource());
                    execute(migrator,"UPDATE public.platform_erasure_policy_v102 SET chat_allowed=false,version=version+1 WHERE singleton");
                    migrator.commit();
                } finally {
                    migrator.rollback();
                    migrator.setAutoCommit(true);
                }
                assertTrue(reader.observe(selector).isEmpty());
                execute(migrator,"UPDATE public.platform_erasure_policy_v102 SET chat_allowed=true,version=version+1 WHERE singleton");
                var newPolicy = reader.observe(selector).orElseThrow().resource();
                assertTrue(newPolicy.versions().policy()>withReply.versions().policy());
                assertNotEquals(withReply.privateDigest(),newPolicy.privateDigest());
                // Actual token version/authority epoch, not caller assertions.
                execute(migrator,"UPDATE public.users SET token_version=token_version+1 WHERE id=" + lit(owner));
                var newOwner = reader.observe(selector).orElseThrow().resource();
                assertEquals(newPolicy.versions().ownerToken()+1,newOwner.versions().ownerToken());
                assertTrue(newOwner.versions().authorityEpoch()>newPolicy.versions().authorityEpoch());
                assertNotEquals(newPolicy.privateDigest(),newOwner.privateDigest());
                // A real committed hold blocks both prompt and answer, not just the requested row.
                String hold = "INSERT INTO public.chat_retention_holds_v86(id,chat_id,organization_id,reason_code) VALUES("
                        + lit(UUID.randomUUID()) + "," + lit(chat) + "," + lit(tenant) + ",'LEGAL_REQUEST')";
                migrator.setAutoCommit(false);
                try {
                    execute(migrator,hold);
                    assertEquals(newOwner,reader.observe(selector).orElseThrow().resource());
                    migrator.rollback();
                    assertEquals(newOwner,reader.observe(selector).orElseThrow().resource());
                    execute(migrator,hold);
                    migrator.commit();
                } finally {
                    migrator.rollback();
                    migrator.setAutoCommit(true);
                }
                assertTrue(reader.observe(selector).isEmpty());
                assertTrue(reader.observe(new Selector(tenant,chat,reply,AI_RESPONSE_CONTENT)).isEmpty());
                assertTrue(flag(migrator,"SELECT count(*)=3 AND bool_and(content<>'[СОДЕРЖИМОЕ УДАЛЕНО]')"
                        + " FROM public.chat_messages WHERE session_id=" + lit(chat)));
                assertTrue(flag(migrator,"SELECT NOT EXISTS(SELECT FROM public.message_admission_r3b)"
                        + " AND NOT EXISTS(SELECT FROM public.message_journal_r3b)"));
                assertTrue(flag(migrator,"SELECT to_regprocedure('public.apply_message_r3b(uuid)') IS NULL"));
            }
        }
        System.out.println("MESSAGE RESOURCE JDBC LIVE PASS: actual V114; tenant and scope; dependency drift; committed policy and hold; ACL; no PERMIT");
    }

    private static void seed(Connection c,UUID tenant,UUID user,UUID chat,UUID first,UUID neighbor) throws SQLException {
        c.setAutoCommit(false);
        try {
            execute(c,"INSERT INTO public.organizations(id,name,enabled,created_at,updated_at) VALUES("
                    + lit(tenant) + ",'Message source fixture',true,transaction_timestamp(),transaction_timestamp())");
            execute(c,"INSERT INTO public.users(id,organization_id,email,password_hash,enabled,created_at,updated_at) VALUES("
                    + lit(user) + "," + lit(tenant) + ",'" + user
                    + "@example.test','encoded-password',true,transaction_timestamp(),transaction_timestamp())");
            execute(c,"INSERT INTO public.user_roles(user_id,role_id) SELECT " + lit(user)
                    + ",id FROM public.roles WHERE name='ADMIN'");
            execute(c,"INSERT INTO public.chat_sessions(id,organization_id,user_id,title,title_source,created_at,updated_at,version) VALUES("
                    + lit(chat) + "," + lit(tenant) + "," + lit(user)
                    + ",'Message fixture','USER',transaction_timestamp(),transaction_timestamp(),0)");
            for (UUID id : new UUID[]{first,neighbor}) {
                execute(c,"INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,client_request_id,"
                        + "created_at,status,usage_status,pricing_status) VALUES(" + lit(id) + "," + lit(chat) + "," + lit(tenant)
                        + ",'USER','fixture text',gen_random_uuid(),transaction_timestamp(),'COMPLETED','NOT_APPLICABLE','NOT_APPLICABLE')");
            }
            c.commit();
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
    }

    private static void addReply(Connection c,UUID tenant,UUID chat,UUID question,UUID answer) throws SQLException {
        execute(c,"""
            INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,reply_to_message_id,
              requested_model,model,provider_message_id,provider_request_id,ai_response_status,finish_reason,
              input_tokens,output_tokens,usage_status,cost_usd,pricing_status,currency,pricing_version,
              pricing_calculated_at,created_at,status)
            VALUES (%s,%s,%s,'ASSISTANT','fixture reply',%s,'mock-safeai','mock-safeai','mock-message','mock-request',
              'COMPLETED','completed',10,20,'AVAILABLE',0,'FREE','USD','mock-2026-01',now(),now(),'COMPLETED')
            """.formatted(lit(answer),lit(chat),lit(tenant),lit(question)));
    }

    private static String lit(UUID id) { return "'" + id + "'::uuid"; }
    private static void execute(Connection c,String sql) throws SQLException {
        try(var s=c.createStatement()) { s.setQueryTimeout(30); s.execute(sql); }
    }
    private static boolean flag(Connection c,String sql) throws SQLException {
        try(var s=c.createStatement();var r=s.executeQuery(sql)) {
            assertTrue(r.next()); boolean result=r.getBoolean(1); assertFalse(r.wasNull()); return result;
        }
    }
    private static void denied(Connection c,String sql) {
        assertEquals("42501",assertThrows(SQLException.class,()->execute(c,sql)).getSQLState());
    }
}
