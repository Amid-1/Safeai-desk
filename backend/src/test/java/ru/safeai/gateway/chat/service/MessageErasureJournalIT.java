package ru.safeai.gateway.chat.service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import ru.safeai.gateway.chat.integration.AbstractChatPostgresIntegrationTest;
import ru.safeai.gateway.chat.service.MessageErasureInventory.Scope;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Non-temporary, transactionally isolated LAB tables. No production permit or application writes. */
@SpringBootTest
@ActiveProfiles("test")
class MessageErasureJournalIT extends AbstractChatPostgresIntegrationTest {
    private static final String MASK = "[СОДЕРЖИМОЕ УДАЛЕНО]";
    private record Command(UUID operation, UUID tenant, UUID owner, UUID chat, UUID message,
                           long version, Scope scope) { }

    private static final class Worker {
        private final JdbcTemplate db;
        private final TransactionTemplate tx;

        Worker(JdbcTemplate db) {
            this.db = db;
            this.tx = new TransactionTemplate(new DataSourceTransactionManager(
                Objects.requireNonNull(db.getDataSource())));
            tx.setTimeout(10);
        }

        boolean run(Command request) {
            return Boolean.TRUE.equals(tx.execute(status -> {
                // All test writers serialize through the same chat row before observing the fence.
                var locked = db.queryForList("""
                    SELECT id FROM r3b_lab.chats WHERE id=? AND tenant=? AND owner_id=?
                      AND version=? AND NOT held AND NOT busy FOR UPDATE
                    """, UUID.class, request.chat(), request.tenant(), request.owner(), request.version());
                if (locked.size() != 1) return false;
                int reserved = db.update("""
                    INSERT INTO r3b_lab.operations(operation,tenant,owner_id,chat,message,version,scope)
                    SELECT operation,tenant,owner_id,chat,message,version,scope FROM r3b_lab.grants
                    WHERE operation=? AND tenant=? AND owner_id=? AND chat=? AND message=? AND version=?
                      AND scope=? AND NOT revoked AND deadline>clock_timestamp()
                    FOR SHARE
                    ON CONFLICT DO NOTHING
                    """, request.operation(), request.tenant(), request.owner(), request.chat(),
                    request.message(), request.version(), request.scope().name());
                if (reserved != 1) return false;
                String role = switch (request.scope()) {
                    case MESSAGE_CONTENT -> "USER";
                    case AI_RESPONSE_CONTENT -> "ASSISTANT";
                };
                int applied = db.update("""
                    WITH changed AS (
                        UPDATE r3b_lab.messages SET content=?,applied=?
                        WHERE chat=? AND id=? AND role=? AND applied IS NULL AND content<>?
                        RETURNING applied
                    )
                    INSERT INTO r3b_lab.events(operation,outcome)
                    SELECT changed.applied,'LAB_MASKED' FROM changed
                    JOIN r3b_lab.grants g ON g.operation=changed.applied
                    WHERE NOT g.revoked AND g.deadline>clock_timestamp()
                    """, MASK, request.operation(), request.chat(), request.message(), role, MASK);
                if (applied != 1) status.setRollbackOnly();
                return applied == 1;
            }));
        }
    }

    @Test
    void durableJournalAndReplay() throws Exception {
        // The fixed schema name is exclusively acquired by CREATE. Never drop a pre-existing schema.
        jdbcTemplate.execute("CREATE SCHEMA r3b_lab");
        try {
            jdbcTemplate.execute("""
                CREATE TABLE r3b_lab.chats(id uuid PRIMARY KEY, tenant uuid NOT NULL, owner_id uuid NOT NULL,
                    version bigint NOT NULL, held boolean NOT NULL DEFAULT false, busy boolean NOT NULL DEFAULT false);
                CREATE TABLE r3b_lab.grants(operation uuid PRIMARY KEY, tenant uuid NOT NULL, owner_id uuid NOT NULL,
                    chat uuid NOT NULL REFERENCES r3b_lab.chats, message uuid NOT NULL, version bigint NOT NULL,
                    scope text NOT NULL, deadline timestamptz NOT NULL, revoked boolean NOT NULL DEFAULT false);
                CREATE TABLE r3b_lab.operations(operation uuid PRIMARY KEY REFERENCES r3b_lab.grants,
                    tenant uuid NOT NULL, owner_id uuid NOT NULL, chat uuid NOT NULL, message uuid NOT NULL,
                    version bigint NOT NULL, scope text NOT NULL, UNIQUE(tenant,chat,message));
                CREATE TABLE r3b_lab.messages(id uuid PRIMARY KEY, chat uuid NOT NULL REFERENCES r3b_lab.chats,
                    role text NOT NULL, content text NOT NULL, reply_to uuid REFERENCES r3b_lab.messages,
                    applied uuid UNIQUE REFERENCES r3b_lab.operations);
                CREATE TABLE r3b_lab.events(operation uuid PRIMARY KEY REFERENCES r3b_lab.operations,
                    outcome text NOT NULL CHECK(outcome='LAB_MASKED'))
                """);
            for (Scope scope : Scope.values()) exercise(scope);
        } finally {
            jdbcTemplate.execute("DROP SCHEMA r3b_lab CASCADE");
        }
    }

