// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/knowledge/service/KnowledgeErasureReviewGateTest.java
package ru.safeai.gateway.knowledge.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import ru.safeai.gateway.common.exception.ConflictException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class KnowledgeErasureReviewGateTest {
    @Test
    void productionAndUnknownEnvironmentCannotUseLegacyAdmission() {
        for (String profile : new String[]{"prod", "production-eu", "unknown"}) {
            var reader = mock(JdbcTemplate.class);
            var env = new MockEnvironment();
            env.setActiveProfiles(profile);
            var gate = new KnowledgeErasureReviewGate(reader, env);
            assertThrows(ConflictException.class,
                    () -> gate.check(UUID.randomUUID(), UUID.randomUUID(), null));
            verifyNoInteractions(reader);
        }
    }

    @Test
    void indeterminateReadIsNotPermission() {
        var env = new MockEnvironment();
        env.setActiveProfiles("test");
        var gate = new KnowledgeErasureReviewGate(mock(JdbcTemplate.class), env);
        assertThrows(ConflictException.class,
                () -> gate.check(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()));
    }
}
