// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/knowledge/service/KnowledgeErasureReviewGateTest.java
package ru.safeai.gateway.knowledge.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import ru.safeai.gateway.common.exception.ConflictException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
    void productionBlocksClaimsEvenWithConfiguredPin() {
        var env = new MockEnvironment().withProperty("safeai.knowledge.permit.spki", "configured");
        env.setActiveProfiles("production-eu");
        var gate = new KnowledgeErasureReviewGate(mock(JdbcTemplate.class), env);
        assertTrue(gate.blocksClaims());
        assertThrows(SecurityException.class, gate::pin);
    }

    @Test
    void onlyAnExactTestProfileCanClaimWithoutAPin() {
        var env = new MockEnvironment();
        env.setActiveProfiles("test");
        var gate = new KnowledgeErasureReviewGate(mock(JdbcTemplate.class), env);
        assertFalse(gate.blocksClaims());
        assertTrue(gate.legacyTest());
        assertThrows(SecurityException.class, gate::pin);

        env.setActiveProfiles("test", "dev");
        assertTrue(new KnowledgeErasureReviewGate(mock(JdbcTemplate.class), env).blocksClaims());
        env.setActiveProfiles("test");
        env.setProperty("safeai.knowledge.permit.spki", "   ");
        assertTrue(new KnowledgeErasureReviewGate(mock(JdbcTemplate.class), env).blocksClaims());
    }

    @Test
    void configuredLabRequiresPermitVerification() {
        var env = new MockEnvironment().withProperty("safeai.knowledge.permit.spki", "configured");
        env.setActiveProfiles("dev");
        var gate = new KnowledgeErasureReviewGate(mock(JdbcTemplate.class), env);
        assertFalse(gate.blocksClaims());
        assertFalse(gate.legacyTest());
        assertEquals("configured", gate.pin());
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
