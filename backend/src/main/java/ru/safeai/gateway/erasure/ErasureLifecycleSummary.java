package ru.safeai.gateway.erasure;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.util.List;

/** Independent request and operation totals in a single PostgreSQL snapshot. */
@Service
public class ErasureLifecycleSummary {
    private final JdbcTemplate jdbc;
    private final ErasureWorkspaceReads workspace;

    public ErasureLifecycleSummary(JdbcTemplate jdbc, ErasureWorkspaceReads workspace) {
        this.jdbc = jdbc;
        this.workspace = workspace;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Resource(String resourceType, long requests, Long active, Long blocked,
                           Long needsReview, Long completed, Long cancelled) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Summary(String scope, List<Resource> items) {}

    // Do not join operations to requests by target. A matching object does not establish causality.
    // V114 message receipts remain owner-only and are not part of this administrative registry.
    static final String COUNTS = """
            WITH kinds(kind,logged) AS (
                VALUES ('CHAT',true),('KNOWLEDGE_DOCUMENT',true),('KNOWLEDGE_BASE',true),
                       ('USER_ACCOUNT',false),('ORGANIZATION',false)
            ), intake AS (
                SELECT resource_type, count(*) AS requests
                FROM public.erasure_requests_v103
                WHERE %s GROUP BY resource_type
            ), operations AS (
                SELECT 'CHAT' AS kind, state, completed_at FROM public.chat_erasure_operations_v86 WHERE %s
                UNION ALL
                SELECT 'KNOWLEDGE_DOCUMENT', state, completed_at FROM public.knowledge_document_deletions_v78 WHERE %s
                UNION ALL
                SELECT 'KNOWLEDGE_BASE', state, completed_at FROM public.knowledge_base_deletions_v82 WHERE %s
            )
            SELECT k.kind, coalesce(i.requests,0) AS requests,
                CASE WHEN k.logged THEN count(*) FILTER (WHERE state IN ('ERASING','DELETING')) END AS active,
                CASE WHEN k.logged THEN count(*) FILTER (WHERE state='BLOCKED_BY_RETENTION') END AS blocked,
                CASE WHEN k.logged THEN count(*) FILTER (WHERE state='NEEDS_REVIEW') END AS needs_review,
                CASE WHEN k.logged THEN count(*) FILTER (WHERE state IN ('ERASED','DELETED') AND completed_at IS NOT NULL) END AS completed,
                CASE WHEN k.logged THEN count(*) FILTER (WHERE state='CANCELLED') END AS cancelled
            FROM kinds k LEFT JOIN intake i ON i.resource_type=k.kind
            LEFT JOIN operations op ON op.kind=k.kind
            GROUP BY k.kind,k.logged,i.requests ORDER BY k.kind
            """;

    @Transactional(timeout = 15)
    public Summary read(SafeAiUserPrincipal actor) {
        var access = workspace.capabilities(actor);
        boolean platform = access.platform();
        if (!platform && (!access.tenantRegistry() || actor.getOrganizationId() == null)) {
            throw new ForbiddenOperationException("Нет доступа к сводке удаления.");
        }
        var org = actor.getOrganizationId();
        String scope = platform ? "true" : "organization_id = ?";
        String intake = platform ? "state IN ('SUBMITTED','WITHDRAWN')" : scope;
        String sql = COUNTS.formatted(intake, scope, scope, scope);
        var rows = jdbc.query(sql, (rs, i) -> new Resource(rs.getString("kind"), rs.getLong("requests"),
                rs.getObject("active", Long.class), rs.getObject("blocked", Long.class),
                rs.getObject("needs_review", Long.class), rs.getObject("completed", Long.class),
                rs.getObject("cancelled", Long.class)), platform ? new Object[0] : new Object[]{org, org, org, org});
        return new Summary(platform ? "PLATFORM" : "TENANT", List.copyOf(rows));
    }
}
