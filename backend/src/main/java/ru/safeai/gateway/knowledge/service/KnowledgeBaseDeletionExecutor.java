package ru.safeai.gateway.knowledge.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import ru.safeai.gateway.knowledge.config.KnowledgeErasureWorkerDatabaseConfig.WorkerConnections;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.safeai.gateway.knowledge.rag.KnowledgeRagExecutionPermitService;
import ru.safeai.gateway.knowledge.storage.ErasureTombstoneJournal;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static ru.safeai.gateway.knowledge.service.KnowledgeDeletionDiagnostics.diagnostic;

/**
 * Parent coordinator. Never deletes objects directly: each V78 child operation
 * runs through the existing verified version-aware document erasure executor.
 * Disabled by default and fenced against multi-instance processing.
 */
@Component
@ConditionalOnProperty(prefix = "safeai.knowledge.base-deletion",
        name = "executor-enabled", havingValue = "true")
public class KnowledgeBaseDeletionExecutor {
    private KnowledgeErasureReviewGate reviewGate;

    private KnowledgeErasureReviewGate requiredGate() {
        if (reviewGate == null) throw new IllegalStateException("Knowledge review gate is unavailable");
        return reviewGate;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void installReviewGate(KnowledgeErasureReviewGate gate) {
        this.reviewGate = java.util.Objects.requireNonNull(gate);
    }

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseDeletionExecutor.class);
    private static final int MAX_FAILURES = 5;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final boolean childExecutorEnabled;
    private final KnowledgeRagExecutionPermitService executionPermits;
    private final ErasureTombstoneJournal tombstoneJournal;

    public KnowledgeBaseDeletionExecutor(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
            boolean childExecutorEnabled) {
        this(jdbc, transactionManager, childExecutorEnabled, null, null);
    }

    public KnowledgeBaseDeletionExecutor(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
            boolean childExecutorEnabled, KnowledgeRagExecutionPermitService executionPermits) {
        this(jdbc, transactionManager, childExecutorEnabled, executionPermits, null);
    }

