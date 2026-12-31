// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/AccountPreparationV118IT.java
package ru.safeai.gateway.erasure;

import org.flywaydb.core.Flyway;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ru.safeai.gateway.testsupport.PostgresTestMigrationBootstrap;

import java.sql.SQLException;
import java.io.DataOutputStream;
import java.nio.file.*;
import java.util.*;
import java.security.*;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
class AccountPreparationV118IT {
    // Проверяем штатную V118 при закрытом доступе.
    @Test
    void upgradeAndKeepApplicationOut() throws Exception {
        try (var db = new PostgreSQLContainer("pgvector/pgvector:pg16")) {
            db.withDatabaseName("safeai_r6_disposable");
            db.start();
            PostgresTestMigrationBootstrap.prepare(db);
            var ds = PostgresTestMigrationBootstrap.migrationDataSource(db);
            var config = Flyway.configure().dataSource(ds).defaultSchema("public")
                    .locations(PostgresTestMigrationBootstrap.productionLocation())
                    .cleanDisabled(true).validateOnMigrate(true);
            config.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
            var original = config.target("117").load();
            original.migrate();
            original.validate();
            var candidate = config.target("118").load();
            var root = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(),db.getUsername(),db.getPassword()));
            String defaults = "ALTER DEFAULT PRIVILEGES FOR ROLE safeai_migrator IN SCHEMA account_guard ";
            root.execute(defaults+"GRANT SELECT ON TABLES TO safeai_app");
            var failure = assertThrows(org.flywaydb.core.api.FlywayException.class,candidate::migrate);
            assertTrue(failure.getMessage().contains("R6 unexpected default grants"),failure::getMessage);
            assertEquals(Boolean.TRUE,root.queryForObject("""
                    SELECT NOT EXISTS(SELECT FROM pg_class WHERE relnamespace='account_guard'::regnamespace)
                       AND NOT EXISTS(SELECT FROM pg_proc WHERE pronamespace='account_guard'::regnamespace)
                       AND NOT EXISTS(SELECT FROM pg_type WHERE typnamespace='account_guard'::regnamespace)
                       AND NOT EXISTS(SELECT FROM public.flyway_schema_history WHERE version='118')
                    """,Boolean.class));
            root.execute(defaults+"REVOKE SELECT ON TABLES FROM safeai_app");
            assertEquals(1, candidate.migrate().migrationsExecuted);
            candidate.validate();
            assertEquals(0, candidate.migrate().migrationsExecuted);
            try (var connection = ds.getConnection(); var stmt = connection.createStatement()) {
                try (var rows = stmt.executeQuery("""
                        SELECT NOT has_schema_privilege('safeai_app','account_guard','USAGE')
                          AND NOT has_function_privilege('safeai_app','account_guard.prepare_access(uuid)','EXECUTE')
                          AND NOT has_function_privilege('safeai_account_verifier','account_guard.prepare_access(uuid)','EXECUTE')
                          AND has_function_privilege('safeai_account_worker','account_guard.prepare_access(uuid)','EXECUTE')
                          AND NOT has_table_privilege('safeai_account_worker','account_guard.plan','UPDATE')
                          AND NOT EXISTS (SELECT FROM account_guard.identity_map)
                          AND NOT EXISTS (SELECT FROM account_guard.receipt)
                        """)) {
                    assertTrue(rows.next() && rows.getBoolean(1));
                }
                var denied = assertThrows(SQLException.class, () -> stmt.execute("""
                        SELECT account_guard.snapshot(gen_random_uuid(),gen_random_uuid(),
                            gen_random_uuid(),gen_random_uuid(),gen_random_uuid())
                        """));
                assertTrue(denied.getMessage().contains("R6_CONTEXT"), denied::getMessage);
            }
            var integration = config.target("119").load();
            // Ошибка в конце установки обязана откатить переименование seal и все DDL.
            String flowDefaults = "ALTER DEFAULT PRIVILEGES FOR ROLE safeai_migrator IN SCHEMA account_flow ";
            root.execute(flowDefaults+"GRANT EXECUTE ON FUNCTIONS TO safeai_app");
            var rejected = assertThrows(org.flywaydb.core.api.FlywayException.class,integration::migrate);
            assertTrue(rejected.getMessage().contains("R66 grants"),rejected::getMessage);
            assertEquals(Boolean.TRUE,root.queryForObject("""
                    SELECT account_guard.catalog_ok()
                      AND to_regclass('account_guard.seal_v118') IS NULL
                      AND NOT EXISTS(SELECT FROM pg_proc WHERE pronamespace='account_flow'::regnamespace)
                      AND NOT EXISTS(SELECT FROM public.flyway_schema_history WHERE version='119')
                    """,Boolean.class));
            root.execute(flowDefaults+"REVOKE EXECUTE ON FUNCTIONS FROM safeai_app");
            assertEquals(1,integration.migrate().migrationsExecuted);
            integration.validate();
            assertEquals(0,integration.migrate().migrationsExecuted);
            assertEquals(Boolean.TRUE,root.queryForObject("""
                    SELECT account_guard.catalog_ok() AND NOT account_guard.active()
                      AND NOT has_schema_privilege('safeai_app','account_flow','USAGE')
                      AND NOT has_function_privilege('safeai_account_api','account_guard.propose(uuid,uuid,uuid,uuid,uuid)','EXECUTE')
                      AND NOT has_function_privilege('safeai_account_api','account_flow.evidence(uuid)','EXECUTE')
                      AND NOT has_function_privilege('safeai_account_dispatch','account_guard.ack_logout(uuid,uuid)','EXECUTE')
                      AND NOT has_function_privilege('safeai_account_worker','account_flow.confirm_logout(uuid,uuid,text)','EXECUTE')
                      AND has_function_privilege('safeai_account_dispatch','account_flow.confirm_logout(uuid,uuid,text)','EXECUTE')
                      AND has_function_privilege('safeai_account_api','account_flow.open_plan(uuid,uuid,uuid,uuid)','EXECUTE')
                    """,Boolean.class));
            root.execute(Files.readString(Path.of("../infra/account/lifecycle.sql")));
            var plan = Objects.requireNonNull(root.queryForObject("""
                    SELECT account_flow.open_plan(a.id,a.organization_id,a.resource_id,s.actor)
                    FROM erasure_requests_v103 a JOIN erasure_reviews_v105 b ON b.request_id=a.id
                    JOIN account_guard.identity_map s ON s.tenant=a.organization_id
                      AND s.actor NOT IN (a.resource_id,b.updated_by_user_id)
                    """,UUID.class), "V118 returned no plan");
            assertEquals(plan,root.queryForObject("""
                    SELECT account_flow.open_plan(request_id,tenant,subject,successor) FROM account_guard.plan
                    """,UUID.class));
            assertEquals(Boolean.TRUE,root.queryForObject("""
                    SELECT account_flow.details(id,tenant,reviewer)->>'canApprove'='true'
                    AND account_flow.details(id,tenant,subject)->>'canApprove'='false'
                    AND account_flow.details(id,gen_random_uuid(),reviewer) IS NULL
                    FROM account_guard.plan
                    """,Boolean.class));
            var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var pin = Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
            record Actor(UUID tenant, UUID id, String body) {}
            var actors = root.query("""
                    SELECT p.tenant,x.actor,h.body FROM account_guard.plan p
                    CROSS JOIN LATERAL (VALUES(p.reviewer),(p.successor)) x(actor)
                    CROSS JOIN LATERAL account_guard.challenge(p.id,p.tenant,x.actor) h
                    """, (rs, row) -> new Actor(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3)));
            assertEquals(2, actors.size());
            for (var actor : actors) {
                String jti = UUID.randomUUID().toString();
                var signer = Signature.getInstance("Ed25519");
                signer.initSign(keys.getPrivate());
                signer.update((actor.body()+"|"+jti).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                root.queryForObject("SELECT account_guard.accept(?,?,?,?,?,?)",Object.class,plan,actor.tenant(),
                        actor.id(),actor.body(),jti,signer.sign());
            }
            crash(db,plan,pin,"before",70);
            assertEquals(0,root.queryForObject("SELECT count(*) FROM account_guard.receipt",Integer.class));
            crash(db,plan,pin,"after",71);
            assertEquals(Boolean.TRUE,root.queryForObject("""
                    SELECT count(*)=1 FROM account_guard.receipt r JOIN account_guard.plan p ON p.id=r.plan_id
                    JOIN account_guard.logout_job j ON j.plan_id=p.id
                    JOIN users u ON u.id=p.subject JOIN users s ON s.id=p.successor
                    WHERE p.id=? AND NOT u.enabled AND s.enabled AND u.token_version=2
                      AND r.tokens_revoked=1 AND r.owners_transferred=1
                      AND EXISTS(SELECT FROM knowledge_base_memberships WHERE user_id=s.id AND access_level='OWNER')
                      AND NOT EXISTS(SELECT FROM refresh_tokens WHERE user_id=u.id AND revoked_at IS NULL)
                    """,Boolean.class,plan));
            assertEquals(0,root.queryForObject("SELECT count(*) FROM account_guard.proofs(?)",Integer.class,plan));
            assertEquals(1,root.queryForObject("SELECT count(*) FROM account_guard.claim_logout()",Integer.class));
            record Dispatch(UUID lease,String binding) {}
            var job = Objects.requireNonNull(root.queryForObject("""
                    SELECT j.lease,e.binding FROM account_guard.logout_job j
                    CROSS JOIN LATERAL account_flow.dispatch_binding(j.plan_id,j.lease) e WHERE j.plan_id=?
                    """,(rs,i)->new Dispatch(rs.getObject(1,UUID.class),rs.getString(2)),plan));
            String confirm = "SELECT account_flow.confirm_logout(?,?,?)";
            for (var invalid : List.of(new Dispatch(UUID.randomUUID(),job.binding()),
                    new Dispatch(job.lease(),"0".repeat(64)))) {
                var fenced = assertThrows(org.springframework.dao.DataAccessException.class, () ->
                        root.queryForObject(confirm,Object.class,plan,invalid.lease(),invalid.binding()));
                assertTrue(Objects.toString(fenced.getMostSpecificCause().getMessage(),"").contains("R6_FENCED"));
            }
            assertEquals(0,root.queryForObject("SELECT count(*) FROM account_guard.logout_ack",Integer.class));
            root.queryForObject(confirm,Object.class,plan,job.lease(),job.binding());
            assertThrows(org.springframework.dao.DataAccessException.class, () ->
                    root.queryForObject(confirm,Object.class,plan,job.lease(),job.binding()));
            assertEquals(1,root.queryForObject("SELECT count(*) FROM account_guard.logout_ack",Integer.class));
        }
    }

    private static void crash(PostgreSQLContainer db, UUID plan, String pin, String phase, int code) throws Exception {
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
                AccountCrashProcess.class.getName(),plan.toString(),pin,phase).inheritIO()
                .redirectInput(ProcessBuilder.Redirect.PIPE).start();
        try {
            try (var stream = new DataOutputStream(child.getOutputStream())) {
                stream.writeUTF(db.getJdbcUrl());
                stream.writeUTF(db.getUsername());
                stream.writeUTF(db.getPassword());
            }
            assertTrue(child.waitFor(40,TimeUnit.SECONDS));
            assertEquals(code,child.exitValue());
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
