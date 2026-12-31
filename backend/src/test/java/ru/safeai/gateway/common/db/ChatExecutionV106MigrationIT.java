// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/common/db/ChatExecutionV106MigrationIT.java
package ru.safeai.gateway.common.db;

import org.flywaydb.core.Flyway;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import ru.safeai.gateway.common.platform.PlatformProperties;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.erasure.ChatExecutionAssessment;
import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionInventoryReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier;
import ru.safeai.gateway.erasure.ErasureCaseAuthority;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Enumeration;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real PostgreSQL 16 + actual production migration/ACL entry point; disposable databases only.
 */
@Tag("integration")
class ChatExecutionV106MigrationIT {
    private static final String PASSWORD = "v106-test-only-password";
    private static final String DB = "safeai_v106_disposable";
    private static final String MIGRATOR = "safeai_migrator";
    private static final String APP = "safeai_app";
    private static final String WORKER = "safeai_chat_erasure_worker";
    private static final String KNOWLEDGE_WORKER = "safeai_knowledge_erasure_worker";
    private static final String OPERATOR_A = "v106_operator_a";
    private static final String OPERATOR_B = "v106_operator_b";
    private static final String PROOF_KEY = "11".repeat(32);
    private static final UUID ORG = UUID.fromString("71000000-0000-0000-0000-000000000001");
    private static final UUID OWNER = UUID.fromString("71000000-0000-0000-0000-000000000002");
    private static final UUID LEGAL_A = UUID.fromString("71000000-0000-0000-0000-000000000003");
    private static final UUID LEGAL_B = UUID.fromString("71000000-0000-0000-0000-000000000004");
    private static final UUID CHAT = UUID.fromString("71000000-0000-0000-0000-000000000005");
    private static final UUID MESSAGE = UUID.fromString("71000000-0000-0000-0000-000000000006");
    private static final UUID REQUEST = UUID.fromString("71000000-0000-0000-0000-000000000007");
    private static final UUID PREVIEW = UUID.fromString("71000000-0000-0000-0000-000000000008");
    private static final UUID HOLD = UUID.fromString("71000000-0000-0000-0000-000000000009");
    private static final UUID REVIEW_HOLD = UUID.fromString("71000000-0000-0000-0000-000000000010");

    @Test
    void cleanInstallRunsActualMigrationMainAndEnforcesV106AndV107Guards() throws Exception {
        exercise(0);
    }

    @Test
    void upgradeFromV105PreservesChatAndRequestEvidenceAndEnforcesAllGuards() throws Exception {
        exercise(105);
    }

    @Test
    void upgradeFromV106PreservesExistingEpochsAndInstallsV107() throws Exception {
        exercise(106);
    }

    @Test
    void upgradeSealedV106RetainsRevokedCandidateAndAllReservedIdentifiers() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrateToHistoricalVersion(url, "106");
            UUID permit = UUID.randomUUID(), nonce = UUID.randomUUID();
            try (var c = connect(url, MIGRATOR)) {
                seed(c);
                execute(c, "UPDATE public.chat_execution_cutover_v106 SET mode='SEALED'");
                execute(c, record(permit, nonce, 0));
                execute(c, "UPDATE public.erasure_execution_permits_v106 SET state='REVOKED' WHERE permit_id=" + lit(permit));
            }
            migrate(url);
            try (var c = connect(url, MIGRATOR)) {
                assertEquals(119L, number(c, "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL AND success"));
                assertEquals("SEALED", text(c, "SELECT mode FROM public.chat_execution_cutover_v106"));
                assertEquals("REVOKED", text(c, "SELECT state FROM public.erasure_execution_permits_v106 WHERE permit_id=" + lit(permit)));
                assertEquals(8L, number(c, "SELECT count(*) FROM public.erasure_execution_identifiers_v106 WHERE permit_id=" + lit(permit)));
                denied(c, "23505", record(UUID.randomUUID(), nonce, 0));
                assertEquals(0L, number(c, "SELECT count(*) FROM public.erasure_gate_audit_v107"));
                assertEquals("V106 test content", text(c, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
            }
        }
    }

