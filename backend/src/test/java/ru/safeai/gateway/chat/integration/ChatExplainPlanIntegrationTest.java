package ru.safeai.gateway.chat.integration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "safeai.chat.recovery.enabled=false",
        "safeai.chat.quota.enabled=false",
        "safeai.rate-limit.ai-messages.enabled=false"
})
@ActiveProfiles("test")
@Import(ChatIntegrationClockConfiguration.class)
class ChatExplainPlanIntegrationTest
        extends AbstractChatPostgresIntegrationTest {

    @Test
    void succeededHistoryQueryUsesPartialHistoryIndex() {
        String plan = explainInTransaction(
                """
                select turn.id,
                       turn.user_message_id,
                       turn.assistant_message_id
                  from public.chat_turns turn
                 where turn.session_id = ?
                   and turn.state = 'SUCCEEDED'
                 order by turn.created_at desc, turn.id desc
                 limit 50
                """,
                CHAT_ID
        );

        assertThat(plan)
                .contains("idx_chat_turns_succeeded_history");
    }

    @Test
    void staleRecoveryQueryUsesProcessingLeaseIndex() {
        String plan = explainInTransaction(
                """
                select id, provider_call_started_at
                  from public.chat_turns
                 where state = 'PROCESSING'
                   and lease_until < ?
                 order by lease_until, id
                 limit 100
                """,
                Timestamp.from(NOW)
        );

        assertThat(plan)
                .containsAnyOf(
                        "idx_chat_turns_expired_processing",
                        "idx_chat_turns_processing_lease_started"
                );
    }

    @Test
    void visibleMessageQueryUsesTenantChatReadIndex() {
        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        String plan = transaction.execute(status -> {
            // The shared fixture contains sessions but no messages. An
            // EXPLAIN on an empty table depends on statistics left by earlier
            // tests. Populate both tenants and exercise the real planner.
            status.setRollbackOnly();
            seedMixedMessageHistory(CHAT_ID, ORGANIZATION_ID);
            seedMixedMessageHistory(OTHER_CHAT_ID, OTHER_ORGANIZATION_ID);
            jdbcTemplate.execute("set constraints all immediate");
            jdbcTemplate.execute("analyze public.chat_messages");

            // Do not disable sequential scans or bitmap scans for this query.
            return explain(
                    """
                    select id, created_at
                      from public.chat_messages
                     where session_id = ?
                       and role in ('USER', 'ASSISTANT')
                     order by created_at desc, id desc
                     limit 100
                    """,
                    CHAT_ID
            );
        });

        assertThat(plan)
                .contains("idx_chat_messages_visible_session")
                .doesNotContain("Sort", "Bitmap", "Seq Scan");
    }

    private void seedMixedMessageHistory(
            UUID sessionId,
            UUID organizationId
    ) {
        // Deliberately stress the visibility predicate. Each session has
        // 512 visible USER messages and 3584 interleaved SYSTEM messages.
        // The visible rows exceed the page limit and the second tenant
        // makes the session predicate selective.
        int inserted = jdbcTemplate.update(
                """
                insert into public.chat_messages (
                    id,
                    session_id,
                    organization_id,
                    role,
                    content,
                    client_request_id,
                    created_at,
                    status,
                    usage_status,
                    pricing_status
                )
                select gen_random_uuid(),
                       ?::uuid,
                       ?::uuid,
                       case when sample % 8 = 0 then 'USER' else 'SYSTEM' end,
                       'explain plan fixture',
                       case when sample % 8 = 0 then gen_random_uuid() end,
                       cast(? as timestamptz) - sample * interval '1 second',
                       'COMPLETED',
                       'NOT_APPLICABLE',
                       'NOT_APPLICABLE'
                  from generate_series(1, 4096) as series(sample)
                """,
                sessionId,
                organizationId,
                Timestamp.from(NOW)
        );
        assertThat(inserted).isEqualTo(4096);
    }

    private String explainInTransaction(
            String sql,
            Object... arguments
    ) {
        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        return transaction.execute(status -> {
            jdbcTemplate.execute("set local enable_seqscan = off");
            return explain(sql, arguments);
        });
    }

    private String explain(String sql, Object... arguments) {
        List<String> lines = jdbcTemplate.query(
                "explain " + sql,
                (resultSet, rowNumber) -> resultSet.getString(1),
                arguments
        );
        return String.join("\n", lines);
    }
}
