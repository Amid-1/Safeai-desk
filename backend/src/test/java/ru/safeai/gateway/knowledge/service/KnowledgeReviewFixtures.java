// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/knowledge/service/KnowledgeReviewFixtures.java
package ru.safeai.gateway.knowledge.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

public final class KnowledgeReviewFixtures {
    private KnowledgeReviewFixtures() { }

    public static <T> T reviewed(JdbcTemplate reader, T target) {
        var env = new MockEnvironment();
        env.setActiveProfiles("test");
        var gate = new KnowledgeErasureReviewGate(reader, env);
        switch (target) {
            case KnowledgeBaseDeletionService service -> service.installReviewGate(gate);
            case KnowledgeDocumentDeletionExecutor doc -> doc.installReviewGate(gate);
            case KnowledgeBaseDeletionExecutor base -> base.installReviewGate(gate);
            case null, default -> throw new IllegalArgumentException("Unsupported fixture");
        }
        return target;
    }
}
