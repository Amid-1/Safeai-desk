// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/knowledge/config/KnowledgeRestoreBarrier.java
package ru.safeai.gateway.knowledge.config;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Check the database setting itself. A per-session SET cannot make a quarantined dump safe. */
@Component
final class KnowledgeRestoreBarrier {
    KnowledgeRestoreBarrier(JdbcTemplate jdbc) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT NOT EXISTS (
                    SELECT FROM pg_catalog.pg_db_role_setting s
                    JOIN pg_catalog.pg_database d ON d.oid=s.setdatabase,
                    LATERAL unnest(s.setconfig) AS cfg(entry)
                    WHERE d.datname=current_database() AND s.setrole=0
                      AND split_part(entry,'=',1)='safeai.knowledge_restore')
                """, Boolean.class))) {
            throw new IllegalStateException("RESTORE HOLD: independent reconciliation required");
        }
    }
}
