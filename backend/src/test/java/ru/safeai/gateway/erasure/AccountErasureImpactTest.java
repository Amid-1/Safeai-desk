// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/AccountErasureImpactTest.java
package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AccountErasureImpactTest {
    @Test
    void refusesImpactBeforeReadingDependenciesWhenAuthorityDeniesSelf() {
        var jdbc = mock(JdbcTemplate.class);
        var authority = mock(ErasureCaseAuthority.class);
        var actor = mock(SafeAiUserPrincipal.class);
        UUID id = UUID.randomUUID();
        when(actor.getId()).thenReturn(id);
        var target = new ErasureCaseTypes.Target(ErasureCaseTypes.ResourceType.USER_ACCOUNT, id,
                ErasureCaseTypes.Operation.DELETE_ACCOUNT, "PERSONAL_DATA_AND_ACCESS");
        when(authority.targetVersion(target, actor)).thenThrow(new SecurityException());
        var controller = new AccountErasureImpactController(jdbc, authority);
        assertThrows(SecurityException.class, () -> controller.impact(actor));
        verifyNoInteractions(jdbc);
    }
}
