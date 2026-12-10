// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionInventoryReader.java
package ru.safeai.gateway.erasure;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.safeai.gateway.chat.service.ChatErasureLimits;
import ru.safeai.gateway.common.exception.ConflictException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.erasure.ChatExecutionAssessment.Blocker;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * R3a.1d.2b: owner-scoped, point-in-time PostgreSQL inventory, not a signed
 * manifest, permit or execution decision. No durable writes or public API.
 */
@Service
public class ChatExecutionInventoryReader {
    private static final Set<Blocker> FOUNDATION_BLOCKERS = Set.of(
        Blocker.VERIFIED_IDENTITY_REQUIRED,
        Blocker.INDEPENDENT_EXECUTION_AUTHORITY_REQUIRED,
        Blocker.FROZEN_MANIFEST_REQUIRED,
        Blocker.UNIFIED_DB_EXECUTION_GATE_REQUIRED);
    private static final int PROBE_LIMIT = ChatErasureLimits.MAX_ROWS_PER_KIND + 1;
    private static final String ERASED_MESSAGE = "[СОДЕРЖИМОЕ УДАЛЕНО]";
    private static final String ERASED_QUERY = "[REDACTED:SHA256_ONLY]";

    private final JdbcTemplate jdbc;
    private final ChatExecutionAssessment assessment;
    private final TransactionTemplate transactions;

    public ChatExecutionInventoryReader(JdbcTemplate jdbc, ChatExecutionAssessment assessment,
                                        PlatformTransactionManager manager) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.assessment = Objects.requireNonNull(assessment);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(manager));
        // Never inherit a caller's READ COMMITTED transaction or stale snapshot.
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transactions.setTimeout(30);
        // Existing assessment takes FOR SHARE locks; PostgreSQL read-only is not usable here.
    }

    public record Observation(ChatExecutionAssessment.Binding assessmentBinding,
                              ChatExecutionFrozenManifest manifest) {
        public Observation {
            Objects.requireNonNull(assessmentBinding);
            Objects.requireNonNull(manifest);
        }
    }

    /** The caller supplies no target IDs, versions, row lists or manifest reference. */
    public Observation collect(UUID requestId, SafeAiUserPrincipal actor) {
        if (actor == null || requestId == null) throw denied();
        return Objects.requireNonNull(transactions.execute(status -> collectInSnapshot(requestId, actor)));
    }

    private Observation collectInSnapshot(UUID requestId, SafeAiUserPrincipal actor) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
            || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))
            || !"repeatable read".equals(jdbc.queryForObject("SHOW transaction_isolation", String.class))) {
            throw new IllegalStateException("ERASURE_INVENTORY_TRANSACTION_REQUIRED");
        }
        // The existing Spring-proxied assessment joins this transaction. Its owner/tenant,
        // REVIEW, policy, hold, active execution and version checks remain authoritative.
        ChatExecutionAssessment.Assessment current = assessment.assess(requestId, actor);
        if (current == null || current.blockers().size() != FOUNDATION_BLOCKERS.size()
            || !FOUNDATION_BLOCKERS.equals(Set.copyOf(current.blockers()))) {
            throw unavailable();
        }
        ChatExecutionAssessment.Binding binding = current.binding()
            .orElseThrow(ChatExecutionInventoryReader::unavailable);
        if (!requestId.equals(binding.requestId()) || !actor.getOrganizationId().equals(binding.organizationId())
            || !actor.getId().equals(binding.ownerId())
            || actor.getTokenVersion() != binding.ownerTokenVersion()
            || actor.getOrganizationAuthVersion() != binding.organizationAuthVersion()) {
            throw denied();
        }
        // V86 freezes archived children. Lock the parent in the same snapshot to
        // reject concurrent changes of its state/version before collection finishes.
        List<UUID> parents = jdbc.queryForList("""
                SELECT c.id FROM public.chat_sessions c
                WHERE c.id=? AND c.organization_id=? AND c.user_id=? AND c.version=?
                  AND c.archived_at IS NOT NULL AND c.erasure_state='AVAILABLE'
                FOR SHARE OF c
                """, UUID.class, binding.chatId(), binding.organizationId(), binding.ownerId(),
            binding.resourceVersion());
        if (parents.size() != 1 || !binding.chatId().equals(parents.getFirst())) throw unavailable();

        // Match the V86 worker's redaction predicates exactly. Read UUIDs only.
        // LIMIT+1 is an overflow probe, never an instruction to truncate a manifest.
        List<UUID> messages = jdbc.queryForList("""
                SELECT m.id FROM public.chat_messages m
                WHERE m.session_id=? AND m.organization_id=? AND m.content IS DISTINCT FROM ?
                ORDER BY m.id LIMIT ?
                """, UUID.class, binding.chatId(), binding.organizationId(), ERASED_MESSAGE, PROBE_LIMIT);
        requireBounded(messages);
        List<UUID> retrievals = jdbc.queryForList("""
                SELECT r.id FROM public.knowledge_retrieval_runs r
                JOIN public.chat_turns t ON t.id=r.chat_turn_id
                    AND t.organization_id=r.organization_id AND t.user_id=r.user_id
                WHERE t.session_id=? AND t.organization_id=? AND t.user_id=?
                  AND r.query_text IS DISTINCT FROM ?
                ORDER BY r.id LIMIT ?
                """, UUID.class, binding.chatId(), binding.organizationId(), binding.ownerId(),
            ERASED_QUERY, PROBE_LIMIT);
        requireBounded(retrievals);
        var scope = new ChatExecutionFrozenManifest.Scope(UUID.randomUUID(), binding.requestId(),
            binding.organizationId(), binding.ownerId(), binding.chatId(), binding.caseVersion(),
            binding.resourceVersion(), binding.intakeDigest());
        return new Observation(binding, new ChatExecutionFrozenManifest(scope, messages, retrievals));
    }

    private static void requireBounded(List<UUID> rows) {
        if (rows == null || rows.size() > ChatErasureLimits.MAX_ROWS_PER_KIND) throw unavailable();
    }

    private static ConflictException unavailable() {
        return new ConflictException("Состав операции стирания не подтверждён.");
    }

    private static ForbiddenOperationException denied() {
        return new ForbiddenOperationException("Недостаточно прав.");
    }
}
