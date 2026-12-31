package ru.safeai.gateway.erasure;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
public class LocalErasureEventsController {
    private final JdbcTemplate jdbc;
    private final ErasureWorkspaceReads workspace;
    private final ErasureReviewActorProof proof;
    private final boolean enabled;

    public LocalErasureEventsController(JdbcTemplate jdbc, ErasureWorkspaceReads workspace,
            ErasureReviewActorProof proof, @Value("${safeai.erasure.local.events.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.workspace = workspace;
        this.proof = proof;
        this.enabled = enabled;
    }

    public record Entry(String company, UUID operation, String result, Instant at) {}
    public record Page(String scope, List<Entry> items, boolean hasNext) {}

    @GetMapping("/api/admin/erasure/local-events")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    @Transactional(timeout = 10)
    public Page events(@AuthenticationPrincipal SafeAiUserPrincipal actor,
            @RequestParam("kind") String kind, @RequestParam("page") int page) {
        var cap = workspace.capabilities(actor);
        if (!enabled || !(cap.platform() || cap.tenantRegistry())) {
            throw new ForbiddenOperationException("Локальный журнал недоступен.");
        }
        if (page < 0 || page > 10000 || !("MESSAGE".equals(kind) || "USER_ACCOUNT".equals(kind))) {
            throw new BadRequestException("Проверьте фильтр.");
        }
        UUID org = actor.getOrganizationId();
        proof.bind(actor.getId(), org, org, "LOCAL_EVENTS_" + kind, page, Boolean.toString(cap.platform()));
        var rows = jdbc.query("SELECT * FROM review_admin.local_events(?,?,?,?,?)",
                (rs, i) -> new Entry(rs.getString("company"), rs.getObject("operation", UUID.class),
                        rs.getString("result"), rs.getTimestamp("happened").toInstant()),
                actor.getId(), org, cap.platform(), kind, page);
        return new Page(cap.platform() ? "PLATFORM" : "TENANT",
                List.copyOf(rows.subList(0, Math.min(25, rows.size()))), rows.size() > 25);
    }
}
