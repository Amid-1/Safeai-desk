// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/AccountErasureImpactController.java
package ru.safeai.gateway.erasure;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.erasure.ErasureCaseTypes.*;

@RestController
@ConditionalOnProperty(name = "safeai.erasure.requests.enabled", havingValue = "true")
public class AccountErasureImpactController {
    private final JdbcTemplate jdbc;
    private final ErasureCaseAuthority authority;

    public AccountErasureImpactController(JdbcTemplate jdbc, ErasureCaseAuthority authority) {
        this.jdbc = jdbc;
        this.authority = authority;
    }

    public record Impact(boolean lastAdmin, long ownedBases, long chats, boolean executionAvailable) {}

    /** Предварительная оценка зависимостей без изменения прав и данных. */
    @GetMapping("/api/erasure/requests/account-impact")
    @PreAuthorize("hasAnyRole('USER','ADMIN') and !hasRole('SUPER_ADMIN')")
    @Transactional
    public Impact impact(@AuthenticationPrincipal(errorOnInvalidType = true) SafeAiUserPrincipal actor) {
        authority.targetVersion(new Target(ResourceType.USER_ACCOUNT, actor.getId(),
                Operation.DELETE_ACCOUNT, "PERSONAL_DATA_AND_ACCESS"), actor);
        return jdbc.queryForObject("""
                WITH target AS (SELECT ?::uuid AS org, ?::uuid AS uid),
                admins AS (SELECT DISTINCT u.id FROM public.users u
                    JOIN public.user_roles ur ON ur.user_id=u.id
                    JOIN public.roles r ON r.id=ur.role_id CROSS JOIN target t
                    WHERE u.organization_id=t.org AND u.enabled AND r.name='ADMIN')
                SELECT EXISTS(SELECT FROM admins WHERE id=t.uid)
                       AND NOT EXISTS(SELECT FROM admins WHERE id<>t.uid),
                    (SELECT count(DISTINCT m.knowledge_base_id) FROM public.knowledge_base_memberships m
                     WHERE m.organization_id=t.org AND m.user_id=t.uid AND m.access_level='OWNER'),
                    (SELECT count(*) FROM public.chat_sessions c WHERE c.organization_id=t.org AND c.user_id=t.uid)
                FROM target t
                """, (rs, row) -> new Impact(rs.getBoolean(1), rs.getLong(2), rs.getLong(3), false),
                actor.getOrganizationId(), actor.getId());
    }
}