    @Test
    void v105HoldBlocksRealV86WorkerAndResumeButAllowsTwoPersonCancellation() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrate(url);
            try (var c = connect(url, MIGRATOR); var app = connect(url, APP); var worker = connect(url, WORKER);
                 var opA = connect(url, OPERATOR_A); var opB = connect(url, OPERATOR_B)) {
                seed(c);
                execute(c, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES (1,decode('" + PROOF_KEY + "','hex'))");
                execute(c, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES(" + lit(ORG) + "," + lit(LEGAL_A) + ",'LEGAL',true)");
                app.setAutoCommit(false);
                try {
                    execute(app, legacyIntent());
                    execute(app, "UPDATE public.chat_sessions SET erasure_state='ERASING',version=version+1 WHERE id=" + lit(CHAT));
                    app.commit();
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                }
                UUID op = UUID.fromString(text(c, "SELECT id::text FROM public.chat_erasure_operations_v86 WHERE chat_id=" + lit(CHAT)));
                UUID token = UUID.randomUUID();
                execute(worker, "UPDATE public.chat_erasure_operations_v86 SET lease_token=" + lit(token) + ",lease_until=clock_timestamp()+interval '2 minutes',attempts=attempts+1 WHERE id=" + lit(op));
                app.setAutoCommit(false);
                try {
                    actorProof(app, LEGAL_A, "HOLD_APPLIED", 1, "v107-apply-hold");
                    execute(app, "INSERT INTO public.erasure_review_holds_v105(id,request_id,organization_id,reason_code,applied_by_user_id,apply_key) VALUES(" + lit(REVIEW_HOLD) + "," + lit(REQUEST) + "," + lit(ORG) + ",'LEGAL_REQUEST'," + lit(LEGAL_A) + ",'v107-apply-hold')");
                    app.commit();
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                }
                execute(worker, "SELECT set_config('safeai.chat.erasure_operation','" + op + "',false),set_config('safeai.chat.erasure_token','" + token + "',false)");
                assertTrue(flag(worker, "SELECT public.chat_erasure_authorized_v86(" + lit(CHAT) + ")"), "Positive control: genuine live V86 lease");
                SQLException failure = expectSqlFailure(worker, "UPDATE public.chat_messages SET content='[СОДЕРЖИМОЕ УДАЛЕНО]' WHERE id=" + lit(MESSAGE));
                assertEquals("23514", failure.getSQLState());
                assertTrue(failure.getMessage().contains("V107_COMBINED_LEGAL_HOLD"), failure.getMessage());
                assertEquals("V106 test content", text(c, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
                execute(worker, "UPDATE public.chat_erasure_operations_v86 SET state='NEEDS_REVIEW',last_error_code='SQLSTATE_23514',lease_token=NULL,lease_until=NULL WHERE id=" + lit(op));
                for (var operator : List.of(opA, opB))
                    execute(operator, "SELECT public.chat_operator_approve_v86('RESUME'," + lit(op) + ",'V107-RESUME-TEST')");
                denied(opA, "23514", "SELECT public.chat_operator_resolve_erasure_v86(" + lit(op) + ",'RESUME','V107-RESUME-TEST')");
                assertEquals("NEEDS_REVIEW", text(c, "SELECT state FROM public.chat_erasure_operations_v86 WHERE id=" + lit(op)));
                for (var operator : List.of(opA, opB))
                    execute(operator, "SELECT public.chat_operator_approve_v86('CANCEL'," + lit(op) + ",'V107-CANCEL-TEST')");
                execute(opA, "SELECT public.chat_operator_resolve_erasure_v86(" + lit(op) + ",'CANCEL','V107-CANCEL-TEST')");
                assertEquals("CANCELLED", text(c, "SELECT state FROM public.chat_erasure_operations_v86 WHERE id=" + lit(op)));
                assertEquals("AVAILABLE", text(c, "SELECT erasure_state FROM public.chat_sessions WHERE id=" + lit(CHAT)));
                assertEquals("V106 test content", text(c, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
                assertEquals(1L, number(c, "SELECT count(*) FROM public.erasure_review_holds_v105 WHERE id=" + lit(REVIEW_HOLD) + " AND released_at IS NULL"));
            }
        }
    }

    @Test
    void upgradeFromV107RevokesHistoricalInvokerGrantsWithoutChangingEvidence() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrateToHistoricalVersion(url, "107");
            long authority;
            long holds;
            String catalogue;
            UUID permit = UUID.randomUUID(), nonce = UUID.randomUUID();
            try (var owner = connect(url, MIGRATOR); var app = connect(url, APP)) {
                seed(owner);
                authority = epoch(owner, "authority_epoch");
                holds = epoch(owner, "all_holds_epoch");
                assertEquals(438264452L, number(owner, "SELECT checksum FROM public.flyway_schema_history WHERE version='107' AND success"));
                catalogue = text(owner, "SELECT encode(sha256(convert_to(string_agg(object_kind||':'||object_name||':'||digest,'|' ORDER BY object_kind,object_name),'UTF8')),'hex') FROM public.erasure_gate_catalog_v107");
                // Real historical V107: preserve a committed cutover event and a recorded candidate.
                execute(owner, "UPDATE public.chat_execution_cutover_v106 SET mode='SEALED'");
                execute(owner, record(permit, nonce, 0));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_gate_audit_v107 WHERE event_type='CUTOVER_SEALED'"));
                assertEquals(8L, number(owner, "SELECT count(*) FROM public.erasure_execution_identifiers_v106 WHERE permit_id=" + lit(permit)));
                // Reproduce the historical generic invoker EXECUTE grants that
                // could be present after the V107 runtime ACL bootstrap.
                execute(owner, """
                    GRANT EXECUTE ON FUNCTION public.guard_erasure_review_v105(), public.guard_erasure_hold_v105()
                    TO safeai_app, safeai_chat_erasure_worker, safeai_knowledge_erasure_worker
                    """);
                assertTrue(flag(app, "SELECT has_function_privilege(current_user,'public.guard_erasure_hold_v105()','EXECUTE')"));
                assertEquals(107L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL AND success"));
            }
            migrate(url);
            try (var owner = connect(url, MIGRATOR); var app = connect(url, APP);
                 var worker = connect(url, WORKER); var knowledge = connect(url, KNOWLEDGE_WORKER);
                 var opA = connect(url, OPERATOR_A); var opB = connect(url, OPERATOR_B)) {
                verifyV108Private(owner, app, worker, knowledge, opA, opB);
                assertEquals(119L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL AND success"));
                assertEquals(authority, epoch(owner, "authority_epoch"));
                assertEquals(holds, epoch(owner, "all_holds_epoch"));
                assertEquals(438264452L, number(owner, "SELECT checksum FROM public.flyway_schema_history WHERE version='107' AND success"));
                assertEquals(catalogue, text(owner, "SELECT encode(sha256(convert_to(string_agg(object_kind||':'||object_name||':'||digest,'|' ORDER BY object_kind,object_name),'UTF8')),'hex') FROM public.erasure_gate_catalog_v107"));
                assertEquals("SEALED", text(owner, "SELECT mode FROM public.chat_execution_cutover_v106"));
                assertEquals("RECORDED_ONLY", text(owner, "SELECT state FROM public.erasure_execution_permits_v106 WHERE permit_id=" + lit(permit)));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_gate_audit_v107"));
                execute(owner, "UPDATE public.erasure_execution_permits_v106 SET state='REVOKED' WHERE permit_id=" + lit(permit));
                assertEquals("REVOKED", text(owner, "SELECT state FROM public.erasure_execution_permits_v106 WHERE permit_id=" + lit(permit)));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_gate_audit_v107 WHERE event_type='CANDIDATE_REVOKED' AND subject_id=" + lit(permit)));
                assertEquals(2L, number(owner, "SELECT count(*) FROM public.erasure_gate_audit_v107"));
                assertEquals(8L, number(owner, "SELECT count(*) FROM public.erasure_execution_identifiers_v106 WHERE permit_id=" + lit(permit)));
                denied(owner, "23505", record(UUID.randomUUID(), nonce, 0));
                assertEquals("PENDING", text(owner, "SELECT review_state FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_review_events_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals("V106 test content", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
            }
            migrate(url);
        }
    }

    @Test
    void privateV105GuardsPreserveIndependentAuthorityAndProofAfterV108() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrate(url);
            try (var owner = connect(url, MIGRATOR); var app = connect(url, APP);
                 var worker = connect(url, WORKER); var knowledge = connect(url, KNOWLEDGE_WORKER);
                 var opA = connect(url, OPERATOR_A); var opB = connect(url, OPERATOR_B)) {
                seed(owner);
                verifyV108Private(owner, app, worker, knowledge, opA, opB);
                execute(owner, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES (1,decode('" + PROOF_KEY + "','hex'))");
                assertEquals(0L, number(owner, "SELECT review_version FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
                // Even a valid HMAC cannot substitute for an independent REVIEW grant.
                rejectReviewDecision(app, LEGAL_A, true, "23503");
                for (UUID actor : List.of(OWNER, LEGAL_A)) {
                    execute(owner, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES(" + lit(ORG) + "," + lit(actor) + ",'REVIEW',true)");
                }
                rejectReviewDecision(app, OWNER, true, "23503");
                rejectReviewDecision(app, LEGAL_A, false, "42501");
                // A revocation that wins the authority row lock must invalidate the decision.
                try (var observer = connect(url, MIGRATOR); var pool = Executors.newSingleThreadExecutor()) {
                    long pid = number(app, "SELECT pg_backend_pid()");
                    owner.setAutoCommit(false);
                    try {
                        execute(owner, "UPDATE public.erasure_review_authorities_v105 SET enabled=false WHERE organization_id=" + lit(ORG) + " AND user_id=" + lit(LEGAL_A) + " AND authority='REVIEW'");
                        var attempt = pool.submit(() -> {
                            rejectReviewDecision(app, LEGAL_A, true, "23503");
                            return true;
                        });
                        awaitLock(observer, pid);
                        owner.commit();
                        assertTrue(attempt.get(10, TimeUnit.SECONDS));
                    } finally {
                        owner.rollback();
                        owner.setAutoCommit(true);
                        pool.shutdownNow();
                        assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
                    }
                }
                assertEquals("PENDING", text(owner, "SELECT review_state FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals(0L, number(owner, "SELECT review_version FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_review_events_v105 WHERE request_id=" + lit(REQUEST)));
                execute(owner, "UPDATE public.erasure_review_authorities_v105 SET enabled=true WHERE organization_id=" + lit(ORG) + " AND user_id=" + lit(LEGAL_A) + " AND authority='REVIEW'");
                app.setAutoCommit(false);
                try {
                    actorProof(app, LEGAL_A, "APPROVED_REVIEW_ONLY", 1, "v108-review-approval");
                    execute(app, reviewDecision(LEGAL_A));
                    app.commit();
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                }
                assertEquals("APPROVED_REVIEW_ONLY", text(owner, "SELECT review_state FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals(1L, number(owner, "SELECT review_version FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals(2L, number(owner, "SELECT count(*) FROM public.erasure_review_events_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.chat_erasure_operations_v86"));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.erasure_execution_permits_v106"));
                assertEquals("V106 test content", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
            }
            // Real migration main must keep the definer delta and ACL strict on reapplication.
            migrate(url);
        }
    }

    private static String reviewDecision(UUID actor) {
        return "UPDATE public.erasure_reviews_v105 SET review_state='APPROVED_REVIEW_ONLY',"
            + "review_version=review_version+1,updated_by_user_id=" + lit(actor)
            + ",last_event_code='APPROVED_REVIEW_ONLY',last_key='v108-review-approval',"
            + "reason_code='VERIFIED_OWNER_REQUEST',updated_at=transaction_timestamp()"
            + " WHERE request_id=" + lit(REQUEST) + " AND organization_id=" + lit(ORG);
    }

    /** Use the same signed action/key as the existing V108 approval fixture.
     * A wrong signed key must be rejected even in the disposable V111 database. */
    private static void approveV111Fixture(Connection app) throws Exception {
        assertFalse(app.getAutoCommit());
        var savepoint = app.setSavepoint();
        try {
            actorProof(app, LEGAL_A, "APPROVED_REVIEW_ONLY", 1, "v111-mismatched-proof");
            denied(app, "42501", reviewDecision(LEGAL_A));
        } finally {
            app.rollback(savepoint);
            app.releaseSavepoint(savepoint);
        }
        actorProof(app, LEGAL_A, "APPROVED_REVIEW_ONLY", 1, "v108-review-approval");
        execute(app, reviewDecision(LEGAL_A));
    }

    private static void rejectReviewDecision(Connection app, UUID actor, boolean validProof, String sqlState) throws Exception {
        app.setAutoCommit(false);
        try {
            if (validProof) {
                actorProof(app, actor, "APPROVED_REVIEW_ONLY", 1, "v108-review-approval");
            } else {
                execute(app, "SELECT set_config('safeai.erasure.review.actor_proof_v105','',true)");
            }
            denied(app, sqlState, reviewDecision(actor));
        } finally {
            app.rollback();
            app.setAutoCommit(true);
        }
    }

    private static void verifyV108Private(Connection owner, Connection app, Connection... otherRoles) throws SQLException {
        assertEquals(2L, number(owner, """
            SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname='public' AND p.proname IN ('guard_erasure_review_v105','guard_erasure_hold_v105')
                AND p.prosecdef AND p.proowner='safeai_migrator'::regrole
                AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
            """));
        assertTrue(flag(app, "SELECT has_table_privilege(current_user,'public.erasure_review_authorities_v105','SELECT')"));
        denied(app, "42501", "SELECT 1 FROM public.erasure_review_authorities_v105 FOR SHARE");
        denied(app, "42501", "UPDATE public.erasure_review_authorities_v105 SET enabled=true WHERE false");
        assertV108NoMutationOrGuardExecute(app);
        for (Connection role : otherRoles) assertV108NoMutationOrGuardExecute(role);
    }

    private static void assertV108NoMutationOrGuardExecute(Connection c) throws SQLException {
        assertFalse(flag(c, "SELECT has_table_privilege(current_user,'public.erasure_review_authorities_v105','INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')"));
        assertFalse(flag(c, "SELECT has_any_column_privilege(current_user,'public.erasure_review_authorities_v105','INSERT,UPDATE,REFERENCES')"));
        assertFalse(flag(c, "SELECT has_function_privilege(current_user,'public.guard_erasure_review_v105()','EXECUTE')"));
        assertFalse(flag(c, "SELECT has_function_privilege(current_user,'public.guard_erasure_hold_v105()','EXECUTE')"));
    for (String function : List.of("guard_erasure_request_fence_v108", "lock_erasure_hold_case_v108", "guard_erasure_review_reason_v108")) {
        assertFalse(flag(c, "SELECT has_function_privilege(current_user,'public." + function + "()','EXECUTE')"));
    }
    }

    @Test
    void nullDecisionReasonAndWithdrawalDuringHoldFailClosed() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrate(url);
            try (var owner = connect(url, MIGRATOR); var app = connect(url, APP);
                 var contender = connect(url, APP); var stale = connect(url, APP);
                 var pool = Executors.newSingleThreadExecutor()) {
                seed(owner);
                execute(owner, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES(1,decode('" + PROOF_KEY + "','hex'))");
                execute(owner, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES(" + lit(ORG) + "," + lit(LEGAL_A) + ",'REVIEW',true)");
                for (UUID legal : List.of(LEGAL_A, LEGAL_B)) {
                    execute(owner, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES(" + lit(ORG) + "," + lit(legal) + ",'LEGAL',true)");
                }
                for (String action : List.of("APPROVED_REVIEW_ONLY", "REJECTED", "NEEDS_INFORMATION")) {
                    app.setAutoCommit(false);
                    try {
                        String operationKey = UUID.randomUUID().toString();
                        actorProof(app, LEGAL_A, action, 1, operationKey);
                        SQLException failure;
                        try (var stmt = app.prepareStatement("""
                                UPDATE public.erasure_reviews_v105
                                   SET review_state=?, review_version=review_version+1, updated_by_user_id=?,
                                       last_event_code=?, last_key=?, reason_code=NULL, updated_at=transaction_timestamp()
                                 WHERE request_id=?
                                """)) {
                            stmt.setString(1, action);
                            stmt.setObject(2, LEGAL_A);
                            stmt.setString(3, action);
                            stmt.setString(4, operationKey);
                            stmt.setObject(5, REQUEST);
                            failure = assertThrows(SQLException.class, stmt::executeUpdate);
                        }
                        assertEquals("23514", failure.getSQLState(), failure.getMessage());
                        assertTrue(failure.getMessage().contains("V108_REVIEW_REASON_REQUIRED"), failure.getMessage());
                    } finally {
                        app.rollback();
                        app.setAutoCommit(true);
                    }
                }
                assertEquals(0L, number(owner, "SELECT review_version FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_review_events_v105 WHERE request_id=" + lit(REQUEST)));
                stale.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                stale.setAutoCommit(false);
                assertEquals(0L, number(stale, "SELECT count(*) FROM public.erasure_review_holds_v105 WHERE released_at IS NULL"));
                String withdraw = "UPDATE public.erasure_requests_v103 SET state='WITHDRAWN',version=version+1,withdraw_key='v108-withdraw-case',updated_at=transaction_timestamp() WHERE id=" + lit(REQUEST);
                app.setAutoCommit(false);
                try {
                    actorProof(app, LEGAL_A, "HOLD_APPLIED", 1, "v108-hold-withdraw");
                    execute(app, "INSERT INTO public.erasure_review_holds_v105(id,request_id,organization_id,reason_code,applied_by_user_id,apply_key) VALUES(" + lit(REVIEW_HOLD) + "," + lit(REQUEST) + "," + lit(ORG) + ",'LEGAL_REQUEST'," + lit(LEGAL_A) + ",'v108-hold-withdraw')");
                    long pid = number(contender, "SELECT pg_backend_pid()");
                    var future = pool.submit(() -> expectSqlFailure(contender, withdraw));
                    awaitLock(owner, pid);
                    app.commit();
                    var failure = future.get(10, TimeUnit.SECONDS);
                    assertEquals("23514", failure.getSQLState(), failure.getMessage());
                    assertTrue(failure.getMessage().contains("V108_ACTIVE_HOLD_BLOCKS_WITHDRAWAL"), failure.getMessage());
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
                }
                denied(stale, "40001", withdraw);
                stale.rollback();
                var failure = expectSqlFailure(app, withdraw);
                assertEquals("23514", failure.getSQLState(), failure.getMessage());
                assertTrue(failure.getMessage().contains("V108_ACTIVE_HOLD_BLOCKS_WITHDRAWAL"), failure.getMessage());
                assertEquals("SUBMITTED", text(owner, "SELECT state FROM public.erasure_requests_v103 WHERE id=" + lit(REQUEST)));
                assertEquals(1L, number(owner, "SELECT version FROM public.erasure_requests_v103 WHERE id=" + lit(REQUEST)));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_review_holds_v105 WHERE id=" + lit(REVIEW_HOLD) + " AND released_at IS NULL"));
                app.setAutoCommit(false);
                try {
                    actorProof(app, LEGAL_B, "HOLD_RELEASED", 2, "v108-release-withdraw");
                    execute(app, "UPDATE public.erasure_review_holds_v105 SET released_at=transaction_timestamp(),released_by_user_id=" + lit(LEGAL_B) + ",release_key='v108-release-withdraw' WHERE id=" + lit(REVIEW_HOLD));
                    app.commit();
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                }
                app.setAutoCommit(false);
                try {
                    execute(app, withdraw);
                    execute(app, "INSERT INTO public.erasure_request_events_v103(id,request_id,organization_id,actor_user_id,event_type,version) VALUES(gen_random_uuid()," + lit(REQUEST) + "," + lit(ORG) + "," + lit(OWNER) + ",'WITHDRAWN',2)");
                    app.commit();
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                }
                assertEquals("WITHDRAWN", text(owner, "SELECT review_state FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
                app.setAutoCommit(false);
                try {
                    actorProof(app, LEGAL_A, "HOLD_APPLIED", 4, "v108-postwithdraw-hold");
                    var deniedHold = expectSqlFailure(app, "INSERT INTO public.erasure_review_holds_v105(id,request_id,organization_id,reason_code,applied_by_user_id,apply_key) VALUES(gen_random_uuid()," + lit(REQUEST) + "," + lit(ORG) + ",'LEGAL_REQUEST'," + lit(LEGAL_A) + ",'v108-postwithdraw-hold')");
                    assertEquals("23514", deniedHold.getSQLState(), deniedHold.getMessage());
                    assertTrue(deniedHold.getMessage().contains("V108_HOLD_CASE_NOT_SUBMITTED"), deniedHold.getMessage());
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                }
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_review_holds_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals(4L, number(owner, "SELECT count(*) FROM public.erasure_review_events_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals("V106 test content", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.chat_erasure_operations_v86"));
            }
        }
    }

    @Test
    void expiredPreviewCannotBeUsedByLongLivedTransaction() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrate(url);
            try (var owner = connect(url, MIGRATOR); var app = connect(url, APP)) {
                seed(owner);
                for (boolean submit : List.of(false, true)) {
                    UUID preview = UUID.randomUUID(), request = UUID.randomUUID();
                    app.setAutoCommit(false);
                    try {
                        execute(app, "INSERT INTO public.erasure_previews_v103(id,organization_id,requester_user_id,resource_type,resource_id,operation,scope,resource_version,preview_digest,expires_at) SELECT " + lit(preview) + ",organization_id,user_id,'CHAT',id,'REDACT_CONTENT','FULL_CHAT_CONTENT',version,repeat('a',64),transaction_timestamp()+interval '3 seconds' FROM public.chat_sessions WHERE id=" + lit(CHAT));
                        String draft = "INSERT INTO public.erasure_requests_v103(id,organization_id,requested_by_user_id,resource_type,resource_id,operation,scope,reason_code,preview_id,preview_digest,expected_resource_version,idempotency_key,request_digest) SELECT " + lit(request) + ",organization_id,requester_user_id,resource_type,resource_id,operation,scope,'SELF_REQUEST',id,preview_digest,resource_version,'v108-expiry-" + request + "',repeat('b',64) FROM public.erasure_previews_v103 WHERE id=" + lit(preview);
                        if (submit) {
                            execute(app, draft);
                            execute(app, "INSERT INTO public.erasure_request_events_v103(id,request_id,organization_id,actor_user_id,event_type,version) VALUES(gen_random_uuid()," + lit(request) + "," + lit(ORG) + "," + lit(OWNER) + ",'DRAFT_CREATED',0)");
                        }
                        execute(app, "SELECT pg_sleep(3.1)");
                        assertTrue(flag(app, "SELECT expires_at > transaction_timestamp() AND expires_at <= clock_timestamp() FROM public.erasure_previews_v103 WHERE id=" + lit(preview)));
                        String sql = submit ? "UPDATE public.erasure_requests_v103 SET state='SUBMITTED',version=1,submitted_at=transaction_timestamp(),updated_at=transaction_timestamp(),submit_key='v108-expired-submit' WHERE id=" + lit(request) : draft;
                        var failure = expectSqlFailure(app, sql);
                        assertEquals("23514", failure.getSQLState(), failure.getMessage());
                        assertTrue(failure.getMessage().contains("V108_PREVIEW_NOT_LIVE"), failure.getMessage());
                    } finally {
                        app.rollback();
                        app.setAutoCommit(true);
                    }
                    assertEquals(0L, number(owner, "SELECT count(*) FROM public.erasure_requests_v103 WHERE id=" + lit(request)));
                    assertEquals(0L, number(owner, "SELECT count(*) FROM public.erasure_previews_v103 WHERE id=" + lit(preview)));
                }
            }
        }
    }

    private static void exercise(int upgradeFrom) throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            long initialAuthority = 0;
            long initialHolds = 0;
            if (upgradeFrom != 0) {
                migrateToHistoricalVersion(url, Integer.toString(upgradeFrom));
                try (var c = connect(url, MIGRATOR)) {
                    assertEquals(upgradeFrom, number(c, "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL AND success"));
                    seed(c);
                    if (upgradeFrom == 106) {
                        initialAuthority = epoch(c, "authority_epoch");
                        initialHolds = epoch(c, "all_holds_epoch");
                        assertTrue(initialAuthority > 0);
                    }
                    assertEquals("SUBMITTED", text(c, "SELECT state FROM public.erasure_requests_v103 WHERE id=" + lit(REQUEST)));
                }
            }
            if (upgradeFrom == 106) {
                try (var writer = connect(url, MIGRATOR)) {
                    writer.setAutoCommit(false);
                    try {
                        execute(writer, legacyIntent());
                        var failure = assertThrows(Exception.class, () -> migrate(url));
                        assertTrue(hasLockNotAvailableSqlState(failure), "V107 must refuse a live concurrent legacy writer: " + failure);
                    } finally {
                        writer.rollback();
                    }
                }
                try (var c = connect(url, MIGRATOR)) {
                    assertEquals(106L, number(c, "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL AND success"));
                }
            }
            migrate(url);
            // Reapplying the actual migration/ACL entry point must neither loosen
            // privileges nor reset the epoch/cutover singleton.
            migrate(url);
            try (var owner = connect(url, MIGRATOR); var app = connect(url, APP);
                 var worker = connect(url, WORKER); var knowledge = connect(url, KNOWLEDGE_WORKER);
                 var operatorA = connect(url, OPERATOR_A); var operatorB = connect(url, OPERATOR_B)) {
                assertEquals(119L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL AND success"));
                assertEquals("LEGACY_COMPATIBILITY", text(owner, "SELECT mode FROM public.chat_execution_cutover_v106"));
                assertEquals(initialAuthority, epoch(owner, "authority_epoch"));
                assertEquals(initialHolds, epoch(owner, "all_holds_epoch"));
                if (upgradeFrom == 0) seed(owner);
                assertEquals("SUBMITTED", text(owner, "SELECT state FROM public.erasure_requests_v103 WHERE id=" + lit(REQUEST)));
                assertEquals("PENDING", text(owner, "SELECT review_state FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
                assertEquals("V106 test content", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
                for (var c : List.of(app, worker, knowledge, operatorA, operatorB)) assertPrivate(c);
                assertEquals(APP, text(app, "SELECT session_user"));
                assertEquals(WORKER, text(worker, "SELECT session_user"));
                assertEquals(OPERATOR_A, text(operatorA, "SELECT session_user"));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.erasure_execution_permits_v106"));
                verifyV107Private(owner, app, worker, knowledge, operatorA, operatorB);
                verifyV108Private(owner, app, worker, knowledge, operatorA, operatorB);
                verifyScopedAuthorization(owner, app);
                verifyEpochs(url, owner, app, operatorA, operatorB);
                verifySealAndLedger(url, owner, app, worker);
                verifyExpiredWhileWaiting(url, owner, false);
                verifyExpiredWhileWaiting(url, owner, true);
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_gate_audit_v107 WHERE event_type='CUTOVER_SEALED'"));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.erasure_gate_audit_v107 WHERE event_type='CANDIDATE_REVOKED'"));
                denied(owner, "23514", "DELETE FROM public.erasure_gate_audit_v107");
                denied(owner, "23514", "TRUNCATE public.erasure_gate_catalog_v107");
                assertEquals("V106 test content", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.chat_erasure_operations_v86"));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.knowledge_document_deletions_v78"));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.knowledge_base_deletions_v82"));
                assertEquals("AVAILABLE", text(owner, "SELECT erasure_state FROM public.chat_sessions WHERE id=" + lit(CHAT)));
            }
            migrate(url);
            verifyCatalogDrift(url);
            try (var owner = connect(url, MIGRATOR)) {
                assertEquals("SEALED", text(owner, "SELECT mode FROM public.chat_execution_cutover_v106"));
                assertEquals(2L, number(owner, "SELECT count(*) FROM public.erasure_execution_permits_v106"));
                assertEquals(16L, number(owner, "SELECT count(*) FROM public.erasure_execution_identifiers_v106"));
            }
        }
    }

    @Test
    void upgradeV108ToLatestUsesIndependentGrantRegistryAndRealInventory() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrateToHistoricalVersion(url, "108");
            long before;
            try (var owner = connect(url, MIGRATOR)) {
                seed(owner);
                before = epoch(owner, "authority_epoch");
                assertEquals(668114675L, number(owner, "SELECT checksum FROM public.flyway_schema_history WHERE version='108' AND success"));
            }
            migrate(url);
            migrate(url);
            String sourceLogin = "safeai_erasure_authority_source";
            var sourceDataSource = new DriverManagerDataSource(url, sourceLogin, PASSWORD);
            var authorityReader = new ChatExecutionAuthorityReader(sourceDataSource);
            var appDataSource = new DriverManagerDataSource(url, APP, PASSWORD);
            var appJdbc = new JdbcTemplate(appDataSource);
            var assessment = new ChatExecutionAssessment(appJdbc,
                new ErasureCaseAuthority(appJdbc, new PlatformProperties(null)));
            var inventory = new ChatExecutionInventoryReader(appJdbc, assessment,
                new DataSourceTransactionManager(appDataSource));
            var principal = SafeAiUserPrincipal.accessTokenPrincipal(OWNER, ORG, 0, 0,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
            UUID grant = UUID.randomUUID(), operator = UUID.randomUUID();
            try (var owner = connect(url, MIGRATOR); var app = connect(url, APP);
                 var source = connect(url, sourceLogin); var worker = connect(url, WORKER);
                 var knowledge = connect(url, KNOWLEDGE_WORKER); var opA = connect(url, OPERATOR_A)) {
                assertEquals(119L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL AND success"));
                assertEquals(before, epoch(owner, "authority_epoch"));
                assertEquals(sourceLogin, text(source, "SELECT session_user"));
                assertEquals("LEGACY_COMPATIBILITY", text(owner, "SELECT mode FROM public.chat_execution_cutover_v106"));
                for (var role : List.of(app, source, worker, knowledge, opA)) {
                    denied(role, "42501", "SELECT * FROM public.erasure_execution_grant_events_v109");
                    denied(role, "42501", grantEvent(grant, LEGAL_B, operator, "GRANTED"));
                }
                for (var role : List.of(app, worker, knowledge, opA)) {
                    denied(role, "42501", "SELECT * FROM public.observe_execution_authority_v109("
                        + lit(REQUEST) + "," + lit(ORG) + "," + lit(LEGAL_B) + ")");
                }
                denied(source, "42501", "SELECT * FROM public.erasure_execution_epochs_v106");
                denied(source, "42501", "SELECT * FROM public.erasure_execution_permits_v106");
                denied(source, "42501", "SELECT * FROM public.chat_messages");
                denied(owner, "42501", "SELECT * FROM public.observe_execution_authority_v109("
                    + lit(REQUEST) + "," + lit(ORG) + "," + lit(LEGAL_B) + ")");
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                source.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                source.setAutoCommit(false);
                try {
                    denied(source, "23514", "SELECT * FROM public.observe_execution_authority_v109("
                        + lit(REQUEST) + "," + lit(ORG) + "," + lit(LEGAL_B) + ")");
                } finally {
                    source.rollback();
                    source.setAutoCommit(true);
                    source.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                }
                execute(owner, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES (1,decode('" + PROOF_KEY + "','hex'))");
                execute(owner, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES("
                    + lit(ORG) + "," + lit(LEGAL_A) + ",'REVIEW',true),(" + lit(ORG) + "," + lit(LEGAL_B) + ",'LEGAL',true)");
                app.setAutoCommit(false);
                try {
                    actorProof(app, LEGAL_A, "APPROVED_REVIEW_ONLY", 1, "v108-review-approval");
                    execute(app, reviewDecision(LEGAL_A));
                    app.commit();
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                }
                // REVIEW or LEGAL alone cannot replace the explicit execution grant.
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                long epoch = epoch(owner, "authority_epoch");
                long scoped = number(owner, "SELECT epoch FROM public.erasure_scoped_epochs_v107 WHERE scope_kind='PLATFORM'");
                denied(owner, "23514", grantEvent(grant, LEGAL_B, LEGAL_B, "GRANTED"));
                denied(owner, "23514", grantEvent(grant, LEGAL_B, operator, "GRANTED").replace("10 minutes", "-1 minute"));
                denied(owner, "23514", grantEvent(grant, LEGAL_B, operator, "GRANTED").replace("10 minutes", "25 hours"));
                assertEquals(epoch, epoch(owner, "authority_epoch"));
                owner.setAutoCommit(false);
                try {
                    execute(owner, grantEvent(grant, LEGAL_B, operator, "GRANTED"));
                    assertEquals(epoch + 1, epoch(owner, "authority_epoch"));
                    assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                } finally {
                    owner.rollback();
                    owner.setAutoCommit(true);
                }
                assertEquals(epoch, epoch(owner, "authority_epoch"));
                assertEquals(scoped, number(owner, "SELECT epoch FROM public.erasure_scoped_epochs_v107 WHERE scope_kind='PLATFORM'"));
                execute(owner, grantEvent(grant, LEGAL_B, operator, "GRANTED"));
                assertEquals(epoch + 1, epoch(owner, "authority_epoch"));
                assertEquals(scoped + 1, number(owner, "SELECT epoch FROM public.erasure_scoped_epochs_v107 WHERE scope_kind='PLATFORM'"));
                var observed = authorityReader.observe(REQUEST, ORG, LEGAL_B).orElseThrow();
                assertEquals(grant, observed.grantId());
                assertEquals(1L, observed.grantRevision());
                assertTrue(authorityReader.observe(REQUEST, UUID.randomUUID(), LEGAL_B).isEmpty());
                assertTrue(authorityReader.observe(REQUEST, ORG, OWNER).isEmpty());
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_A).isEmpty());
                var current = inventory.collect(REQUEST, principal);
                var a = current.assessmentBinding();
                var binding = new ChatExecutionPermitVerifier.Binding(a.requestId(), a.organizationId(), a.ownerId(), a.chatId(),
                    a.reviewerId(), LEGAL_B, a.caseVersion(), a.resourceVersion(), a.reviewVersion(), a.ownerTokenVersion(),
                    a.reviewerTokenVersion(), observed.approverTokenVersion(), a.organizationAuthVersion(), a.policyVersion(),
                    observed.authorityEpoch(), observed.allHoldsEpoch(), a.intakeDigest(), current.manifest().digest(),
                    UUID.randomUUID(), current.manifest().scope().manifestRef(), UUID.randomUUID());
                assertTrue(current.manifest().matchesBinding(binding));
                assertEquals(List.of(MESSAGE), current.manifest().messageIds());
                assertTrue(observed.matches(binding, a.holdRevision(), observed.observedAt()));
                assertFalse(observed.matches(binding, a.holdRevision()+1, observed.observedAt()));
                assertFalse(observed.matches(binding, a.holdRevision(), observed.observedAt().plusSeconds(15)));
                denied(owner, "23514", grantEvent(UUID.randomUUID(), LEGAL_B, operator, "GRANTED"));
                denied(owner, "23514", "DELETE FROM public.erasure_execution_grant_events_v109");
                denied(owner, "23514", "UPDATE public.erasure_execution_grant_events_v109 SET revision=1");
                denied(owner, "23514", "TRUNCATE public.erasure_execution_grant_events_v109");
                execute(owner, grantEvent(grant, LEGAL_B, operator, "REVOKED"));
                assertEquals(epoch + 2, epoch(owner, "authority_epoch"));
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                UUID secondGrant = UUID.randomUUID();
                // Two independent schema-owner transactions race for the same subject.
                // Exactly one grant may win; both the revision and epoch remain atomic.
                try (var contender = connect(url, MIGRATOR); var observer = connect(url, MIGRATOR);
                     var pool = Executors.newSingleThreadExecutor()) {
                    long pid = number(contender, "SELECT pg_backend_pid()");
                    owner.setAutoCommit(false);
                    try {
                        execute(owner, grantEvent(secondGrant, LEGAL_B, operator, "GRANTED"));
                        var attempt = pool.submit(() -> {
                            denied(contender, "23514", grantEvent(UUID.randomUUID(), LEGAL_B, operator, "GRANTED"));
                            return true;
                        });
                        awaitLock(observer, pid);
                        assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                        owner.commit();
                        assertTrue(attempt.get(10, TimeUnit.SECONDS));
                    } finally {
                        owner.rollback();
                        owner.setAutoCommit(true);
                        pool.shutdownNow();
                        assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
                    }
                }
                var renewed = authorityReader.observe(REQUEST, ORG, LEGAL_B).orElseThrow();
                assertEquals(3L, renewed.grantRevision());
                assertEquals(secondGrant, renewed.grantId());
                assertFalse(renewed.matches(binding, a.holdRevision(), renewed.observedAt()));
                // Epoch change cannot be hidden by keeping the same subject and grant id.
                execute(owner, "UPDATE public.users SET token_version=token_version+1 WHERE id=" + lit(LEGAL_B));
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                // Even explicit grants cannot turn the owner or reviewer into the independent approver.
                execute(owner, grantEvent(UUID.randomUUID(), OWNER, operator, "GRANTED"));
                execute(owner, grantEvent(UUID.randomUUID(), LEGAL_A, operator, "GRANTED"));
                assertTrue(authorityReader.observe(REQUEST, ORG, OWNER).isEmpty());
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_A).isEmpty());
                execute(owner, grantEvent(secondGrant, LEGAL_B, operator, "REVOKED"));
                UUID thirdGrant = UUID.randomUUID();
                execute(owner, grantEvent(thirdGrant, LEGAL_B, operator, "GRANTED"));
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isPresent());
                try (var root = connect(url, pg.getUsername())) {
                    execute(root, "GRANT CREATE ON DATABASE " + DB + " TO safeai_erasure_authority_source");
                    try {
                        var failure = assertThrows(SQLException.class, () -> authorityReader.observe(REQUEST, ORG, LEGAL_B));
                        assertEquals("42501", failure.getSQLState());
                    } finally {
                        execute(root, "REVOKE CREATE ON DATABASE " + DB + " FROM safeai_erasure_authority_source");
                    }
                }
                long catalog = number(owner, "SELECT epoch FROM public.erasure_role_catalog_epoch_v110 WHERE singleton");
                owner.setAutoCommit(false);
                try {
                    execute(owner, "UPDATE public.roles SET name=name WHERE name='ADMIN'");
                    assertEquals(catalog+1, number(owner, "SELECT epoch FROM public.erasure_role_catalog_epoch_v110 WHERE singleton"));
                    assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isPresent());
                } finally {
                    owner.rollback();
                    owner.setAutoCommit(true);
                }
                assertEquals(catalog, number(owner, "SELECT epoch FROM public.erasure_role_catalog_epoch_v110 WHERE singleton"));
                // Actual catalogue mutation without changing any actor's role membership.
                UUID unusedRole = UUID.fromString(text(owner, "SELECT id::text FROM public.roles WHERE name='USER'"));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.user_roles WHERE role_id=" + lit(unusedRole)));
                execute(owner, "DELETE FROM public.roles WHERE id=" + lit(unusedRole));
                assertEquals(catalog+1, number(owner, "SELECT epoch FROM public.erasure_role_catalog_epoch_v110 WHERE singleton"));
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                execute(owner, "INSERT INTO public.roles(id,name) VALUES (" + lit(unusedRole) + ",'USER')");
                assertEquals(catalog+2, number(owner, "SELECT epoch FROM public.erasure_role_catalog_epoch_v110 WHERE singleton"));
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                denied(owner, "23514", "UPDATE public.erasure_role_catalog_epoch_v110 SET epoch=0");
                denied(source, "42501", "SELECT * FROM public.erasure_role_catalog_epoch_v110");
                denied(app, "42501", "SELECT * FROM public.erasure_role_catalog_epoch_v110");
                execute(owner, grantEvent(thirdGrant, LEGAL_B, operator, "REVOKED"));
                execute(owner, grantEvent(UUID.randomUUID(), LEGAL_B, operator, "GRANTED"));
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isPresent());
                execute(owner, "INSERT INTO public.chat_retention_holds_v86(id,chat_id,organization_id,reason_code) VALUES("
                    + lit(HOLD) + "," + lit(CHAT) + "," + lit(ORG) + ",'LEGAL_REQUEST')");
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                assertThrows(ru.safeai.gateway.common.exception.ConflictException.class,
                    () -> inventory.collect(REQUEST, principal));
                assertEquals(9L, number(owner, "SELECT count(*) FROM public.erasure_execution_grant_events_v109"));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.erasure_execution_permits_v106"));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.chat_erasure_operations_v86"));
                assertEquals("V106 test content", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
            }
            migrate(url);
            try (var owner = connect(url, MIGRATOR)) {
                assertEquals(9L, number(owner, "SELECT count(*) FROM public.erasure_execution_grant_events_v109"));
                assertEquals("LEGACY_COMPATIBILITY", text(owner, "SELECT mode FROM public.chat_execution_cutover_v106"));
            }
        }
    }

    @Test
    void populatedV109UpgradeInvalidatesOldGrantsAndRejectsUnsafeSource() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrateToHistoricalVersion(url, "108");
            try (var root = connect(url, pg.getUsername())) {
                execute(root, "REVOKE CONNECT ON DATABASE " + DB + " FROM safeai_erasure_authority_source");
                execute(root, "DROP ROLE safeai_erasure_authority_source");
                assertTrue(assertThrows(org.flywaydb.core.api.FlywayException.class,
                    () -> migrateToHistoricalVersion(url, "109")).getMessage().contains("V109 requires isolated migrator"));
                assertEquals(0L, number(root, "SELECT count(*) FROM public.flyway_schema_history WHERE version='109' AND success"));
                execute(root, "CREATE ROLE safeai_erasure_authority_source NOLOGIN NOINHERIT");
                execute(root, "GRANT CONNECT ON DATABASE " + DB + " TO safeai_erasure_authority_source");
                execute(root, "GRANT USAGE ON SCHEMA public TO safeai_erasure_authority_source");
            }
            migrateToHistoricalVersion(url, "109");
            UUID grant = UUID.randomUUID(), operator = UUID.randomUUID();
            long before;
            try (var owner = connect(url, MIGRATOR)) {
                seed(owner);
                execute(owner, grantEvent(grant, LEGAL_B, operator, "GRANTED"));
                before = epoch(owner, "authority_epoch");
            }
            try (var root = connect(url, pg.getUsername())) {
                execute(root, "GRANT CREATE ON DATABASE " + DB + " TO safeai_erasure_authority_source");
                assertTrue(assertThrows(org.flywaydb.core.api.FlywayException.class,
                    () -> migrateToHistoricalVersion(url, "110")).getMessage().contains("V110 unsafe authority source capabilities"));
                assertEquals(0L, number(root, "SELECT count(*) FROM public.flyway_schema_history WHERE version='110' AND success"));
                execute(root, "REVOKE CREATE ON DATABASE " + DB + " FROM safeai_erasure_authority_source");
            }
            // An unexpected EXECUTE grant must abort before any V110 DDL commits.
            try (var owner = connect(url, MIGRATOR)) {
                execute(owner, "GRANT EXECUTE ON FUNCTION public.observe_execution_authority_v109(uuid,uuid,uuid) TO safeai_app");
                try {
                    assertTrue(assertThrows(org.flywaydb.core.api.FlywayException.class,
                        () -> migrateToHistoricalVersion(url, "110")).getMessage().contains("V110 historical routine ACL drift"));
                    assertEquals(0L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='110' AND success"));
                    assertEquals(before, epoch(owner, "authority_epoch"));
                } finally {
                    execute(owner, "REVOKE EXECUTE ON FUNCTION public.observe_execution_authority_v109(uuid,uuid,uuid) FROM safeai_app");
                }
                owner.setAutoCommit(false);
                try {
                    execute(owner, "LOCK TABLE public.roles IN ACCESS SHARE MODE");
                    assertTrue(assertThrows(org.flywaydb.core.api.FlywayException.class,
                        () -> migrateToHistoricalVersion(url, "110")).getMessage().contains("could not obtain lock"));
                } finally {
                    owner.rollback();
                    owner.setAutoCommit(true);
                }
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='110' AND success"));
                assertEquals(before, epoch(owner, "authority_epoch"));
            }
            migrate(url);
            migrate(url);
            try (var owner = connect(url, MIGRATOR)) {
                assertEquals(before+1, epoch(owner, "authority_epoch"));
                assertEquals(0L, number(owner, "SELECT role_catalog_epoch FROM public.erasure_execution_grant_events_v109"));
                assertEquals(1L, number(owner, "SELECT epoch FROM public.erasure_role_catalog_epoch_v110 WHERE singleton"));
                execute(owner, grantEvent(grant, LEGAL_B, operator, "REVOKED"));
                execute(owner, grantEvent(UUID.randomUUID(), LEGAL_B, operator, "GRANTED"));
                assertEquals(1L, number(owner, "SELECT role_catalog_epoch FROM public.erasure_execution_grant_events_v109 WHERE revision=3"));
                assertEquals(3L, number(owner, "SELECT count(*) FROM public.erasure_execution_grant_events_v109"));
            }
        }
    }

    @Test
    void v111ProvisioningUpgradeAndInventoryIsolation() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
                .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)
                .withEnv("POSTGRES_HOST_AUTH_METHOD", "scram-sha-256")) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrateToHistoricalVersion(url, "110");
            String history;
            String login = "safeai_erasure_inventory_source";
            String sql = "SELECT * FROM public.observe_execution_inventory_v111(" + lit(REQUEST) + "," + lit(ORG) + ")";
            try (var root = connect(url, pg.getUsername()); var owner = connect(url, MIGRATOR)) {
                seed(owner);
                history = text(owner, "SELECT string_agg(version||':'||checksum,',' ORDER BY installed_rank) FROM public.flyway_schema_history WHERE version IS NOT NULL");
                execute(root, "REVOKE CONNECT ON DATABASE " + DB + " FROM " + login);
                execute(root, "REVOKE USAGE ON SCHEMA public FROM " + login);
                execute(root, "DROP ROLE " + login);
                assertTrue(assertThrows(Exception.class, () -> migrateToHistoricalVersion(url, "111"))
                    .getMessage().contains("V111 unsafe or missing inventory role"));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='111'"));
                assertTrue(flag(owner, "SELECT to_regprocedure('public.observe_execution_inventory_v111(uuid,uuid)') IS NULL"));
                var prepare = java.nio.file.Path.of("../infra/postgres/prepare-inventory-source-v111.sql");
                if (!Files.isRegularFile(prepare)) {
                    prepare = java.nio.file.Path.of("infra/postgres/prepare-inventory-source-v111.sql");
                }
                execute(root, Files.readString(prepare));
                execute(root, "ALTER ROLE " + login + " LOGIN");
                assertTrue(assertThrows(Exception.class, () -> migrateToHistoricalVersion(url, "111"))
                    .getMessage().contains("V111 unsafe or missing inventory role"));
                execute(root, "ALTER ROLE " + login + " NOLOGIN");
                execute(owner, "GRANT SELECT(content) ON public.chat_messages TO " + login);
                assertTrue(assertThrows(Exception.class, () -> migrateToHistoricalVersion(url, "111"))
                    .getMessage().contains("V111 unexpected effective inventory privileges"));
                execute(owner, "REVOKE SELECT(content) ON public.chat_messages FROM " + login);
                // Mixed pg_class relation types must not cause SQLSTATE 42809, even
                // when the planner reorders filters. An actual sequence grant must deny.
                execute(owner, "CREATE SEQUENCE public.inventory_acl_probe_v111");
                try {
                    execute(owner, "GRANT USAGE ON SEQUENCE public.inventory_acl_probe_v111 TO " + login);
                    assertTrue(assertThrows(Exception.class, () -> migrateToHistoricalVersion(url, "111"))
                        .getMessage().contains("V111 unexpected effective inventory privileges"));
                    execute(owner, "REVOKE USAGE ON SEQUENCE public.inventory_acl_probe_v111 FROM " + login);
                } finally {
                    execute(owner, "DROP SEQUENCE public.inventory_acl_probe_v111");
                }
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='111'"));
            }
            migrate(url);
            migrate(url);
            try (var root = connect(url, pg.getUsername()); var owner = connect(url, MIGRATOR);
                    var app = connect(url, APP); var authority = connect(url, "safeai_erasure_authority_source");
                    var worker = connect(url, WORKER)) {
                // Compare exactly the historical V1–V110 chain. New migrations must not
                // enter this prefix, and changes or duplicates of historical rows must fail.
                assertEquals(history, text(owner, """
                    SELECT string_agg(version||':'||checksum,',' ORDER BY installed_rank)
                    FROM public.flyway_schema_history
                    WHERE version IN (SELECT generate_series(1,110)::text)
                    """));
                assertEquals(119L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL AND success"));
                assertEquals(1L, number(owner, """
                    SELECT count(*) FROM public.flyway_schema_history
                    WHERE version='117' AND success AND checksum=1204231153
                      AND script='V117__knowledge_signed_execution.sql'
                    """));
                assertEquals(0L, number(owner, "SELECT count(*) FROM knowledge_guard.mode_v117"));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='111' AND success"));
                assertFalse(flag(root, "SELECT rolcanlogin FROM pg_roles WHERE rolname='" + login + "'"));
                for (var deniedRole : List.of(app, authority, worker, owner)) {
                    denied(deniedRole, "42501", sql);
                }
                // The disposable test explicitly enables only its own independent login.
                execute(root, "ALTER ROLE " + login + " LOGIN PASSWORD '" + PASSWORD + "'");
                try (var source = connect(url, login)) {
                    assertEquals(0L, number(source, "SELECT count(*) FROM (" + sql + ") observed"));
                    denied(source, "42501", "SELECT * FROM public.chat_messages");
                    denied(source, "42501", "UPDATE public.chat_messages SET content='forbidden'");
                    denied(source, "42501", "CREATE TEMP TABLE forbidden(id int)");
                    denied(source, "42501", "SET ROLE safeai_migrator");
                    denied(source, "42501", "SELECT * FROM public.observe_execution_authority_v109(" + lit(REQUEST) + "," + lit(ORG) + "," + lit(LEGAL_B) + ")");
                    execute(owner, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES (1,decode('" + PROOF_KEY + "','hex'))");
                    execute(owner, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES(" + lit(ORG) + "," + lit(LEGAL_A) + ",'REVIEW',true),(" + lit(ORG) + "," + lit(LEGAL_B) + ",'LEGAL',true)");
                    app.setAutoCommit(false);
                    try {
                        approveV111Fixture(app);
                        app.commit();
                    } finally {
                        app.rollback();
                        app.setAutoCommit(true);
                    }
                    var ds = new DriverManagerDataSource(url, APP, PASSWORD);
                    var jdbc = new JdbcTemplate(ds);
                    var reader = new ChatExecutionInventoryReader(jdbc,
                        new ChatExecutionAssessment(jdbc, new ErasureCaseAuthority(jdbc, new PlatformProperties(null))),
                        new DataSourceTransactionManager(ds));
                    var principal = SafeAiUserPrincipal.accessTokenPrincipal(OWNER, ORG, 0, 0,
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
                    var current = reader.collect(REQUEST, principal).manifest();
                    try (var statement = source.createStatement(); var rs = statement.executeQuery(sql)) {
                        assertTrue(rs.next());
                        var scope = new ru.safeai.gateway.erasure.ChatExecutionFrozenManifest.Scope(
                            current.scope().manifestRef(), rs.getObject("request_id", UUID.class),
                            rs.getObject("organization_id", UUID.class), rs.getObject("owner_id", UUID.class),
                            rs.getObject("chat_id", UUID.class), rs.getLong("case_version"),
                            rs.getLong("resource_version"), rs.getString("intake_digest"));
                        var messages = rs.getArray("message_ids");
                        var retrievals = rs.getArray("retrieval_run_ids");
                        try {
                            var observed = new ru.safeai.gateway.erasure.ChatExecutionFrozenManifest(scope,
                                List.of((UUID[]) messages.getArray()), List.of((UUID[]) retrievals.getArray()));
                            assertEquals(current, observed);
                            assertEquals(current.digest(), observed.digest());
                            assertEquals(List.of(MESSAGE), observed.messageIds());
                            assertNotNull(rs.getTimestamp("observed_at"));
                            assertFalse(rs.next());
                        } finally {
                            messages.free();
                            retrievals.free();
                        }
                    }
                    assertEquals(0L, number(source, "SELECT count(*) FROM public.observe_execution_inventory_v111(" + lit(REQUEST) + "," + lit(UUID.randomUUID()) + ")"));
                    denied(source, "22023", "SELECT * FROM public.observe_execution_inventory_v111(NULL," + lit(ORG) + ")");
                    source.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                    source.setAutoCommit(false);
                    try {
                        denied(source, "23514", sql);
                    } finally {
                        source.rollback();
                        source.setAutoCommit(true);
                        source.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                    }
                    execute(owner, "GRANT SELECT(content) ON public.chat_messages TO " + login);
                    try {
                        denied(source, "42501", sql);
                    } finally {
                        execute(owner, "REVOKE SELECT(content) ON public.chat_messages FROM " + login);
                    }
                    assertEquals(1L, number(source, "SELECT count(*) FROM (" + sql + ") observed"));
                    verifyV111Hardening(root, owner, source, login, sql);
                    runV111TwoDatabaseAcceptance(pg, root, owner, current);
                    assertEquals(0L, number(source, "SELECT count(*) FROM (" + sql + ") observed"));
                    assertEquals("V106 test content", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
                } finally {
                    execute(root, "ALTER ROLE " + login + " NOLOGIN PASSWORD NULL");
                }
            }
        }
    }

    @Test
    void v111MessageBoundariesAndMutation() throws Exception {
        // Separate fresh clusters ensure no historical migration or archive guard is bypassed.
        for (int messages : List.of(10_000, 10_001)) {
            try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
                    .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)
                    .withEnv("POSTGRES_HOST_AUTH_METHOD", "scram-sha-256")) {
                pg.start();
                String url = pg.getJdbcUrl();
                bootstrap(url, pg.getUsername());
                migrate(url);
                String login = "safeai_erasure_inventory_source";
                try (var root = connect(url, pg.getUsername()); var owner = connect(url, MIGRATOR);
                        var app = connect(url, APP)) {
                    seed(owner, messages - 1);
                    execute(owner, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES (1,decode('" + PROOF_KEY + "','hex'))");
                    execute(owner, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES(" + lit(ORG) + "," + lit(LEGAL_A) + ",'REVIEW',true)");
                    app.setAutoCommit(false);
                    try {
                        approveV111Fixture(app);
                        app.commit();
                    } finally {
                        app.rollback();
                        app.setAutoCommit(true);
                    }
                    execute(root, "ALTER ROLE " + login + " LOGIN PASSWORD '" + PASSWORD + "'");
                    try (var source = connect(url, login)) {
                        String call = "public.observe_execution_inventory_v111(" + lit(REQUEST) + "," + lit(ORG) + ")";
                        String rows = "SELECT count(*) FROM " + call;
                        String size = "SELECT cardinality(message_ids) FROM " + call;
                        assertEquals(messages + 1L, number(owner, "SELECT count(*) FROM public.chat_messages WHERE session_id=" + lit(CHAT)));
                        assertEquals(messages == 10_000 ? 1L : 0L, number(source, rows));
                        if (messages == 10_000) {
                            assertEquals(10_000L, number(source, size));
                            long started = System.nanoTime();
                            try (var pool = Executors.newFixedThreadPool(4)) {
                                var tasks = new java.util.ArrayList<java.util.concurrent.Future<Long>>();
                                for (int i = 0; i < 8; i++) {
                                    tasks.add(pool.submit(() -> {
                                        try (var connection = connect(url, login); var statement = connection.createStatement()) {
                                            statement.setQueryTimeout(5);
                                            try (var result = statement.executeQuery(size)) {
                                                assertTrue(result.next());
                                                long actual = result.getLong(1);
                                                assertFalse(result.wasNull());
                                                assertFalse(result.next());
                                                return actual;
                                            }
                                        }
                                    }));
                                }
                                for (var task : tasks) assertEquals(10_000L, task.get(15, TimeUnit.SECONDS).longValue());
                            }
                            System.out.println("V111 MESSAGE LOAD: 8 observations, 4 clients, elapsed_ms="
                                + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                        }
                        String definition = text(owner, "SELECT pg_get_functiondef('public.observe_execution_inventory_v111(uuid,uuid)'::regprocedure)");
                        String predicate = messages == 10_000
                            ? "AND m.content IS DISTINCT FROM '[СОДЕРЖИМОЕ УДАЛЕНО]'"
                            : "AND cardinality(messages.ids)<=10000";
                        assertEquals(1, definition.split(java.util.regex.Pattern.quote(predicate), -1).length - 1);
                        try {
                            execute(owner, definition.replace(predicate, ""));
                            if (messages == 10_000) {
                                assertEquals(0L, number(source, rows), "Redaction predicate mutation must violate the invariant");
                            } else {
                                assertEquals(10_001L, number(source, size), "Overflow predicate mutation must violate the invariant");
                            }
                        } finally {
                            execute(owner, definition);
                        }
                        assertEquals(messages == 10_000 ? 1L : 0L, number(source, rows));
                    } finally {
                        execute(root, "ALTER ROLE " + login + " NOLOGIN PASSWORD NULL");
                    }
                }
                migrate(url); // Verify restored function definition/ACL after the mutation.
            }
        }
        System.out.println("V111 MESSAGE BOUNDARY PASS: 10000 accepted, 10001 denied; redaction and overflow predicates killed; 8 bounded queries");
    }

    @Test
    void v111HistoricalRetrievalBoundaries() throws Exception {
        for (int limit : List.of(10_000, 10_001)) {
            try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
                    .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)
                    .withEnv("POSTGRES_HOST_AUTH_METHOD", "scram-sha-256")) {
                pg.start();
                String url = pg.getJdbcUrl();
                bootstrap(url, pg.getUsername());
                migrateToHistoricalVersion(url, "75");
                List<UUID> expected;
                try (var owner = connect(url, MIGRATOR)) {
                    expected = seedHistoricalRetrievals(owner, limit);
                }
                migrateToHistoricalVersion(url, "76");
                try (var owner = connect(url, MIGRATOR)) {
                    // V76 must forbid new plaintext without destroying historical rows.
                    var error = assertThrows(SQLException.class, () -> execute(owner, """
                        INSERT INTO public.knowledge_retrieval_runs(id,organization_id,user_id,
                            knowledge_base_id,query_text,query_sha256,embedding_model,top_k,candidate_limit,rrf_k,
                            started_at,completed_at)
                        SELECT gen_random_uuid(),organization_id,user_id,knowledge_base_id,'new-plaintext',
                            query_sha256,embedding_model,top_k,candidate_limit,rrf_k,
                            transaction_timestamp(),transaction_timestamp()
                        FROM public.knowledge_retrieval_runs LIMIT 1
                        """));
                    assertEquals("23514", error.getSQLState());
                    assertTrue(error.getMessage().contains("chk_knowledge_retrieval_query_redacted_v76"));
                    assertEquals(limit + 1L, number(owner, "SELECT count(*) FROM public.knowledge_retrieval_runs"));
                }
                migrate(url);
                String login = "safeai_erasure_inventory_source";
                try (var root = connect(url, pg.getUsername()); var owner = connect(url, MIGRATOR);
                        var app = connect(url, APP)) {
                    assertEquals(limit + 1L, number(owner, "SELECT count(*) FROM public.knowledge_retrieval_runs"));
                    assertEquals(limit, number(owner, "SELECT count(*) FROM public.knowledge_retrieval_runs "
                        + "WHERE query_text='historical-fixture'"));
                    assertTrue(flag(owner, "SELECT NOT convalidated FROM pg_constraint WHERE "
                        + "conname='chk_knowledge_retrieval_query_redacted_v76' AND "
                        + "conrelid='public.knowledge_retrieval_runs'::regclass"));
                    seedHistoricalCase(owner);
                    execute(owner, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES (1,decode('" + PROOF_KEY + "','hex'))");
                    execute(owner, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES(" + lit(ORG) + "," + lit(LEGAL_A) + ",'REVIEW',true)");
                    app.setAutoCommit(false);
                    try {
                        approveV111Fixture(app);
                        app.commit();
                    } finally {
                        app.rollback();
                        app.setAutoCommit(true);
                    }
                    // Bulk historical import followed immediately by observation must not rely
                    // on an asynchronous autovacuum/analyze cycle or planner defaults.
                    explainHistoricalInventory(owner, limit, "before-statistics", false);
                    analyzeV111Inventory(owner);
                    explainHistoricalInventory(owner, limit, "after-statistics", false);
                    explainHistoricalInventory(owner, limit, "after-statistics-execution", true);
                    execute(root, "ALTER ROLE " + login + " LOGIN PASSWORD '" + PASSWORD + "'");
                    try (var source = connect(url, login)) {
                        String call = "public.observe_execution_inventory_v111(" + lit(REQUEST) + "," + lit(ORG) + ")";
                        // All real source calls, including mutation probes, are bounded server-side.
                        execute(source, "SET statement_timeout='5s'");
                        String rows = "SELECT count(*) FROM " + call;
                        long started = System.nanoTime();
                        if (limit == 10_000) {
                            try (var st = source.createStatement()) {
                                st.setQueryTimeout(5);
                                try (var rs = st.executeQuery("SELECT message_ids,retrieval_run_ids FROM " + call)) {
                                    assertTrue(rs.next());
                                    var messages = rs.getArray(1);
                                    var retrievals = rs.getArray(2);
                                    try {
                                        assertEquals(0, ((UUID[]) messages.getArray()).length);
                                        assertEquals(expected, List.of((UUID[]) retrievals.getArray()));
                                    } finally {
                                        messages.free();
                                        retrievals.free();
                                    }
                                    assertFalse(rs.next());
                                }
                            }
                        } else {
                            assertEquals(0L, number(source, rows));
                        }
                        System.out.println("V111 RETRIEVAL OBSERVATION: limit=" + limit + ", elapsed_ms="
                            + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                        String definition = text(owner, "SELECT pg_get_functiondef('public.observe_execution_inventory_v111(uuid,uuid)'::regprocedure)");
                        String predicate = limit == 10_000
                            ? "AND rr.query_text IS DISTINCT FROM '[REDACTED:SHA256_ONLY]'"
                            : "AND cardinality(retrievals.ids)<=10000";
                        assertEquals(1, definition.split(java.util.regex.Pattern.quote(predicate), -1).length - 1);
                        try {
                            execute(owner, definition.replace(predicate, ""));
                            if (limit == 10_000) {
                                assertEquals(0L, number(source, rows), "Removing redaction filter must reject a previously valid scope");
                            } else {
                                assertEquals(10_001L, number(source, "SELECT cardinality(retrieval_run_ids) FROM " + call));
                            }
                        } finally {
                            execute(owner, definition);
                        }
                        assertEquals(limit == 10_000 ? 1L : 0L, number(source, rows));
                    } finally {
                        execute(root, "ALTER ROLE " + login + " NOLOGIN PASSWORD NULL");
                    }
                }
                migrate(url);
            }
        }
        System.out.println("V111 RETRIEVAL PERFORMANCE PASS: analyzed plans; all source calls bounded at 5s");
        System.out.println("V111 HISTORICAL RETRIEVAL PASS: V75 upgrade; exact 10000 UUIDs; 10001 denied; 2 mutations killed");
    }

    /** Simultaneous maximum-size message and historical retrieval lists. All data
     * and all mutations remain in a fresh disposable PostgreSQL cluster. */
    @Test
    void v111CombinedInventoryLoadAndMutations() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
                .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)
                .withEnv("POSTGRES_HOST_AUTH_METHOD", "scram-sha-256")) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrateToHistoricalVersion(url, "75");
            List<UUID> retrievals;
            try (var owner = connect(url, MIGRATOR)) {
                retrievals = seedHistoricalRetrievals(owner, 10_000);
            }
            migrate(url);
            String login = "safeai_erasure_inventory_source";
            try (var root = connect(url, pg.getUsername()); var owner = connect(url, MIGRATOR);
                    var app = connect(url, APP)) {
                // The chat is not yet archived. Add normal messages using the
                // same supported insert contract as the existing boundary fixture.
                try (var st = owner.prepareStatement("""
                    INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,client_request_id,
                        created_at,status,usage_status,pricing_status)
                    SELECT gen_random_uuid(),?,?,'USER','combined-load-fixture',gen_random_uuid(),
                        transaction_timestamp(),'COMPLETED','NOT_APPLICABLE','NOT_APPLICABLE'
                    FROM generate_series(1,10000)
                    """)) {
                    st.setObject(1, CHAT);
                    st.setObject(2, ORG);
                    st.setQueryTimeout(120);
                    assertEquals(10_000, st.executeUpdate());
                }
                assertEquals(20_001L, number(owner, "SELECT count(*) FROM public.chat_messages WHERE session_id=" + lit(CHAT)));
                assertEquals(10_001L, number(owner, "SELECT count(*) FROM public.knowledge_retrieval_runs"));
                var expectedMessages = new java.util.ArrayList<UUID>();
                try (var st = owner.createStatement(); var rs = st.executeQuery("SELECT id FROM public.chat_messages "
                        + "WHERE session_id=" + lit(CHAT) + " AND content='combined-load-fixture' ORDER BY id")) {
                    while (rs.next()) expectedMessages.add(rs.getObject(1, UUID.class));
                }
                List<UUID> messages = List.copyOf(expectedMessages);
                assertEquals(10_000, messages.size());
                assertEquals(10_000, retrievals.size());
                seedHistoricalCase(owner);
                execute(owner, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES (1,decode('" + PROOF_KEY + "','hex'))");
                execute(owner, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES("
                    + lit(ORG) + "," + lit(LEGAL_A) + ",'REVIEW',true)");
                app.setAutoCommit(false);
                try {
                    approveV111Fixture(app);
                    app.commit();
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                }
                analyzeV111Inventory(owner);
                explainHistoricalInventory(owner, 10_000, "combined-statistics-execution", true);
                execute(root, "ALTER ROLE " + login + " LOGIN PASSWORD '" + PASSWORD + "'");
                try (var source = connect(url, login)) {
                    execute(source, "SET statement_timeout='5s'");
                    UUID wrongRequest = UUID.randomUUID(), wrongOrg = UUID.randomUUID();
                    assertV111CombinedRow(source, REQUEST, ORG, messages, retrievals, true);
                    assertV111CombinedRow(source, wrongRequest, ORG, messages, retrievals, false);
                    assertV111CombinedRow(source, REQUEST, wrongOrg, messages, retrievals, false);
                    runV111CombinedLoad(url, login, messages, retrievals, wrongRequest, wrongOrg);

                    // Each mutation is a genuine negative-control failure, not just
                    // a text comparison. Restore the exact reviewed body in finally.
                    String routine = "public.observe_execution_inventory_v111(uuid,uuid)";
                    String definition = text(owner, "SELECT pg_get_functiondef('" + routine + "'::regprocedure)");
                    String requestPredicate = "r.id=p_request AND ";
                    assertEquals(1, definition.split(java.util.regex.Pattern.quote(requestPredicate), -1).length - 1);
                    try {
                        execute(owner, definition.replace(requestPredicate, ""));
                        assertV111CombinedRow(source, wrongRequest, ORG, messages, retrievals, true);
                    } finally {
                        execute(owner, definition);
                    }
                    assertV111CombinedRow(source, wrongRequest, ORG, messages, retrievals, false);
                    assertV111CombinedRow(source, REQUEST, ORG, messages, retrievals, true);

                    String authorityPredicate = "AND a.enabled";
                    assertEquals(1, definition.split(java.util.regex.Pattern.quote(authorityPredicate), -1).length - 1);
                    String grant = "UPDATE public.erasure_review_authorities_v105 SET enabled=";
                    String scope = " WHERE organization_id=" + lit(ORG) + " AND user_id=" + lit(LEGAL_A) + " AND authority='REVIEW'";
                    execute(owner, grant + "false" + scope);
                    try {
                        assertV111CombinedRow(source, REQUEST, ORG, messages, retrievals, false);
                        try {
                            execute(owner, definition.replace(authorityPredicate, ""));
                            assertV111CombinedRow(source, REQUEST, ORG, messages, retrievals, true);
                        } finally {
                            execute(owner, definition);
                        }
                        assertV111CombinedRow(source, REQUEST, ORG, messages, retrievals, false);
                    } finally {
                        execute(owner, grant + "true" + scope);
                    }
                    assertV111CombinedRow(source, REQUEST, ORG, messages, retrievals, true);
                    assertEquals(definition, text(owner, "SELECT pg_get_functiondef('" + routine + "'::regprocedure)"));
                    assertEquals(0L, number(owner, "SELECT count(*) FROM public.erasure_execution_permits_v106"));
                    assertEquals(0L, number(owner, "SELECT count(*) FROM public.chat_erasure_operations_v86"));
                    assertEquals(20_001L, number(owner, "SELECT count(*) FROM public.chat_messages WHERE session_id=" + lit(CHAT)));
                    assertEquals(10_001L, number(owner, "SELECT count(*) FROM public.knowledge_retrieval_runs"));
                } finally {
                    execute(root, "ALTER ROLE " + login + " NOLOGIN PASSWORD NULL");
                }
            }
            migrate(url); // Exact reviewed routine body and ACL must pass again.
        }
        System.out.println("V111 EXTENDED MUTATION PASS: request binding and enabled reviewer grant killed; exact function restored; no permit or deletion");
        System.out.println("V111 COMBINED INVENTORY PASS: 10000 messages and 10000 retrievals; exact UUIDs; 4 valid and 8 denied queries; 4 clients; 5s query limits");
    }

    private static void analyzeV111Inventory(Connection owner) throws SQLException {
        execute(owner, "ANALYZE public.chat_messages, public.chat_turns, public.knowledge_retrieval_runs, "
                + "public.erasure_requests_v103, public.erasure_reviews_v105, public.chat_sessions, "
                + "public.users, public.organizations, public.user_roles, public.roles, "
                + "public.erasure_review_authorities_v105, public.erasure_review_events_v105, "
                + "public.platform_erasure_policy_v102, public.chat_retention_holds_v86, "
                + "public.erasure_review_holds_v105, public.chat_erasure_operations_v86, "
                + "public.model_execution_attempts, public.model_execution_plans, "
                + "public.knowledge_rag_execution_permits_v85, public.knowledge_rag_execution_attempt_leases_v85");
    }

    /** Query and materialize both ordered arrays, not only their cardinalities.
     * A mutated wrong-request query deliberately returns the original request;
     * the caller then proves the same query denies after restoring the function. */
    private static long assertV111CombinedRow(Connection source, UUID request, UUID org,
            List<UUID> messages, List<UUID> retrievals, boolean expected) throws SQLException {
        long started = System.nanoTime();
        try (var st = source.prepareStatement("SELECT * FROM public.observe_execution_inventory_v111(?,?)")) {
            st.setObject(1, request);
            st.setObject(2, org);
            st.setQueryTimeout(5);
            try (var rs = st.executeQuery()) {
                if (expected) {
                    assertTrue(rs.next());
                    assertEquals(REQUEST, rs.getObject("request_id", UUID.class));
                    assertEquals(ORG, rs.getObject("organization_id", UUID.class));
                    assertEquals(OWNER, rs.getObject("owner_id", UUID.class));
                    assertEquals(CHAT, rs.getObject("chat_id", UUID.class));
                    assertEquals(1L, rs.getLong("case_version"));
                    assertEquals(1L, rs.getLong("resource_version"));
                    assertEquals("b".repeat(64), rs.getString("intake_digest"));
                    assertNotNull(rs.getTimestamp("observed_at"));
                    var messageIds = rs.getArray("message_ids");
                    assertNotNull(messageIds);
                    try {
                        var retrievalIds = rs.getArray("retrieval_run_ids");
                        assertNotNull(retrievalIds);
                        try {
                            assertEquals(messages, List.of((UUID[]) messageIds.getArray()));
                            assertEquals(retrievals, List.of((UUID[]) retrievalIds.getArray()));
                        } finally {
                            retrievalIds.free();
                        }
                    } finally {
                        messageIds.free();
                    }
                }
                assertFalse(rs.next(), "Unexpected additional or unauthorized inventory row");
            }
        }
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private static void runV111CombinedLoad(String url, String login, List<UUID> messages,
            List<UUID> retrievals, UUID wrongRequest, UUID wrongOrg) throws Exception {
        var ready = new CountDownLatch(4);
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<List<Long>>>();
            try {
                for (int i = 0; i < 4; i++) {
                    tasks.add(pool.submit(() -> {
                        try (var source = connect(url, login)) {
                            execute(source, "SET statement_timeout='5s'");
                            ready.countDown();
                            assertTrue(go.await(10, TimeUnit.SECONDS));
                            return List.of(
                                assertV111CombinedRow(source, REQUEST, ORG, messages, retrievals, true),
                                assertV111CombinedRow(source, wrongRequest, ORG, messages, retrievals, false),
                                assertV111CombinedRow(source, REQUEST, wrongOrg, messages, retrievals, false));
                        }
                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS), "All four independent clients must be ready");
                go.countDown();
                long validMax = 0, wrongRequestMax = 0, wrongOrgMax = 0;
                for (var task : tasks) {
                    var timings = task.get(25, TimeUnit.SECONDS);
                    validMax = Math.max(validMax, timings.get(0));
                    wrongRequestMax = Math.max(wrongRequestMax, timings.get(1));
                    wrongOrgMax = Math.max(wrongOrgMax, timings.get(2));
                }
                // Diagnostic end-to-end timings include JDBC array decoding;
                // PostgreSQL and JDBC enforce the actual query limits separately.
                System.out.println("V111 COMBINED LOAD METRICS: samples=12; valid_max_ms=" + validMax
                    + "; wrong_request_max_ms=" + wrongRequestMax + "; wrong_org_max_ms=" + wrongOrgMax);
            } finally {
                go.countDown();
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void v111ConcurrentObservationsAndDrift() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
                .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)
                .withEnv("POSTGRES_HOST_AUTH_METHOD", "scram-sha-256")) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrate(url);
            String login = "safeai_erasure_inventory_source";
            String call = "public.observe_execution_inventory_v111(" + lit(REQUEST) + "," + lit(ORG) + ")";
            String rows = "SELECT count(*) FROM " + call;
            String authorityCall = "SELECT * FROM public.observe_execution_authority_v109("
                + lit(REQUEST) + "," + lit(ORG) + "," + lit(LEGAL_B) + ")";
            var authorityReader = new ChatExecutionAuthorityReader(
                new DriverManagerDataSource(url, "safeai_erasure_authority_source", PASSWORD));
            try (var root = connect(url, pg.getUsername()); var owner = connect(url, MIGRATOR);
                    var app = connect(url, APP); var authority = connect(url, "safeai_erasure_authority_source")) {
                seed(owner);
                execute(owner, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES (1,decode('" + PROOF_KEY + "','hex'))");
                execute(owner, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES("
                    + lit(ORG) + "," + lit(LEGAL_A) + ",'REVIEW',true)");
                app.setAutoCommit(false);
                try {
                    approveV111Fixture(app);
                    app.commit();
                } finally {
                    app.rollback();
                    app.setAutoCommit(true);
                }
                UUID grant = UUID.randomUUID(), operator = UUID.randomUUID();
                execute(owner, grantEvent(grant, LEGAL_B, operator, "GRANTED"));
                execute(root, "ALTER ROLE " + login + " LOGIN PASSWORD '" + PASSWORD + "'");
                try (var source = connect(url, login)) {
                    execute(source, "SET statement_timeout='5s'");
                    execute(authority, "SET statement_timeout='5s'");
                    var baseline = authorityReader.observe(REQUEST, ORG, LEGAL_B).orElseThrow();
                    assertEquals(grant, baseline.grantId());
                    var originalBinding = v111ObservationBinding(baseline);
                    assertTrue(baseline.matches(originalBinding, baseline.holdRevision(), baseline.observedAt()));
                    assertEquals(1L, number(source, rows));
                    assertEquals("{" + MESSAGE + "}", text(source, "SELECT message_ids::text FROM " + call));
                    assertV111Parallel(url, login, authorityReader, rows, true, true);

                    // Both real source functions reject stronger isolation levels; READ COMMITTED
                    // can keep a transaction open but must use a new snapshot on each statement.
                    for (var role : List.of(source, authority)) {
                        String observationSql = role == source ? rows : authorityCall;
                        role.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                        assertV111NonReadCommittedRejected(role, observationSql);
                        role.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
                        assertV111NonReadCommittedRejected(role, observationSql);
                    }
                    source.setAutoCommit(false);
                    authority.setAutoCommit(false);
                    owner.setAutoCommit(false);
                    try {
                        execute(owner, "UPDATE public.platform_erasure_policy_v102 SET chat_allowed=false,version=version+1 WHERE singleton");
                        assertEquals(1L, number(source, rows), "Uncommitted policy must not leak");
                        assertEquals(1L, number(authority, "SELECT count(*) FROM (" + authorityCall + ") a"));
                        owner.commit();
                        assertEquals(0L, number(source, rows), "Same READ COMMITTED transaction must see committed policy");
                        assertEquals(0L, number(authority, "SELECT count(*) FROM (" + authorityCall + ") a"));
                    } finally {
                        owner.rollback();
                        owner.setAutoCommit(true);
                        source.rollback();
                        source.setAutoCommit(true);
                        authority.rollback();
                        authority.setAutoCommit(true);
                    }
                    execute(owner, "UPDATE public.platform_erasure_policy_v102 SET chat_allowed=true,version=version+1 WHERE singleton");
                    var afterPolicy = authorityReader.observe(REQUEST, ORG, LEGAL_B).orElseThrow();
                    assertTrue(afterPolicy.policyVersion() > baseline.policyVersion());
                    assertTrue(afterPolicy.authorityEpoch() > baseline.authorityEpoch());
                    assertFalse(afterPolicy.matches(originalBinding, baseline.holdRevision(), afterPolicy.observedAt()));
                    var policyBinding = v111ObservationBinding(afterPolicy);
                    assertTrue(afterPolicy.matches(policyBinding, afterPolicy.holdRevision(), afterPolicy.observedAt()));
                    assertEquals(1L, number(source, rows));
                    System.out.println("V111 CONCURRENCY POLICY PASS: uncommitted hidden; committed visible in READ COMMITTED; stale isolation rejected");

                    // A valid Inventory observation is deliberately not an independent approval.
                    owner.setAutoCommit(false);
                    try {
                        execute(owner, grantEvent(grant, LEGAL_B, operator, "REVOKED"));
                        assertEquals(grant, authorityReader.observe(REQUEST, ORG, LEGAL_B).orElseThrow().grantId());
                        assertEquals(1L, number(source, rows));
                        owner.commit();
                    } finally {
                        owner.rollback();
                        owner.setAutoCommit(true);
                    }
                    assertV111Parallel(url, login, authorityReader, rows, false, true);
                    UUID renewed = UUID.randomUUID();
                    execute(owner, grantEvent(renewed, LEGAL_B, operator, "GRANTED"));
                    var afterGrant = authorityReader.observe(REQUEST, ORG, LEGAL_B).orElseThrow();
                    assertEquals(renewed, afterGrant.grantId());
                    assertTrue(afterGrant.grantRevision() > afterPolicy.grantRevision());
                    assertTrue(afterGrant.authorityEpoch() > afterPolicy.authorityEpoch());
                    assertFalse(afterGrant.matches(policyBinding, afterPolicy.holdRevision(), afterGrant.observedAt()));
                    var grantBinding = v111ObservationBinding(afterGrant);
                    assertTrue(afterGrant.matches(grantBinding, afterGrant.holdRevision(), afterGrant.observedAt()));
                    System.out.println("V111 CONCURRENCY AUTHORITY PASS: revocation commit; inventory asymmetry; new grant generation");

                    String hold = "INSERT INTO public.chat_retention_holds_v86(id,chat_id,organization_id,reason_code) VALUES("
                        + lit(HOLD) + "," + lit(CHAT) + "," + lit(ORG) + ",'LEGAL_REQUEST')";
                    owner.setAutoCommit(false);
                    try {
                        execute(owner, hold);
                        assertEquals(1L, number(source, rows));
                        assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isPresent());
                        owner.rollback();
                    } finally {
                        owner.rollback();
                        owner.setAutoCommit(true);
                    }
                    assertEquals(0L, number(owner, "SELECT count(*) FROM public.chat_retention_holds_v86 WHERE id=" + lit(HOLD)));
                    assertEquals(afterGrant.allHoldsEpoch(), authorityReader.observe(REQUEST, ORG, LEGAL_B).orElseThrow().allHoldsEpoch());
                    assertEquals(1L, number(source, rows));
                    owner.setAutoCommit(false);
                    try {
                        execute(owner, hold);
                        assertEquals(1L, number(source, rows));
                        assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isPresent());
                        owner.commit();
                    } finally {
                        owner.rollback();
                        owner.setAutoCommit(true);
                    }
                    assertV111Parallel(url, login, authorityReader, rows, false, false);
                    try (var opA = connect(url, OPERATOR_A); var opB = connect(url, OPERATOR_B)) {
                        for (var op : List.of(opA, opB)) {
                            execute(op, "SELECT public.chat_operator_approve_v86('RELEASE_HOLD'," + lit(HOLD) + ",'V111-RACE-HOLD')");
                        }
                        execute(opA, "SELECT public.chat_operator_release_hold_v86(" + lit(HOLD) + ",'V111-RACE-HOLD')");
                    }
                    var afterHold = authorityReader.observe(REQUEST, ORG, LEGAL_B).orElseThrow();
                    assertTrue(afterHold.allHoldsEpoch() > afterGrant.allHoldsEpoch());
                    assertFalse(afterHold.matches(grantBinding, afterGrant.holdRevision(), afterHold.observedAt()));
                    assertEquals(1L, number(source, rows));
                    System.out.println("V111 CONCURRENCY HOLD PASS: rollback invisible; commit denies both; two-person release changes epoch");

                    // Real lock timeout on the exact inventory source, then reuse the same
                    // autocommit JDBC connection. No failure may be interpreted as an empty result.
                    owner.setAutoCommit(false);
                    try {
                        execute(owner, "LOCK TABLE public.chat_messages IN ACCESS EXCLUSIVE MODE");
                        execute(source, "SET lock_timeout='500ms'");
                        denied(source, "55P03", rows);
                    } finally {
                        owner.rollback();
                        owner.setAutoCommit(true);
                        execute(source, "RESET lock_timeout");
                    }
                    assertEquals(1L, number(source, rows));
                    verifyV111Deadlock(url);
                    assertV111Parallel(url, login, authorityReader, rows, true, true);
                    System.out.println("V111 CONCURRENCY LOCK PASS: source lock timeout; same connection recovered; exactly one deadlock victim");

                    // Archived inventory is frozen; legitimate restore permits a new message,
                    // but the old approved request must never silently expand to the new scope.
                    UUID added = UUID.randomUUID();
                    String insert = "INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,client_request_id,created_at,status,usage_status,pricing_status) VALUES ("
                        + lit(added) + "," + lit(CHAT) + "," + lit(ORG)
                        + ",'USER','new-scope-fixture',gen_random_uuid(),transaction_timestamp(),'COMPLETED','NOT_APPLICABLE','NOT_APPLICABLE')";
                    denied(owner, "23514", insert);
                    app.setAutoCommit(false);
                    try {
                        execute(app, "UPDATE public.chat_sessions SET archived_at=NULL,archived_by_user_id=NULL,version=version+1 WHERE id=" + lit(CHAT));
                        assertEquals(1L, number(source, rows));
                        assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isPresent());
                        app.commit();
                    } finally {
                        app.rollback();
                        app.setAutoCommit(true);
                    }
                    assertEquals(0L, number(source, rows));
                    assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                    execute(owner, insert);
                    execute(app, "UPDATE public.chat_sessions SET archived_at=transaction_timestamp(),archived_by_user_id=" + lit(OWNER) + ",version=version+1 WHERE id=" + lit(CHAT));
                    assertEquals(2L, number(owner, "SELECT count(*) FROM public.chat_messages WHERE session_id=" + lit(CHAT)));
                    assertTrue(flag(owner, "SELECT c.version>r.expected_resource_version FROM public.chat_sessions c JOIN public.erasure_requests_v103 r ON r.resource_id=c.id WHERE r.id=" + lit(REQUEST)));
                    assertV111Parallel(url, login, authorityReader, rows, false, false);
                    String routine = "public.observe_execution_inventory_v111(uuid,uuid)";
                    String definition = text(owner, "SELECT pg_get_functiondef('" + routine + "'::regprocedure)");
                    String versionPredicate = "AND c.version=r.expected_resource_version";
                    assertEquals(1, definition.split(java.util.regex.Pattern.quote(versionPredicate), -1).length - 1);
                    String currentIds = text(owner, "SELECT array_agg(id ORDER BY id)::text FROM public.chat_messages WHERE session_id=" + lit(CHAT));
                    try {
                        execute(owner, definition.replace(versionPredicate, ""));
                        assertEquals(1L, number(source, rows), "Removing version binding must expose the stale request");
                        assertEquals(currentIds, text(source, "SELECT message_ids::text FROM " + call));
                        assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                    } finally {
                        execute(owner, definition);
                    }
                    assertEquals(0L, number(source, rows));
                    assertEquals(definition, text(owner, "SELECT pg_get_functiondef('" + routine + "'::regprocedure)"));
                    System.out.println("V111 RESOURCE VERSION MUTATION PASS: stale archived scope exposed by mutant; exact function restored; original denies");
                    assertEquals("V106 test content", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
                    assertEquals("new-scope-fixture", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(added)));
                    assertEquals(0L, number(owner, "SELECT count(*) FROM public.erasure_execution_permits_v106"));
                    assertEquals(0L, number(owner, "SELECT count(*) FROM public.chat_erasure_operations_v86"));
                    System.out.println("V111 CONCURRENCY INVENTORY PASS: archived write denied; restore and rearchive invalidate old scope; no permit or deletion");
                } finally {
                    execute(root, "ALTER ROLE " + login + " NOLOGIN PASSWORD NULL");
                }
            }
            migrate(url);
        }
        System.out.println("V111 CONCURRENCY PASS: 5 parallel batches of 4 clients; policy, authority, hold, timeout, deadlock and inventory drift");
    }

    private static void assertV111NonReadCommittedRejected(Connection role, String sql) throws SQLException {
        role.setAutoCommit(false);
        try {
            denied(role, "23514", sql);
        } finally {
            role.rollback();
            role.setAutoCommit(true);
            role.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        }
    }

    /** Synthetic comparison binding only: no signature, permit issuance or execution. */
    private static ChatExecutionPermitVerifier.Binding v111ObservationBinding(ChatExecutionAuthorityReader.Observation a) {
        var scope = new ru.safeai.gateway.erasure.ChatExecutionFrozenManifest.Scope(UUID.randomUUID(),
            a.requestId(), a.organizationId(), a.ownerId(), a.chatId(), a.caseVersion(), a.resourceVersion(), a.intakeDigest());
        var manifest = new ru.safeai.gateway.erasure.ChatExecutionFrozenManifest(scope, List.of(MESSAGE), List.of());
        return new ChatExecutionPermitVerifier.Binding(a.requestId(), a.organizationId(), a.ownerId(), a.chatId(),
            a.reviewerId(), a.approverId(), a.caseVersion(), a.resourceVersion(), a.reviewVersion(),
            a.ownerTokenVersion(), a.reviewerTokenVersion(), a.approverTokenVersion(), a.organizationAuthVersion(),
            a.policyVersion(), a.authorityEpoch(), a.allHoldsEpoch(), a.intakeDigest(), manifest.digest(),
            UUID.randomUUID(), scope.manifestRef(), UUID.randomUUID());
    }

    private static void assertV111Parallel(String url, String login, ChatExecutionAuthorityReader reader,
            String rows, boolean authorityExpected, boolean inventoryExpected) throws Exception {
        var ready = new CountDownLatch(4);
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            try {
                for (int i = 0; i < 4; i++) {
                    tasks.add(pool.submit(() -> {
                        try (var source = connect(url, login)) {
                            execute(source, "SET statement_timeout='5s'");
                            ready.countDown();
                            assertTrue(go.await(10, TimeUnit.SECONDS));
                            assertEquals(authorityExpected, reader.observe(REQUEST, ORG, LEGAL_B).isPresent());
                            assertEquals(inventoryExpected ? 1L : 0L, number(source, rows));
                            return null;
                        }
                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS), "All four independent clients must be ready");
                go.countDown();
                for (var task : tasks) task.get(15, TimeUnit.SECONDS);
            } finally {
                go.countDown();
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
            }
        }
    }

    private static void verifyV111Deadlock(String url) throws Exception {
        String lockA = "SELECT id FROM public.users WHERE id=" + lit(OWNER) + " FOR UPDATE";
        String lockB = "SELECT id FROM public.users WHERE id=" + lit(LEGAL_A) + " FOR UPDATE";
        try (var first = connect(url, MIGRATOR); var second = connect(url, MIGRATOR);
                var observer = connect(url, MIGRATOR); var pool = Executors.newSingleThreadExecutor()) {
            long pid = number(second, "SELECT pg_backend_pid()");
            first.setAutoCommit(false);
            second.setAutoCommit(false);
            try {
                for (var c : List.of(first, second)) {
                    execute(c, "SET LOCAL lock_timeout='8s'");
                    execute(c, "SET LOCAL statement_timeout='10s'");
                }
                execute(first, lockA);
                execute(second, lockB);
                var task = pool.submit(() -> {
                    try {
                        return v111DeadlockOutcome(second, lockA);
                    } finally {
                        second.rollback();
                    }
                });
                int firstVictim;
                try {
                    awaitLock(observer, pid);
                    firstVictim = v111DeadlockOutcome(first, lockB);
                } finally {
                    first.rollback();
                }
                assertEquals(1, firstVictim + task.get(15, TimeUnit.SECONDS));
            } finally {
                first.rollback();
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
                second.rollback();
            }
            first.setAutoCommit(true);
            second.setAutoCommit(true);
            assertEquals(1L, number(first, "SELECT 1"));
            assertEquals(1L, number(second, "SELECT 1"));
        }
    }

    private static int v111DeadlockOutcome(Connection c, String sql) {
        try {
            execute(c, sql);
            return 0;
        } catch (SQLException failure) {
            assertEquals("40P01", failure.getSQLState(), failure.getMessage());
            return 1;
        }
    }

    /** Capture the exact immutable V111 inner query with fixture-only scope literals.
     * EXPLAIN of the outer PL/pgSQL call would show only a Function Scan. The inner plan
     * is diagnostic (not proof of the cached PL/pgSQL plan); the actual source call is
     * independently bounded and checked. No planner GUC is forced. */
    private static void explainHistoricalInventory(Connection owner, int limit, String phase, boolean analyzed) throws SQLException {
        String definition = text(owner, "SELECT pg_get_functiondef('public.observe_execution_inventory_v111(uuid,uuid)'::regprocedure)");
        String marker = "RETURN QUERY";
        int start = definition.indexOf(marker);
        assertTrue(start >= 0 && start == definition.lastIndexOf(marker));
        int end = definition.indexOf(';', start);
        assertTrue(end > start);
        String query = definition.substring(start + marker.length(), end)
            .replace("p_request", lit(REQUEST)).replace("p_org", lit(ORG));
        String options = analyzed ? "ANALYZE, BUFFERS, SETTINGS" : "COSTS, SETTINGS";
        try (var statement = owner.createStatement()) {
            statement.setQueryTimeout(5);
            try (var rs = statement.executeQuery("EXPLAIN (" + options + ") " + query)) {
                System.out.println("V111 RETRIEVAL PLAN: limit=" + limit + ", phase=" + phase);
                int lines = 0;
                while (rs.next()) {
                    System.out.println(rs.getString(1));
                    lines++;
                }
                assertTrue(lines > 0);
            }
        }
    }

    /** Historical plaintext exists only in a disposable V75 fixture. Each run has a real
     * terminal turn, matching message and knowledge base. No production guard is bypassed. */
    private static List<UUID> seedHistoricalRetrievals(Connection c, int limit) throws SQLException {
        assertTrue(c.getAutoCommit());
        c.setAutoCommit(false);
        try {
            execute(c, "INSERT INTO public.organizations(id,name,enabled,created_at,updated_at) VALUES (" + lit(ORG) + ",'V106 migration fixture',true,transaction_timestamp(),transaction_timestamp())");
            for (UUID id : List.of(OWNER, LEGAL_A, LEGAL_B)) {
                insertFixtureUser(c, id);
                try (var statement = c.prepareStatement("""
                    INSERT INTO public.user_roles(user_id, role_id)
                    SELECT ?, id FROM public.roles WHERE name = 'ADMIN'
                    """)) {
                    statement.setObject(1, id);
                    assertEquals(1, statement.executeUpdate(), "Exactly one ADMIN role must be assigned");
                }
            }
            execute(c, "INSERT INTO public.chat_sessions(id,organization_id,user_id,title,title_source,created_at,updated_at,version) VALUES (" + lit(CHAT) + "," + lit(ORG) + "," + lit(OWNER) + ",'V106 chat','USER',transaction_timestamp(),transaction_timestamp(),0)");
            UUID base = UUID.randomUUID();
            execute(c, "INSERT INTO public.knowledge_bases(id,organization_id,name,visibility,created_by_user_id) VALUES ("
                + lit(base) + "," + lit(ORG) + ",'historical-fixture','ORGANIZATION'," + lit(OWNER) + ")");
            try (var st = c.prepareStatement("""
                INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,client_request_id,
                    created_at,status,usage_status,pricing_status)
                SELECT gen_random_uuid(),?,?,'USER','[СОДЕРЖИМОЕ УДАЛЕНО]',gen_random_uuid(),
                    transaction_timestamp(),'COMPLETED','NOT_APPLICABLE','NOT_APPLICABLE'
                FROM generate_series(1,?)
                """)) {
                st.setObject(1, CHAT);
                st.setObject(2, ORG);
                st.setInt(3, limit + 1);
                st.setQueryTimeout(120);
                assertEquals(limit + 1, st.executeUpdate());
            }
            try (var st = c.prepareStatement("""
                INSERT INTO public.chat_turns(id,session_id,organization_id,user_id,client_request_id,
                    request_content_hash,provider_operation_id,user_message_id,state,created_at,updated_at,
                    completed_at,failure_code,knowledge_base_id,knowledge_mode)
                SELECT gen_random_uuid(),session_id,organization_id,?,client_request_id,repeat('a',64),
                    gen_random_uuid(),id,'FAILED',transaction_timestamp(),transaction_timestamp(),
                    transaction_timestamp(),'FIXTURE_FAILED',?,'KNOWLEDGE_ASSISTED'
                FROM public.chat_messages WHERE session_id=?
                """)) {
                st.setObject(1, OWNER);
                st.setObject(2, base);
                st.setObject(3, CHAT);
                st.setQueryTimeout(120);
                assertEquals(limit + 1, st.executeUpdate());
            }
            try (var st = c.prepareStatement("""
                INSERT INTO public.knowledge_retrieval_runs(id,chat_turn_id,organization_id,user_id,
                    knowledge_base_id,query_text,query_sha256,embedding_model,top_k,candidate_limit,rrf_k,
                    started_at,completed_at)
                SELECT gen_random_uuid(),id,organization_id,user_id,knowledge_base_id,
                    CASE WHEN row_number() OVER (ORDER BY id)=1 THEN '[REDACTED:SHA256_ONLY]'
                        ELSE 'historical-fixture' END,
                    repeat('b',64),'fixture-embedding',1,1,60,transaction_timestamp(),transaction_timestamp()
                FROM public.chat_turns WHERE session_id=?
                """)) {
                st.setObject(1, CHAT);
                st.setQueryTimeout(120);
                assertEquals(limit + 1, st.executeUpdate());
            }
            var expected = new java.util.ArrayList<UUID>();
            try (var st = c.createStatement(); var rs = st.executeQuery("SELECT id FROM public.knowledge_retrieval_runs "
                    + "WHERE query_text='historical-fixture' ORDER BY id")) {
                while (rs.next()) expected.add(rs.getObject(1, UUID.class));
            }
            assertEquals(limit, expected.size());
            c.commit();
            return List.copyOf(expected);
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
    }

    private static void seedHistoricalCase(Connection c) throws SQLException {
        assertTrue(c.getAutoCommit());
        c.setAutoCommit(false);
        try {
            execute(c, "UPDATE public.chat_sessions SET archived_at=transaction_timestamp(),archived_by_user_id=" + lit(OWNER) + ",version=version+1 WHERE id=" + lit(CHAT));
            execute(c, "INSERT INTO public.erasure_previews_v103(id,organization_id,requester_user_id,resource_type,resource_id,operation,scope,resource_version,preview_digest,expires_at) SELECT " + lit(PREVIEW) + "," + lit(ORG) + "," + lit(OWNER) + ",'CHAT',id,'REDACT_CONTENT','FULL_CHAT_CONTENT',version,repeat('a',64),transaction_timestamp()+interval '10 minutes' FROM public.chat_sessions WHERE id=" + lit(CHAT));
            execute(c, "INSERT INTO public.erasure_requests_v103(id,organization_id,requested_by_user_id,resource_type,resource_id,operation,scope,reason_code,preview_id,preview_digest,expected_resource_version,idempotency_key,request_digest) SELECT " + lit(REQUEST) + ",organization_id,requester_user_id,resource_type,resource_id,operation,scope,'SELF_REQUEST',id,preview_digest,resource_version,'v106-draft-fixture',repeat('b',64) FROM public.erasure_previews_v103 WHERE id=" + lit(PREVIEW));
            execute(c, "INSERT INTO public.erasure_request_events_v103(id,request_id,organization_id,actor_user_id,event_type,version) VALUES(gen_random_uuid()," + lit(REQUEST) + "," + lit(ORG) + "," + lit(OWNER) + ",'DRAFT_CREATED',0)");
            execute(c, "UPDATE public.erasure_requests_v103 SET state='SUBMITTED',version=1,submitted_at=transaction_timestamp(),updated_at=transaction_timestamp(),submit_key='v106-submit-fixture' WHERE id=" + lit(REQUEST));
            execute(c, "INSERT INTO public.erasure_request_events_v103(id,request_id,organization_id,actor_user_id,event_type,version) VALUES(gen_random_uuid()," + lit(REQUEST) + "," + lit(ORG) + "," + lit(OWNER) + ",'SUBMITTED',1)");
            c.commit();
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
    }

    /** Each committed ACL change is observed through the same already-open source login. */
    private static void verifyV111Hardening(Connection root, Connection owner, Connection source,
            String login, String sql) throws SQLException {
        String count = "SELECT count(*) FROM (" + sql + ") observed";
        assertEquals(1L, number(source, count));
        for (String[] change : new String[][] {
            {"ALTER ROLE " + login + " NOLOGIN", "ALTER ROLE " + login + " LOGIN"},
            {"ALTER ROLE " + login + " VALID UNTIL '2000-01-01 UTC'", "ALTER ROLE " + login + " VALID UNTIL 'infinity'"},
            {"GRANT CONNECT ON DATABASE " + DB + " TO " + login + " WITH GRANT OPTION",
                "REVOKE GRANT OPTION FOR CONNECT ON DATABASE " + DB + " FROM " + login},
            {"GRANT USAGE ON SCHEMA public TO " + login + " WITH GRANT OPTION",
                "REVOKE GRANT OPTION FOR USAGE ON SCHEMA public FROM " + login},
            {"CREATE SCHEMA inventory_probe AUTHORIZATION " + login, "DROP SCHEMA inventory_probe"},
            {"ALTER DEFAULT PRIVILEGES FOR ROLE safeai_migrator GRANT SELECT ON TABLES TO " + login,
                "ALTER DEFAULT PRIVILEGES FOR ROLE safeai_migrator REVOKE SELECT ON TABLES FROM " + login},
            {"GRANT pg_read_all_data TO " + login, "REVOKE pg_read_all_data FROM " + login}
        }) {
            execute(root, change[0]);
            try {
                denied(source, "42501", sql);
            } finally {
                execute(root, change[1]);
            }
            assertEquals(1L, number(source, count), change[1]);
        }
        execute(root, "CREATE SCHEMA inventory_probe");
        try {
            execute(root, "CREATE TABLE inventory_probe.secret(id int)");
            execute(root, "CREATE SEQUENCE inventory_probe.seq");
            execute(root, "CREATE FUNCTION inventory_probe.probe() RETURNS int LANGUAGE sql AS 'SELECT 1'");
            execute(root, "REVOKE ALL ON FUNCTION inventory_probe.probe() FROM PUBLIC");
            for (String[] change : new String[][] {
                {"GRANT USAGE ON SCHEMA inventory_probe TO " + login, "REVOKE USAGE ON SCHEMA inventory_probe FROM " + login},
                {"GRANT SELECT(id) ON inventory_probe.secret TO " + login, "REVOKE SELECT(id) ON inventory_probe.secret FROM " + login},
                {"GRANT USAGE ON SEQUENCE inventory_probe.seq TO " + login, "REVOKE USAGE ON SEQUENCE inventory_probe.seq FROM " + login},
                {"GRANT EXECUTE ON FUNCTION inventory_probe.probe() TO PUBLIC", "REVOKE EXECUTE ON FUNCTION inventory_probe.probe() FROM PUBLIC"}
            }) {
                execute(root, change[0]);
                try {
                    denied(source, "42501", sql);
                } finally {
                    execute(root, change[1]);
                }
                assertEquals(1L, number(source, count), change[1]);
            }
        } finally {
            execute(root, "DROP SCHEMA inventory_probe CASCADE");
        }
        String routine = "public.observe_execution_inventory_v111(uuid,uuid)";
        execute(owner, "GRANT EXECUTE ON FUNCTION " + routine + " TO safeai_app");
        try {
            denied(source, "42501", sql);
        } finally {
            execute(owner, "REVOKE EXECUTE ON FUNCTION " + routine + " FROM safeai_app");
        }
        assertEquals(1L, number(source, count));
        // Mutation is confined to this disposable database; restore the exact definition even on failure.
        String definition = text(owner, "SELECT pg_get_functiondef('" + routine + "'::regprocedure)");
        String predicate = "r.id=p_request AND r.organization_id=p_org";
        assertEquals(1, definition.split(java.util.regex.Pattern.quote(predicate), -1).length - 1);
        String wrongOrg = "SELECT count(*) FROM public.observe_execution_inventory_v111("
            + lit(REQUEST) + "," + lit(UUID.randomUUID()) + ")";
        assertEquals(0L, number(source, wrongOrg));
        try {
            // Organization is bound by multiple independent predicates. Removing just
            // the first predicate is an equivalent mutant for this fixture. Mutate
            // the entire caller-organization binding, not the redundant single check.
            int where = definition.indexOf("WHERE " + predicate);
            assertTrue(where >= 0);
            String tail = definition.substring(where);
            assertEquals(6, tail.split(java.util.regex.Pattern.quote("p_org"), -1).length - 1);
            execute(owner, definition.substring(0, where) + tail.replace("p_org", "r.organization_id"));
            assertEquals(1L, number(source, wrongOrg), "Composite tenant-binding mutation must violate the invariant");
        } finally {
            execute(owner, definition);
        }
        assertEquals(0L, number(source, wrongOrg));
        assertEquals(1L, number(source, count));
        System.out.println("V111 HARDENING PASS: 12 ACL mutations; tenant predicate killed");
    }

    /** Launch a different JVM and a second, disposable PostgreSQL. No Backend JAR or
     * privileged Backend credentials are passed to the child. The only cross-process
     * mutation is an explicit test fixture hold after the real receipt was committed. */
    private static void runV111TwoDatabaseAcceptance(PostgreSQLContainer pg, Connection root,
            Connection owner, ru.safeai.gateway.erasure.ChatExecutionFrozenManifest manifest) throws Exception {
        assertTrue(List.of("localhost", "127.0.0.1").contains(pg.getHost()), "Local disposable Docker required");
        String backendUrl = "jdbc:postgresql://127.0.0.1:" + pg.getMappedPort(5432) + "/" + DB;
        var grant = UUID.randomUUID();
        execute(owner, grantEvent(grant, LEGAL_B, UUID.randomUUID(), "GRANTED").replace("10 minutes", "30 minutes"));
        String authorityPassword = UUID.randomUUID().toString();
        String inventoryPassword = UUID.randomUUID().toString();
        execute(root, "ALTER ROLE safeai_erasure_authority_source LOGIN PASSWORD '" + authorityPassword + "'");
        execute(root, "ALTER ROLE safeai_erasure_inventory_source LOGIN PASSWORD '" + inventoryPassword + "'");
        var authorityReader = new ChatExecutionAuthorityReader(new DriverManagerDataSource(backendUrl,
            "safeai_erasure_authority_source", authorityPassword));
        var sourceData = new DriverManagerDataSource(backendUrl, "safeai_erasure_inventory_source", inventoryPassword);
        try (var source = sourceData.getConnection()) {
            String sql = "SELECT count(*) FROM public.observe_execution_inventory_v111(" + lit(REQUEST) + "," + lit(ORG) + ")";
            assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isPresent());
            assertEquals(1L, number(source, sql));
            for (UUID[] scope : new UUID[][] {{UUID.randomUUID(), ORG}, {REQUEST, UUID.randomUUID()}}) {
                assertTrue(authorityReader.observe(scope[0], scope[1], LEGAL_B).isEmpty());
                assertEquals(0L, number(source, "SELECT count(*) FROM public.observe_execution_inventory_v111("
                    + lit(scope[0]) + "," + lit(scope[1]) + ")"));
            }
            // Inventory deliberately does not authorize the independent approver.
            assertTrue(authorityReader.observe(REQUEST, ORG, OWNER).isEmpty());
            assertEquals(1L, number(source, sql));
            // Policy drift is committed by the fixture owner, then read through the
            // independent logins. A stale snapshot must never authorize a later call.
            execute(owner, "UPDATE public.platform_erasure_policy_v102 SET chat_allowed=false,version=version+1 WHERE singleton");
            try {
                assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                assertEquals(0L, number(source, sql));
                String definition = text(owner, "SELECT pg_get_functiondef('public.observe_execution_inventory_v111(uuid,uuid)'::regprocedure)");
                String predicate = "AND p.chat_allowed";
                assertEquals(1, definition.split(java.util.regex.Pattern.quote(predicate), -1).length - 1);
                try {
                    execute(owner, definition.replace(predicate, ""));
                    assertEquals(1L, number(source, sql), "Policy mutation must violate the invariant");
                    assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                } finally {
                    execute(owner, definition);
                }
                assertEquals(0L, number(source, sql));
            } finally {
                execute(owner, "UPDATE public.platform_erasure_policy_v102 SET chat_allowed=true,version=version+1 WHERE singleton");
            }
            assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isPresent());
            assertEquals(1L, number(source, sql));
            System.out.println("V111 POLICY DRIFT PASS: both sources deny; policy predicate killed; restored");
        }
        var authority = authorityReader.observe(REQUEST, ORG, LEGAL_B).orElseThrow();
        assertEquals(grant, authority.grantId());
        // A database dump is not a trusted checkpoint. Keep the fixture checkpoint
        // outside both restored databases and never use it to issue a real PERMIT.
        String oldBackendCheckpoint = backendRestoreCheckpoint(owner);
        backupBackend(pg, "old");
        assertEquals(oldBackendCheckpoint, backendRestoreCheckpoint(owner));
        var fixture = Files.createTempDirectory("safeai-v111-e2e-");
        Process process = null;
        try {
            var values = new java.util.Properties();
            values.setProperty("backendUrl", backendUrl);
            values.setProperty("request", REQUEST.toString());
            values.setProperty("org", ORG.toString());
            values.setProperty("owner", OWNER.toString());
            values.setProperty("approver", LEGAL_B.toString());
            values.setProperty("reviewer", LEGAL_A.toString());
            values.setProperty("chat", CHAT.toString());
            values.setProperty("caseVersion", Long.toString(authority.caseVersion()));
            values.setProperty("resourceVersion", Long.toString(authority.resourceVersion()));
            values.setProperty("reviewVersion", Long.toString(authority.reviewVersion()));
            values.setProperty("holdRevision", Long.toString(authority.holdRevision()));
            values.setProperty("ownerTokenVersion", Long.toString(authority.ownerTokenVersion()));
            values.setProperty("reviewerTokenVersion", Long.toString(authority.reviewerTokenVersion()));
            values.setProperty("approverTokenVersion", Long.toString(authority.approverTokenVersion()));
            values.setProperty("orgVersion", Long.toString(authority.organizationAuthVersion()));
            values.setProperty("policyVersion", Long.toString(authority.policyVersion()));
            values.setProperty("authorityEpoch", Long.toString(authority.authorityEpoch()));
            values.setProperty("allHoldsEpoch", Long.toString(authority.allHoldsEpoch()));
            values.setProperty("intakeDigest", authority.intakeDigest());
            values.setProperty("manifestDigest", manifest.digest());
            // The launcher derives each expected manifest from the frozen Backend inventory.
            // The coordinator independently recomputes it through the V111 source login.
            for (int scenario : List.of(10, 11, 12)) {
                values.setProperty("liveManifest" + scenario, freezeLiveManifest(manifest, scenario).digest());
            }
            values.setProperty("manifestRef", manifest.scope().manifestRef().toString());
            values.setProperty("grant", grant.toString());
            values.setProperty("grantRevision", Long.toString(authority.grantRevision()));
            values.setProperty("grantExpires", authority.grantExpiresAt().toString());
            var input = fixture.resolve("fixture.properties");
            try (var out = Files.newOutputStream(input)) { values.store(out, "Disposable metadata only"); }
            var runner = java.nio.file.Path.of("../attestation-service/test_inventory_v111_e2e.py").toAbsolutePath().normalize();
            if (!Files.isRegularFile(runner)) {
                runner = java.nio.file.Path.of("attestation-service/test_inventory_v111_e2e.py").toAbsolutePath().normalize();
            }
            assertTrue(Files.isRegularFile(runner), "Missing mandatory Attestation two-database runner");
            var driver = java.nio.file.Path.of(org.postgresql.Driver.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            var log = fixture.resolve("acceptance.log");
            var builder = new ProcessBuilder("python3", runner.toString(), input.toString(), driver.toString(), System.getProperty("java.home"));
            builder.environment().put("SAFEAI_V111_AUTHORITY_PASSWORD", authorityPassword);
            builder.environment().put("SAFEAI_V111_INVENTORY_PASSWORD", inventoryPassword);
            process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(16);
            boolean mutated = false;
            String witnessAnchor = null;
            String latestBackendCheckpoint = null;
            List<String> measured = List.of();
            while (process.isAlive()) {
                if (Files.exists(fixture.resolve("mutate-ready")) && !mutated) {
                    execute(owner, "INSERT INTO public.chat_retention_holds_v86(id,chat_id,organization_id,reason_code) VALUES("
                        + lit(HOLD) + "," + lit(CHAT) + "," + lit(ORG) + ",'LEGAL_REQUEST')");
                    Files.createFile(fixture.resolve("mutate-done"));
                    mutated = true;
                }
                if (witnessAnchor == null && Files.exists(fixture.resolve("witness-ready"))) {
                    assertTrue(mutated, "Witness requested before hold");
                    measured = Files.readAllLines(fixture.resolve("witness-source"));
                    assertEquals(2, measured.size());
                    assertTrue(measured.stream().allMatch(value -> value.matches("[0-9a-f]{64}")));
                    assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                    try (var source = sourceData.getConnection()) {
                        String sql = "SELECT count(*) FROM public.observe_execution_inventory_v111(" + lit(REQUEST) + "," + lit(ORG) + ")";
                        assertEquals(0L, number(source, sql));
                        String definition = text(owner, "SELECT pg_get_functiondef('public.observe_execution_inventory_v111(uuid,uuid)'::regprocedure)");
                        String predicate = "AND NOT EXISTS (SELECT FROM public.chat_retention_holds_v86 h WHERE h.chat_id=c.id AND h.organization_id=p_org AND h.released_at IS NULL)";
                        assertEquals(1, definition.split(java.util.regex.Pattern.quote(predicate), -1).length - 1);
                        try {
                            execute(owner, definition.replace(predicate, ""));
                            assertEquals(1L, number(source, sql), "Legal hold mutation must violate the invariant");
                            assertTrue(authorityReader.observe(REQUEST, ORG, LEGAL_B).isEmpty());
                        } finally {
                            execute(owner, definition);
                        }
                        assertEquals(0L, number(source, sql));
                    }
                    System.out.println("V111 DIFFERENTIAL PASS: valid, wrong-request, wrong-org, approver-asymmetry, legal-hold; hold predicate killed");
                    // Consumption is complete. Exercise the hold alone before revocation.
                    execute(owner, grantEvent(grant, LEGAL_B, UUID.randomUUID(), "REVOKED"));
                    latestBackendCheckpoint = backendRestoreCheckpoint(owner);
                    assertNotEquals(oldBackendCheckpoint, latestBackendCheckpoint);
                    witnessAnchor = restoreWitness(fixture, "prepare", oldBackendCheckpoint, measured.get(0),
                        latestBackendCheckpoint, measured.get(1), null);
                    assertTrue(witnessAnchor.matches("[0-9a-f]{88} [0-9a-f]{88} [0-9a-f]{64}"));
                    assertEquals(latestBackendCheckpoint, backendRestoreCheckpoint(owner));
                    Files.createFile(fixture.resolve("witness-published"));
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new AssertionError("Two-database acceptance timed out");
                // Until the file handshake is complete, periodically inspect its marker.
                // Afterwards block on actual process exit, bounded by the same deadline.
                long wait = witnessAnchor != null ? remaining : Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50));
                process.waitFor(wait, TimeUnit.NANOSECONDS);
            }
            String report = Files.readString(log).replace(authorityPassword, "[REDACTED]").replace(inventoryPassword, "[REDACTED]");
            assertEquals(0, process.exitValue(), report);
            assertTrue(mutated, "Missing real hold after consumption");
            assertNotNull(witnessAnchor, "Missing independent pre-restore witness anchor");
            assertEquals(latestBackendCheckpoint, backendRestoreCheckpoint(owner));
            for (String marker : List.of("valid 1|1|1", "wrong-manifest 0|0|0", "login-denied 0|0|0", "post-consumption-hold 1|1|1",
                    "trust-invalid-signature 0|0|0", "trust-stale-snapshot 0|0|0",
                    "trust-pre-consumption-rotation 0|0|0", "trust-post-consumption-rotation 1|1|1",
                    "concurrent-replay 1|1|1", "crash-recovery 1|1|1")) {
                assertTrue(report.contains("V111 TWO DB RECONCILIATION PASS: " + marker), report);
            }
            assertTrue(report.contains("V111 TWO DB CRYPTO EVIDENCE PASS: 3 isolated signer JVMs; strict receipt binding; tamper denied; no PERMIT"), report);
            assertTrue(report.contains("V111 TWO DB CRASH RECOVERY PASS: JVM halt 73 after commit; separate restart; SQLSTATE 23505; exact ledger unchanged"), report);
            assertTrue(report.contains("V111 TWO DB ACCEPTANCE PASS: 10 cases; signed Trust with external lab pin; synthetic step-up events; no PERMIT"), report);
            backupBackend(pg, "latest");
            assertEquals(latestBackendCheckpoint, backendRestoreCheckpoint(owner));
            String restoredOld = restoreBackend(pg, root, "old", oldBackendCheckpoint,
                authorityPassword, inventoryPassword, true);
            String restoredLatest = restoreBackend(pg, root, "latest", latestBackendCheckpoint,
                authorityPassword, inventoryPassword, false);
            verifyCorruptedBackendBackup(pg, root);
            assertEquals(latestBackendCheckpoint, backendRestoreCheckpoint(owner), "Source database must be unchanged by restores");
            var checkpoint = java.util.regex.Pattern.compile(
                "(?m)^V111 RESTORE ATTESTATION CHECKPOINT: expected=([0-9a-f]{64}) old=([0-9a-f]{64}) latest=([0-9a-f]{64})$").matcher(report);
            assertTrue(checkpoint.find(), "Missing verified Attestation restore checkpoints");
            String expectedAttestation = checkpoint.group(1), oldAttestation = checkpoint.group(2), latestAttestation = checkpoint.group(3);
            assertFalse(checkpoint.find(), "Duplicate Attestation restore checkpoints");
            assertNotEquals(oldAttestation, latestAttestation);
            assertEquals(expectedAttestation, latestAttestation);
            assertTrue(restoreCheckpointMatches(latestBackendCheckpoint, expectedAttestation, restoredLatest, latestAttestation));
            assertFalse(restoreCheckpointMatches(latestBackendCheckpoint, expectedAttestation, restoredOld, latestAttestation));
            assertFalse(restoreCheckpointMatches(latestBackendCheckpoint, expectedAttestation, restoredLatest, oldAttestation));
            assertFalse(restoreCheckpointMatches(latestBackendCheckpoint, expectedAttestation, restoredOld, oldAttestation));
            assertFalse(restoreCheckpointMatches(latestBackendCheckpoint, expectedAttestation, null, latestAttestation));
            assertFalse(restoreCheckpointMatches(latestBackendCheckpoint, expectedAttestation, restoredLatest, null));
            System.out.println("V111 RESTORE BACKEND PASS: old and latest dumps; exact history and evidence; source ACL; revoked grant and hold");
            System.out.println("V111 RESTORE CORRUPTION PASS: truncated Backend archive rejected; no restored history");
            System.out.println("V111 RESTORE PAIR PASS: latest pair matches external lab checkpoint; three stale combinations and missing evidence blocked");
            assertEquals(measured, List.of(oldAttestation, latestAttestation));
            String evidence = restoreWitness(fixture, "verify", restoredOld, oldAttestation,
                restoredLatest, latestAttestation, witnessAnchor);
            assertEquals("V111 TWO DB WITNESS RESTORE PASS: latest verified; stale, mixed and joint rollback denied; no PERMIT", evidence);
            System.out.println(evidence);
            System.out.print(report);
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
            execute(root, "ALTER ROLE safeai_erasure_authority_source NOLOGIN PASSWORD NULL");
            try (var paths = Files.walk(fixture)) {
                for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static ru.safeai.gateway.erasure.ChatExecutionFrozenManifest freezeLiveManifest(
            ru.safeai.gateway.erasure.ChatExecutionFrozenManifest manifest, int scenario) {
        var original = manifest.scope();
        var ref = new UUID(0, 50000L + 100L * scenario + 6);
        var scope = new ru.safeai.gateway.erasure.ChatExecutionFrozenManifest.Scope(ref,
            original.requestId(), original.organizationId(), original.ownerId(), original.chatId(),
            original.caseVersion(), original.resourceVersion(), original.intakeDigest());
        return new ru.safeai.gateway.erasure.ChatExecutionFrozenManifest(scope,
            manifest.messageIds(), manifest.retrievalRunIds());
    }

    private static String restoreWitness(java.nio.file.Path fixture, String action, String oldBackend,
                                         String oldAttestation, String backend, String attestation,
                                         String anchor) throws Exception {
        var command = new java.util.ArrayList<>(List.of(
            java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", fixture.resolve("witness-classes").toString(), "ru.safeai.attestation.LabWitnessRestoreIT",
            action, fixture.toString(), oldBackend, oldAttestation, backend, attestation));
        if (anchor != null) command.addAll(List.of(anchor.split(" ")));
        var builder = new ProcessBuilder(command);
        builder.environment().clear();
        var child = builder.start();
        try {
            child.getOutputStream().close();
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "Restore witness timed out");
            String output = new String(child.getInputStream().readNBytes(512), StandardCharsets.US_ASCII);
            assertEquals(0, child.exitValue(), () -> "Restore witness failed during " + action);
            assertTrue(output.endsWith("\n") && output.lines().count() == 1 && output.length() < 512);
            return output.stripTrailing();
        } finally {
            if (child.isAlive()) {
                child.descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
            }
        }
    }

    /** Exact fixture evidence, not a general database checksum or a production trust anchor. */
    private static String backendRestoreCheckpoint(Connection c) throws SQLException {
        execute(c, "SET TIME ZONE 'UTC'");
        return text(c, "SELECT encode(sha256(convert_to(jsonb_build_array(" +
            Stream.of("flyway_schema_history", "erasure_execution_epochs_v106", "erasure_scoped_epochs_v107",
                "erasure_execution_grant_events_v109", "erasure_role_catalog_epoch_v110",
                "chat_retention_holds_v86", "erasure_review_holds_v105", "erasure_requests_v103",
                "erasure_reviews_v105", "erasure_review_events_v105", "chat_sessions", "chat_messages",
                "erasure_execution_permits_v106", "erasure_execution_identifiers_v106", "chat_erasure_operations_v86")
                .map(table -> "(SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text), '[]'::jsonb) FROM public."
                    + table + " t)").collect(java.util.stream.Collectors.joining(",")) + ")::text,'UTF8')),'hex')");
    }

    private static void backupBackend(PostgreSQLContainer pg, String generation) throws Exception {
        assertTrue(List.of("old", "latest").contains(generation));
        var result = pg.execInContainer("timeout", "90s", "sh", "-c", "umask 077; exec \"$@\"", "dump",
            "pg_dump", "--no-password", "--format=custom", "--lock-wait-timeout=5s", "-U", pg.getUsername(),
            "-d", DB, "-f", "/tmp/safeai-v111-" + generation + ".dump");
        assertEquals(0, result.getExitCode(), "Disposable Backend pg_dump failed: " + result.getStderr());
    }

    private static String restoreBackend(PostgreSQLContainer pg, Connection root, String generation,
            String expected, String authorityPassword, String inventoryPassword, boolean stale) throws Exception {
        assertTrue(List.of("old", "latest").contains(generation));
        assertEquals(DB, text(root, "SELECT current_database()"));
        String target = "safeai_v111_restore_" + generation;
        String url = pg.getJdbcUrl().replace("/" + DB, "/" + target);
        assertNotEquals(pg.getJdbcUrl(), url);
        execute(root, "CREATE DATABASE " + target + " TEMPLATE template0");
        try {
            // No PUBLIC access to a restored copy. Global roles are already present
            // in this disposable cluster; pg_dump does not recreate them.
            execute(root, "REVOKE ALL ON DATABASE " + target + " FROM PUBLIC");
            var result = pg.execInContainer("timeout", "90s", "pg_restore", "--no-password", "--exit-on-error",
                "--single-transaction", "-U", pg.getUsername(), "-d", target, "/tmp/safeai-v111-" + generation + ".dump");
            assertEquals(0, result.getExitCode(), "Disposable Backend pg_restore failed: " + result.getStderr());
            execute(root, "GRANT CONNECT,TEMPORARY ON DATABASE " + target + " TO safeai_migrator");
            execute(root, "GRANT CONNECT ON DATABASE " + target + " TO safeai_app,safeai_erasure_authority_source,safeai_erasure_inventory_source");
            try (var restored = connect(url, MIGRATOR)) {
                assertEquals(target, text(restored, "SELECT current_database()"));
                assertEquals(119L, number(restored, "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL AND success"));
                assertEquals(24237440L, number(restored, "SELECT checksum FROM public.flyway_schema_history WHERE version='111'"));
                assertEquals(expected, backendRestoreCheckpoint(restored));
                assertEquals(stale ? "GRANTED" : "REVOKED", text(restored,
                    "SELECT event_type FROM public.erasure_execution_grant_events_v109 ORDER BY revision DESC LIMIT 1"));
                assertEquals(stale ? 0L : 1L, number(restored, "SELECT count(*) FROM public.chat_retention_holds_v86 WHERE released_at IS NULL"));
            }
            var restoredAuthority = new ChatExecutionAuthorityReader(new DriverManagerDataSource(url,
                "safeai_erasure_authority_source", authorityPassword));
            String call = "SELECT count(*) FROM public.observe_execution_inventory_v111(" + lit(REQUEST) + "," + lit(ORG) + ")";
            try (var inventory = DriverManager.getConnection(url, "safeai_erasure_inventory_source", inventoryPassword);
                 var authority = DriverManager.getConnection(url, "safeai_erasure_authority_source", authorityPassword);
                 var app = connect(url, APP)) {
                execute(inventory, "SET statement_timeout='5s'");
                execute(authority, "SET statement_timeout='5s'");
                for (var source : List.of(inventory, authority)) {
                    denied(source, "42501", "SELECT * FROM public.chat_messages");
                    denied(source, "42501", "CREATE TEMP TABLE forbidden(id int)");
                    denied(source, "42501", "SET ROLE safeai_migrator");
                }
                denied(authority, "42501", call);
                denied(app, "42501", call);
                denied(inventory, "42501", "SELECT * FROM public.observe_execution_authority_v109(" + lit(REQUEST) + "," + lit(ORG) + "," + lit(LEGAL_B) + ")");
                assertEquals(stale, restoredAuthority.observe(REQUEST, ORG, LEGAL_B).isPresent());
                assertEquals(stale ? 1L : 0L, number(inventory, call));
                // A restored catalog must still detect a newly introduced direct grant.
                try (var restored = connect(url, MIGRATOR)) {
                    execute(restored, "GRANT SELECT(content) ON public.chat_messages TO safeai_erasure_inventory_source");
                    try {
                        denied(inventory, "42501", call);
                    } finally {
                        execute(restored, "REVOKE SELECT(content) ON public.chat_messages FROM safeai_erasure_inventory_source");
                    }
                }
                assertEquals(stale ? 1L : 0L, number(inventory, call));
            }
            // Real Flyway and reviewed Runtime ACL must also accept the restored catalog.
            // This proves integrity alone cannot distinguish the older valid snapshot.
            migrate(url);
            try (var restored = connect(url, MIGRATOR)) {
                assertEquals(expected, backendRestoreCheckpoint(restored));
                return backendRestoreCheckpoint(restored);
            }
        } finally {
            execute(root, "DROP DATABASE " + target + " WITH (FORCE)");
        }
    }

    private static void verifyCorruptedBackendBackup(PostgreSQLContainer pg, Connection root) throws Exception {
        String target = "safeai_v111_restore_bad";
        execute(root, "CREATE DATABASE " + target + " TEMPLATE template0");
        try {
            execute(root, "REVOKE ALL ON DATABASE " + target + " FROM PUBLIC");
            var cut = pg.execInContainer("sh", "-c", "umask 077; head -c 64 /tmp/safeai-v111-latest.dump > /tmp/safeai-v111-bad.dump");
            assertEquals(0, cut.getExitCode());
            var result = pg.execInContainer("timeout", "90s", "pg_restore", "--no-password", "--exit-on-error",
                "--single-transaction", "-U", pg.getUsername(), "-d", target, "/tmp/safeai-v111-bad.dump");
            assertNotEquals(0, result.getExitCode(), "Truncated archive must be rejected");
            assertNotEquals(124, result.getExitCode(), "Timeout is not a corruption proof");
            assertTrue(result.getStderr().contains("pg_restore:"), "Expected pg_restore rejection");
            try (var copy = connect(pg.getJdbcUrl().replace("/" + DB, "/" + target), pg.getUsername())) {
                assertTrue(flag(copy, "SELECT to_regclass('public.flyway_schema_history') IS NULL"));
            }
        } finally {
            execute(root, "DROP DATABASE " + target + " WITH (FORCE)");
        }
    }

    private static boolean restoreCheckpointMatches(String expectedBackend, String expectedAttestation,
            String backend, String attestation) {
        // Lab-only external checkpoint comparison. No trusted external storage,
        // signed monotonic generation, or runtime authorization is implemented here.
        return expectedBackend != null && expectedAttestation != null
            && expectedBackend.matches("[0-9a-f]{64}") && expectedAttestation.matches("[0-9a-f]{64}")
            && expectedBackend.equals(backend) && expectedAttestation.equals(attestation);
    }

    private static String grantEvent(UUID grant, UUID subject, UUID operator, String event) {
        return """
            INSERT INTO public.erasure_execution_grant_events_v109
                (event_id,organization_id,approver_id,grant_id,event_type,operator_ref,approval_ref,approval_digest,
                 expires_at,revision,recorded_by,recorded_at,approver_token_version,organization_auth_version,organization_scope_epoch)
            VALUES (gen_random_uuid(),%s,%s,%s,'%s',%s,gen_random_uuid(),repeat('a',64),
                clock_timestamp()+interval '10 minutes',0,session_user,clock_timestamp(),0,0,0)
            """.formatted(lit(ORG),lit(subject),lit(grant),event,lit(operator));
    }

    private static void bootstrap(String url, String root) throws SQLException {
        try (var c = connect(url, root)) {
            assertEquals(DB, text(c, "SELECT current_database()"));
            // Fixed literals and test-only credentials in a newly created container.
            execute(c, """
                CREATE ROLE safeai_migrator LOGIN NOINHERIT PASSWORD 'v106-test-only-password';
                CREATE ROLE safeai_erasure_authority_source LOGIN PASSWORD 'v106-test-only-password'
                    NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT;
                GRANT CONNECT ON DATABASE safeai_v106_disposable TO safeai_erasure_authority_source;
                CREATE ROLE safeai_erasure_inventory_source NOLOGIN
                    NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT;
                GRANT CONNECT ON DATABASE safeai_v106_disposable TO safeai_erasure_inventory_source;
                GRANT USAGE ON SCHEMA public TO safeai_erasure_inventory_source;
                CREATE ROLE safeai_app LOGIN PASSWORD 'v106-test-only-password';
                CREATE ROLE safeai_chat_erasure_worker LOGIN PASSWORD 'v106-test-only-password';
                CREATE ROLE safeai_knowledge_erasure_worker LOGIN PASSWORD 'v106-test-only-password';
                CREATE ROLE safeai_chat_erasure_operator NOLOGIN;
                CREATE ROLE safeai_knowledge_erasure_operator NOLOGIN;
                CREATE ROLE v106_operator_a LOGIN PASSWORD 'v106-test-only-password';
                CREATE ROLE v106_operator_b LOGIN PASSWORD 'v106-test-only-password';
                GRANT safeai_chat_erasure_operator TO v106_operator_a,v106_operator_b;
                REVOKE CREATE ON SCHEMA public FROM PUBLIC;
                ALTER SCHEMA public OWNER TO safeai_migrator;
                CREATE ROLE safeai_knowledge_verifier NOLOGIN NOINHERIT;
                CREATE SCHEMA knowledge_guard AUTHORIZATION safeai_migrator;
                CREATE ROLE safeai_account_api NOLOGIN NOINHERIT;
                CREATE ROLE safeai_account_verifier NOLOGIN NOINHERIT;
                CREATE ROLE safeai_account_worker NOLOGIN NOINHERIT;
                CREATE ROLE safeai_account_dispatch NOLOGIN NOINHERIT;
                CREATE SCHEMA account_guard AUTHORIZATION safeai_migrator;
                CREATE SCHEMA account_flow AUTHORIZATION safeai_migrator;
                REVOKE TEMPORARY ON DATABASE safeai_v106_disposable FROM PUBLIC;
                GRANT TEMPORARY ON DATABASE safeai_v106_disposable TO safeai_migrator;
                CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;
                REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA public FROM PUBLIC;
                ALTER DEFAULT PRIVILEGES FOR ROLE safeai_migrator REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
                DO $vector_acl$ DECLARE f record; BEGIN
                    FOR f IN SELECT p.oid::regprocedure AS signature FROM pg_proc p
                        JOIN pg_depend d ON d.classid='pg_proc'::regclass AND d.objid=p.oid AND d.deptype='e'
                        JOIN pg_extension e ON e.oid=d.refobjid AND e.extname='vector' WHERE NOT p.prosecdef
                    LOOP
                        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO safeai_migrator,safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker',f.signature);
                    END LOOP;
                END; $vector_acl$;

                """);
        }
    }

    /**
     * Only production migrations must be discovered by the real production entry
     * point. Maven's test classpath also contains V0 for older Spring fixtures.
     * Keep all dependency classes delegated to the existing class loader; restrict
     * just the db/migration and db/acl resource namespaces to main output.
     */
    private static final class ProductionResources extends URLClassLoader {
        private static final String TEST_V0 = "db/migration/V0__test_chat_erasure_roles.sql";

        private ProductionResources() {
            super(new URL[]{DatabaseMigrationMain.class.getProtectionDomain().getCodeSource().getLocation()},
                DatabaseMigrationMain.class.getClassLoader());
        }

        private static boolean isDatabaseResource(String name) {
            return name.equals("db") || name.equals("db/")
                || name.equals("db/migration") || name.startsWith("db/migration/")
                || name.equals("db/acl") || name.startsWith("db/acl/");
        }

        @Override
        public URL getResource(String name) {
            return isDatabaseResource(name) ? findResource(name) : super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return isDatabaseResource(name) ? findResources(name) : super.getResources(name);
        }

        private void assertIsolated() throws IOException {
            assertNotNull(getResource("db/migration/V1__init_schema.sql"));
            assertNotNull(getResource("db/migration/V105__erasure_review_intake.sql"));
            assertNotNull(getResource("db/migration/V106__chat_execution_permit_ledger.sql"));
            assertNotNull(getResource("db/migration/V107__chat_execution_hardening.sql"));
            assertNotNull(getResource("db/migration/V108__erasure_review_guard_lock_privileges.sql"));
            assertNotNull(getResource("db/migration/V109__execution_authority_registry.sql"));
            assertNotNull(getResource("db/migration/V110__execution_authority_hardening.sql"));
            assertNotNull(getResource("db/migration/V111__execution_inventory_source.sql"));
            assertNotNull(getResource("db/migration/V112__message_erasure_journal.sql"));
            assertNotNull(getResource("db/migration/V113__message_erasure_signed_admission.sql"));
            assertNotNull(getResource("db/migration/V119__account_integration.sql"));
            assertNotNull(getResource("db/migration/V118__account_lifecycle.sql"));
            assertNotNull(getResource("db/migration/V117__knowledge_signed_execution.sql"));
            assertNotNull(getResource("db/migration/V116__knowledge_signing_journal.sql"));
            assertNotNull(getResource("db/migration/V115__knowledge_permit.sql"));
            assertNotNull(getResource("db/migration/V114__message_erasure_requests.sql"));
            assertNotNull(getResource("db/acl/reviewed-migrations.sha256"));
            assertNull(getResource(TEST_V0), "Production migration path must never contain test V0");
            assertFalse(getResources(TEST_V0).hasMoreElements());
            assertEquals(1, Collections.list(getResources("db/migration")).size(),
                "Exactly one production migration resource directory is required");
        }
    }

    @Test
    void productionMigrationResourceIsolationExcludesTestV0WithoutChangingGlobalClasspath() throws Exception {
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        assertNotNull(original.getResource(ProductionResources.TEST_V0),
            "Positive control: ordinary integration test classpath includes V0");
        try (var resources = new ProductionResources()) {
            resources.assertIsolated();
            assertSame(original, Thread.currentThread().getContextClassLoader());
        }
        assertNotNull(original.getResource(ProductionResources.TEST_V0));
    }

    private static void migrateToHistoricalVersion(String url, String version) throws Exception {
        try (var resources = new ProductionResources()) {
            resources.assertIsolated();
            var flyway = Flyway.configure(resources).dataSource(url, MIGRATOR, PASSWORD)
                .locations("classpath:db/migration").schemas("public").defaultSchema("public")
                .createSchemas(false).baselineOnMigrate(false).outOfOrder(false)
                .cleanDisabled(true).validateMigrationNaming(true).target(version)
                .ignoreMigrationPatterns("versioned:pending").load();
            flyway.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
            flyway.migrate();
        }
    }

    private static void migrate(String url) throws Exception {
        var f = Files.createTempFile("safeai-v106-test-migration-password-", ".txt");
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var resources = new ProductionResources()) {
            resources.assertIsolated();
            Files.writeString(f, PASSWORD);
            // Flyway.configure() defaults to the calling thread context loader.
            // Exercise the real production entry point without allowing test V0.
            Thread.currentThread().setContextClassLoader(resources);
            try {
                DatabaseMigrationMain.run(new String[0], name -> switch (name) {
                    case "SAFEAI_MIGRATION_JDBC_URL" -> url;
                    case "SAFEAI_MIGRATION_PASSWORD_FILE" -> f.toString();
                    default -> null;
                });
            } finally {
                Thread.currentThread().setContextClassLoader(original);
            }
        } finally {
            Files.deleteIfExists(f);
        }
    }

    private static void seed(Connection c) throws SQLException {
        seed(c, 0);
    }

    private static void seed(Connection c, int extraMessages) throws SQLException {
        assertTrue(extraMessages == 0 || extraMessages == 9_999 || extraMessages == 10_000);
        assertTrue(c.getAutoCommit(), "Fixture requires its own transaction");
        c.setAutoCommit(false);
        try {
            // V20 requires a user and at least one role to commit together.
            // Keep the complete case fixture atomic, including V103/V105 history.
            // V6 set_updated_at() uses now() (transaction start). Use the same
            // clock for INSERT timestamps, message, archive and preview expiry.
            // Wall-clock timestamps here would violate V4 after an UPDATE.
            execute(c, "INSERT INTO public.organizations(id,name,enabled,created_at,updated_at) VALUES (" + lit(ORG) + ",'V106 migration fixture',true,transaction_timestamp(),transaction_timestamp())");
            for (UUID id : List.of(OWNER, LEGAL_A, LEGAL_B)) {
                insertFixtureUser(c, id);
                try (var statement = c.prepareStatement("""
                    INSERT INTO public.user_roles(user_id, role_id)
                    SELECT ?, id FROM public.roles WHERE name = 'ADMIN'
                    """)) {
                    statement.setObject(1, id);
                    assertEquals(1, statement.executeUpdate(), "Exactly one ADMIN role must be assigned");
                }
            }
            execute(c, "INSERT INTO public.chat_sessions(id,organization_id,user_id,title,title_source,created_at,updated_at,version) VALUES (" + lit(CHAT) + "," + lit(ORG) + "," + lit(OWNER) + ",'V106 chat','USER',transaction_timestamp(),transaction_timestamp(),0)");
            execute(c, "INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,client_request_id,created_at,status,usage_status,pricing_status) VALUES (" + lit(MESSAGE) + "," + lit(CHAT) + "," + lit(ORG) + ",'USER','V106 test content',gen_random_uuid(),transaction_timestamp(),'COMPLETED','NOT_APPLICABLE','NOT_APPLICABLE')");
            if (extraMessages > 0) {
                try (var statement = c.prepareStatement("""
                        INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,client_request_id,
                            created_at,status,usage_status,pricing_status)
                        SELECT gen_random_uuid(),?,?,'USER',CASE WHEN n=0 THEN '[СОДЕРЖИМОЕ УДАЛЕНО]' ELSE 'boundary' END,
                            gen_random_uuid(),transaction_timestamp(),'COMPLETED','NOT_APPLICABLE','NOT_APPLICABLE'
                        FROM generate_series(0,?) AS g(n)
                        """)) {
                    statement.setObject(1, CHAT);
                    statement.setObject(2, ORG);
                    statement.setInt(3, extraMessages);
                    statement.setQueryTimeout(120);
                    assertEquals(extraMessages + 1, statement.executeUpdate());
                }
            }
            execute(c, "UPDATE public.chat_sessions SET archived_at=transaction_timestamp(),archived_by_user_id=" + lit(OWNER) + ",version=version+1 WHERE id=" + lit(CHAT));
            execute(c, "INSERT INTO public.erasure_previews_v103(id,organization_id,requester_user_id,resource_type,resource_id,operation,scope,resource_version,preview_digest,expires_at) SELECT " + lit(PREVIEW) + "," + lit(ORG) + "," + lit(OWNER) + ",'CHAT',id,'REDACT_CONTENT','FULL_CHAT_CONTENT',version,repeat('a',64),transaction_timestamp()+interval '10 minutes' FROM public.chat_sessions WHERE id=" + lit(CHAT));
            execute(c, "INSERT INTO public.erasure_requests_v103(id,organization_id,requested_by_user_id,resource_type,resource_id,operation,scope,reason_code,preview_id,preview_digest,expected_resource_version,idempotency_key,request_digest) SELECT " + lit(REQUEST) + ",organization_id,requester_user_id,resource_type,resource_id,operation,scope,'SELF_REQUEST',id,preview_digest,resource_version,'v106-draft-fixture',repeat('b',64) FROM public.erasure_previews_v103 WHERE id=" + lit(PREVIEW));
            execute(c, "INSERT INTO public.erasure_request_events_v103(id,request_id,organization_id,actor_user_id,event_type,version) VALUES(gen_random_uuid()," + lit(REQUEST) + "," + lit(ORG) + "," + lit(OWNER) + ",'DRAFT_CREATED',0)");
            execute(c, "UPDATE public.erasure_requests_v103 SET state='SUBMITTED',version=1,submitted_at=transaction_timestamp(),updated_at=transaction_timestamp(),submit_key='v106-submit-fixture' WHERE id=" + lit(REQUEST));
            execute(c, "INSERT INTO public.erasure_request_events_v103(id,request_id,organization_id,actor_user_id,event_type,version) VALUES(gen_random_uuid()," + lit(REQUEST) + "," + lit(ORG) + "," + lit(OWNER) + ",'SUBMITTED',1)");
            assertFixtureTimestamps(c);
            c.commit();
        } finally {
            // Also handles deferred constraint errors raised by commit().
            c.rollback();
            c.setAutoCommit(true);
        }

        for (UUID id : List.of(OWNER, LEGAL_A, LEGAL_B)) {
            try (var statement = c.prepareStatement("""
                SELECT count(*) FROM public.users u
                JOIN public.user_roles ur ON ur.user_id = u.id
                JOIN public.roles r ON r.id = ur.role_id
                WHERE u.id = ? AND u.organization_id = ? AND u.enabled AND r.name = 'ADMIN'
                """)) {
                statement.setObject(1, id);
                statement.setObject(2, ORG);
                try (var result = statement.executeQuery()) {
                    assertTrue(result.next());
                    assertEquals(1L, result.getLong(1), "Committed tenant ADMIN fixture");
                }
            }
        }
        assertFixtureTimestamps(c);
        assertRolelessUserRejected(c);
        assertReversedChatTimestampsRejected(c);
    }

    private static void insertFixtureUser(Connection c, UUID id) throws SQLException {
        try (var statement = c.prepareStatement("""
            INSERT INTO public.users(id, organization_id, email, password_hash,
                enabled, created_at, updated_at)
            VALUES (?, ?, ?, 'encoded-password', true, transaction_timestamp(), transaction_timestamp())
            """)) {
            statement.setObject(1, id);
            statement.setObject(2, ORG);
            statement.setString(3, id + "@example.test");
            assertEquals(1, statement.executeUpdate());
        }
    }

    private static void assertRolelessUserRejected(Connection c) throws SQLException {
        // Negative control on every schema version exercised by seed(): V105,
        // V106 and V107 must still enforce the deferred V20 role invariant.
        UUID roleless = UUID.randomUUID();
        c.setAutoCommit(false);
        try {
            insertFixtureUser(c, roleless);
            var failure = assertThrows(SQLException.class, c::commit,
                "A user without a role must not commit");
            assertEquals("23514", failure.getSQLState(), failure.getMessage());
            assertTrue(failure.getMessage().contains("must have at least one role"),
                failure.getMessage());
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        try (var statement = c.prepareStatement("SELECT count(*) FROM public.users WHERE id = ?")) {
            statement.setObject(1, roleless);
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals(0L, result.getLong(1), "Rejected roleless user must not persist");
            }
        }
    }

    private static void assertFixtureTimestamps(Connection c) throws SQLException {
        try (var statement = c.prepareStatement("""
            SELECT count(*) FROM public.chat_sessions s
            JOIN public.chat_messages m ON m.session_id = s.id
                AND m.organization_id = s.organization_id
            WHERE s.id = ? AND s.organization_id = ? AND m.id = ?
                AND s.created_at = s.updated_at
                AND s.archived_at = s.created_at
                AND m.created_at = s.created_at
                AND s.archived_by_user_id = ? AND s.version = 1
            """)) {
            statement.setObject(1, CHAT);
            statement.setObject(2, ORG);
            statement.setObject(3, MESSAGE);
            statement.setObject(4, OWNER);
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals(1L, result.getLong(1),
                    "Atomic fixture must share the transaction clock through archive");
            }
        }
    }

    private static void assertReversedChatTimestampsRejected(Connection c) throws SQLException {
        // Negative control: V4 still rejects updated_at < created_at. Test an
        // INSERT because V6 intentionally normalizes updated_at on UPDATE.
        assertTrue(c.getAutoCommit(), "Negative fixture must be isolated");
        UUID invalidChat = UUID.randomUUID();
        try (var statement = c.prepareStatement("""
            INSERT INTO public.chat_sessions(id, organization_id, user_id, title,
                title_source, created_at, updated_at, version)
            VALUES (?, ?, ?, 'Invalid timestamp fixture', 'USER',
                transaction_timestamp() + interval '1 second', transaction_timestamp(), 0)
            """)) {
            statement.setObject(1, invalidChat);
            statement.setObject(2, ORG);
            statement.setObject(3, OWNER);
            var failure = assertThrows(SQLException.class, statement::executeUpdate);
            assertEquals("23514", failure.getSQLState(), failure.getMessage());
            assertTrue(failure.getMessage().contains("chk_chat_sessions_updated_after_created"),
                failure.getMessage());
        }
        try (var statement = c.prepareStatement("SELECT count(*) FROM public.chat_sessions WHERE id = ?")) {
            statement.setObject(1, invalidChat);
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals(0L, result.getLong(1), "Rejected timestamp fixture must not persist");
            }
        }
    }

    private static void assertPrivate(Connection c) throws SQLException {
        for (String table : List.of("chat_execution_cutover_v106", "erasure_execution_epochs_v106",
            "erasure_execution_permits_v106", "erasure_execution_identifiers_v106")) {
            assertFalse(flag(c, "SELECT has_table_privilege(current_user,'public." + table + "','SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')"));
            denied(c, "42501", "SELECT * FROM public." + table);
            denied(c, "42501", "DELETE FROM public." + table);
            denied(c, "42501", "TRUNCATE public." + table);
        }
        for (String fn : List.of("guard_chat_execution_cutover_v106", "guard_chat_execution_intent_v106",
            "guard_erasure_epochs_v106", "bump_erasure_epochs_v106", "guard_erasure_permit_v106",
            "reserve_erasure_identifiers_v106", "guard_erasure_identifiers_v106")) {
            assertFalse(flag(c, "SELECT has_function_privilege(current_user,'public." + fn + "()','EXECUTE')"));
            denied(c, "42501", "SELECT public." + fn + "()");
        }
        denied(c, "42501", "UPDATE public.chat_execution_cutover_v106 SET mode='SEALED'");
        denied(c, "42501", "UPDATE public.erasure_execution_epochs_v106 SET authority_epoch=0");
        denied(c, "42501", "INSERT INTO public.erasure_execution_permits_v106 DEFAULT VALUES");
        denied(c, "42501", "INSERT INTO public.erasure_execution_identifiers_v106 DEFAULT VALUES");
    }

    private static void verifyEpochs(String url, Connection c, Connection app, Connection opA, Connection opB) throws Exception {
        long a = epoch(c, "authority_epoch");
        execute(c, "INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES (1,decode('" + PROOF_KEY + "','hex'))");
        assertEquals(++a, epoch(c, "authority_epoch"));
        for (UUID legal : List.of(LEGAL_A, LEGAL_B)) {
            execute(c, "INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES(" + lit(ORG) + "," + lit(legal) + ",'LEGAL',true)");
            assertEquals(++a, epoch(c, "authority_epoch"));
        }
        for (boolean enabled : List.of(false, true)) {
            execute(c, "UPDATE public.erasure_review_authorities_v105 SET enabled=" + enabled + " WHERE user_id=" + lit(LEGAL_A));
            assertEquals(++a, epoch(c, "authority_epoch"));
        }
        c.setAutoCommit(false);
        try {
            execute(c, "UPDATE public.erasure_review_authorities_v105 SET enabled=false WHERE user_id=" + lit(LEGAL_A));
            assertEquals(a + 1, epoch(c, "authority_epoch"));
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        assertEquals(a, epoch(c, "authority_epoch"));
        execute(app, "UPDATE public.platform_erasure_policy_v102 SET version=version+1 WHERE singleton");
        assertEquals(a + 1, epoch(c, "authority_epoch"));
        denied(c, "23514", "UPDATE public.erasure_execution_epochs_v106 SET authority_epoch=0");
        denied(c, "23514", "DELETE FROM public.erasure_execution_epochs_v106");
        denied(c, "23514", "TRUNCATE public.erasure_execution_epochs_v106");
        long h = epoch(c, "all_holds_epoch");
        long scopedHold = scope(c, "CHAT", ORG, CHAT);
        execute(c, "INSERT INTO public.chat_retention_holds_v86(id,chat_id,organization_id,reason_code) VALUES(" + lit(HOLD) + "," + lit(CHAT) + "," + lit(ORG) + ",'LEGAL_REQUEST')");
        assertEquals(++h, epoch(c, "all_holds_epoch"));
        assertEquals(++scopedHold, scope(c, "CHAT", ORG, CHAT));
        execute(opA, "SELECT public.chat_operator_approve_v86('RELEASE_HOLD'," + lit(HOLD) + ",'V106-TEST-HOLD')");
        denied(opA, "42501", "SELECT public.chat_operator_release_hold_v86(" + lit(HOLD) + ",'V106-TEST-HOLD')");
        execute(opB, "SELECT public.chat_operator_approve_v86('RELEASE_HOLD'," + lit(HOLD) + ",'V106-TEST-HOLD')");
        execute(opA, "SELECT public.chat_operator_release_hold_v86(" + lit(HOLD) + ",'V106-TEST-HOLD')");
        assertEquals(++h, epoch(c, "all_holds_epoch"));
        assertEquals(++scopedHold, scope(c, "CHAT", ORG, CHAT));
        try (var stale = connect(url, APP); var contender = connect(url, APP);
             var pool = Executors.newSingleThreadExecutor()) {
            stale.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            stale.setAutoCommit(false);
            assertEquals(0L, number(stale, "SELECT count(*) FROM public.erasure_review_holds_v105 WHERE released_at IS NULL"));
            app.setAutoCommit(false);
            try {
                actorProof(app, LEGAL_A, "HOLD_APPLIED", 1, "v106-apply-hold");
                execute(app, "INSERT INTO public.erasure_review_holds_v105(id,request_id,organization_id,reason_code,applied_by_user_id,apply_key) VALUES(" + lit(REVIEW_HOLD) + "," + lit(REQUEST) + "," + lit(ORG) + ",'LEGAL_REQUEST'," + lit(LEGAL_A) + ",'v106-apply-hold')");
                long pid = number(contender, "SELECT pg_backend_pid()");
                var task = pool.submit(() -> expectSqlFailure(contender, legacyIntent()));
                awaitLock(c, pid);
                app.commit();
                SQLException failure = task.get(10, TimeUnit.SECONDS);
                assertEquals("23514", failure.getSQLState(), failure.getMessage());
                assertTrue(failure.getMessage().contains("V107_COMBINED_LEGAL_HOLD"), failure.getMessage());
                denied(stale, "40001", legacyIntent());
            } finally {
                app.rollback();
                app.setAutoCommit(true);
                stale.rollback();
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
            }
        }
        assertEquals(++h, epoch(c, "all_holds_epoch"));
        assertEquals(++scopedHold, scope(c, "CHAT", ORG, CHAT));
        var holdFailure = assertThrows(SQLException.class, () -> execute(app, legacyIntent()));
        assertEquals("23514", holdFailure.getSQLState());
        assertTrue(holdFailure.getMessage().contains("V107_COMBINED_LEGAL_HOLD"), holdFailure.getMessage());
        assertEquals(0L, number(c, "SELECT count(*) FROM public.chat_erasure_operations_v86"));
        assertEquals("V106 test content", text(c, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
        app.setAutoCommit(false);
        try {
            actorProof(app, LEGAL_B, "HOLD_RELEASED", 2, "v106-release-hold");
            execute(app, "UPDATE public.erasure_review_holds_v105 SET released_at=transaction_timestamp(),released_by_user_id=" + lit(LEGAL_B) + ",release_key='v106-release-hold' WHERE id=" + lit(REVIEW_HOLD));
            app.commit();
        } finally {
            app.rollback();
            app.setAutoCommit(true);
        }
        assertEquals(h + 1, epoch(c, "all_holds_epoch"));
        assertEquals(scopedHold + 1, scope(c, "CHAT", ORG, CHAT));
        assertEquals(2L, number(c, "SELECT hold_revision FROM public.erasure_reviews_v105 WHERE request_id=" + lit(REQUEST)));
    }

    private static void actorProof(Connection c, UUID actor, String action, int version, String key) throws Exception {
        String payload = "v1|" + number(c, "SELECT txid_current()") + "|" + actor + "|" + ORG + "|" + REQUEST + "|" + action + "|" + version + "|" + key;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HexFormat.of().parseHex(PROOF_KEY), "HmacSHA256"));
        String proof = HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        try (var s = c.prepareStatement("SELECT set_config('safeai.erasure.review.actor_proof_v105',?,true)")) {
            s.setString(1, proof);
            s.execute();
        }
    }

    private static void verifySealAndLedger(String url, Connection c, Connection app, Connection worker) throws Exception {
        String intent = legacyIntent();
        UUID permit = UUID.randomUUID(), nonce = UUID.randomUUID();
        denied(c, "23514", record(permit, nonce, 0));
        // Real positive control: legacy intent works before seal, and blocks seal
        // even when in the same transaction. Roll back without redaction.
        c.setAutoCommit(false);
        try {
            execute(c, intent);
            var savepoint = c.setSavepoint();
            denied(c, "23514", "UPDATE public.chat_execution_cutover_v106 SET mode='SEALED'");
            c.rollback(savepoint);
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        // A concurrent writer must prevent the cutover, not slip through its snapshot.
        execute(c, "SET lock_timeout='2s'");
        app.setAutoCommit(false);
        try {
            execute(app, intent);
            denied(c, "55P03", "UPDATE public.chat_execution_cutover_v106 SET mode='SEALED'");
        } finally {
            app.rollback();
            app.setAutoCommit(true);
        }
        assertEquals("LEGACY_COMPATIBILITY", text(c, "SELECT mode FROM public.chat_execution_cutover_v106"));
        // A successful cutover and its audit row must commit or roll back together.
        c.setAutoCommit(false);
        try {
            long tx = number(c, "SELECT txid_current()");
            execute(c, "UPDATE public.chat_execution_cutover_v106 SET mode='SEALED'");
            assertEquals(1L, number(c, "SELECT count(*) FROM public.erasure_gate_audit_v107 WHERE event_type='CUTOVER_SEALED' AND subject_id IS NULL AND database_login='safeai_migrator' AND transaction_id=" + tx));
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        assertEquals("LEGACY_COMPATIBILITY", text(c, "SELECT mode FROM public.chat_execution_cutover_v106"));
        assertEquals(0L, number(c, "SELECT count(*) FROM public.erasure_gate_audit_v107"));
        execute(c, "UPDATE public.chat_execution_cutover_v106 SET mode='SEALED'");
        assertEquals(1L, number(c, "SELECT count(*) FROM public.erasure_gate_audit_v107 WHERE event_type='CUTOVER_SEALED' AND subject_id IS NULL AND database_login='safeai_migrator'"));
        denied(c, "23514", "UPDATE public.chat_execution_cutover_v106 SET mode='LEGACY_COMPATIBILITY',sealed_at=NULL");
        denied(c, "23514", "DELETE FROM public.chat_execution_cutover_v106");
        denied(c, "23514", "TRUNCATE public.chat_execution_cutover_v106");
        denied(app, "23514", intent);
        denied(app, "23514", "UPDATE public.chat_sessions SET erasure_state='ERASING',version=version+1 WHERE id=" + lit(CHAT));
        execute(worker, "SELECT set_config('safeai.chat.erasure_operation','" + UUID.randomUUID() + "',false)");
        execute(worker, "SELECT set_config('safeai.chat.erasure_token','" + UUID.randomUUID() + "',false)");
        denied(worker, "23514", "UPDATE public.chat_messages SET content='[СОДЕРЖИМОЕ УДАЛЕНО]' WHERE id=" + lit(MESSAGE));
        denied(c, "23514", record(permit, nonce, -1));
        c.setAutoCommit(false);
        try {
            execute(c, record(permit, nonce, 0));
            assertEquals(8L, number(c, "SELECT count(*) FROM public.erasure_execution_identifiers_v106"));
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        assertEquals(0L, number(c, "SELECT count(*) FROM public.erasure_execution_identifiers_v106"));
        denied(c, "23514", record(permit, nonce, 0).replace(
            "statement_timestamp()+interval '2 minutes'", "statement_timestamp()"));
        denied(c, "23505", record(permit, permit, 0));
        execute(c, record(permit, nonce, 0));
        assertEquals(8L, number(c, "SELECT count(*) FROM public.erasure_execution_identifiers_v106"));
        denied(c, "23514", "UPDATE public.erasure_execution_permits_v106 SET state='CONSUMED'");
        denied(c, "23514", "UPDATE public.erasure_execution_permits_v106 SET owner_id=gen_random_uuid()");
        denied(c, "23514", "DELETE FROM public.erasure_execution_permits_v106");
        denied(c, "23514", "DELETE FROM public.erasure_execution_identifiers_v106");
        denied(c, "23514", "TRUNCATE public.erasure_execution_permits_v106,public.erasure_execution_identifiers_v106");
        // The second audit target has state, not mode. Exercise both the
        // real revocation and rollback before the permanent revocation.
        c.setAutoCommit(false);
        try {
            long tx = number(c, "SELECT txid_current()");
            execute(c, "UPDATE public.erasure_execution_permits_v106 SET state='REVOKED' WHERE permit_id=" + lit(permit));
            assertEquals(1L, number(c, "SELECT count(*) FROM public.erasure_gate_audit_v107 WHERE event_type='CANDIDATE_REVOKED' AND subject_id=" + lit(permit) + " AND database_login='safeai_migrator' AND transaction_id=" + tx));
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        assertEquals("RECORDED_ONLY", text(c, "SELECT state FROM public.erasure_execution_permits_v106 WHERE permit_id=" + lit(permit)));
        assertEquals(0L, number(c, "SELECT count(*) FROM public.erasure_gate_audit_v107 WHERE event_type='CANDIDATE_REVOKED'"));
        assertEquals(8L, number(c, "SELECT count(*) FROM public.erasure_execution_identifiers_v106 WHERE permit_id=" + lit(permit)));
        execute(c, "UPDATE public.erasure_execution_permits_v106 SET state='REVOKED' WHERE permit_id=" + lit(permit));
        assertEquals(1L, number(c, "SELECT count(*) FROM public.erasure_gate_audit_v107 WHERE event_type='CANDIDATE_REVOKED' AND subject_id=" + lit(permit) + " AND database_login='safeai_migrator'"));
        denied(c, "23514", "UPDATE public.erasure_execution_permits_v106 SET state='RECORDED_ONLY'");
        denied(c, "23514", "UPDATE public.erasure_gate_audit_v107 SET recorded_at=clock_timestamp()");
        denied(c, "23514", "TRUNCATE public.erasure_gate_audit_v107");
        var forgedAudit = expectSqlFailure(c, "INSERT INTO public.erasure_gate_audit_v107(event_type,database_login,transaction_id) VALUES('CUTOVER_SEALED',session_user,txid_current())");
        assertEquals("23514", forgedAudit.getSQLState(), forgedAudit.getMessage());
        assertTrue(forgedAudit.getMessage().contains("V107_AUDIT_INSERT_REQUIRES_TRIGGER"), forgedAudit.getMessage());
        assertEquals(2L, number(c, "SELECT count(*) FROM public.erasure_gate_audit_v107"));
        // An incorrectly attached trigger must fail closed, not manufacture audit events.
        c.setAutoCommit(false);
        try {
            execute(c, "CREATE TEMP TABLE fixture_wrong_audit_target (id integer) ON COMMIT DROP");
            execute(c, "INSERT INTO fixture_wrong_audit_target VALUES(1)");
            execute(c, "CREATE TRIGGER fixture_wrong_audit AFTER UPDATE ON fixture_wrong_audit_target FOR EACH ROW EXECUTE FUNCTION public.audit_erasure_gate_v107()");
            var wrongTarget = expectSqlFailure(c, "UPDATE fixture_wrong_audit_target SET id=2");
            assertEquals("23514", wrongTarget.getSQLState(), wrongTarget.getMessage());
            assertTrue(wrongTarget.getMessage().contains("V107_AUDIT_TRIGGER_CONTEXT_INVALID"), wrongTarget.getMessage());
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        assertEquals(2L, number(c, "SELECT count(*) FROM public.erasure_gate_audit_v107"));
        denied(c, "23505", record(permit, UUID.randomUUID(), 0));
        denied(c, "23505", record(UUID.randomUUID(), nonce, 0));
        denied(c, "23505", record(nonce, UUID.randomUUID(), 0));
        denied(c, "23505", record(UUID.randomUUID(), permit, 0));
        UUID usedProofRef = UUID.fromString(text(c, "SELECT identity_proof_ref::text FROM public.erasure_execution_permits_v106 WHERE permit_id=" + lit(permit)));
        denied(c, "23505", record(UUID.randomUUID(), usedProofRef, 0));
        assertEquals(1L, number(c, "SELECT count(*) FROM public.erasure_execution_permits_v106"));
        // Two different transactions race over the same nonce. Exactly one commits.
        UUID shared = UUID.randomUUID();
        var started = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> race(url, shared, started, go));
            var two = pool.submit(() -> race(url, shared, started, go));
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                go.countDown();
                assertEquals(1, one.get(20, TimeUnit.SECONDS) + two.get(20, TimeUnit.SECONDS));
            } finally {
                go.countDown();
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
            }
        }
        assertEquals(2L, number(c, "SELECT count(*) FROM public.erasure_execution_permits_v106"));
        assertEquals(16L, number(c, "SELECT count(*) FROM public.erasure_execution_identifiers_v106"));
        // Normal restoration is not an execution operation.
        execute(app, "UPDATE public.chat_sessions SET archived_at=NULL,archived_by_user_id=NULL,version=version+1 WHERE id=" + lit(CHAT));
        assertTrue(flag(c, "SELECT archived_at IS NULL FROM public.chat_sessions WHERE id=" + lit(CHAT)));
    }

    private static String legacyIntent() {
        return "INSERT INTO public.chat_erasure_operations_v86(id,chat_id,organization_id,owner_user_id,requested_by_user_id,idempotency_key,expected_version,request_sha256) SELECT gen_random_uuid(),id,organization_id,user_id,user_id,'v106-intent-fixture',version,repeat('a',64) FROM public.chat_sessions WHERE id=" + lit(CHAT);
    }

    private static long scope(Connection c, String kind, UUID org, UUID resource) throws SQLException {
        try (var ps = c.prepareStatement("SELECT coalesce((SELECT epoch FROM public.erasure_scoped_epochs_v107 WHERE scope_kind=? AND organization_id=? AND resource_id=?),0)")) {
            ps.setString(1, kind);
            ps.setObject(2, org);
            ps.setObject(3, resource);
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }
    }

    private static void verifyScopedAuthorization(Connection owner, Connection app) throws SQLException {
        UUID other = UUID.randomUUID();
        execute(owner, "INSERT INTO public.organizations(id,name,enabled,created_at,updated_at) VALUES (" + lit(other) + ",'V107 other tenant',true,clock_timestamp(),clock_timestamp())");
        long first = scope(owner, "ORGANIZATION", ORG, ORG);
        long second = scope(owner, "ORGANIZATION", other, other);
        long global = epoch(owner, "authority_epoch");
        execute(app, "UPDATE public.users SET enabled=enabled WHERE id=" + lit(OWNER));
        assertEquals(first, scope(owner, "ORGANIZATION", ORG, ORG));
        assertEquals(global + 1, epoch(owner, "authority_epoch"));
        // A BEFORE trigger changes a security field not mentioned in UPDATE.
        // The actual OLD/NEW guard must catch this, while unrelated updates do not.
        execute(owner, """
            CREATE FUNCTION public.fixture_auth_side_effect() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN NEW.token_version:=OLD.token_version+1; RETURN NEW; END; $$;
            CREATE TRIGGER zz_fixture_auth_side_effect BEFORE UPDATE OF email ON public.users
                FOR EACH ROW EXECUTE FUNCTION public.fixture_auth_side_effect();
            """);
        try {
            execute(app, "UPDATE public.users SET email=email WHERE id=" + lit(OWNER));
            assertEquals(first + 1, scope(owner, "ORGANIZATION", ORG, ORG));
            assertEquals(second, scope(owner, "ORGANIZATION", other, other));
            assertEquals(global + 2, epoch(owner, "authority_epoch"));
            owner.setAutoCommit(false);
            try {
                execute(owner, "UPDATE public.users SET email=email WHERE id=" + lit(OWNER));
                assertEquals(first + 2, scope(owner, "ORGANIZATION", ORG, ORG));
            } finally {
                owner.rollback();
                owner.setAutoCommit(true);
            }
            assertEquals(first + 1, scope(owner, "ORGANIZATION", ORG, ORG));
            assertEquals(global + 2, epoch(owner, "authority_epoch"));
        } finally {
            execute(owner, "DROP TRIGGER zz_fixture_auth_side_effect ON public.users; DROP FUNCTION public.fixture_auth_side_effect()");
        }
        assertEquals(second, scope(owner, "ORGANIZATION", other, other));
        denied(owner, "23514", "UPDATE public.erasure_scoped_epochs_v107 SET epoch=0 WHERE organization_id=" + lit(ORG));
        denied(owner, "23514", "TRUNCATE public.erasure_scoped_epochs_v107");
    }

    private static void verifyV107Private(Connection owner, Connection... roles) throws SQLException {
        assertTrue(number(owner, "SELECT count(*) FROM public.erasure_gate_catalog_v107") > 25);
        for (var c : roles) {
            for (String table : List.of("erasure_scoped_epochs_v107", "erasure_gate_audit_v107", "erasure_gate_catalog_v107")) {
                denied(c, "42501", "SELECT * FROM public." + table);
                denied(c, "42501", "INSERT INTO public." + table + " DEFAULT VALUES");
                denied(c, "42501", "TRUNCATE public." + table);
            }
            for (String function : List.of("check_permit_after_reservation_v107", "lock_v105_chat_hold_v107", "guard_combined_chat_holds_v107", "guard_scoped_epochs_v107", "bump_scoped_epochs_v107", "audit_erasure_gate_v107", "reject_gate_evidence_change_v107", "guard_gate_audit_insert_v107")) {
                assertFalse(flag(c, "SELECT has_function_privilege(current_user,'public." + function + "()','EXECUTE')"));
            }
        }
    }

    private static void verifyExpiredWhileWaiting(String url, Connection owner, boolean uniqueWait) throws Exception {
        UUID permit = UUID.randomUUID();
        long count = number(owner, "SELECT count(*) FROM public.erasure_execution_permits_v106");
        long ids = number(owner, "SELECT count(*) FROM public.erasure_execution_identifiers_v106");
        try (var blocker = connect(url, MIGRATOR); var contender = connect(url, MIGRATOR);
             var pool = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try {
                UUID nonce = UUID.randomUUID();
                if (uniqueWait) {
                    // The holder has already reserved the same nonce, but will roll back.
                    execute(blocker, record(UUID.randomUUID(), nonce, 0));
                } else {
                    execute(blocker, "SELECT 1 FROM public.erasure_execution_epochs_v106 WHERE singleton FOR UPDATE");
                }
                long pid = number(contender, "SELECT pg_backend_pid()");
                var task = pool.submit(() -> expectSqlFailure(contender,
                    record(permit, nonce, 0).replace("interval '2 minutes'", "interval '3 seconds'")));
                awaitLock(owner, pid);
                // The statement is already waiting; use PostgreSQL's clock to
                // outlive the three-second lifetime before releasing the lock.
                execute(owner, "SELECT pg_sleep(3.1)");
                blocker.rollback();
                var failure = task.get(10, TimeUnit.SECONDS);
                assertEquals("23514", failure.getSQLState());
                assertTrue(failure.getMessage().contains(uniqueWait ? "ERASURE_PERMIT_EXPIRED_AFTER_RESERVATION" : "ERASURE_PERMIT_EXPIRED_AFTER_LOCK"), failure.getMessage());
            } finally {
                blocker.rollback();
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
            }
        }
        assertEquals(count, number(owner, "SELECT count(*) FROM public.erasure_execution_permits_v106"));
        assertEquals(ids, number(owner, "SELECT count(*) FROM public.erasure_execution_identifiers_v106"));
    }

    private static boolean hasLockNotAvailableSqlState(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && "55P03".equals(sql.getSQLState())) return true;
        }
        return false;
    }

    private static SQLException expectSqlFailure(Connection c, String sql) {
        try {
            execute(c, sql);
        } catch (SQLException failure) {
            return failure;
        }
        throw new AssertionError("Protected statement unexpectedly committed");
    }

    private static void awaitLock(Connection observer, long pid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (var ps = observer.prepareStatement("SELECT cardinality(pg_blocking_pids(?))>0")) {
            ps.setInt(1, Math.toIntExact(pid));
            ps.setQueryTimeout(2);
            // A server-side lock wait is not a Java latch event. Poll the real
            // PostgreSQL blocker graph, with bounded JDBC calls and an outer deadline.
            while (true) {
                try (var rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    if (rs.getBoolean(1)) return;
                }
                assertTrue(System.nanoTime() < deadline, "Concurrent statement must wait on a PostgreSQL lock");
                TimeUnit.MILLISECONDS.sleep(20);
            }
        }
    }

    private static void verifyCatalogDrift(String url) throws Exception {
        try (var c = connect(url, MIGRATOR)) {
            String reviewed = text(c, "SELECT pg_get_functiondef('public.audit_erasure_gate_v107()'::regprocedure)");
            execute(c, """
                CREATE OR REPLACE FUNCTION public.audit_erasure_gate_v107() RETURNS trigger
                LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
                BEGIN RETURN NULL; END;
                $$;
                """);
            try {
                var failure = assertThrows(SQLException.class, () -> migrate(url));
                assertTrue(failure.getMessage().contains("V108 audit function definition or ACL drift"), failure.getMessage());
            } finally {
                execute(c, reviewed);
            }
        }
        migrate(url);
        try (var c = connect(url, MIGRATOR)) {
            execute(c, "ALTER TABLE public.erasure_execution_permits_v106 DISABLE TRIGGER trg_permit_revoke_audit_v107");
            try {
                var failure = assertThrows(SQLException.class, () -> migrate(url));
                assertTrue(failure.getMessage().contains("V107 catalog definition drift"), failure.getMessage());
            } finally {
                execute(c, "ALTER TABLE public.erasure_execution_permits_v106 ENABLE ALWAYS TRIGGER trg_permit_revoke_audit_v107");
            }
        }
        migrate(url);
        try (var c = connect(url, MIGRATOR)) {
            execute(c, "ALTER TABLE public.erasure_requests_v103 DISABLE TRIGGER zz_erasure_request_fence_v108");
            try {
                var failure = assertThrows(SQLException.class, () -> migrate(url));
                assertTrue(failure.getMessage().contains("V108 intake guard trigger drift"), failure.getMessage());
            } finally {
                execute(c, "ALTER TABLE public.erasure_requests_v103 ENABLE ALWAYS TRIGGER zz_erasure_request_fence_v108");
            }
        }
        migrate(url);
        try (var c = connect(url, MIGRATOR)) {
            execute(c, "ALTER FUNCTION public.guard_erasure_hold_v105() SECURITY INVOKER");
            try {
                assertThrows(SQLException.class, () -> migrate(url), "V108 must reject reverted definer attribute");
            } finally {
                execute(c, "ALTER FUNCTION public.guard_erasure_hold_v105() SECURITY DEFINER");
            }
        }
        migrate(url);
        try (var c = connect(url, MIGRATOR)) {
            execute(c, "ALTER TABLE public.erasure_execution_permits_v106 DISABLE TRIGGER zz_permit_after_reservation_v107");
            try {
                var failure = assertThrows(SQLException.class, () -> migrate(url));
                assertTrue(failure.getMessage().contains("V107 catalog definition drift"), failure.getMessage());
            } finally {
                execute(c, "ALTER TABLE public.erasure_execution_permits_v106 ENABLE ALWAYS TRIGGER zz_permit_after_reservation_v107");
            }
        }
        migrate(url);
        try (var c = connect(url, MIGRATOR)) {
            String drop = "DROP TRIGGER trg_v107_user_actual_auth_epoch_v107 ON public.users";
            String prefix = "CREATE TRIGGER trg_v107_user_actual_auth_epoch_v107 AFTER UPDATE ON public.users FOR EACH ROW WHEN (";
            String suffix = ") EXECUTE FUNCTION public.bump_erasure_epochs_v106(); ALTER TABLE public.users ENABLE ALWAYS TRIGGER trg_v107_user_actual_auth_epoch_v107";
            execute(c, drop + ";" + prefix + "false" + suffix);
            try {
                var failure = assertThrows(SQLException.class, () -> migrate(url));
                assertTrue(failure.getMessage().contains("V107 catalog definition drift"), failure.getMessage());
            } finally {
                execute(c, drop + ";" + prefix + "OLD.id IS DISTINCT FROM NEW.id OR OLD.organization_id IS DISTINCT FROM NEW.organization_id OR OLD.enabled IS DISTINCT FROM NEW.enabled OR OLD.token_version IS DISTINCT FROM NEW.token_version OR OLD.password_hash IS DISTINCT FROM NEW.password_hash" + suffix);
            }
        }
        migrate(url);
    }

    private static int race(String url, UUID nonce, CountDownLatch started, CountDownLatch go) throws Exception {
        try (var c = connect(url, MIGRATOR)) {
            execute(c, "SET statement_timeout='10s'");
            started.countDown();
            assertTrue(go.await(10, TimeUnit.SECONDS));
            try {
                execute(c, record(UUID.randomUUID(), nonce, 0));
                return 1;
            } catch (SQLException ex) {
                assertEquals("23505", ex.getSQLState(), ex.getMessage());
                return 0;
            }
        }
    }

    /**
     * Fixture records synthetic evidence only, not an approval or a real signed permit.
     */
    @Test
    void pendingMessageWorkerMasksOnlyAdmittedContent(@org.junit.jupiter.api.io.TempDir java.nio.file.Path lab) throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrateToHistoricalVersion(url, "111");
            try (var owner = connect(url, MIGRATOR)) {
                assertTrue(flag(owner, "SELECT to_regclass('public.message_admission_r3b') IS NULL"));
            }
            migrateToHistoricalVersion(url, "112");
            try (var owner = connect(url, MIGRATOR)) {
                assertEquals(DB, text(owner, "SELECT current_database()"));
                try (var input = getClass().getResourceAsStream("/db/migration/V113__message_erasure_signed_admission.sql")) {
                    assertNotNull(input);
                    String sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                    int start = sql.indexOf("DO $preflight113$");
                    int end = sql.indexOf("$preflight113$;", start);
                    assertTrue(start >= 0 && end > start);
                    assertV113RequiresReadCommitted(owner, sql.substring(start, end + "$preflight113$;".length()),
                        "V113 requires READ COMMITTED");
                }
                // V112 allowed owner inserts. V113 must refuse, never backfill fabricated signatures.
                UUID unsigned = UUID.randomUUID();
                execute(owner, """
                    INSERT INTO public.message_admission_r3b(operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,
                        scope,chat_version,token_version,auth_version,policy_version,authority_epoch,holds_epoch,issued_at,expires_at)
                    VALUES(%s,gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),
                        'MESSAGE_CONTENT',1,1,1,1,1,1,now(),now()+interval '1 minute')
                    """.formatted(lit(unsigned)));
                var rejected = assertThrows(Exception.class, () -> migrateToHistoricalVersion(url, "113"));
                assertTrue(rejected.getMessage().contains("V113 refuses existing unsigned"), rejected.getMessage());
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.message_admission_r3b"));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='113'"));
                assertFalse(flag(owner, "SELECT EXISTS(SELECT FROM pg_attribute WHERE attrelid="
                    + "'public.message_admission_r3b'::regclass AND attname='permit_digest')"));
                // Explicit cleanup of only the synthetic row in the disposable test DB;
                // no migration repair, no production history edits, no fabricated backfill.
                owner.setAutoCommit(false);
                try {
                    execute(owner, "ALTER TABLE public.message_admission_r3b DISABLE TRIGGER immutable_message_admission_r3b");
                    execute(owner, "DELETE FROM public.message_admission_r3b WHERE operation_id=" + lit(unsigned));
                    execute(owner, "ALTER TABLE public.message_admission_r3b ENABLE TRIGGER immutable_message_admission_r3b");
                    owner.commit();
                } finally {
                    owner.rollback();
                    owner.setAutoCommit(true);
                }
                // A competing reader/writer must not allow a partially applied V113.
                owner.setAutoCommit(false);
                try {
                    execute(owner, "LOCK TABLE public.message_admission_r3b IN ACCESS SHARE MODE");
                    var locked = assertThrows(Exception.class, () -> migrateToHistoricalVersion(url, "113"));
                    assertTrue(locked.getMessage().contains("55P03") || locked.getMessage().contains("lock timeout"),
                        locked.getMessage());
                } finally {
                    owner.rollback();
                    owner.setAutoCommit(true);
                }
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='113'"));
            }
            migrate(url);
            migrate(url);
            try (var owner = connect(url, MIGRATOR); var worker = connect(url, WORKER); var app = connect(url, APP)) {
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='112' AND success"));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='113' AND success"));
                assertEquals(1L, number(owner, "SELECT count(*) FROM public.flyway_schema_history WHERE version='114' AND success"));
                verifyMessageRequestIsolation(owner, app, worker);
                assertTrue(flag(owner, "SELECT to_regprocedure('public.apply_message_r3b(uuid)') IS NULL"));
                denied(owner, "23514", "INSERT INTO public.message_admission_r3b DEFAULT VALUES");
                denied(owner, "23514", "INSERT INTO public.message_journal_r3b DEFAULT VALUES");
                for (var login : List.of(app, worker)) {
                    for (String table : List.of("message_admission_r3b", "message_journal_r3b")) {
                        denied(login, "42501", "SELECT * FROM public." + table);
                        denied(login, "42501", "DELETE FROM public." + table);
                    }
                }
                for (var change : List.of(
                    List.of("GRANT SELECT (permit_id) ON public.message_admission_r3b TO safeai_chat_erasure_worker",
                        "REVOKE SELECT (permit_id) ON public.message_admission_r3b FROM safeai_chat_erasure_worker"),
                    List.of("GRANT EXECUTE ON FUNCTION public.guard_message_admission_r3b() TO safeai_chat_erasure_worker",
                        "REVOKE EXECUTE ON FUNCTION public.guard_message_admission_r3b() FROM safeai_chat_erasure_worker"),
                    List.of("ALTER TABLE public.message_journal_r3b DISABLE TRIGGER immutable_message_journal_r3b",
                        "ALTER TABLE public.message_journal_r3b ENABLE TRIGGER immutable_message_journal_r3b"),
                    List.of("ALTER TABLE public.message_admission_r3b DISABLE TRIGGER sealed_message_admission_r3b",
                        "ALTER TABLE public.message_admission_r3b ENABLE TRIGGER sealed_message_admission_r3b"),
                    List.of("ALTER TABLE public.message_journal_r3b DISABLE TRIGGER sealed_message_journal_r3b",
                        "ALTER TABLE public.message_journal_r3b ENABLE TRIGGER sealed_message_journal_r3b"))) {
                    execute(owner, change.getFirst());
                    try {
                        var failure = assertThrows(SQLException.class, () -> migrate(url));
                        assertTrue(failure.getMessage().contains("V113"), failure.getMessage());
                    } finally {
                        execute(owner, change.getLast());
                    }
                }
            }
            // The migration entry point must reject unsafe role drift before
            // Flyway, even if the V113 catalog itself has not changed.
            String v113Acl;
            try (var input = getClass().getResourceAsStream("/db/acl/runtime-v90.sql")) {
                assertNotNull(input);
                String acl = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                int start = acl.indexOf("DO $v113_acl$");
                int end = acl.indexOf("$v113_acl$;", start);
                assertTrue(start >= 0 && end > start);
                v113Acl = acl.substring(start, end + "$v113_acl$;".length());
            }
            try (var owner = connect(url, MIGRATOR); var concurrent = connect(url, MIGRATOR)) {
                assertV113RequiresReadCommitted(owner, v113Acl, "V113 ACL requires READ COMMITTED");
                owner.setAutoCommit(false);
                concurrent.setAutoCommit(false);
                try {
                    execute(owner, "LOCK TABLE public.message_admission_r3b IN ROW EXCLUSIVE MODE");
                    execute(concurrent, "SET LOCAL lock_timeout='500ms'");
                    denied(concurrent, "55P03", v113Acl);
                } finally {
                    concurrent.rollback();
                    concurrent.setAutoCommit(true);
                    owner.rollback();
                    owner.setAutoCommit(true);
                }
                // Both probes are transactional, and only affect the disposable DB.
                for (String drift : List.of(
                    "ALTER TABLE public.message_admission_r3b FORCE ROW LEVEL SECURITY",
                    "CREATE TABLE public.v113_external_fk_probe (permit_id uuid REFERENCES public.message_admission_r3b(permit_id))")) {
                    owner.setAutoCommit(false);
                    try {
                        execute(owner, drift);
                        var rejected = assertThrows(SQLException.class, () -> execute(owner, v113Acl));
                        assertTrue(rejected.getMessage().contains("V113 private table drift"), rejected.getMessage());
                    } finally {
                        owner.rollback();
                        owner.setAutoCommit(true);
                    }
                }
                owner.setAutoCommit(false);
                try {
                    execute(owner, v113Acl);
                } finally {
                    owner.rollback();
                    owner.setAutoCommit(true);
                }
            }
            try (var root = connect(url, pg.getUsername())) {
                for (var change : List.of(
                    List.of("ALTER ROLE safeai_migrator BYPASSRLS", "ALTER ROLE safeai_migrator NOBYPASSRLS"),
                    List.of("ALTER ROLE safeai_migrator CREATEROLE", "ALTER ROLE safeai_migrator NOCREATEROLE"),
                    List.of("ALTER ROLE safeai_migrator CREATEDB", "ALTER ROLE safeai_migrator NOCREATEDB"),
                    List.of("ALTER ROLE safeai_migrator REPLICATION", "ALTER ROLE safeai_migrator NOREPLICATION"),
                    List.of("ALTER ROLE safeai_migrator SUPERUSER", "ALTER ROLE safeai_migrator NOSUPERUSER"),
                    List.of("ALTER ROLE safeai_migrator INHERIT", "ALTER ROLE safeai_migrator NOINHERIT"),
                    List.of("GRANT safeai_migrator TO safeai_app", "REVOKE safeai_migrator FROM safeai_app"),
                    List.of("GRANT safeai_app TO safeai_migrator", "REVOKE safeai_app FROM safeai_migrator"))) {
                    execute(root, change.getFirst());
                    try {
                        var failure = assertThrows(IllegalStateException.class, () -> migrate(url));
                        assertEquals("Migration identity/database check failed", failure.getMessage());
                        // Independently exercise the second (post-Flyway) ACL gate.
                        try (var drifted = connect(url, MIGRATOR)) {
                            drifted.setAutoCommit(false);
                            try {
                                var aclFailure = assertThrows(SQLException.class, () -> execute(drifted, v113Acl));
                                assertTrue(aclFailure.getMessage().contains("V113 ownership or journal binding drift"),
                                    aclFailure.getMessage());
                            } finally {
                                drifted.rollback();
                            }
                        }
                    } finally {
                        execute(root, change.getLast());
                    }
                }
            }
            migrate(url);
            try (var owner = connect(url, MIGRATOR); var app = connect(url, APP)) {
                verifyMessageCatalog(owner, false);
                seed(owner);
                execute(app, "UPDATE public.chat_sessions SET archived_at=NULL,archived_by_user_id=NULL,version=version+1 WHERE id=" + lit(CHAT));
                try (var input = getClass().getResourceAsStream("/erasure-pending/message-worker.sql")) {
                    assertNotNull(input);
                    byte[] bytes = input.readAllBytes();
                    assertEquals("4cb71a73e1bb60462164e1294a7fa762c1c2a3ed0ffae1594f8966b082d6886b",
                        HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
                    var script = lab.resolve("V119_1__lab_message_worker.sql");
                    Files.write(script, bytes);
                    try (var resources = new ProductionResources()) {
                        resources.assertIsolated();
                        var flyway = Flyway.configure(resources).dataSource(url, MIGRATOR, PASSWORD)
                            .locations("classpath:db/migration", "filesystem:" + lab.toAbsolutePath())
                            .schemas("public").defaultSchema("public").createSchemas(false)
                            .baselineOnMigrate(false).cleanDisabled(true).outOfOrder(false)
                            .validateMigrationNaming(true).target("119.1").load();
                        flyway.getConfigurationExtension(PostgreSQLConfigurationExtension.class)
                            .setTransactionalLock(false);
                        assertEquals(1, flyway.migrate().migrationsExecuted);
                        flyway.validate();
                        assertEquals(0, flyway.migrate().migrationsExecuted);
                        assertEquals(1L, number(owner, """
                            SELECT count(*) FROM public.flyway_schema_history
                            WHERE version='119.1' AND script='V119_1__lab_message_worker.sql' AND success
                            """));
                        Files.writeString(script, "\n-- checksum drift\n", java.nio.file.StandardOpenOption.APPEND);
                        assertFalse(flyway.validateWithResult().validationSuccessful);
                        Files.write(script, bytes);
                        flyway.validate();
                    }
                }
                verifyMessagePlans(owner);
                checkMessageWorker(url, owner);
                verifyMessageRestore(pg, owner);
            }
        }
    }

    private static void verifyMessageRequestIsolation(Connection owner, Connection app, Connection worker)
            throws Exception {
        denied(worker, "42501", "SELECT id FROM public.message_erasure_requests_v114");
        denied(app, "42501", "DELETE FROM public.message_erasure_requests_v114");
        denied(app, "42501", "UPDATE public.message_erasure_requests_v114 SET submit_key=gen_random_uuid()");
        denied(app, "42501", "TRUNCATE public.message_erasure_requests_v114");
        String guard;
        try (var input = ChatExecutionV106MigrationIT.class.getResourceAsStream("/db/acl/runtime-v90.sql")) {
            assertNotNull(input);
            String acl = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            int start = acl.indexOf("DO $v114_acl$");
            int end = acl.indexOf("$shape114$;", start);
            assertTrue(start > 0 && end > start);
            guard = acl.substring(start, end + "$shape114$;".length());
        }
        execute(owner, guard);
        for (String drift : List.of(
                "DROP INDEX public.uq_message_request_active_v114",
                "ALTER TABLE public.message_erasure_requests_v114 DROP CONSTRAINT ck_message_request_withdrawal_v114",
                "ALTER TABLE public.message_erasure_requests_v114 DISABLE TRIGGER guard_message_request_v114",
                "GRANT SELECT(id) ON public.message_erasure_requests_v114 TO safeai_chat_erasure_worker",
                "GRANT EXECUTE ON FUNCTION public.guard_message_request_v114() TO safeai_app")) {
            owner.setAutoCommit(false);
            try {
                execute(owner, drift);
                var error = assertThrows(SQLException.class, () -> execute(owner, guard), drift);
                assertEquals("P0001", error.getSQLState());
                assertTrue(error.getMessage().contains("V114"), error.getMessage());
            } finally {
                owner.rollback();
                owner.setAutoCommit(true);
            }
        }
        execute(owner, guard);
    }

    private static void assertV113RequiresReadCommitted(Connection owner, String sql, String message) throws SQLException {
        owner.setAutoCommit(false);
        try {
            execute(owner, "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
            var failure = assertThrows(SQLException.class, () -> execute(owner, sql));
            assertEquals("P0001", failure.getSQLState());
            assertTrue(failure.getMessage().contains(message), failure.getMessage());
        } finally {
            owner.rollback();
            owner.setAutoCommit(true);
        }
    }

    private static void verifyMessageRestore(PostgreSQLContainer pg, Connection owner) throws Exception {
        String expected = messageSnapshot(owner);
        backupBackend(pg, "latest");
        String target = "safeai_r3b_restore";
        String copy = pg.getJdbcUrl().replace("/" + DB, "/" + target);
        assertNotEquals(pg.getJdbcUrl(), copy);
        try (var root = connect(pg.getJdbcUrl(), pg.getUsername())) {
            execute(root, "CREATE DATABASE safeai_r3b_restore TEMPLATE template0");
            execute(root, "REVOKE ALL ON DATABASE safeai_r3b_restore FROM PUBLIC");
            var result = pg.execInContainer("timeout", "90s", "pg_restore", "--no-password", "--exit-on-error",
                "--single-transaction", "-U", pg.getUsername(), "-d", target, "/tmp/safeai-v111-latest.dump");
            assertEquals(0, result.getExitCode(), result.getStderr());
            execute(root, "GRANT CONNECT ON DATABASE safeai_r3b_restore TO safeai_migrator,safeai_chat_erasure_worker,safeai_app");
            execute(root, "GRANT TEMPORARY ON DATABASE safeai_r3b_restore TO safeai_migrator");
            try (var restored = connect(copy, MIGRATOR); var worker = connect(copy, WORKER); var app = connect(copy, APP)) {
                assertEquals(target, text(restored, "SELECT current_database()"));
                assertEquals(expected, messageSnapshot(restored));
                assertEquals(2L, number(restored, "SELECT count(*) FROM public.message_journal_r3b"));
                verifyMessageCatalog(restored, true);
                for (var login : List.of(app, worker)) {
                    denied(login, "42501", "SELECT * FROM public.message_journal_r3b");
                    denied(login, "42501", "UPDATE public.message_admission_r3b SET revoked=true");
                }
                String operation = text(restored, "SELECT operation_id::text FROM public.message_journal_r3b LIMIT 1");
                assertTrue(flag(restored, "SELECT has_function_privilege('safeai_chat_erasure_worker',"
                    + "'public.apply_message_r3b(uuid)','EXECUTE')"));
                assertEquals("false", text(worker, "SELECT public.apply_message_r3b(" + lit(UUID.fromString(operation)) + ")::text"));
                denied(restored, "23514", "DELETE FROM public.message_journal_r3b");
                denied(restored, "23514", "INSERT INTO public.message_admission_r3b DEFAULT VALUES");
                denied(restored, "23514", "INSERT INTO public.message_journal_r3b DEFAULT VALUES");
                assertEquals(expected, messageSnapshot(restored));
            }
        }
        System.out.println("V113 LAB RESTORE PASS: two journal rows, exact content, restored ACL, foreign database denied");
    }

    private static void verifyMessageCatalog(Connection owner, boolean labRestore) throws Exception {
        String catalog;
        try (var input = ChatExecutionV106MigrationIT.class.getResourceAsStream("/db/acl/runtime-v90.sql")) {
            assertNotNull(input);
            String acl = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            int start = acl.indexOf("DO $shape113$");
            assertTrue(start > 0);
            String production = acl.substring(start);
            if (labRestore) {
                // A restored LAB copy must contain the additional deferred constraint, never accepted in production.
                assertEquals("safeai_r3b_restore", text(owner, "SELECT current_database()"));
                assertEquals(1L, number(owner, """
                    SELECT count(*) FROM pg_trigger t JOIN pg_constraint c ON c.oid=t.tgconstraint
                    WHERE t.tgrelid='public.message_journal_r3b'::regclass
                      AND t.tgname='zz_confirm_message_mask_lab' AND t.tgenabled='O'
                      AND t.tgfoid='public.confirm_message_mask_lab()'::regprocedure
                      AND t.tgtype=5 AND t.tgdeferrable AND t.tginitdeferred
                      AND t.tgqual IS NULL AND t.tgnargs=0 AND NOT t.tgisinternal
                      AND c.contype='t' AND c.conname=t.tgname
                    """));
                var rejection = assertThrows(SQLException.class, () -> execute(owner, production));
                assertTrue(rejection.getMessage().contains("V113 catalog mismatch"));
                // Exclude only the verified LAB-only constraint from the structural comparison.
                String anchor = "LEFT JOIN relations other ON other.oid=c.confrelid";
                assertTrue(production.contains(anchor));
                catalog = production.replace(anchor, anchor
                    + " WHERE NOT (r.side='p' AND r.relname='message_journal_r3b'"
                    + " AND c.contype='t' AND c.conname='zz_confirm_message_mask_lab')");

            } else {
                catalog = production;
            }
        }
        execute(owner, catalog);
        for (String mutation : List.of(
            "ALTER TABLE public.message_admission_r3b ALTER COLUMN revoked SET DEFAULT true",
            "ALTER TABLE public.message_admission_r3b ALTER COLUMN owner_id DROP NOT NULL",
            "ALTER TABLE public.message_admission_r3b ADD COLUMN unexpected integer",
            "ALTER TABLE public.message_admission_r3b ALTER COLUMN token_version TYPE numeric",
            "ALTER TABLE public.message_admission_r3b DROP CONSTRAINT message_admission_r3b_check1,"
                + " ADD CONSTRAINT message_admission_r3b_check1 CHECK (operation_id IS NOT NULL)",
            "ALTER TABLE public.message_journal_r3b DROP CONSTRAINT message_journal_r3b_outcome_check",
            "ALTER TABLE public.message_journal_r3b DROP CONSTRAINT message_journal_r3b_message_id_key",
            "ALTER TABLE public.message_journal_r3b DROP CONSTRAINT journal_admission_r3b",
            "ALTER TABLE public.message_journal_r3b DROP CONSTRAINT journal_signed_admission_r3b",
            "ALTER TABLE public.message_admission_r3b ALTER COLUMN trust_digest DROP NOT NULL",
            "ALTER TABLE public.message_admission_r3b DROP CONSTRAINT message_signed_digests_r3b",
            "ALTER TABLE public.message_admission_r3b DROP CONSTRAINT message_admission_r3b_permit_digest_key",
            "CREATE TABLE public.v113_external_fk_probe (permit_id uuid REFERENCES public.message_admission_r3b(permit_id))")) {
            owner.setAutoCommit(false);
            try {
                execute(owner, mutation);
                var error = assertThrows(SQLException.class, () -> execute(owner, catalog), mutation);
                assertEquals("P0001", error.getSQLState());
                assertTrue(error.getMessage().contains("V113 catalog mismatch"));
            } finally {
                owner.rollback();
                owner.setAutoCommit(true);
            }
        }
        execute(owner, catalog);
    }

    private static void verifyMessagePlans(Connection owner) throws SQLException {
        owner.setAutoCommit(false);
        try {
            execute(owner, """
                INSERT INTO public.message_admission_r3b(operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,chat_version,token_version,
                  auth_version,policy_version,authority_epoch,holds_epoch,issued_at,expires_at,revoked,
                  deployment_id,request_id,case_id,reviewer_id,approver_id,case_version,review_version,
                  reviewer_token_version,approver_token_version,intake_digest,manifest_digest,evidence_digest,
                  trust_revision,trust_digest,signing_key_id,identity_nonce,manifest_nonce,decision_nonce,
                  permit_nonce,permit_signature,permit_digest)
                SELECT gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),
                       gen_random_uuid(),'MESSAGE_CONTENT',1,1,1,1,1,1,now(),now()+interval '1 minute',false,
                       gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),
                       1,1,1,1,sha256(uuid_send(gen_random_uuid())),sha256(uuid_send(gen_random_uuid())),
                       sha256(uuid_send(gen_random_uuid())),1,sha256(uuid_send(gen_random_uuid())),
                       'LAB_ONLY_NO_PERMIT',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),
                       decode(repeat('11',64),'hex'),sha256(uuid_send(gen_random_uuid()))
                FROM generate_series(1,10000)
                """);
            execute(owner, """
                INSERT INTO public.message_journal_r3b(operation_id,permit_id,tenant_id,chat_id,message_id,scope,owner_id,request_id,permit_digest)
                SELECT operation_id,permit_id,tenant_id,chat_id,message_id,scope,owner_id,request_id,permit_digest FROM public.message_admission_r3b
                """);
            execute(owner, "ANALYZE public.message_admission_r3b");
            execute(owner, "ANALYZE public.message_journal_r3b");
            try (var st = owner.createStatement(); var rows = st.executeQuery(
                    "SELECT operation_id,permit_id,message_id FROM public.message_journal_r3b LIMIT 1")) {
                assertTrue(rows.next());
                for (String column : List.of("operation_id", "permit_id", "message_id")) {
                    String relation = column.equals("operation_id") ? "message_admission_r3b" : "message_journal_r3b";
                    try (var query = owner.prepareStatement("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) SELECT * FROM public."
                            + relation + " WHERE " + column + "=?")) {
                        query.setObject(1, rows.getObject(column, UUID.class));
                        try (var plan = query.executeQuery()) {
                            assertTrue(plan.next());
                            String json = plan.getString(1);
                            assertTrue(json.contains("Index Scan") || json.contains("Bitmap Index Scan"), json);
                            assertFalse(json.contains("Seq Scan"), json);
                            assertTrue(json.contains("\"Actual Rows\": 1,"), json);
                        }
                    }
                }
            }
        } finally {
            owner.rollback();
            owner.setAutoCommit(true);
        }
        assertEquals(0L, number(owner, "SELECT count(*) FROM public.message_admission_r3b"));
        assertEquals(0L, number(owner, "SELECT count(*) FROM public.message_journal_r3b"));
        System.out.println("V113 PLAN PASS: 10000 synthetic rows, three indexed lookups, rolled back");
    }

    private static String messageSnapshot(Connection c) throws SQLException {
        execute(c, "SET TIME ZONE 'UTC'");
        return text(c, """
            SELECT encode(sha256(convert_to(jsonb_build_array(
                (SELECT jsonb_agg(to_jsonb(a) ORDER BY operation_id) FROM public.message_admission_r3b a),
                (SELECT jsonb_agg(to_jsonb(j) ORDER BY operation_id) FROM public.message_journal_r3b j),
                (SELECT jsonb_agg(to_jsonb(m) ORDER BY m.id) FROM public.chat_messages m
                 JOIN public.message_journal_r3b j ON j.message_id=m.id)
            )::text,'UTF8')),'hex')
            """);
    }

    private static void checkMessageWorker(String url, Connection owner) throws Exception {
        UUID reply = UUID.randomUUID();
        execute(owner, """
            INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,reply_to_message_id,
              requested_model,model,provider_message_id,provider_request_id,ai_response_status,finish_reason,
              input_tokens,output_tokens,usage_status,cost_usd,pricing_status,currency,pricing_version,
              pricing_calculated_at,created_at,status)
            VALUES (%s,%s,%s,'ASSISTANT','answer',%s,'mock-safeai','mock-safeai','mock-message','mock-request',
              'COMPLETED','completed',10,20,'AVAILABLE',0,'FREE','USD','mock-2026-01',now(),now(),'COMPLETED')
            """.formatted(lit(reply), lit(CHAT), lit(ORG), lit(MESSAGE)));
        assertEquals(0L, number(owner, """
            SELECT count(*) FROM pg_roles WHERE rolname IN ('safeai_app','safeai_chat_erasure_worker')
              AND has_function_privilege(oid,'public.apply_message_r3b(uuid)','EXECUTE')
            """));
        try (var app = connect(url, APP); var restricted = connect(url, WORKER)) {
            assertThrows(IllegalStateException.class, () -> LabMessageErasureJdbc.apply(restricted, reply));
            for (var session : List.of(app, restricted)) {
                session.setAutoCommit(false);
                try {
                    assertEquals("42501", assertThrows(SQLException.class,
                        () -> LabMessageErasureJdbc.apply(session, reply)).getSQLState());
                } finally {
                    session.rollback();
                }
            }
        }
        // Test-only privilege. No production issuer or grant is installed.
        execute(owner, "GRANT EXECUTE ON FUNCTION public.apply_message_r3b(uuid) TO safeai_chat_erasure_worker");
        try (var worker = connect(url, WORKER)) {
            assertThrows(SQLException.class, () -> execute(worker, "DELETE FROM public.message_admission_r3b"));
            assertThrows(SQLException.class, () -> execute(worker,
                "UPDATE public.chat_messages SET content='[СОДЕРЖИМОЕ УДАЛЕНО]' WHERE id=" + lit(MESSAGE)));
            execute(owner, "CREATE TEMP TABLE candidate_r3b (LIKE public.message_admission_r3b)");
            for (UUID id : List.of(MESSAGE, reply)) {
                UUID operation = UUID.randomUUID();
                String call = "SELECT public.apply_message_r3b(" + lit(operation) + ")::text";
                assertEquals("false", text(worker, call));
                execute(owner, """
                    INSERT INTO public.message_admission_r3b(operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,chat_version,token_version,
                        auth_version,policy_version,authority_epoch,holds_epoch,issued_at,expires_at,revoked,
                        deployment_id,request_id,case_id,reviewer_id,approver_id,case_version,review_version,
                        reviewer_token_version,approver_token_version,intake_digest,manifest_digest,evidence_digest,
                        trust_revision,trust_digest,signing_key_id,identity_nonce,manifest_nonce,decision_nonce,
                        permit_nonce,permit_signature,permit_digest)
                    SELECT %s,gen_random_uuid(),s.organization_id,s.user_id,s.id,%s,'%s',s.version,
                      u.token_version,o.auth_version,p.version,e.authority_epoch,e.all_holds_epoch,
                      now(),now()+interval '2 minutes',false,
                      gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),
                       1,1,1,1,sha256(uuid_send(gen_random_uuid())),sha256(uuid_send(gen_random_uuid())),
                       sha256(uuid_send(gen_random_uuid())),1,sha256(uuid_send(gen_random_uuid())),
                       'LAB_ONLY_NO_PERMIT',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),
                       decode(repeat('11',64),'hex'),sha256(uuid_send(gen_random_uuid()))
                    FROM public.chat_sessions s JOIN public.users u ON u.id=s.user_id
                    JOIN public.organizations o ON o.id=s.organization_id
                    CROSS JOIN public.platform_erasure_policy_v102 p CROSS JOIN public.erasure_execution_epochs_v106 e
                    WHERE s.id=%s AND p.singleton AND e.singleton
                    """.formatted(lit(operation), lit(id), id.equals(MESSAGE) ? "MESSAGE_CONTENT" : "AI_RESPONSE_CONTENT", lit(CHAT)));
                String content = "SELECT content FROM public.chat_messages WHERE id=" + lit(id);
                String original = text(owner, content);
                for (String mutation : List.of("revoked=true", "chat_version=chat_version+1",
                    "owner_id=gen_random_uuid()", "tenant_id=gen_random_uuid()", "holds_epoch=holds_epoch+1",
                    "policy_version=policy_version+1", "authority_epoch=authority_epoch+1",
                    "token_version=token_version+1", "auth_version=auth_version+1",
                    "issued_at=now()-interval '2 minutes',expires_at=now()-interval '1 minute'",
                    "scope=CASE scope WHEN 'MESSAGE_CONTENT' THEN 'AI_RESPONSE_CONTENT' ELSE 'MESSAGE_CONTENT' END")) {
                    UUID invalid = UUID.randomUUID();
                    stageAdmission(owner, operation, invalid);
                    execute(owner, "UPDATE pg_temp.candidate_r3b SET " + mutation);
                    execute(owner, "INSERT INTO public.message_admission_r3b SELECT * FROM pg_temp.candidate_r3b");
                    assertEquals("false", text(worker, "SELECT public.apply_message_r3b(" + lit(invalid) + ")::text"), mutation);
                    assertEquals(original, text(owner, content));
                }
                String target = " WHERE operation_id=" + lit(operation);
                for (String change : List.of("message_id=gen_random_uuid()", "revoked=true,chat_version=chat_version+1",
                    "expires_at=expires_at+interval '1 second'", "permit_id=gen_random_uuid()",
                    "trust_revision=trust_revision+1", "permit_digest=sha256(uuid_send(gen_random_uuid()))",
                    "manifest_digest=sha256(uuid_send(gen_random_uuid()))", "signing_key_id='other'")) {
                    assertEquals("23514", assertThrows(SQLException.class, () -> execute(owner,
                        "UPDATE public.message_admission_r3b SET " + change + target)).getSQLState());
                }
                assertEquals("23514", assertThrows(SQLException.class, () -> execute(owner,
                    "DELETE FROM public.message_admission_r3b" + target)).getSQLState());
                for (String field : List.of("token_version", "auth_version", "policy_version", "authority_epoch",
                    "holds_epoch", "chat_version")) {
                    stageAdmission(owner, operation, UUID.randomUUID());
                    execute(owner, "UPDATE pg_temp.candidate_r3b SET " + field + "=-1");
                    assertEquals("23514", assertThrows(SQLException.class, () -> execute(owner,
                        "INSERT INTO public.message_admission_r3b SELECT * FROM pg_temp.candidate_r3b")).getSQLState());
                }
                // V113 rejects malformed evidence and within-envelope replay even in the lab.
                for (String mutation : List.of("request_id='00000000-0000-0000-0000-000000000000'",
                    "reviewer_id=owner_id", "approver_id=reviewer_id", "trust_revision=0",
                    "case_version=-1", "review_version=-1", "reviewer_token_version=-1",
                    "manifest_digest=decode('11','hex')", "permit_signature=decode('11','hex')",
                    "signing_key_id='bad key'", "manifest_nonce=identity_nonce")) {
                    stageAdmission(owner, operation, UUID.randomUUID());
                    execute(owner, "UPDATE pg_temp.candidate_r3b SET " + mutation);
                    assertEquals("23514", assertThrows(SQLException.class, () -> execute(owner,
                        "INSERT INTO public.message_admission_r3b SELECT * FROM pg_temp.candidate_r3b")).getSQLState(), mutation);
                }
                for (String field : List.of("request_id", "permit_digest", "permit_nonce")) {
                    stageAdmission(owner, operation, UUID.randomUUID());
                    execute(owner, "UPDATE pg_temp.candidate_r3b SET " + field
                        + "=(SELECT " + field + " FROM public.message_admission_r3b" + target + ")");
                    assertEquals("23505", assertThrows(SQLException.class, () -> execute(owner,
                        "INSERT INTO public.message_admission_r3b SELECT * FROM pg_temp.candidate_r3b")).getSQLState(), field);
                }
                UUID revoked = UUID.randomUUID();
                stageAdmission(owner, operation, revoked);
                execute(owner, "INSERT INTO public.message_admission_r3b SELECT * FROM pg_temp.candidate_r3b");
                execute(owner, "UPDATE public.message_admission_r3b SET revoked=true WHERE operation_id=" + lit(revoked));
                assertEquals("false", text(worker, "SELECT public.apply_message_r3b(" + lit(revoked) + ")::text"));
                assertEquals("23514", assertThrows(SQLException.class, () -> execute(owner,
                    "UPDATE public.message_admission_r3b SET revoked=false WHERE operation_id=" + lit(revoked))).getSQLState());
                assertEquals("23503", assertThrows(SQLException.class, () -> execute(owner, """
                    INSERT INTO public.message_journal_r3b(operation_id,permit_id,tenant_id,chat_id,message_id,scope,owner_id,request_id,permit_digest)
                    SELECT operation_id,gen_random_uuid(),tenant_id,chat_id,message_id,scope,owner_id,request_id,permit_digest
                    FROM public.message_admission_r3b
                    """ + target)).getSQLState());
                assertEquals("23503", assertThrows(SQLException.class, () -> execute(owner, """
                    INSERT INTO public.message_journal_r3b(operation_id,permit_id,tenant_id,chat_id,message_id,scope,
                        owner_id,request_id,permit_digest)
                    SELECT operation_id,permit_id,tenant_id,chat_id,message_id,scope,owner_id,request_id,
                        sha256(uuid_send(gen_random_uuid())) FROM public.message_admission_r3b
                    """ + target)).getSQLState());
                for (String relation : List.of("user_roles", "chat_retention_holds_v86", "erasure_review_holds_v105")) {
                    owner.setAutoCommit(false);
                    try {
                        execute(owner, "LOCK TABLE public." + relation + " IN ROW EXCLUSIVE MODE");
                        assertEquals("55P03", assertThrows(SQLException.class, () -> text(worker, call)).getSQLState());
                    } finally {
                        owner.rollback();
                        owner.setAutoCommit(true);
                    }
                    assertEquals(original, text(owner, content));
                }
                assertEquals("23514", assertThrows(SQLException.class, () -> execute(owner, """
                    INSERT INTO public.message_journal_r3b(operation_id,permit_id,tenant_id,chat_id,message_id,scope,owner_id,request_id,permit_digest)
                    SELECT operation_id,permit_id,tenant_id,chat_id,message_id,scope,owner_id,request_id,permit_digest
                    FROM public.message_admission_r3b
                    """ + target)).getSQLState());
                // Simulate a later BEFORE trigger silently restoring OLD after the normal guard.
                execute(owner, """
                    CREATE FUNCTION public.no_mask_lab() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RETURN OLD; END $$;
                    CREATE TRIGGER zzzz_no_mask_lab BEFORE UPDATE ON public.chat_messages
                    FOR EACH ROW EXECUTE FUNCTION public.no_mask_lab()
                    """);
                worker.setAutoCommit(false);
                try {
                    assertTrue(LabMessageErasureJdbc.apply(worker, operation));
                    var failure = assertThrows(SQLException.class, worker::commit);
                    assertEquals("23514", failure.getSQLState());
                    assertTrue(failure.getMessage().contains("MESSAGE_MASK_NOT_CONFIRMED"));
                } finally {
                    worker.rollback();
                    worker.setAutoCommit(true);
                    execute(owner, "DROP TRIGGER zzzz_no_mask_lab ON public.chat_messages");
                    execute(owner, "DROP FUNCTION public.no_mask_lab()");
                }
                assertEquals(original, text(owner, content));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.message_journal_r3b" + target));
                worker.setAutoCommit(false);
                try {
                    assertTrue(LabMessageErasureJdbc.apply(worker, operation));
                    assertEquals(original, text(owner, content));
                    // Revocation cannot race past the worker's admission row lock.
                    execute(owner, "SET lock_timeout='500ms'");
                    try {
                        assertEquals("55P03", assertThrows(SQLException.class, () -> execute(owner,
                            "UPDATE public.message_admission_r3b SET revoked=true" + target)).getSQLState());
                    } finally {
                        execute(owner, "RESET lock_timeout");
                    }
                } finally {
                    worker.rollback();
                    worker.setAutoCommit(true);
                }
                assertEquals(original, text(owner, content));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.message_journal_r3b WHERE message_id=" + lit(id)));
                // A disconnected transaction cannot leave a durable reservation or mask.
                try (var lost = connect(url, WORKER)) {
                    lost.setAutoCommit(false);
                    assertTrue(LabMessageErasureJdbc.apply(lost, operation));
                    lost.abort(Runnable::run);
                    assertTrue(lost.isClosed());
                }
                // Wait for server-side rollback, then read the result through a fresh snapshot.
                execute(owner, "SET lock_timeout='5s'");
                try {
                    execute(owner, "SELECT operation_id FROM public.message_admission_r3b" + target + " FOR UPDATE");
                } finally {
                    execute(owner, "RESET lock_timeout");
                }
                assertEquals(original, text(owner, content));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.message_journal_r3b" + target));
                var start = new CountDownLatch(2);
                try (var pool = Executors.newFixedThreadPool(2)) {
                    java.util.concurrent.Callable<Boolean> contender = () -> {
                        try (var other = connect(url, WORKER)) {
                            start.countDown();
                            assertTrue(start.await(5, TimeUnit.SECONDS));
                            other.setAutoCommit(false);
                            boolean applied = LabMessageErasureJdbc.apply(other, operation);
                            other.commit();
                            if (applied) {
                                other.abort(Runnable::run);
                                assertTrue(other.isClosed());
                            }
                            return applied;
                        }
                    };
                    var left = pool.submit(contender);
                    var right = pool.submit(contender);
                    assertEquals(List.of(false, true), Stream.of(left.get(10, TimeUnit.SECONDS),
                        right.get(10, TimeUnit.SECONDS)).sorted().toList());
                }
                assertEquals("[СОДЕРЖИМОЕ УДАЛЕНО]", text(owner, content));
                assertEquals("23514", assertThrows(SQLException.class, () -> execute(owner,
                    "UPDATE public.message_admission_r3b SET revoked=true" + target)).getSQLState());
                if (id.equals(MESSAGE)) assertEquals("answer", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(reply)));
                try (var restarted = connect(url, WORKER)) {
                    restarted.setAutoCommit(false);
                    assertFalse(LabMessageErasureJdbc.apply(restarted, operation));
                    restarted.commit();
                }
            }
            assertEquals("23514", assertThrows(SQLException.class,
                () -> execute(owner, "TRUNCATE public.message_journal_r3b")).getSQLState());
            assertEquals(2L, number(owner, "SELECT count(*) FROM public.message_journal_r3b"));
            assertEquals(1L, number(owner, "SELECT count(*) FROM public.chat_messages WHERE id=" + lit(reply)
                + " AND reply_to_message_id=" + lit(MESSAGE) + " AND input_tokens=10 AND output_tokens=20"));
        }
    }

    private static void stageAdmission(Connection owner, UUID source, UUID candidate) throws SQLException {
        execute(owner, "TRUNCATE pg_temp.candidate_r3b");
        execute(owner, "INSERT INTO pg_temp.candidate_r3b SELECT * FROM public.message_admission_r3b"
            + " WHERE operation_id=" + lit(source));
        execute(owner, "UPDATE pg_temp.candidate_r3b SET operation_id=" + lit(candidate)
            + ",permit_id=gen_random_uuid(),request_id=gen_random_uuid(),permit_digest=sha256(uuid_send(gen_random_uuid()))"
            + ",identity_nonce=gen_random_uuid(),manifest_nonce=gen_random_uuid(),decision_nonce=gen_random_uuid(),permit_nonce=gen_random_uuid()");
    }

    @Test
    void sealedCandidatesCompeteForOneDurableLabSlotWithoutExecution() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName(DB).withUsername("v106_test_root").withPassword(PASSWORD)) {
            pg.start();
            String url = pg.getJdbcUrl();
            bootstrap(url, pg.getUsername());
            migrate(url);
            try (var owner = connect(url, MIGRATOR)) {
                seed(owner);
                execute(owner, "UPDATE public.chat_execution_cutover_v106 SET mode='SEALED'");
                exerciseReplayFence(url, owner);
                assertEquals("V106 test content", text(owner, "SELECT content FROM public.chat_messages WHERE id=" + lit(MESSAGE)));
                assertEquals(0L, number(owner, "SELECT count(*) FROM public.chat_erasure_operations_v86"));
            }
        }
    }

    // Disposable database only. A recorded candidate is never an execution credential.
    private static void exerciseReplayFence(String url, Connection owner) throws Exception {
        execute(owner, """
            CREATE TABLE public.lab_replay_slot (
                permit_id uuid PRIMARY KEY REFERENCES public.erasure_execution_permits_v106(permit_id),
                organization_id uuid NOT NULL, request_id uuid NOT NULL, chat_id uuid NOT NULL,
                resource_version bigint NOT NULL, UNIQUE(organization_id,request_id),
                UNIQUE(organization_id,chat_id,resource_version))
            """);
        execute(owner, """
            CREATE TABLE public.lab_receipt_obligations (
                permit_id uuid PRIMARY KEY REFERENCES public.lab_replay_slot(permit_id),
                request_id uuid UNIQUE NOT NULL,
                obligations text NOT NULL CHECK (obligations='ORIGINAL_RETAINED,BACKUP_UNKNOWN,HOLD_UNKNOWN,PROVIDER_UNKNOWN'),
                signature bytea CHECK (octet_length(signature)=64))
            """);
        // Only a disposable projection may be redacted. Keep the actual V86 data untouched.
        execute(owner, """
            CREATE TABLE public.lab_execution_target (
                chat_id uuid PRIMARY KEY, organization_id uuid NOT NULL, owner_id uuid NOT NULL,
                resource_version bigint NOT NULL, content text NOT NULL,
                applied_permit uuid UNIQUE REFERENCES public.lab_replay_slot(permit_id))
            """);
        try (var copy = owner.prepareStatement("""
            INSERT INTO public.lab_execution_target(chat_id,organization_id,owner_id,resource_version,content)
            SELECT s.id,s.organization_id,s.user_id,s.version,m.content
            FROM public.chat_sessions s JOIN public.chat_messages m
              ON m.session_id=s.id AND m.organization_id=s.organization_id
            WHERE s.id=? AND m.id=? AND s.archived_at IS NOT NULL AND s.erasure_state='AVAILABLE'
            """)) {
            copy.setObject(1, CHAT);
            copy.setObject(2, MESSAGE);
            assertEquals(1, copy.executeUpdate());
        }
        UUID first = UUID.randomUUID(), second = UUID.randomUUID(), revoked = UUID.randomUUID();
        for (UUID id : List.of(first, second, revoked)) execute(owner, record(id, UUID.randomUUID(), 0));
        execute(owner, "UPDATE public.erasure_execution_permits_v106 SET state='REVOKED' WHERE permit_id=" + lit(revoked));
        assertFalse(tryLabSlot(url, revoked, ORG, true));
        assertFalse(tryLabSlot(url, first, UUID.randomUUID(), true));
        assertTrue(tryLabSlot(url, first, ORG, false));
        assertEquals(0L, number(owner, "SELECT count(*) FROM public.lab_replay_slot"));

        assertUnchangedLabTarget(owner);
        execute(owner, "UPDATE public.lab_execution_target SET resource_version=2 WHERE resource_version=1");
        assertFalse(tryLabSlot(url, first, ORG, true));
        assertUnchangedLabTarget(owner);
        execute(owner, "UPDATE public.lab_execution_target SET resource_version=1 WHERE resource_version=2");
        // Force a real PostgreSQL error after reservation. Neither write may survive.
        execute(owner, "ALTER TABLE public.lab_execution_target ADD CONSTRAINT lab_fault CHECK (applied_permit IS NULL)");
        var failed = assertThrows(SQLException.class, () -> tryLabSlot(url, first, ORG, true));
        assertEquals("23514", failed.getSQLState());
        assertUnchangedLabTarget(owner);
        execute(owner, "ALTER TABLE public.lab_execution_target DROP CONSTRAINT lab_fault");

        var ready = new CountDownLatch(8);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < 8; i++) {
                UUID candidate = i % 2 == 0 ? first : second;
                tasks.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return tryLabSlot(url, candidate, ORG, true);
                }));
            }
            boolean allReady = ready.await(10, TimeUnit.SECONDS);
            start.countDown();
            assertTrue(allReady);
            int winners = 0;
            for (var task : tasks) if (task.get(20, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
        }
        // Reconnect without relying on the winning connection or its acknowledgement.
        assertFalse(tryLabSlot(url, first, ORG, true));
        assertFalse(tryLabSlot(url, second, ORG, true));
        assertEquals(1L, number(owner, "SELECT count(*) FROM public.lab_replay_slot"));
        assertEquals(24L, number(owner, "SELECT count(*) FROM public.erasure_execution_identifiers_v106"));
        assertEquals(1L, number(owner, """
            SELECT count(*) FROM public.lab_execution_target t JOIN public.lab_replay_slot l
              ON l.permit_id=t.applied_permit AND l.organization_id=t.organization_id
              AND l.chat_id=t.chat_id AND l.resource_version=t.resource_version
            WHERE t.content='[СОДЕРЖИМОЕ УДАЛЕНО]'
            """));
        checkCommittedLabReceipt(url);
    }

    // Sign only the committed LAB projection. No user text or production credential in the payload.
    private static String labReceiptPayload(Connection c) throws SQLException {
        try (var statement = c.prepareStatement("""
            SELECT l.permit_id,l.organization_id,l.request_id,l.chat_id,l.resource_version,
                   p.manifest_digest,p.evidence_digest,r.obligations
            FROM public.lab_receipt_obligations r
            JOIN public.lab_replay_slot l ON l.permit_id=r.permit_id
            JOIN public.lab_execution_target t ON t.applied_permit=l.permit_id
              AND t.chat_id=l.chat_id AND t.organization_id=l.organization_id
              AND t.resource_version=l.resource_version
            JOIN public.erasure_execution_permits_v106 p ON p.permit_id=l.permit_id
              AND p.request_id=l.request_id AND p.organization_id=l.organization_id
              AND p.chat_id=l.chat_id AND p.resource_version=l.resource_version AND p.owner_id=t.owner_id
            WHERE l.organization_id=? AND l.request_id=? AND l.chat_id=?
              AND t.content='[СОДЕРЖИМОЕ УДАЛЕНО]'
            """)) {
            statement.setObject(1, ORG);
            statement.setObject(2, REQUEST);
            statement.setObject(3, CHAT);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                var result = new StringBuilder("SAFEAI/LAB/RECEIPT/V1|PROJECTION_ONLY|ONE_ROW");
                for (int i = 1; i <= 8; i++) result.append('|').append(rows.getString(i));
                assertFalse(rows.next());
                return result.toString();
            }
        }
    }

    private static boolean verifyLabReceipt(java.security.PublicKey key, String payload, byte[] signature)
        throws java.security.GeneralSecurityException {
        var verifier = java.security.Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return verifier.verify(signature);
    }

    private static void checkCommittedLabReceipt(String url) throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var key = generator.generateKeyPair();
        try (var signerConnection = connect(url, MIGRATOR)) {
            var signer = java.security.Signature.getInstance("Ed25519");
            signer.initSign(key.getPrivate());
            signer.update(labReceiptPayload(signerConnection).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try (var save = signerConnection.prepareStatement("""
                UPDATE public.lab_receipt_obligations SET signature=?
                WHERE request_id=? AND signature IS NULL
                """)) {
                save.setBytes(1, signer.sign());
                save.setObject(2, REQUEST);
                assertEquals(1, save.executeUpdate());
                assertEquals(0, save.executeUpdate());
            }
        }
        try (var reader = connect(url, MIGRATOR)) {
            String payload = labReceiptPayload(reader);
            assertTrue(payload.endsWith("|ORIGINAL_RETAINED,BACKUP_UNKNOWN,HOLD_UNKNOWN,PROVIDER_UNKNOWN"));
            try (var query = reader.prepareStatement("""
                SELECT signature FROM public.lab_receipt_obligations WHERE request_id=?
                """)) {
                query.setObject(1, REQUEST);
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next());
                    byte[] signature = rows.getBytes(1);
                    assertFalse(rows.next());
                    assertTrue(verifyLabReceipt(key.getPublic(), payload, signature));
                    assertFalse(verifyLabReceipt(generator.generateKeyPair().getPublic(), payload, signature));
                    assertFalse(verifyLabReceipt(key.getPublic(), payload.replace("BACKUP_UNKNOWN", "CLEARED"), signature));
                    assertFalse(verifyLabReceipt(key.getPublic(), payload.replace(CHAT.toString(), ORG.toString()), signature));
                }
            }
        }
    }


    private static void assertUnchangedLabTarget(Connection owner) throws SQLException {
        assertEquals(0L, number(owner, "SELECT count(*) FROM public.lab_receipt_obligations"));
        assertEquals(0L, number(owner, "SELECT count(*) FROM public.lab_replay_slot"));
        assertEquals(1L, number(owner, """
            SELECT count(*) FROM public.lab_execution_target
            WHERE content='V106 test content' AND applied_permit IS NULL
            """));
    }

    private static boolean applyLabTarget(Connection c, UUID permit) throws SQLException {
        try (var update = c.prepareStatement("""
            UPDATE public.lab_execution_target t
            SET applied_permit=p.permit_id,content='[СОДЕРЖИМОЕ УДАЛЕНО]'
            FROM public.erasure_execution_permits_v106 p
            WHERE p.permit_id=? AND p.chat_id=t.chat_id AND p.organization_id=t.organization_id
              AND p.owner_id=t.owner_id AND p.resource_version=t.resource_version
              AND t.applied_permit IS NULL AND p.expires_at>clock_timestamp()
            """)) {
            update.setQueryTimeout(8);
            update.setObject(1, permit);
            return update.executeUpdate() == 1;
        }
    }

    private static boolean tryLabSlot(String url, UUID id, UUID tenant, boolean commit) throws SQLException {
        try (var c = connect(url, MIGRATOR)) {
            c.setAutoCommit(false);
            try (var statement = c.prepareStatement("""
                WITH candidate AS MATERIALIZED (
                    SELECT p.permit_id,p.organization_id,p.request_id,p.chat_id,p.resource_version,p.expires_at
                    FROM public.erasure_execution_permits_v106 p
                    JOIN public.erasure_execution_epochs_v106 e ON e.singleton
                    JOIN public.chat_execution_cutover_v106 g ON g.singleton
                    WHERE p.permit_id=? AND p.organization_id=? AND p.request_id=? AND p.chat_id=?
                      AND p.state='RECORDED_ONLY' AND g.mode='SEALED'
                      AND p.authority_epoch=e.authority_epoch AND p.all_holds_epoch=e.all_holds_epoch
                    FOR SHARE OF p,e,g
                )
                INSERT INTO public.lab_replay_slot
                SELECT permit_id,organization_id,request_id,chat_id,resource_version
                FROM candidate WHERE expires_at>clock_timestamp()
                ON CONFLICT DO NOTHING
                """)) {
                statement.setQueryTimeout(8);
                statement.setObject(1, id);
                statement.setObject(2, tenant);
                statement.setObject(3, REQUEST);
                statement.setObject(4, CHAT);
                boolean inserted = statement.executeUpdate() == 1 && applyLabTarget(c, id);
                if (inserted) {
                    try (var pending = c.prepareStatement("""
                        INSERT INTO public.lab_receipt_obligations(permit_id,request_id,obligations)
                        VALUES (?,?,'ORIGINAL_RETAINED,BACKUP_UNKNOWN,HOLD_UNKNOWN,PROVIDER_UNKNOWN')
                        """)) {
                        pending.setObject(1, id);
                        pending.setObject(2, REQUEST);
                        if (pending.executeUpdate() != 1) throw new SQLException("Missing LAB receipt obligation");
                    }
                }
                if (commit && inserted) c.commit();
                else c.rollback();
                return inserted;
            } catch (SQLException ex) {
                c.rollback();
                throw ex;
            }
        }
    }

    private static String record(UUID permit, UUID nonce, int epochOffset) {
        return """
            INSERT INTO public.erasure_execution_permits_v106
            (permit_id,request_id,organization_id,owner_id,chat_id,reviewer_id,execution_approver_id,
             case_version,resource_version,review_version,owner_token_version,reviewer_token_version,
             approver_token_version,organization_auth_version,policy_version,authority_epoch,all_holds_epoch,
             intake_digest,manifest_digest,evidence_digest,identity_proof_ref,manifest_ref,decision_ref,
             identity_nonce,manifest_nonce,decision_nonce,permit_nonce,issued_at,expires_at)
            SELECT %s,%s,%s,%s,%s,%s,%s,1,1,2,0,0,0,0,1,authority_epoch+(%d),all_holds_epoch,
                repeat('a',64),repeat('b',64),repeat('c',64),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),
                %s,gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),statement_timestamp(),statement_timestamp()+interval '2 minutes'
            FROM public.erasure_execution_epochs_v106 WHERE singleton
            """.formatted(lit(permit), lit(REQUEST), lit(ORG), lit(OWNER), lit(CHAT), lit(LEGAL_A), lit(LEGAL_B), epochOffset, lit(nonce));
    }

    private static Connection connect(String url, String login) throws SQLException {
        return DriverManager.getConnection(url, login, PASSWORD);
    }

    private static String lit(UUID id) {
        return "'" + id + "'::uuid";
    }

    private static long epoch(Connection c, String name) throws SQLException {
        return switch (name) {
            case "authority_epoch" -> number(c, "SELECT authority_epoch FROM public.erasure_execution_epochs_v106");
            case "all_holds_epoch" -> number(c, "SELECT all_holds_epoch FROM public.erasure_execution_epochs_v106");
            default -> throw new IllegalArgumentException(name);
        };
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement()) {
            s.setQueryTimeout(20);
            s.execute(sql);
        }
    }

    private static long number(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) {
            assertTrue(r.next());
            long v = r.getLong(1);
            assertFalse(r.wasNull());
            return v;
        }
    }

    private static boolean flag(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) {
            assertTrue(r.next());
            boolean v = r.getBoolean(1);
            assertFalse(r.wasNull());
            return v;
        }
    }

    private static String text(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) {
            assertTrue(r.next());
            return r.getString(1);
        }
    }

    private static void denied(Connection c, String sqlState, String sql) {
        var ex = assertThrows(SQLException.class, () -> execute(c, sql), sql);
        assertEquals(sqlState, ex.getSQLState(), ex.getMessage());
    }
}
