// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/knowledge/config/KnowledgeRestoreBarrierTest.java
package ru.safeai.gateway.knowledge.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class KnowledgeRestoreBarrierTest {
    @Test
    void refusesPendingAndIndeterminateSnapshots() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class))).thenReturn(false, null, true);
        assertThrows(IllegalStateException.class, () -> new KnowledgeRestoreBarrier(jdbc));
        assertThrows(IllegalStateException.class, () -> new KnowledgeRestoreBarrier(jdbc));
        new KnowledgeRestoreBarrier(jdbc);
    }
}
