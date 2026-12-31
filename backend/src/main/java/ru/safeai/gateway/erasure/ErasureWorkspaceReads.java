package ru.safeai.gateway.erasure;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class ErasureWorkspaceReads {

    static final int PAGE_SIZE = 25;

    private static final Set<String> STATES = Set.of(
            "ALL",
            "ATTENTION",
            "HELD",
            "PENDING",
            "NEEDS_INFORMATION",
            "APPROVED_REVIEW_ONLY",
            "REJECTED",
            "WITHDRAWN",
            "SUBMITTED",
            "DRAFT"
    );

    private final JdbcTemplate jdbc;
    private final ErasureCaseAuthority authority;
    private final ErasureReviewService reviews;

    private final boolean requestsEnabled;
    private final boolean approvalsEnabled;

    public ErasureWorkspaceReads(
            JdbcTemplate jdbc,
            ErasureCaseAuthority authority,
            ErasureReviewService reviews,
            @Value("${safeai.erasure.requests.enabled:false}")
            boolean requestsEnabled,
            @Value("${safeai.erasure.approvals.enabled:false}")
            boolean approvalsEnabled
    ) {
        this.jdbc = jdbc;
        this.authority = authority;
        this.reviews = reviews;
        this.requestsEnabled = requestsEnabled;
        this.approvalsEnabled = approvalsEnabled;
    }

    public record Capabilities(
            boolean platform,
            boolean tenantRegistry,
            boolean personalRequests,
            boolean reviewQueue,
            boolean requestsEnabled,
            boolean approvalsEnabled
    ) {
    }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record Item(
            UUID requestId,
            String organization,
            String requester,
            String resourceType,
            String state,
            boolean holdActive,
            Instant updatedAt, String intakeState, String reviewState, boolean reviewVisible
    ) {
    }

    // Empty selections must retain the exact wire contract, including items: [].
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record Page(
            List<Item> items,
            int page,
            int pageSize,
            boolean hasNext
    ) {
    }

    @Transactional
    public Capabilities capabilities(SafeAiUserPrincipal actor) {
        return resolveCapabilitiesInTransaction(actor);
    }

    // Called only from transactional public entry points. Keep the role
    // locks and subsequent registry reads in the same transaction.
    private Capabilities resolveCapabilitiesInTransaction(SafeAiUserPrincipal actor) {
        List<String> roles = authority.liveRoles(actor);
        boolean platform = roles.contains("SUPER_ADMIN") && authority.platformSuperAdmin(actor);
        boolean tenant = roles.contains("ADMIN");
        boolean review = false;
        if (approvalsEnabled && (tenant || platform)) {
            var grant = reviews.access(actor);
            review = grant.reviewer() || grant.legal();
        }
        return new Capabilities(platform, tenant && requestsEnabled,
                requestsEnabled && !roles.contains("SUPER_ADMIN") && (tenant || roles.contains("USER")),
                review, requestsEnabled, approvalsEnabled);
    }

    /** Read projection: no resource identity, content, requester or destructive authority. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record RegistryDetail(UUID requestId, String organization, String resourceType,
            String intakeState, String reviewState, boolean reviewVisible, Boolean holdActive,
            Instant createdAt, Instant updatedAt, String executionState, boolean completionProven) { }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record RegistrySummary(String scope, long total, long registered, long withdrawn,
            Long drafts, Long reviewed, Long pending, Long needsInformation, Long held) { }

    public record HistoryItem(UUID requestId, String organization, String eventCode, Instant createdAt,
            long version, UUID eventId, String source) { }
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record HistoryPage(List<HistoryItem> items, int page, int pageSize, boolean hasNext) { }

    private static final String REGISTERED_SCOPE = "r.state IN ('SUBMITTED', 'WITHDRAWN')";
    private static final String REVIEW_JOIN = " LEFT JOIN public.erasure_reviews_v105 v "
            + "ON v.request_id = r.id AND v.organization_id = r.organization_id ";
    private static final String HOLD_EXISTS = "EXISTS (SELECT 1 FROM public.erasure_review_holds_v105 h "
            + "WHERE h.request_id = r.id AND h.organization_id = r.organization_id AND h.released_at IS NULL)";

    private boolean registryPlatform(SafeAiUserPrincipal actor) {
        var cap = resolveCapabilitiesInTransaction(actor);
        if (!cap.platform() && !cap.tenantRegistry()) {
            throw new ForbiddenOperationException("Нет доступа к реестру.");
        }
        return cap.platform();
    }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record Receipt(UUID operationId, String organization, String resource, Instant completedAt,
                          Instant recordedAt, String evidence, String delivery, Instant deliveredAt) {}

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record ReceiptPage(String scope, List<Receipt> items, boolean hasNext) {}

    /**
     * The terminal operation alone is insufficient. Verify the erased session or
     * the matching committed V89 receipt without exposing resource or owner IDs.
     * Delivery means the publisher recorded delivery, never external erasure.
     */
    @Transactional(timeout = 15)
    public ReceiptPage receipts(SafeAiUserPrincipal actor, String resource, String operationId, int page) {
        boolean platform = registryPlatform(actor);
        if (!platform && actor.getOrganizationId() == null) {
            throw new ForbiddenOperationException("Не удалось определить организацию.");
        }
        if (page < 0 || page > 10000 || resource == null || operationId == null
                || !Set.of("ALL", "CHAT", "DOCUMENT", "BASE").contains(resource)) {
            throw new BadRequestException("Некорректный фильтр подтверждений.");
        }
        String sql = """
                SELECT x.id, o.name AS organization, x.resource, x.completed_at, x.recorded_at,
                       x.evidence, x.delivery, x.delivered_at
                FROM (
                  SELECT c.id, c.organization_id, 'CHAT' AS resource, c.completed_at,
                         s.erased_at AS recorded_at, 'CHAT_SESSION' AS evidence,
                         NULL::varchar AS delivery, NULL::timestamptz AS delivered_at
                  FROM public.chat_erasure_operations_v86 c
                  JOIN public.chat_sessions s ON s.id = c.chat_id AND s.organization_id = c.organization_id
                        AND s.user_id = c.owner_user_id
                  WHERE c.state = 'ERASED' AND c.completed_at IS NOT NULL
                        AND s.erasure_state = 'ERASED' AND s.erased_at IS NOT NULL
                  UNION ALL
                  SELECT k.id, k.organization_id, k.kind, k.completed_at,
                         r.created_at, 'KNOWLEDGE_COMMIT', r.state, r.delivered_at
                  FROM (
                    SELECT id, organization_id, 'DOCUMENT' AS kind, knowledge_base_id, document_id,
                           requested_by_user_id, expected_version, completed_at
                    FROM public.knowledge_document_deletions_v78
                    WHERE state = 'DELETED' AND completed_at IS NOT NULL
                    UNION ALL
                    SELECT id, organization_id, 'BASE', knowledge_base_id, NULL::uuid,
                           requested_by_user_id, expected_version, completed_at
                    FROM public.knowledge_base_deletions_v82
                    WHERE state = 'DELETED' AND completed_at IS NOT NULL
                  ) k JOIN public.knowledge_erasure_commit_outbox_v89 r
                    ON r.kind = k.kind AND r.operation_id = k.id AND r.organization_id = k.organization_id
                    AND r.knowledge_base_id = k.knowledge_base_id AND r.document_id IS NOT DISTINCT FROM k.document_id
                    AND r.requested_by_user_id = k.requested_by_user_id AND r.expected_version = k.expected_version
                ) x JOIN public.organizations o ON o.id = x.organization_id WHERE true
                """;
        List<Object> args = new ArrayList<>();
        if (!platform) {
            sql += " AND x.organization_id = ?";
            args.add(actor.getOrganizationId());
        }
        if (!"ALL".equals(resource)) {
            sql += " AND x.resource = ?";
            args.add(resource);
        }
        if (!operationId.isEmpty()) {
            if (!operationId.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
                throw new BadRequestException("Укажите полный номер операции.");
            }
            sql += " AND x.id = ?";
            args.add(UUID.fromString(operationId));
        }
        args.add(PAGE_SIZE + 1);
        args.add(page * PAGE_SIZE);
        var rows = jdbc.query(sql + " ORDER BY x.completed_at DESC, x.resource, x.id LIMIT ? OFFSET ?", (rs, i) -> {
            var delivered = rs.getTimestamp("delivered_at");
            return new Receipt(rs.getObject("id", UUID.class), rs.getString("organization"),
                    rs.getString("resource"), rs.getTimestamp("completed_at").toInstant(),
                    rs.getTimestamp("recorded_at").toInstant(), rs.getString("evidence"),
                    rs.getString("delivery"), delivered == null ? null : delivered.toInstant());
        }, args.toArray());
        return new ReceiptPage(platform ? "PLATFORM" : "TENANT",
                List.copyOf(rows.subList(0, Math.min(PAGE_SIZE, rows.size()))), rows.size() > PAGE_SIZE);
    }

    public record Execution(UUID operationId, String organization, String resource, String state,
                            int attempts, Instant updatedAt, Instant completedAt) {}
    public record ExecutionPage(String scope, List<Execution> items, boolean hasNext) {}

    /** Current operation states only. Never expose content, user IDs, leases or error payloads. */
    @Transactional
    public ExecutionPage executions(SafeAiUserPrincipal actor, String resource, String state, int page) {
        boolean platform = registryPlatform(actor);
        if (page < 0 || page > 10000 || resource == null || state == null
                || !Set.of("ALL", "CHAT", "DOCUMENT", "BASE").contains(resource)
                || !Set.of("ALL", "ACTIVE", "BLOCKED_BY_RETENTION", "NEEDS_REVIEW", "DONE", "CANCELLED").contains(state)) {
            throw new BadRequestException("Некорректный фильтр операций.");
        }
        String sql = """
                SELECT x.id, o.name AS organization, x.resource, x.state, x.attempts, x.updated_at, x.completed_at
                FROM (
                  SELECT id, organization_id, 'CHAT' AS resource, state, attempts, updated_at, completed_at
                  FROM public.chat_erasure_operations_v86
                  UNION ALL
                  SELECT id, organization_id, 'DOCUMENT', state, attempts, updated_at, completed_at
                  FROM public.knowledge_document_deletions_v78
                  UNION ALL
                  SELECT id, organization_id, 'BASE', state, attempts, updated_at, completed_at
                  FROM public.knowledge_base_deletions_v82
                ) x JOIN public.organizations o ON o.id = x.organization_id WHERE true
                """;
        List<Object> args = new ArrayList<>();
        if (!platform) {
            sql += " AND x.organization_id = ?";
            args.add(actor.getOrganizationId());
        }
        if (!"ALL".equals(resource)) {
            sql += " AND x.resource = ?";
            args.add(resource);
        }
        switch (state) {
            case "ALL" -> { }
            case "ACTIVE" -> sql += " AND x.state IN ('ERASING','DELETING')";
            case "DONE" -> sql += " AND x.state IN ('ERASED','DELETED') AND x.completed_at IS NOT NULL";
            default -> {
                sql += " AND x.state = ?";
                args.add(state);
            }
        }
        args.add(PAGE_SIZE + 1);
        args.add(page * PAGE_SIZE);
        var rows = jdbc.query(sql + " ORDER BY x.updated_at DESC, x.resource, x.id LIMIT ? OFFSET ?", (rs, i) -> {
            var completed = rs.getTimestamp("completed_at");
            return new Execution(rs.getObject("id", UUID.class), rs.getString("organization"),
                    rs.getString("resource"), rs.getString("state"), rs.getInt("attempts"),
                    rs.getTimestamp("updated_at").toInstant(), completed == null ? null : completed.toInstant());
        }, args.toArray());
        return new ExecutionPage(platform ? "PLATFORM" : "TENANT",
                List.copyOf(rows.subList(0, Math.min(PAGE_SIZE, rows.size()))), rows.size() > PAGE_SIZE);
    }

    @Transactional
    public RegistrySummary registrySummary(SafeAiUserPrincipal actor) {
        boolean platform = registryPlatform(actor);
        if (platform) {
            return jdbc.query("""
                    SELECT count(*) AS total,
                           count(*) FILTER (WHERE r.state = 'SUBMITTED') AS registered,
                           count(*) FILTER (WHERE r.state = 'WITHDRAWN') AS withdrawn,
                           count(v.request_id) AS reviewed,
                           count(*) FILTER (WHERE v.review_state = 'PENDING') AS pending,
                           count(*) FILTER (WHERE v.review_state = 'NEEDS_INFORMATION') AS needs_information,
                           count(*) FILTER (WHERE
                    """ + HOLD_EXISTS + ") AS held FROM public.erasure_requests_v103 r "
                    + REVIEW_JOIN + " WHERE " + REGISTERED_SCOPE,
                    (rs, i) -> new RegistrySummary("PLATFORM", rs.getLong("total"),
                            rs.getLong("registered"), rs.getLong("withdrawn"), null,
                            rs.getLong("reviewed"), rs.getLong("pending"),
                            rs.getLong("needs_information"), rs.getLong("held"))).getFirst();
        }
        return jdbc.query("""
                SELECT count(*) AS total,
                       count(*) FILTER (WHERE r.state = 'SUBMITTED') AS registered,
                       count(*) FILTER (WHERE r.state = 'WITHDRAWN') AS withdrawn,
                       count(*) FILTER (WHERE r.state = 'DRAFT') AS drafts
                FROM public.erasure_requests_v103 r WHERE r.organization_id = ?
                """, (rs, i) -> new RegistrySummary("TENANT", rs.getLong("total"),
                rs.getLong("registered"), rs.getLong("withdrawn"), rs.getLong("drafts"),
                null, null, null, null), actor.getOrganizationId()).getFirst();
    }

    @Transactional
    public RegistryDetail registryDetail(SafeAiUserPrincipal actor, UUID requestId) {
        boolean platform = registryPlatform(actor);
        String sql = "SELECT r.id, o.name AS organization, r.resource_type, r.state AS intake_state, "
                + (platform ? "v.review_state" : "CAST(NULL AS text)") + " AS review_state, "
                + (platform ? HOLD_EXISTS : "CAST(NULL AS boolean)") + " AS hold_active, "
                + "r.created_at, " + (platform ? "coalesce(v.updated_at, r.updated_at)" : "r.updated_at")
                + " AS workspace_updated_at FROM public.erasure_requests_v103 r "
                + "JOIN public.organizations o ON o.id = r.organization_id "
                + (platform ? REVIEW_JOIN : "") + " WHERE r.id = ? AND "
                + (platform ? REGISTERED_SCOPE : "r.organization_id = ?");
        Object[] args = platform ? new Object[]{requestId} : new Object[]{requestId, actor.getOrganizationId()};
        var rows = jdbc.query(sql, (rs, i) -> new RegistryDetail(rs.getObject("id", UUID.class),
                rs.getString("organization"), rs.getString("resource_type"), rs.getString("intake_state"),
                rs.getString("review_state"), platform, rs.getObject("hold_active", Boolean.class),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("workspace_updated_at").toInstant(),
                "NOT_AVAILABLE", false), args);
        if (rows.isEmpty()) {
            throw new ru.safeai.gateway.common.exception.ResourceNotFoundException("Заявка не найдена.");
        }
        return rows.getFirst();
    }

    @Transactional
    public HistoryPage history(SafeAiUserPrincipal actor, String query, int page) {
        var cap = resolveCapabilitiesInTransaction(actor);
        if (!cap.platform() && !cap.reviewQueue()) {
            throw new ForbiddenOperationException("Нет доступа к истории.");
        }
        if (query == null || query.length() > 160 || page < 0 || page > 100_000) {
            throw new BadRequestException("Некорректные параметры поиска.");
        }
        // V103 and V105 are separate append-only journals. The review event mirrored from
        // intake remains a distinct event; source and UUID disambiguate their versions.
        // Platform never sees cases still in DRAFT. Tenant reviewers see only reviewed cases.
        String sql = """
                WITH visible AS (
                    SELECT r.id, r.organization_id, o.name AS organization
                    FROM public.erasure_requests_v103 r
                    JOIN public.organizations o ON o.id = r.organization_id
                    WHERE
                """ + REGISTERED_SCOPE;
        List<Object> args = new ArrayList<>();
        if (!cap.platform()) {
            sql += " AND r.organization_id = ? AND EXISTS (SELECT 1 FROM public.erasure_reviews_v105 v "
                    + "WHERE v.request_id = r.id AND v.organization_id = r.organization_id) ";
            args.add(actor.getOrganizationId());
        }
        if (!query.isBlank()) {
            sql += " AND strpos(lower(r.id::text), lower(?)) > 0 ";
            args.add(query.strip());
        }
        sql += """
                ), events AS (
                    SELECT e.id AS event_id, e.request_id, v.organization, e.event_type AS event_code,
                           e.created_at, e.version AS event_version, 'INTAKE' AS event_source
                    FROM public.erasure_request_events_v103 e
                    JOIN visible v ON v.id = e.request_id AND v.organization_id = e.organization_id
                    UNION ALL
                    SELECT e.id AS event_id, e.request_id, v.organization, e.event_code,
                           e.created_at, e.review_version AS event_version, 'REVIEW' AS event_source
                    FROM public.erasure_review_events_v105 e
                    JOIN visible v ON v.id = e.request_id AND v.organization_id = e.organization_id
                )
                SELECT * FROM events
                ORDER BY created_at DESC, request_id DESC, event_source DESC, event_version DESC, event_id DESC
                LIMIT ? OFFSET ?
                """;
        args.add(PAGE_SIZE + 1);
        args.add((long) page * PAGE_SIZE);
        var rows = jdbc.query(sql, (rs, i) -> new HistoryItem(rs.getObject("request_id", UUID.class),
                rs.getString("organization"), rs.getString("event_code"), rs.getTimestamp("created_at").toInstant(),
                rs.getLong("event_version"), rs.getObject("event_id", UUID.class), rs.getString("event_source")),
                args.toArray());
        return new HistoryPage(List.copyOf(rows.subList(0, Math.min(rows.size(), PAGE_SIZE))),
                page, PAGE_SIZE, rows.size() > PAGE_SIZE);
    }

    @Transactional
    public Page registry(
            SafeAiUserPrincipal actor,
            boolean reviewOnly,
            String state,
            String query,
            int page
    ) {
        return registry(actor, reviewOnly, state, query, page, "ALL");
    }

    @Transactional
    public Page registry(SafeAiUserPrincipal actor, boolean reviewOnly, String state,
                         String query, int page, String resource) {
        var cap = resolveCapabilitiesInTransaction(actor);

        if (reviewOnly
                ? !cap.reviewQueue()
                : !cap.platform() && !cap.tenantRegistry()) {

            throw new ForbiddenOperationException(
                    "Нет доступа к реестру."
            );
        }

        if (state == null || !STATES.contains(state) || resource == null
                || !("ALL".equals(resource) || java.util.Arrays.stream(ErasureCaseTypes.ResourceType.values())
                        .anyMatch(type -> type.name().equals(resource)))) {
            throw new BadRequestException(
                    "Некорректные параметры поиска."
            );
        }

        validateSearch(query, page);

        // Платформенный реестр не раскрывает персональные
        // данные заявителей и содержимое объектов.
        //
        // Реестр организации сохраняет область доступа V103.
        //
        // Очередь согласований ограничена организацией
        // текущего пользователя, включая SUPER_ADMIN.

        boolean global = cap.platform() && !reviewOnly;
        boolean reviewMetadata = global || reviewOnly;

        String stateSql = reviewMetadata
                ? "coalesce(v.review_state, r.state)"
                : "r.state";

        String holdSql = reviewMetadata
                ? """
                  EXISTS (
                      SELECT 1
                      FROM public.erasure_review_holds_v105 h
                      WHERE h.request_id = r.id
                        AND h.organization_id = r.organization_id
                        AND h.released_at IS NULL
                  )
                  """
                : "false";

        String requesterSql = global
                ? "CAST(NULL AS text)"
                : "coalesce(nullif(u.full_name, ''), u.email)";

        String updatedAtSql = reviewMetadata
                ? "coalesce(v.updated_at, r.updated_at)"
                : "r.updated_at";

        List<String> conditions = new ArrayList<>();
        List<Object> args = new ArrayList<>();

        StringBuilder sql = new StringBuilder();

        sql.append("SELECT r.id, ");
        sql.append("o.name AS organization, ");
        sql.append(requesterSql).append(" AS requester, ");
        sql.append("r.resource_type, ");
        sql.append(stateSql).append(" AS state, r.state AS intake_state, ");
        sql.append(reviewMetadata ? "v.review_state" : "CAST(NULL AS text)").append(" AS review_state, ");
        sql.append(holdSql).append(" AS hold_active, ");
        sql.append(updatedAtSql)
                .append(" AS workspace_updated_at ");

        sql.append("""
                FROM public.erasure_requests_v103 r
                JOIN public.organizations o
                    ON o.id = r.organization_id
                """);

        if (reviewMetadata) {
            sql.append("""
                    LEFT JOIN public.erasure_reviews_v105 v
                        ON v.request_id = r.id
                        AND v.organization_id = r.organization_id
                    """);

            conditions.add(
                    "r.state IN ('SUBMITTED', 'WITHDRAWN')"
            );
        }

        if (!global) {
            sql.append("""
                    LEFT JOIN public.users u
                        ON u.id = r.requested_by_user_id
                        AND u.organization_id = r.organization_id
                    """);

            conditions.add("r.organization_id = ?");
            args.add(actor.getOrganizationId());
        }

        if (reviewOnly) {
            conditions.add("v.request_id IS NOT NULL");
        }

        if (!"ALL".equals(resource)) {
            conditions.add("r.resource_type = ?");
            args.add(resource);
        }

        if ("HELD".equals(state)) {

            conditions.add(holdSql);

        } else if ("ATTENTION".equals(state)) {

            conditions.add(
                    "(" + stateSql
                            + " IN ('PENDING', 'NEEDS_INFORMATION')"
                            + " OR " + holdSql + ")"
            );

        } else if (!"ALL".equals(state)) {

            conditions.add(stateSql + " = ?");
            args.add(state);
        }

        if (!query.isBlank()) {

            String search = query.strip();

            StringBuilder searchCondition = new StringBuilder(
                    """
                    (
                        strpos(lower(r.id::text), lower(?)) > 0
                        OR strpos(lower(o.name), lower(?)) > 0
                    """
            );

            args.add(search);
            args.add(search);

            if (!global) {
                searchCondition.append("""
                        OR strpos(
                            lower(coalesce(u.email, '')),
                            lower(?)
                        ) > 0
                        OR strpos(
                            lower(coalesce(u.full_name, '')),
                            lower(?)
                        ) > 0
                        """);

                args.add(search);
                args.add(search);
            }

            searchCondition.append(")");

            conditions.add(searchCondition.toString());
        }

        sql.append(whereClause(conditions));

        sql.append("""
                ORDER BY
                    workspace_updated_at DESC,
                    r.id DESC
                LIMIT ? OFFSET ?
                """);

        args.add(PAGE_SIZE + 1);
        args.add((long) page * PAGE_SIZE);

        var rows = jdbc.query(
                sql.toString(),
                (rs, i) -> new Item(
                        rs.getObject("id", UUID.class),
                        rs.getString("organization"),
                        rs.getString("requester"),
                        rs.getString("resource_type"),
                        rs.getString("state"),
                        rs.getBoolean("hold_active"),
                        rs.getTimestamp(
                                "workspace_updated_at"
                        ).toInstant(), rs.getString("intake_state"),
                        rs.getString("review_state"), reviewMetadata
                ),
                args.toArray()
        );

        return new Page(
                List.copyOf(
                        rows.subList(
                                0,
                                Math.min(rows.size(), PAGE_SIZE)
                        )
                ),
                page,
                PAGE_SIZE,
                rows.size() > PAGE_SIZE
        );
    }

    /**
     * Проверяет параметры поиска и пагинации.
     */
    private static void validateSearch(String query, int page) {

        if (query == null
                || query.length() > 160
                || page < 0
                || page > 100_000) {

            throw new BadRequestException(
                    "Некорректные параметры поиска."
            );
        }
    }

    /**
     * Формирует WHERE только при наличии условий.
     */
    private static String whereClause(List<String> conditions) {

        if (conditions.isEmpty()) {
            return "";
        }

        return " WHERE "
                + String.join(" AND ", conditions)
                + " ";
    }
}
