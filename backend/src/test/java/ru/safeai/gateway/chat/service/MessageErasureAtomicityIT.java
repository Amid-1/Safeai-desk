package ru.safeai.gateway.chat.service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import ru.safeai.gateway.chat.integration.AbstractChatPostgresIntegrationTest;
import ru.safeai.gateway.chat.service.MessageErasureInventory.Scope;
import ru.safeai.gateway.chat.service.MessageErasureInventory.Target;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** LAB only. No permission to redact public.chat_messages. */
@SpringBootTest
@ActiveProfiles("test")
class MessageErasureAtomicityIT extends AbstractChatPostgresIntegrationTest {
    private static final String MASK = "[СОДЕРЖИМОЕ УДАЛЕНО]";

    @Test
    void questionOnly() {
        exercise(Scope.MESSAGE_CONTENT);
    }

    @Test
    void answerOnly() {
        exercise(Scope.AI_RESPONSE_CONTENT);
    }

    private void exercise(Scope scope) {
        UUID question = insertUserMessage(CHAT_ID, ORGANIZATION_ID, UUID.randomUUID(), "question", NOW);
        UUID reply = insertCompletedAssistant(CHAT_ID, ORGANIZATION_ID, question, "answer", "COMPLETED", NOW.plusSeconds(1));
        UUID neighbor = insertUserMessage(CHAT_ID, ORGANIZATION_ID, UUID.randomUUID(), "neighbor", NOW.plusSeconds(2));
        boolean user = scope == Scope.MESSAGE_CONTENT;
        UUID selected = user ? question : reply;
        var actor = SafeAiUserPrincipal.accessTokenPrincipal(USER_ID, ORGANIZATION_ID, 0, 0,
            Set.of(new SimpleGrantedAuthority("ROLE_USER")));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(
            Objects.requireNonNull(jdbcTemplate.getDataSource())));
        tx.executeWithoutResult(status -> {
            long version = Objects.requireNonNull(jdbcTemplate.queryForObject("""
                SELECT version FROM public.chat_sessions
                WHERE id=? AND organization_id=? AND user_id=? FOR UPDATE
                """, Long.class, CHAT_ID, ORGANIZATION_ID, USER_ID));
            var target = new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, selected, version, scope);
            // Both rows are linked. The dependency is retained in this projection only.
            assertThat(MessageErasureInventory.assess(jdbcTemplate, actor, target))
                .isEqualTo(MessageErasureInventory.Review.DEPENDENCIES);
            jdbcTemplate.execute("""
                CREATE TEMP TABLE lab_messages ON COMMIT DROP AS
                SELECT m.id,m.session_id,m.organization_id,m.role,m.reply_to_message_id,m.content,
                       c.user_id,c.version AS chat_version,NULL::uuid AS applied
                FROM public.chat_messages m JOIN public.chat_sessions c
                  ON c.id=m.session_id AND c.organization_id=m.organization_id WHERE false
                """);
            assertThat(jdbcTemplate.update("""
                INSERT INTO pg_temp.lab_messages
                SELECT m.id,m.session_id,m.organization_id,m.role,m.reply_to_message_id,m.content,
                       c.user_id,c.version,NULL::uuid
                FROM public.chat_messages m JOIN public.chat_sessions c
                  ON c.id=m.session_id AND c.organization_id=m.organization_id
                WHERE m.session_id=? AND c.organization_id=? AND c.user_id=? AND c.version=?
                  AND m.id IN (?,?,?)
                """, CHAT_ID, ORGANIZATION_ID, USER_ID, version, question, reply, neighbor)).isEqualTo(3);
            jdbcTemplate.execute("""
                CREATE TEMP TABLE lab_message_events (
                    operation_id uuid PRIMARY KEY, message_id uuid UNIQUE NOT NULL, scope text NOT NULL
                ) ON COMMIT DROP
                """);
            UUID operation = UUID.randomUUID();
            assertThat(apply(new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, selected, version + 1, scope), operation))
                .isZero();
            assertThat(apply(new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, selected, version,
                user ? Scope.AI_RESPONSE_CONTENT : Scope.MESSAGE_CONTENT), operation)).isZero();
            Object before = status.createSavepoint();
            jdbcTemplate.execute("ALTER TABLE pg_temp.lab_message_events ADD CHECK (scope IS NULL)");
            assertThatThrownBy(() -> apply(target, operation)).isInstanceOf(DataIntegrityViolationException.class);
            status.rollbackToSavepoint(before);
            assertThat(projected(selected)).isEqualTo(user ? "question" : "answer");
            assertThat(apply(target, operation)).isOne();
            assertThat(apply(target, operation)).isZero();
            assertThat(apply(target, UUID.randomUUID())).isZero();
            assertThat(projected(question)).isEqualTo(user ? MASK : "question");
            assertThat(projected(reply)).isEqualTo(user ? "answer" : MASK);
            assertThat(projected(neighbor)).isEqualTo("neighbor");
            assertThat(jdbcTemplate.queryForObject(
                "SELECT reply_to_message_id FROM pg_temp.lab_messages WHERE id=?", UUID.class, reply))
                .isEqualTo(question);
            assertThat(jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_temp.lab_message_events
                WHERE operation_id=? AND message_id=? AND scope=?
                """, Integer.class, operation, selected, scope.name())).isEqualTo(1);
        });
        assertThat(jdbcTemplate.queryForList("""
            SELECT content FROM public.chat_messages WHERE session_id=? ORDER BY created_at
            """, String.class, CHAT_ID)).containsExactly("question", "answer", "neighbor");
    }

    private String projected(UUID id) {
        return jdbcTemplate.queryForObject("SELECT content FROM pg_temp.lab_messages WHERE id=?", String.class, id);
    }

    private int apply(Target target, UUID operation) {
        String role = switch (target.scope()) {
            case MESSAGE_CONTENT -> "USER";
            case AI_RESPONSE_CONTENT -> "ASSISTANT";
        };
        return jdbcTemplate.update("""
            WITH changed AS (
                UPDATE pg_temp.lab_messages SET content=?,applied=?
                WHERE organization_id=? AND user_id=? AND session_id=? AND id=? AND chat_version=?
                  AND role=? AND applied IS NULL AND content<>?
                RETURNING id,applied
            )
            INSERT INTO pg_temp.lab_message_events(operation_id,message_id,scope)
            SELECT applied,id,? FROM changed
            """, MASK, operation, target.organization(), target.owner(), target.chat(), target.message(),
            target.chatVersion(), role, MASK, target.scope().name());
    }
}
