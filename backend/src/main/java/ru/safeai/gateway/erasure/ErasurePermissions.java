package ru.safeai.gateway.erasure;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.util.List;

import static ru.safeai.gateway.erasure.ErasureWorkspaceReads.PAGE_SIZE;

/** Inventory of enabled V105 assignments. This projection never authorizes a decision. */
@Service
public class ErasurePermissions {

    private final JdbcTemplate jdbc;
    private final ErasureWorkspaceReads workspace;
    private final ErasureReviewService reviews;

    public ErasurePermissions(JdbcTemplate jdbc, ErasureWorkspaceReads workspace, ErasureReviewService reviews) {
        this.jdbc = jdbc;
        this.workspace = workspace;
        this.reviews = reviews;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Assignment(String organization, @Nullable String employee,
                             long admins, long reviewers, long legal, long unassigned) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Page(String scope, boolean approvalsEnabled, boolean reviewer, boolean legal,
                       List<Assignment> items, boolean hasNext) { }

    // One row per eligible administrator even with several roles or both grants.
    // V105 enforces uniqueness of (organization_id, user_id, authority).
    private static final String GRANTS = """
            LEFT JOIN public.erasure_review_authorities_v105 review
              ON review.organization_id = o.id AND review.user_id = u.id
              AND review.enabled AND review.authority = 'REVIEW'
            LEFT JOIN public.erasure_review_authorities_v105 legal
              ON legal.organization_id = o.id AND legal.user_id = u.id
              AND legal.enabled AND legal.authority = 'LEGAL'
            """;

    private static final String TENANT = """
            SELECT o.name AS organization, coalesce(nullif(btrim(u.full_name), ''), u.email) AS employee,
                   u.id AS sort_id, 1 AS admins,
                   (review.user_id IS NOT NULL)::int AS reviewers,
                   (legal.user_id IS NOT NULL)::int AS legal,
                   (review.user_id IS NULL AND legal.user_id IS NULL)::int AS unassigned
            FROM public.organizations o
            JOIN public.users u ON u.organization_id = o.id AND u.enabled
            """ + GRANTS + """
            WHERE o.enabled AND o.id = ?
              AND EXISTS (
                  SELECT 1 FROM public.user_roles ur JOIN public.roles r ON r.id = ur.role_id
                  WHERE ur.user_id = u.id AND r.name = 'ADMIN'
              )
              AND (strpos(lower(coalesce(u.full_name, '')), lower(?)) > 0
                   OR strpos(lower(u.email), lower(?)) > 0)
            """;

    // Search only by organization across tenants. Filter *after* aggregation so counts
    // are always for the whole organization, including organizations with no admins.
    private static final String PLATFORM = """
            SELECT o.name AS organization, CAST(NULL AS text) AS employee,
                   o.id AS sort_id, count(u.id) AS admins,
                   count(review.user_id) AS reviewers, count(legal.user_id) AS legal,
                   count(u.id) FILTER (WHERE review.user_id IS NULL AND legal.user_id IS NULL) AS unassigned
            FROM public.organizations o
            LEFT JOIN public.users u ON u.organization_id = o.id AND u.enabled AND EXISTS (
                SELECT 1 FROM public.user_roles ur JOIN public.roles r ON r.id = ur.role_id
                WHERE ur.user_id = u.id AND (r.name = 'ADMIN' OR (r.name = 'SUPER_ADMIN' AND o.id = ?))
            )
            """ + GRANTS + """
            WHERE o.enabled AND strpos(lower(o.name), lower(?)) > 0
            GROUP BY o.id, o.name
            """;

    @Transactional
    public Page directory(SafeAiUserPrincipal actor, String authority, String query, int page) {
        // Join the live role check and the directory read in the same transaction.
        var cap = workspace.capabilities(actor);
        if (!cap.platform() && !cap.tenantRegistry()) {
            throw new ForbiddenOperationException("Нет доступа к полномочиям сотрудников.");
        }
        if (authority == null || query == null || query.length() > 160 || page < 0 || page > 10_000) {
            throw invalid();
        }
        String filter = switch (authority) {
            case "ALL" -> "";
            case "REVIEW" -> " WHERE reviewers > 0";
            case "LEGAL" -> " WHERE legal > 0";
            case "NONE" -> " WHERE unassigned > 0";
            default -> throw invalid();
        };
        String sql = "SELECT organization, employee, admins, reviewers, legal, unassigned FROM ("
                + (cap.platform() ? PLATFORM : TENANT) + ") assignments" + filter
                + " ORDER BY lower(organization), lower(employee), sort_id LIMIT ? OFFSET ?";
        String term = query.strip();
        int offset = page * PAGE_SIZE;
        Object[] args = cap.platform()
                ? new Object[]{actor.getOrganizationId(), term, PAGE_SIZE + 1, offset}
                : new Object[]{actor.getOrganizationId(), term, term, PAGE_SIZE + 1, offset};
        var rows = jdbc.query(sql, (rs, i) -> new Assignment(rs.getString("organization"),
                rs.getString("employee"), rs.getLong("admins"), rs.getLong("reviewers"),
                rs.getLong("legal"), rs.getLong("unassigned")), args);
        var access = cap.approvalsEnabled() && cap.reviewQueue()
                ? reviews.access(actor) : new ErasureReviewTypes.ReviewAccess(false, false);
        return new Page(cap.platform() ? "PLATFORM" : "TENANT", cap.approvalsEnabled(),
                access.reviewer(), access.legal(),
                List.copyOf(rows.subList(0, Math.min(rows.size(), PAGE_SIZE))), rows.size() > PAGE_SIZE);
    }

    private static BadRequestException invalid() {
        return new BadRequestException("Некорректные параметры поиска полномочий.");
    }
}