    public KnowledgeBaseDeletionExecutor(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
            @Value("${safeai.knowledge.deletion.executor-enabled:false}") boolean childExecutorEnabled,
            KnowledgeRagExecutionPermitService executionPermits,
            ErasureTombstoneJournal tombstoneJournal) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.childExecutorEnabled = childExecutorEnabled;
        this.executionPermits = executionPermits;
        this.tombstoneJournal = tombstoneJournal;
    }

    @Autowired
    public KnowledgeBaseDeletionExecutor(
            WorkerConnections connections,
            @Value("${safeai.knowledge.deletion.executor-enabled:false}") boolean childExecutorEnabled,
            KnowledgeRagExecutionPermitService executionPermits,
            ErasureTombstoneJournal tombstoneJournal) {
        this(connections.jdbc(), connections.transactionManager(), childExecutorEnabled,
                executionPermits, tombstoneJournal);
    }

    private record Claim(UUID id, UUID baseId, UUID orgId, UUID requestedByUserId,
                         long expectedVersion, UUID token, int attempts) { }
    private static final class LeaseLost extends RuntimeException { }

    @Scheduled(fixedDelayString = "${safeai.knowledge.base-deletion.poll-delay:PT20S}")
    public void poll() {
        // No parent coordination while the actual child purge mechanism is disabled.
        if (!childExecutorEnabled) return;
        for (int i = 0; i < 5; i++) {
            Claim claim = claim();
            if (claim == null) return;
            processClaim(claim, false);
        }
    }

    /**
     * Processes no more than one eligible attempt of exactly this base erasure.
     * Unlike processOperation(), it does not require an immediate DELETED state:
     * blocked child operations, active child deletion and retention are valid
     * intermediate outcomes. It never claims another queued base or bypasses
     * the existing SQL worker-role, lease and V82/V89 guards.
     */
    public void pollOperation(UUID operationId) {
        java.util.Objects.requireNonNull(operationId, "operationId");
        if (!childExecutorEnabled) {
            throw new IllegalStateException("Child document deletion executor must be enabled");
        }
        Claim claim = claim(operationId);
        if (claim != null) {
            processClaim(claim, false);
        }
    }

    /**
     * Адресно завершает только указанную операцию удаления базы знаний.
     * Использует те же lease/fencing и проверки, что и штатный poll().
     */
    public void processOperation(UUID operationId) {
        java.util.Objects.requireNonNull(operationId, "operationId");
        if (!childExecutorEnabled) {
            throw new IllegalStateException("Child document deletion executor must be enabled");
        }
        Claim claim = claim(operationId);
        if (claim == null) {
            requireOperationDeleted(operationId);
            return;
        }
        processClaim(claim, true);
        requireOperationDeleted(operationId);
    }

    private void requireOperationDeleted(UUID operationId) {
        List<String> states = jdbc.queryForList("""
                SELECT state FROM public.knowledge_base_deletions_v82 WHERE id=?
                """, String.class, operationId);
        if (states.size() != 1 || !"DELETED".equals(states.getFirst())) {
            String state = states.isEmpty() ? "MISSING" : states.getFirst();
            throw new IllegalStateException(
                    "KNOWLEDGE_BASE_ERASURE_OPERATION_NOT_DELETED: operationId="
                            + operationId + ", state=" + state);
        }
    }

    private KnowledgePermit permit(Claim claim) {
        return new KnowledgePermit(claim.id(), claim.orgId(), claim.baseId(), null,
                claim.requestedByUserId(), claim.expectedVersion(), claim.token());
    }

    private void processClaim(Claim claim, boolean propagateFailures) {
        try {
            // The transactional V89 trigger queues the external COMMITTED receipt
            // only after the base has been deleted and marked DELETED.
            // The separate publisher delivers it after the PostgreSQL commit.
            transactions.executeWithoutResult(tx -> finishOrReschedule(claim));
        } catch (LeaseLost lost) {
            log.warn("Base deletion lease expired or fenced: {}", claim.id());
            if (propagateFailures) throw lost;
        } catch (Exception error) {
            fail(claim, error);
            if (propagateFailures) {
                throw new IllegalStateException(
                        "Knowledge base deletion operation failed: " + claim.id(), error);
            }
        }
    }

    private String claimSql(String sql) {
        if (!requiredGate().signedMode()) return sql;
        return sql.replace("WHERE state", "WHERE knowledge_guard.ready_v117(id) AND state")
                .replace("WHERE id=?", "WHERE knowledge_guard.ready_v117(id) AND id=?")
                .replace("WHERE id = ?", "WHERE knowledge_guard.ready_v117(id) AND id = ?");
    }

    private Claim claim() {
        if (requiredGate().blocksClaims()) return null;
        UUID token = UUID.randomUUID();
        List<Claim> claimed = jdbc.query(claimSql("""
                WITH candidate AS (
                    SELECT id FROM public.knowledge_base_deletions_v82
                    WHERE state='DELETING' AND next_attempt_at<=clock_timestamp()
                      AND (lease_until IS NULL OR lease_until<clock_timestamp())
                    ORDER BY next_attempt_at,id FOR UPDATE SKIP LOCKED LIMIT 1
                )
                UPDATE public.knowledge_base_deletions_v82 op
                   SET lease_token=?,lease_until=clock_timestamp()+interval '2 minutes',
                       updated_at=clock_timestamp()
                  FROM candidate WHERE op.id=candidate.id
                RETURNING op.id,op.knowledge_base_id,op.organization_id,
                          op.requested_by_user_id,op.expected_version,op.lease_token,op.attempts
                """), (rs, n) -> new Claim(
                rs.getObject("id", UUID.class), rs.getObject("knowledge_base_id", UUID.class),
                rs.getObject("organization_id", UUID.class),
                rs.getObject("requested_by_user_id", UUID.class),
                rs.getLong("expected_version"),
                rs.getObject("lease_token", UUID.class), rs.getInt("attempts")), token);
        return claimed.isEmpty() ? null : claimed.getFirst();
    }

    private Claim claim(UUID operationId) {
        if (requiredGate().blocksClaims()) return null;
        UUID token = UUID.randomUUID();
        List<Claim> claimed = jdbc.query(claimSql("""
                WITH candidate AS (
                    SELECT id
                    FROM public.knowledge_base_deletions_v82
                    WHERE id=?
                      AND state='DELETING'
                      AND next_attempt_at<=clock_timestamp()
                      AND (lease_until IS NULL OR lease_until<clock_timestamp())
                    ORDER BY next_attempt_at,id
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                )
                UPDATE public.knowledge_base_deletions_v82 op
                   SET lease_token=?,lease_until=clock_timestamp()+interval '2 minutes',
                       updated_at=clock_timestamp()
                  FROM candidate WHERE op.id=candidate.id
                RETURNING op.id,op.knowledge_base_id,op.organization_id,
                          op.requested_by_user_id,op.expected_version,op.lease_token,op.attempts
                """), (rs, n) -> new Claim(
                rs.getObject("id", UUID.class), rs.getObject("knowledge_base_id", UUID.class),
                rs.getObject("organization_id", UUID.class),
                rs.getObject("requested_by_user_id", UUID.class),
                rs.getLong("expected_version"),
                rs.getObject("lease_token", UUID.class), rs.getInt("attempts")),
                operationId, token);
        return claimed.isEmpty() ? null : claimed.getFirst();
    }

    // External journal delivery is deliberately moved to
    // KnowledgeErasureCommitPublisher (V89 outbox, post-commit).

    private void finishOrReschedule(Claim claim) {
        // Fail before irreversible SQL if the external receipt boundary is absent.
        if (tombstoneJournal == null) {
            throw new IllegalStateException("External erasure tombstone journal required");
        }
        // Serialize parent finalization with base mutation, then validate live lease.
        List<String> states = jdbc.queryForList("""
                SELECT lifecycle_state FROM public.knowledge_bases
                WHERE id=? AND organization_id=? FOR UPDATE
                """, String.class, claim.baseId(), claim.orgId());
        if (states.size() != 1 || !"DELETING".equals(states.getFirst())) {
            throw new IllegalStateException("BASE_NOT_DELETING");
        }
        requireLease(claim);

        // Empty-retrieval Knowledge turns are not tied to a document source,
        // therefore the parent must also wait on base-scoped attempt leases.
        if (executionPermits != null
                && executionPermits.hasActiveAttemptsForBase(claim.orgId(), claim.baseId())) {
            reschedule(claim);
            return;
        }

        requiredGate().check(claim.orgId(), claim.baseId(), null);
        List<String> childStates = jdbc.queryForList("""
                SELECT DISTINCT state FROM public.knowledge_document_deletions_v78
                WHERE organization_id=? AND knowledge_base_id=?
                """, String.class, claim.orgId(), claim.baseId());
        if (childStates.contains("BLOCKED_BY_RETENTION")) {
            transition(claim, "BLOCKED_BY_RETENTION", "CHILD_BLOCKED_BY_RETENTION");
            return;
        }
        if (childStates.contains("NEEDS_REVIEW")) {
            transition(claim, "NEEDS_REVIEW", "CHILD_NEEDS_REVIEW");
            return;
        }
        if (childStates.contains("DELETING")) {
            reschedule(claim);
            return;
        }

        boolean unsettledIntent = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM public.knowledge_storage_upload_intents
                    WHERE knowledge_base_id=? AND organization_id=?
                      AND state NOT IN ('LINKED','CLEANED')
                )
                """, Boolean.class, claim.baseId(), claim.orgId()));
        if (unsettledIntent) {
            // Never silently purge an ambiguous/orphan storage upload.
            transition(claim, "NEEDS_REVIEW", "UNSETTLED_UPLOAD_INTENT");
            return;
        }
        boolean remaining = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM public.knowledge_documents WHERE knowledge_base_id=?)
                    OR EXISTS(SELECT 1 FROM public.knowledge_document_versions WHERE knowledge_base_id=?)
                    OR EXISTS(SELECT 1 FROM public.knowledge_document_chunks WHERE knowledge_base_id=?)
                    OR EXISTS(SELECT 1 FROM public.knowledge_ingestion_jobs WHERE knowledge_base_id=?)
                    OR EXISTS(SELECT 1 FROM public.knowledge_document_erasure_objects_v81 inventory
                        JOIN public.knowledge_document_deletions_v78 deletion
                        ON deletion.id=inventory.operation_id WHERE deletion.knowledge_base_id=?)
                """, Boolean.class, claim.baseId(), claim.baseId(), claim.baseId(),
                claim.baseId(), claim.baseId()));
        if (remaining) {
            transition(claim, "NEEDS_REVIEW", "INCOMPLETE_CHILD_CLEANUP");
            return;
        }

        if (requiredGate().signedMode()) jdbc.execute("SET LOCAL synchronous_commit=on");
        permit(claim).reserve(jdbc, requiredGate(), true);
        // Transaction-local fencing: V82 trigger checks the same live DB lease.
        jdbc.queryForObject("SELECT set_config('safeai.knowledge.base_erasure_operation', ?, true)",
                String.class, claim.id().toString());
        jdbc.queryForObject("SELECT set_config('safeai.knowledge.base_erasure_token', ?, true)",
                String.class, claim.token().toString());
        if (jdbc.update("""
                DELETE FROM public.knowledge_bases
                WHERE id=? AND organization_id=? AND lifecycle_state='DELETING' AND NOT enabled
                """, claim.baseId(), claim.orgId()) != 1) {
            throw new IllegalStateException("BASE_DELETION_NOT_APPLIED");
        }
        transition(claim, "DELETED", null);
        permit(claim).finish(jdbc, requiredGate());
    }

    private void requireLease(Claim claim) {
        boolean owned = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM public.knowledge_base_deletions_v82
                WHERE id=? AND knowledge_base_id=? AND organization_id=?
                  AND lease_token=? AND lease_until>clock_timestamp()
                  AND state='DELETING')
                """, Boolean.class, claim.id(), claim.baseId(), claim.orgId(), claim.token()));
        if (!owned) throw new LeaseLost();
    }

    private void transition(Claim claim, String state, String reason) {
        int count = jdbc.update("""
                UPDATE public.knowledge_base_deletions_v82
                SET state=?,last_error_code=?,lease_token=NULL,lease_until=NULL,
                    completed_at=CASE WHEN ?='DELETED' THEN clock_timestamp() END,
                    updated_at=clock_timestamp()
                WHERE id=? AND organization_id=? AND knowledge_base_id=?
                  AND lease_token=? AND state='DELETING' AND lease_until>clock_timestamp()
                """, state, reason, state, claim.id(), claim.orgId(), claim.baseId(), claim.token());
        if (count != 1) throw new LeaseLost();
    }

    private void reschedule(Claim claim) {
        if (jdbc.update("""
                UPDATE public.knowledge_base_deletions_v82
                SET next_attempt_at=clock_timestamp()+interval '20 seconds',
                    lease_token=NULL,lease_until=NULL,updated_at=clock_timestamp()
                WHERE id=? AND lease_token=? AND state='DELETING' AND lease_until>clock_timestamp()
                """, claim.id(), claim.token()) != 1) throw new LeaseLost();
    }


    private void fail(Claim claim, Exception error) {
        String code = error.getClass().getSimpleName().toUpperCase(Locale.ROOT);
        int nextAttempt = claim.attempts() + 1;
        String status = requiredGate().signedMode() || error instanceof ru.safeai.gateway.common.exception.ConflictException
                || nextAttempt >= MAX_FAILURES ? "NEEDS_REVIEW" : "DELETING";
        int backoff = Math.min(900, 10 * (1 << Math.min(nextAttempt, 6)));
        int updated = jdbc.update("""
                UPDATE public.knowledge_base_deletions_v82
                SET state=?,attempts=attempts+1,last_error_code=?,
                    next_attempt_at=clock_timestamp()+(? * interval '1 second'),
                    lease_token=NULL,lease_until=NULL,updated_at=clock_timestamp()
                WHERE id=? AND lease_token=? AND state='DELETING' AND lease_until>clock_timestamp()
                """, status, code.substring(0, Math.min(code.length(), 64)),
                backoff, claim.id(), claim.token());
        log.warn("KB erasure failed: opId={},status={},acknowledged={},reason={},diagnostic={}",
                claim.id(), status, updated == 1, code, diagnostic(error));
    }
}
