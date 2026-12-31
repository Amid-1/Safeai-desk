// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ErasureRestrictionReads.java
package ru.safeai.gateway.erasure;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Active V86 retention holds and blocked execution records. These are separate
 * facts, even if a single chat has both. V105 review holds stay in the review
 * workspace with its separate access rules.
 */
@Service
public class ErasureRestrictionReads {
    private static final Set<String> RESOURCES = Set.of("ALL", "CHAT", "DOCUMENT", "BASE");
    private static final int PAGE_SIZE = ErasureWorkspaceReads.PAGE_SIZE;
    private static final String RESTRICTIONS = """
            SELECT x.id, o.name AS organization, x.resource, x.kind, x.updated_at
            FROM (
                SELECT id, organization_id, 'CHAT' AS resource, 'CHAT_HOLD' AS kind, created_at AS updated_at
                FROM public.chat_retention_holds_v86 WHERE released_at IS NULL
                UNION ALL
                SELECT id, organization_id, 'CHAT', 'BLOCKED_OPERATION', updated_at
                FROM public.chat_erasure_operations_v86 WHERE state = 'BLOCKED_BY_RETENTION'
                UNION ALL
                SELECT id, organization_id, 'DOCUMENT', 'BLOCKED_OPERATION', updated_at
                FROM public.knowledge_document_deletions_v78 WHERE state = 'BLOCKED_BY_RETENTION'
                UNION ALL
                SELECT id, organization_id, 'BASE', 'BLOCKED_OPERATION', updated_at
                FROM public.knowledge_base_deletions_v82 WHERE state = 'BLOCKED_BY_RETENTION'
            ) x
            JOIN public.organizations o ON o.id = x.organization_id
            WHERE (x.organization_id = ? OR ?) AND (x.resource = ? OR ? = 'ALL')
            ORDER BY x.updated_at DESC, x.resource, x.kind, x.id
            LIMIT ? OFFSET ?
            """;

    private final JdbcTemplate jdbc;
    private final ErasureWorkspaceReads workspace;

    public ErasureRestrictionReads(JdbcTemplate jdbc, ErasureWorkspaceReads workspace) {
        this.jdbc = jdbc;
        this.workspace = workspace;
    }

    public record Restriction(UUID restrictionId, String organization, String resource, String kind, Instant updatedAt) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Page(String scope, List<Restriction> items, boolean hasNext) {}

    // The live role check uses FOR SHARE. Keep its locks through the read.
    @Transactional(timeout = 15)
    public Page restrictions(SafeAiUserPrincipal actor, String resource, int page) {
        var access = workspace.capabilities(actor);
        if (!access.platform() && (!access.tenantRegistry() || actor.getOrganizationId() == null)) {
            throw new ForbiddenOperationException("Нет доступа к ограничениям удаления.");
        }
        if (resource == null || !RESOURCES.contains(resource) || page < 0 || page > 10_000) {
            throw new BadRequestException("Некорректный фильтр ограничений удаления.");
        }
        var rows = jdbc.query(RESTRICTIONS, (rs, row) -> new Restriction(
                rs.getObject("id", UUID.class), rs.getString("organization"),
                rs.getString("resource"), rs.getString("kind"), rs.getTimestamp("updated_at").toInstant()),
                actor.getOrganizationId(), access.platform(), resource, resource, PAGE_SIZE + 1, page * PAGE_SIZE);
        return new Page(access.platform() ? "PLATFORM" : "TENANT",
                List.copyOf(rows.subList(0, Math.min(PAGE_SIZE, rows.size()))), rows.size() > PAGE_SIZE);
    }
}
