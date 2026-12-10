// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/ChatExecutionInventoryReaderIT.java
package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import ru.safeai.gateway.chat.service.ChatErasureLimits;
import ru.safeai.gateway.common.exception.ConflictException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.erasure.ChatExecutionAssessment.Assessment;
import ru.safeai.gateway.erasure.ChatExecutionAssessment.Binding;
import ru.safeai.gateway.erasure.ChatExecutionAssessment.Blocker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real SQL/transaction test with a minimal fixture schema, not V108 migration acceptance. */
@Testcontainers
class ChatExecutionInventoryReaderIT {
    // Reviewed image from check-infra-security-policy.py. No mutable tag or shared DB.
    private static final String IMAGE = "pgvector/pgvector:0.8.7-pg16-trixie@sha256:"
        + "9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a";
    private static final String ROOT_PASSWORD = UUID.randomUUID().toString();
    private static final String APP_PASSWORD = UUID.randomUUID().toString();
    // Testcontainers' JUnit extension owns this class-scoped resource and closes it after all tests.
    @SuppressWarnings("resource")
    @Container
    private static final GenericContainer<?> POSTGRES = new GenericContainer<>(DockerImageName.parse(IMAGE))
        .withEnv("POSTGRES_PASSWORD", ROOT_PASSWORD).withEnv("POSTGRES_DB", "inventory_test")
        .withExposedPorts(5432).waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2)
            .withStartupTimeout(Duration.ofMinutes(2)));
    private static final UUID REQUEST = id(1), ORG = id(2), OWNER = id(3), CHAT = id(4);
    private static final UUID OTHER_ORG = id(5), OTHER_OWNER = id(6), OTHER_CHAT = id(7), TURN = id(8);
    private static final List<Blocker> FOUNDATION = List.of(Blocker.VERIFIED_IDENTITY_REQUIRED,
        Blocker.INDEPENDENT_EXECUTION_AUTHORITY_REQUIRED, Blocker.FROZEN_MANIFEST_REQUIRED,
        Blocker.UNIFIED_DB_EXECUTION_GATE_REQUIRED);
    private static JdbcTemplate admin;
    private static JdbcTemplate app;
    private static DataSourceTransactionManager manager;
    private ChatExecutionAssessment assessment;
    private ChatExecutionInventoryReader reader;
    private SafeAiUserPrincipal actor;

    @BeforeAll
    static void startDatabase() {
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
            + "/inventory_test";
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", ROOT_PASSWORD));
        admin.execute("CREATE ROLE safeai_app LOGIN PASSWORD '" + APP_PASSWORD + "'");
        admin.execute("""
            CREATE TABLE public.chat_sessions(id uuid PRIMARY KEY, organization_id uuid NOT NULL,
              user_id uuid NOT NULL, version bigint NOT NULL, archived_at timestamptz,
              erasure_state text NOT NULL, title text NOT NULL,
              UNIQUE(id, organization_id), UNIQUE(id, organization_id, user_id));
            CREATE TABLE public.chat_messages(id uuid PRIMARY KEY, session_id uuid NOT NULL,
              organization_id uuid NOT NULL, content text NOT NULL,
              role varchar(50) NOT NULL, usage_status varchar(32) NOT NULL,
              pricing_status varchar(32) NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
              FOREIGN KEY(session_id, organization_id) REFERENCES public.chat_sessions(id, organization_id));
            CREATE TABLE public.chat_turns(id uuid PRIMARY KEY, session_id uuid NOT NULL,
              organization_id uuid NOT NULL, user_id uuid NOT NULL,
              client_request_id uuid NOT NULL, request_content_hash varchar(64) NOT NULL,
              provider_operation_id uuid NOT NULL, user_message_id uuid NOT NULL,
              state varchar(32) NOT NULL, created_at timestamptz NOT NULL, updated_at timestamptz NOT NULL,
              UNIQUE(id, organization_id, user_id),
              FOREIGN KEY(session_id, organization_id, user_id)
                REFERENCES public.chat_sessions(id, organization_id, user_id));
            CREATE TABLE public.knowledge_retrieval_runs(id uuid PRIMARY KEY, chat_turn_id uuid UNIQUE,
              organization_id uuid NOT NULL, user_id uuid NOT NULL, query_text text NOT NULL,
              knowledge_base_id uuid NOT NULL, query_sha256 varchar(64) NOT NULL,
              embedding_model varchar(128) NOT NULL, top_k integer NOT NULL,
              candidate_limit integer NOT NULL, rrf_k integer NOT NULL,
              started_at timestamptz NOT NULL, completed_at timestamptz NOT NULL,
              FOREIGN KEY(chat_turn_id, organization_id, user_id)
                REFERENCES public.chat_turns(id, organization_id, user_id));
            GRANT USAGE ON SCHEMA public TO safeai_app;
            GRANT SELECT ON public.chat_sessions, public.chat_messages, public.chat_turns,
              public.knowledge_retrieval_runs TO safeai_app;
            GRANT UPDATE ON public.chat_sessions TO safeai_app;
            """);
        var dataSource = new DriverManagerDataSource(url, "safeai_app", APP_PASSWORD);
        app = new JdbcTemplate(dataSource);
        manager = new DataSourceTransactionManager(dataSource);
    }

    @BeforeEach
    void prepare() {
        admin.execute("TRUNCATE public.knowledge_retrieval_runs, public.chat_turns,"
            + " public.chat_messages, public.chat_sessions");
        parent(CHAT, ORG, OWNER);
        parent(OTHER_CHAT, OTHER_ORG, OTHER_OWNER);
        turn(TURN, CHAT, ORG, OWNER);
        assessment = mock(ChatExecutionAssessment.class);
        actor = SafeAiUserPrincipal.accessTokenPrincipal(OWNER, ORG, 11, 12,
            List.of(new SimpleGrantedAuthority("ROLE_USER")));
        reader = new ChatExecutionInventoryReader(app, assessment, manager);
        doReturn(ready(binding(ORG, OWNER, 11, 12))).when(assessment).assess(REQUEST, actor);
    }

    @Test
    void collectsOnlyUnredactedRowsOfExactChatAndDoesNotWrite() {
        message(id(20), CHAT, ORG, "private text");
        message(id(21), CHAT, ORG, "[СОДЕРЖИМОЕ УДАЛЕНО]");
        message(id(22), OTHER_CHAT, OTHER_ORG, "other tenant");
        retrieval(id(30), TURN, ORG, OWNER, "legacy query");
        turn(id(40), CHAT, ORG, OWNER);
        retrieval(id(31), id(40), ORG, OWNER, "[REDACTED:SHA256_ONLY]");
        turn(id(41), OTHER_CHAT, OTHER_ORG, OTHER_OWNER);
        retrieval(id(33), id(41), OTHER_ORG, OTHER_OWNER, "other tenant query");
        retrieval(id(32), null, ORG, OWNER, "not tied to chat");
        var observation = reader.collect(REQUEST, actor);
        assertEquals(List.of(id(20)), observation.manifest().messageIds());
        assertEquals(List.of(id(30)), observation.manifest().retrievalRunIds());
        assertEquals(REQUEST, observation.manifest().scope().requestId());
        assertEquals(CHAT, observation.manifest().scope().chatId());
        assertEquals(64, observation.manifest().digest().length());
        assertEquals("private text", admin.queryForObject(
            "SELECT content FROM public.chat_messages WHERE id=?", String.class, id(20)));
        assertEquals("legacy query", admin.queryForObject(
            "SELECT query_text FROM public.knowledge_retrieval_runs WHERE id=?", String.class, id(30)));
        assertEquals("title", admin.queryForObject(
            "SELECT title FROM public.chat_sessions WHERE id=?", String.class, CHAT));
    }

    @Test
    void titleOnlyManifestAndServerGeneratedReference() {
        var first = reader.collect(REQUEST, actor).manifest();
        var second = reader.collect(REQUEST, actor).manifest();
        assertTrue(first.messageIds().isEmpty());
        assertTrue(first.retrievalRunIds().isEmpty());
        assertNotEquals(first.scope().manifestRef(), second.scope().manifestRef());
    }

    @Test
    void allActualBlockersDenyCollection() {
        for (Blocker blocker : Blocker.values()) {
            if (FOUNDATION.contains(blocker)) continue;
            var blockers = new ArrayList<>(FOUNDATION);
            blockers.add(blocker);
            when(assessment.assess(REQUEST, actor)).thenReturn(new Assessment(blockers,
                Optional.of(binding(ORG, OWNER, 11, 12))));
            assertThrows(ConflictException.class, () -> reader.collect(REQUEST, actor), blocker.name());
        }
        when(assessment.assess(REQUEST, actor)).thenReturn(new Assessment(FOUNDATION, Optional.empty()));
        assertThrows(ConflictException.class, () -> reader.collect(REQUEST, actor));
    }

    @Test
    void rejectsWrongTenantOwnerAndStaleEpochs() {
        for (Binding invalid : List.of(binding(OTHER_ORG, OWNER, 11, 12),
            binding(ORG, OTHER_OWNER, 11, 12), binding(ORG, OWNER, 10, 12), binding(ORG, OWNER, 11, 13))) {
            when(assessment.assess(REQUEST, actor)).thenReturn(ready(invalid));
            assertThrows(ForbiddenOperationException.class, () -> reader.collect(REQUEST, actor));
        }
    }

    @Test
    void rejectsChangedOrUnarchivedParent() {
        admin.update("UPDATE public.chat_sessions SET version=8 WHERE id=?", CHAT);
        assertThrows(ConflictException.class, () -> reader.collect(REQUEST, actor));
        admin.update("UPDATE public.chat_sessions SET version=7, archived_at=NULL WHERE id=?", CHAT);
        assertThrows(ConflictException.class, () -> reader.collect(REQUEST, actor));
        admin.update("UPDATE public.chat_sessions SET archived_at=now(), erasure_state='ERASING' WHERE id=?", CHAT);
        assertThrows(ConflictException.class, () -> reader.collect(REQUEST, actor));
    }

    @Test
    void exactMessageLimitAndOverflowAreNotTruncated() {
        int limit = ChatErasureLimits.MAX_ROWS_PER_KIND;
        admin.update("""
            INSERT INTO public.chat_messages (id, session_id, organization_id, content,
                role, usage_status, pricing_status, created_at)
            SELECT gen_random_uuid(), ?, ?, 'x', 'USER', 'NOT_APPLICABLE', 'NOT_APPLICABLE', now()
            FROM generate_series(1, ?)
            """, CHAT, ORG, limit);
        assertEquals(limit, reader.collect(REQUEST, actor).manifest().messageIds().size());
        message(id(20), CHAT, ORG, "overflow");
        assertThrows(ConflictException.class, () -> reader.collect(REQUEST, actor));
    }

    @Test
    void exactRetrievalLimitAndOverflowAreNotTruncated() {
        int limit = ChatErasureLimits.MAX_ROWS_PER_KIND;
        // The production V42 unique chat_turn_id implies one distinct turn per run.
        admin.update("""
            INSERT INTO public.chat_turns (id, session_id, organization_id, user_id,
                client_request_id, request_content_hash, provider_operation_id, user_message_id,
                state, created_at, updated_at)
            SELECT gen_random_uuid(), ?, ?, ?, gen_random_uuid(), repeat('ab', 32),
                gen_random_uuid(), gen_random_uuid(), 'FAILED', now(), now()
            FROM generate_series(1, ?)
            """, CHAT, ORG, OWNER, limit - 1);
        admin.update("""
            INSERT INTO public.knowledge_retrieval_runs (id, chat_turn_id, organization_id, user_id, query_text,
                knowledge_base_id, query_sha256, embedding_model, top_k, candidate_limit, rrf_k,
                started_at, completed_at)
            SELECT gen_random_uuid(), id, organization_id, user_id, 'q',
                gen_random_uuid(), repeat('ab', 32), 'fixture-embedding', 1, 1, 60, now(), now()
            FROM public.chat_turns WHERE session_id=?
            """, CHAT);
        assertEquals(limit, reader.collect(REQUEST, actor).manifest().retrievalRunIds().size());
        UUID extraTurn = id(50);
        turn(extraTurn, CHAT, ORG, OWNER);
        retrieval(id(51), extraTurn, ORG, OWNER, "overflow");
        assertThrows(ConflictException.class, () -> reader.collect(REQUEST, actor));
    }

    @Test
    void snapshotIsConsistentButDoesNotAuthorizeLaterState() {
        message(id(20), CHAT, ORG, "first");
        when(assessment.assess(REQUEST, actor)).thenAnswer(invocation -> {
            // Acquire the RR snapshot, then simulate a concurrent writer on the fixture.
            app.queryForObject("SELECT count(*) FROM public.chat_messages", Long.class);
            message(id(21), CHAT, ORG, "concurrent");
            return ready(binding(ORG, OWNER, 11, 12));
        });
        assertEquals(List.of(id(20)), reader.collect(REQUEST, actor).manifest().messageIds());
        doReturn(ready(binding(ORG, OWNER, 11, 12))).when(assessment).assess(REQUEST, actor);
        assertEquals(List.of(id(20), id(21)), reader.collect(REQUEST, actor).manifest().messageIds());
    }

    @Test
    void concurrentParentChangeAfterSnapshotFailsClosed() {
        when(assessment.assess(REQUEST, actor)).thenAnswer(invocation -> {
            app.queryForObject("SELECT count(*) FROM public.chat_sessions", Long.class);
            admin.update("UPDATE public.chat_sessions SET version=8 WHERE id=?", CHAT);
            return ready(binding(ORG, OWNER, 11, 12));
        });
        assertThrows(DataAccessException.class, () -> reader.collect(REQUEST, actor));
    }

    @Test
    void requiresNewRepeatableReadEvenUnderReadCommittedCaller() {
        var outer = new TransactionTemplate(manager);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        when(assessment.assess(REQUEST, actor)).thenAnswer(invocation -> {
            assertEquals("repeatable read", app.queryForObject("SHOW transaction_isolation", String.class));
            return ready(binding(ORG, OWNER, 11, 12));
        });
        outer.executeWithoutResult(status -> {
            assertEquals("read committed", app.queryForObject("SHOW transaction_isolation", String.class));
            reader.collect(REQUEST, actor);
            assertEquals("read committed", app.queryForObject("SHOW transaction_isolation", String.class));
        });
    }

    @Test
    void runtimeLoginHasNoDirectContentMutation() {
        message(id(20), CHAT, ORG, "content");
        assertThrows(DataAccessException.class, () -> app.update(
            "UPDATE public.chat_messages SET content='changed' WHERE id=?", id(20)));
        assertThrows(DataAccessException.class, () -> app.update(
            "DELETE FROM public.chat_messages WHERE id=?", id(20)));
        assertEquals(List.of(id(20)), reader.collect(REQUEST, actor).manifest().messageIds());
    }

    private static Assessment ready(Binding binding) {
        return new Assessment(FOUNDATION, Optional.of(binding));
    }

    private static Binding binding(UUID org, UUID owner, long userEpoch, long orgEpoch) {
        return new Binding(REQUEST, org, owner, CHAT, 6, 7, 1, 0, id(9), 10,
            userEpoch, orgEpoch, 2, "ab".repeat(32));
    }

    private static void parent(UUID chat, UUID org, UUID owner) {
        admin.update("INSERT INTO public.chat_sessions (id, organization_id, user_id, version, archived_at,"
            + " erasure_state, title)"
            + " VALUES (?,?,?,7,now(),'AVAILABLE','title')", chat, org, owner);
    }

    // The fixture intentionally omits the production message/knowledge-base foreign keys.
    // These synthetic metadata values must not create extra inventory rows.
    private static void turn(UUID id, UUID chat, UUID org, UUID owner) {
        admin.update("""
            INSERT INTO public.chat_turns (id, session_id, organization_id, user_id,
                client_request_id, request_content_hash, provider_operation_id, user_message_id,
                state, created_at, updated_at)
            VALUES (?,?,?,?,gen_random_uuid(),repeat('ab', 32),gen_random_uuid(),gen_random_uuid(),
                'FAILED',now(),now())
            """, id, chat, org, owner);
    }

    private static void message(UUID id, UUID chat, UUID org, String content) {
        admin.update("""
            INSERT INTO public.chat_messages (id, session_id, organization_id, content,
                role, usage_status, pricing_status, created_at)
            VALUES (?,?,?,?,'USER','NOT_APPLICABLE','NOT_APPLICABLE',now())
            """, id, chat, org, content);
    }

    private static void retrieval(UUID id, UUID turn, UUID org, UUID owner, String query) {
        admin.update("""
            INSERT INTO public.knowledge_retrieval_runs (id, chat_turn_id, organization_id, user_id, query_text,
                knowledge_base_id, query_sha256, embedding_model, top_k, candidate_limit, rrf_k,
                started_at, completed_at)
            VALUES (?,?,?,?,?,gen_random_uuid(),repeat('ab', 32),'fixture-embedding',1,1,60,now(),now())
            """, id, turn, org, owner, query);
    }

    private static UUID id(long number) {
        return new UUID(0, number);
    }
}