    private void exercise(Scope scope) throws Exception {
        UUID chat = UUID.randomUUID(), question = UUID.randomUUID(), answer = UUID.randomUUID();
        UUID selected = scope == Scope.MESSAGE_CONTENT ? question : answer;
        jdbcTemplate.update("INSERT INTO r3b_lab.chats(id,tenant,owner_id,version) VALUES(?,?,?,1)",
            chat, ORGANIZATION_ID, USER_ID);
        jdbcTemplate.update("""
            INSERT INTO r3b_lab.messages(id,chat,role,content,reply_to)
            VALUES (?,?,'USER','question',NULL),(?,?,'ASSISTANT','answer',?)
            """, question, chat, answer, chat, question);
        Command first = grant(chat, selected, scope);
        Command second = grant(chat, selected, scope);
        var worker = new Worker(jdbcTemplate);
        assertThat(worker.run(new Command(first.operation(), OTHER_ORGANIZATION_ID, USER_ID, chat, selected, 1, scope))).isFalse();
        assertThat(worker.run(new Command(first.operation(), ORGANIZATION_ID, OTHER_USER_ID, chat, selected, 1, scope))).isFalse();
        assertThat(worker.run(new Command(first.operation(), ORGANIZATION_ID, USER_ID, chat, selected, 2, scope))).isFalse();
        assertThat(worker.run(grant(chat, selected, scope == Scope.MESSAGE_CONTENT
            ? Scope.AI_RESPONSE_CONTENT : Scope.MESSAGE_CONTENT))).isFalse();
        jdbcTemplate.update("UPDATE r3b_lab.chats SET held=true WHERE id=?", chat);
        assertThat(worker.run(first)).isFalse();
        jdbcTemplate.update("UPDATE r3b_lab.chats SET held=false,busy=true WHERE id=?", chat);
        assertThat(worker.run(first)).isFalse();
        jdbcTemplate.update("UPDATE r3b_lab.chats SET busy=false WHERE id=?", chat);
        var expired = grant(chat, selected, scope);
        jdbcTemplate.update("UPDATE r3b_lab.grants SET deadline=clock_timestamp() WHERE operation=?", expired.operation());
        assertThat(worker.run(expired)).isFalse();
        var revoked = grant(chat, selected, scope);
        jdbcTemplate.update("UPDATE r3b_lab.grants SET revoked=true WHERE operation=?", revoked.operation());
        assertThat(worker.run(revoked)).isFalse();
        var racing = grant(chat, selected, scope);
        var manager = new DataSourceTransactionManager(Objects.requireNonNull(jdbcTemplate.getDataSource()));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var started = new CountDownLatch(1);
            var result = new TransactionTemplate(manager).execute(status -> {
                jdbcTemplate.update("UPDATE r3b_lab.grants SET revoked=true WHERE operation=?", racing.operation());
                var pending = pool.submit(() -> {
                    started.countDown();
                    return worker.run(racing);
                });
                try {
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(() -> pending.get(200, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return pending;
            });
            assertThat(Objects.requireNonNull(result).get(15, TimeUnit.SECONDS)).isFalse();
        }
        jdbcTemplate.execute("ALTER TABLE r3b_lab.events ADD CONSTRAINT fault CHECK (false) NOT VALID");
        assertThatThrownBy(() -> worker.run(first)).isInstanceOf(DataIntegrityViolationException.class);
        jdbcTemplate.execute("ALTER TABLE r3b_lab.events DROP CONSTRAINT fault");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM r3b_lab.operations WHERE chat=?",
            Integer.class, chat)).isZero();
        assertThat(content(question)).isEqualTo("question");
        assertThat(content(answer)).isEqualTo("answer");
        var ready = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> compete(first, ready));
            var b = pool.submit(() -> compete(second, ready));
            assertThat(a.get(20, TimeUnit.SECONDS)).isNotEqualTo(b.get(20, TimeUnit.SECONDS));
        }
        var restarted = new Worker(jdbcTemplate);
        assertThat(restarted.run(first)).isFalse();
        assertThat(restarted.run(second)).isFalse();
        assertThat(content(question)).isEqualTo(selected.equals(question) ? MASK : "question");
        assertThat(content(answer)).isEqualTo(selected.equals(answer) ? MASK : "answer");
        assertThat(jdbcTemplate.queryForObject("SELECT reply_to FROM r3b_lab.messages WHERE id=?",
            UUID.class, answer)).isEqualTo(question);
        assertThat(jdbcTemplate.queryForObject("""
            SELECT count(*) FROM r3b_lab.operations o JOIN r3b_lab.events e USING(operation)
            JOIN r3b_lab.messages m ON m.applied=o.operation AND m.id=o.message
            WHERE o.chat=? AND o.message=? AND o.scope=?
            """, Integer.class, chat, selected, scope.name())).isEqualTo(1);
    }

    private boolean compete(Command command, CountDownLatch ready) throws InterruptedException {
        ready.countDown();
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        return new Worker(jdbcTemplate).run(command);
    }

    private Command grant(UUID chat, UUID message, Scope scope) {
        UUID operation = UUID.randomUUID();
        jdbcTemplate.update("""
            INSERT INTO r3b_lab.grants(operation,tenant,owner_id,chat,message,version,scope,deadline)
            VALUES(?,?,?,?,?,1,?,clock_timestamp()+interval '2 minutes')
            """, operation, ORGANIZATION_ID, USER_ID, chat, message, scope.name());
        return new Command(operation, ORGANIZATION_ID, USER_ID, chat, message, 1, scope);
    }

    private String content(UUID id) {
        return jdbcTemplate.queryForObject("SELECT content FROM r3b_lab.messages WHERE id=?", String.class, id);
    }
}
