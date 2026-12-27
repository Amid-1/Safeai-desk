package ru.safeai.gateway.chat.service;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import ru.safeai.gateway.chat.config.ChatErasureWorkerDatabaseConfig.WorkerConnections;
import ru.safeai.gateway.chat.dto.ChatErasureRequest;
import ru.safeai.gateway.chat.integration.AbstractChatPostgresIntegrationTest;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
    "safeai.chat.erasure.accept-enabled=true",
    "safeai.chat.erasure.executor-enabled=true",
    "safeai.chat.erasure.retention-approved=true",
    "safeai.chat.erasure.poll-delay=PT24H",
    "safeai.chat.erasure.worker-jdbc-url=${spring.datasource.url}",
    "safeai.chat.erasure.worker-username=safeai_chat_erasure_worker",
    "safeai.chat.erasure.worker-password=test-only-worker-password"
})
@ActiveProfiles("test")
@WithMockUser(roles = "ADMIN")
class ChatErasureAtomicityIT extends AbstractChatPostgresIntegrationTest {
    @Autowired private ChatLifecycleService lifecycle;
    @Autowired private WorkerConnections connections;
    @Autowired private ChatErasureWorker worker;

    @Test
    void lateActiveExecutionRollsBackEarlierBatchBeforeReview() {
        UUID chat = submit();
        var checks = new AtomicInteger();
        // Inject just the second observation. All locks, writes and triggers run on PostgreSQL.
        var jdbc = new JdbcTemplate(Objects.requireNonNull(connections.jdbc().getDataSource())) {
            @Override
            public <T> T queryForObject(@NonNull String sql, @NonNull Class<T> type, Object... args) {
                T value = super.queryForObject(sql, type, args);
                if (sql.contains("chat_has_active_execution_v86") && checks.incrementAndGet() == 2) {
                    assertThat(value).isEqualTo(Boolean.FALSE);
                    assertThat(queryForObject("""
                        SELECT count(*) FROM public.chat_messages
                        WHERE session_id=? AND content='[СОДЕРЖИМОЕ УДАЛЕНО]'
                        """, Integer.class, chat)).isEqualTo(ChatErasureLimits.BATCH_SIZE);
                    return type.cast(Boolean.TRUE);
                }
                return value;
            }
        };
        new ChatErasureWorker(jdbc, connections.transactionManager()).poll();
        assertThat(checks.get()).isEqualTo(2);
        worker.poll();
        assertReview(chat, "ACTIVE_AI_OPERATION");
    }

    @Test
    void lockedMessageRollsBackTheWholeChatAndPollDoesNotRetryReview() throws Exception {
        UUID chat = submit();
        var source = Objects.requireNonNull(jdbcTemplate.getDataSource());
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("""
                    SELECT id FROM public.chat_messages WHERE session_id=?
                    ORDER BY created_at,id LIMIT 1 FOR UPDATE
                    """)) {
                lock.setObject(1, chat);
                try (var rows = lock.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    worker.poll();
                }
            } finally {
                connection.rollback();
            }
        }
        worker.poll();
        assertReview(chat, "ERASURE_EXECUTION_FAILED");
    }

    @Test
    void completedChatIsNotClaimedAgain() {
        UUID chat = submit();
        worker.poll();
        worker.poll();
        assertThat(jdbcTemplate.queryForObject("""
            SELECT count(*) FROM public.chat_erasure_operations_v86
            WHERE chat_id=? AND state='ERASED' AND attempts=1 AND completed_at IS NOT NULL
              AND lease_token IS NULL AND lease_until IS NULL
            """, Integer.class, chat)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("""
            SELECT count(*) FROM public.chat_messages
            WHERE session_id=? AND content='[СОДЕРЖИМОЕ УДАЛЕНО]'
            """, Integer.class, chat)).isEqualTo(ChatErasureLimits.BATCH_SIZE + 1);
    }

    private UUID submit() {
        UUID owner = UUID.randomUUID();
        UUID chat = UUID.randomUUID();
        insertUser(owner, ORGANIZATION_ID, "atomic-" + owner + "@example.test",
            true, "ADMIN", NOW.minusSeconds(3600));
        insertChatSession(chat, owner, ORGANIZATION_ID);
        for (int i = 0; i <= ChatErasureLimits.BATCH_SIZE; i++) {
            insertUserMessage(chat, ORGANIZATION_ID, UUID.randomUUID(), "marker-" + i, NOW.plusMillis(i));
        }
        var actor = SafeAiUserPrincipal.accessTokenPrincipal(owner, ORGANIZATION_ID,
            0L, 0L, Set.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        lifecycle.archive(chat, actor);
        long version = Objects.requireNonNull(jdbcTemplate.queryForObject(
            "SELECT version FROM public.chat_sessions WHERE id=?", Long.class, chat));
        lifecycle.acceptErasure(chat, version, "atomic:" + UUID.randomUUID(),
            new ChatErasureRequest("Integration chat", "УДАЛИТЬ НАВСЕГДА"), actor);
        return chat;
    }

    private void assertReview(UUID chat, String code) {
        assertThat(jdbcTemplate.queryForObject("""
            SELECT count(*) FROM public.chat_erasure_operations_v86 o
            JOIN public.chat_sessions s ON s.id=o.chat_id
            WHERE o.chat_id=? AND o.state='NEEDS_REVIEW' AND o.last_error_code=?
              AND o.attempts=1 AND o.lease_token IS NULL AND o.lease_until IS NULL
              AND o.completed_at IS NULL AND s.erasure_state='ERASING'
              AND s.title='Integration chat' AND s.erased_at IS NULL
            """, Integer.class, chat, code)).isEqualTo(1);
        var contents = jdbcTemplate.queryForList("""
            SELECT content FROM public.chat_messages WHERE session_id=? ORDER BY created_at,id
            """, String.class, chat);
        assertThat(contents).hasSize(ChatErasureLimits.BATCH_SIZE + 1);
        for (int i = 0; i < contents.size(); i++) {
            assertThat(contents.get(i)).isEqualTo("marker-" + i);
        }
    }
}
