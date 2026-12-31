package ru.safeai.gateway.erasure;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.PermissionDeniedDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.exception.ConflictException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
public class ReviewAppointmentController {
    private final JdbcTemplate jdbc;
    private final ErasureCaseAuthority authority;
    private final ErasureReviewActorProof proof;
    private final boolean enabled;

    public ReviewAppointmentController(JdbcTemplate jdbc, ErasureCaseAuthority authority,
            ErasureReviewActorProof proof, @Value("${safeai.erasure.appointments.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.authority = authority;
        this.proof = proof;
        this.enabled = enabled;
    }

    public record Command(UUID organization, UUID recipient, String kind, String operation, Long version) {}
    public record Event(UUID actor, boolean enabled, Instant at) {}
    public record Result(String company, String employee, boolean active, long version, List<Event> events) {}

    @PostMapping("/api/admin/erasure/permissions/appointment")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @Transactional(timeout = 10)
    public Result appointment(@AuthenticationPrincipal SafeAiUserPrincipal actor, @RequestBody Command cmd) {
        if (!enabled || !authority.platformSuperAdmin(actor) || actor.getId().equals(cmd.recipient())) {
            throw denied();
        }
        if (cmd.organization() == null || cmd.recipient() == null || cmd.version() == null || cmd.version() < 0
                || !("REVIEW".equals(cmd.kind()) || "LEGAL".equals(cmd.kind()))
                || !("READ".equals(cmd.operation()) || "GRANT".equals(cmd.operation()) || "REVOKE".equals(cmd.operation()))) {
            throw new BadRequestException("Проверьте параметры назначения.");
        }
        proof.bind(actor.getId(), actor.getOrganizationId(), cmd.recipient(),
                "APPOINTMENT_" + cmd.kind() + "_" + cmd.operation(), cmd.version(), cmd.organization().toString());
        try {
            return jdbc.query("SELECT * FROM review_admin.appointment(?,?,?,?,?,?,?)", rs -> {
                if (!rs.next()) throw new ConflictException("Назначение изменилось. Проверьте его повторно.");
                var events = new java.util.ArrayList<Event>();
                var result = new Result(rs.getString("company"), rs.getString("employee"),
                        rs.getBoolean("active"), rs.getLong("version_id"), events);
                do {
                    var at = rs.getTimestamp("event_time");
                    if (at != null) events.add(new Event(rs.getObject("event_actor", UUID.class),
                            rs.getBoolean("event_enabled"), at.toInstant()));
                } while (rs.next());
                return result;
            }, actor.getId(), actor.getOrganizationId(), cmd.organization(), cmd.recipient(),
                    cmd.kind(), cmd.operation(), cmd.version());
        } catch (PermissionDeniedDataAccessException ex) {
            throw denied();
        }
    }

    private static ForbiddenOperationException denied() {
        return new ForbiddenOperationException("Назначение недоступно. Проверьте полномочия и настройки сервера.");
    }
}
