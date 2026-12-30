// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/knowledge/service/KnowledgeV115IT.java
package ru.safeai.gateway.knowledge.service;

import org.flywaydb.core.Flyway;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ru.safeai.gateway.testsupport.PostgresTestMigrationBootstrap;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("integration")
class KnowledgeV115IT {
    @Test
    void upgradeAndValidate() throws Exception {
        try (var db = new PostgreSQLContainer("pgvector/pgvector:pg16")) {
            db.start();
            PostgresTestMigrationBootstrap.prepare(db);
            exercise(new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(),
                    db.getPassword())), PostgresTestMigrationBootstrap.migrationDataSource(db));
        }
    }

    static void exercise(JdbcTemplate root, DriverManagerDataSource migrator) throws Exception {
        String prod = PostgresTestMigrationBootstrap.productionLocation();
        var config = Flyway.configure().dataSource(migrator).locations(prod).defaultSchema("public")
                .cleanDisabled(true).validateOnMigrate(true);
        config.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
        var original = config.target("114").load();
        original.migrate();
        assertEquals("114", original.info().current().getVersion().getVersion());
        assertEquals(575987256, root.queryForObject(
                "SELECT checksum FROM public.flyway_schema_history WHERE version='114'", Integer.class));
        // Recreate the pre-upgrade state of an existing V114 installation in this disposable DB.
        root.execute("DROP SCHEMA knowledge_guard RESTRICT");
        root.execute("DROP ROLE safeai_knowledge_verifier");
        var preparation = Files.readString(Path.of("../infra/postgres/prepare-knowledge-v115.sql"));
        root.execute(preparation);
        root.execute(preparation);
        assertEquals(Boolean.FALSE, root.queryForObject("""
                SELECT rolcanlogin OR rolinherit OR rolsuper OR rolbypassrls OR rolcreaterole
                       OR rolcreatedb OR rolreplication
                  FROM pg_roles WHERE rolname='safeai_knowledge_verifier'
                """, Boolean.class));
        var candidate = config.target("115").load();
        assertEquals(1, candidate.migrate().migrationsExecuted);
        candidate.validate();
        assertEquals("115", candidate.info().current().getVersion().getVersion());
        assertEquals(0, candidate.migrate().migrationsExecuted);
        var journal = config.target("116").load();
        assertEquals(1, journal.migrate().migrationsExecuted);
        journal.validate();
        assertEquals(0, journal.migrate().migrationsExecuted);
        assertEquals(Boolean.TRUE, root.queryForObject("""
                SELECT NOT has_table_privilege('safeai_app','knowledge_guard.signing_attempt','SELECT')
                  AND NOT has_table_privilege('safeai_knowledge_verifier','knowledge_guard.signing_result','INSERT')
                  AND NOT has_function_privilege('safeai_knowledge_erasure_worker',
                      'knowledge_guard.record_v116(uuid,uuid,uuid,bigint,bigint,text,bytea,bytea)','EXECUTE')
                  AND has_function_privilege('safeai_knowledge_verifier',
                      'knowledge_guard.record_v116(uuid,uuid,uuid,bigint,bigint,text,bytea,bytea)','EXECUTE')
                """, Boolean.class));
        assertEquals(Boolean.TRUE, root.queryForObject("""
                SELECT NOT has_schema_privilege('safeai_app','knowledge_guard','USAGE')
                   AND NOT has_function_privilege('safeai_knowledge_erasure_worker',
                       'knowledge_guard.register(uuid,uuid,uuid,bigint,bigint,text,bytea)','EXECUTE')
                   AND NOT has_table_privilege('safeai_knowledge_verifier','knowledge_guard.permit','INSERT')
                   AND NOT has_table_privilege('safeai_knowledge_erasure_worker','knowledge_guard.permit','SELECT')
                   AND NOT has_function_privilege('safeai_knowledge_verifier',
                       'knowledge_guard.finish(uuid,uuid)','EXECUTE')
                   AND has_function_privilege('safeai_knowledge_erasure_worker',
                       'knowledge_guard.reserve(uuid,uuid,boolean)','EXECUTE')
                """, Boolean.class));
        var executor = config.target("117").load();
        assertEquals(1, executor.migrate().migrationsExecuted);
        executor.validate();
        assertEquals(0, executor.migrate().migrationsExecuted);
        assertEquals(Boolean.TRUE, root.queryForObject("""
                SELECT NOT EXISTS (SELECT FROM knowledge_guard.mode_v117)
                   AND NOT has_function_privilege('safeai_app','knowledge_guard.reserve_v117(uuid,uuid,boolean)','EXECUTE')
                   AND NOT has_function_privilege('safeai_knowledge_verifier','knowledge_guard.finish_v117(uuid,uuid)','EXECUTE')
                   AND has_function_privilege('safeai_knowledge_erasure_worker','knowledge_guard.reserve_v117(uuid,uuid,boolean)','EXECUTE')
                   AND NOT has_table_privilege('safeai_knowledge_erasure_worker','knowledge_guard.execution_v117','INSERT')
                """, Boolean.class));
    }
}
