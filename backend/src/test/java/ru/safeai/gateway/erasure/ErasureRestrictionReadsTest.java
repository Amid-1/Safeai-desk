// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/ErasureRestrictionReadsTest.java
package ru.safeai.gateway.erasure;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ErasureRestrictionReadsTest {
    private final SafeAiUserPrincipal actor = mock(SafeAiUserPrincipal.class);
    private final ErasureCaseAuthority authority = mock(ErasureCaseAuthority.class);
    private final ErasureReviewService reviews = mock(ErasureReviewService.class);

    private ErasureRestrictionReads reads(JdbcTemplate jdbc, boolean enabled) {
        return new ErasureRestrictionReads(jdbc,
                new ErasureWorkspaceReads(jdbc, authority, reviews, enabled, false));
    }

    @Test
    void checksLiveRolesAndRegistryAccessOnEveryCall() {
        var jdbc = mock(JdbcTemplate.class);
        var service = reads(jdbc, true);
        when(authority.liveRoles(actor)).thenReturn(List.of("SUPER_ADMIN"));
        when(authority.platformSuperAdmin(actor)).thenReturn(false);
        assertThrows(ForbiddenOperationException.class, () -> service.restrictions(actor, "ALL", 0));
        when(authority.liveRoles(actor)).thenReturn(List.of("USER"));
        assertThrows(ForbiddenOperationException.class, () -> service.restrictions(actor, "ALL", 0));
        when(authority.liveRoles(actor)).thenReturn(List.of("ADMIN"));
        assertThrows(ForbiddenOperationException.class, () -> service.restrictions(actor, "ALL", 0));
        when(actor.getOrganizationId()).thenReturn(UUID.randomUUID());
        var disabled = reads(jdbc, false);
        assertThrows(ForbiddenOperationException.class, () -> disabled.restrictions(actor, "ALL", 0));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsUnknownResourceAndInvalidPageBeforeQuery() {
        var jdbc = mock(JdbcTemplate.class);
        var service = reads(jdbc, true);
        when(authority.liveRoles(actor)).thenReturn(List.of("ADMIN"));
        when(actor.getOrganizationId()).thenReturn(UUID.randomUUID());
        assertThrows(BadRequestException.class, () -> service.restrictions(actor, "MODEL", 0));
        assertThrows(BadRequestException.class, () -> service.restrictions(actor, "ALL", -1));
        assertThrows(BadRequestException.class, () -> service.restrictions(actor, "ALL", 10_001));
        verifyNoInteractions(jdbc);
    }

    @Test
    void paginatesBlockedOperationsAndBindsScopeFromLiveAccess() {
        var db = new FixtureJdbc();
        var service = reads(db, true);
        var org = UUID.randomUUID();
        when(actor.getOrganizationId()).thenReturn(org);
        when(authority.liveRoles(actor)).thenReturn(List.of("ADMIN"));
        var result = service.restrictions(actor, "DOCUMENT", 2);
        assertEquals("TENANT", result.scope());
        assertTrue(result.hasNext());
        assertEquals(25, result.items().size());
        assertEquals("BLOCKED_OPERATION", result.items().getFirst().kind());
        assertEquals("DOCUMENT", result.items().getFirst().resource());
        assertArrayEquals(new Object[]{org, false, "DOCUMENT", "DOCUMENT", 26, 50}, db.args);
        when(authority.liveRoles(actor)).thenReturn(List.of("SUPER_ADMIN"));
        when(authority.platformSuperAdmin(actor)).thenReturn(true);
        var global = service.restrictions(actor, "ALL", 0);
        assertEquals("PLATFORM", global.scope());
        assertArrayEquals(new Object[]{org, true, "ALL", "ALL", 26, 0}, db.args);
    }

    private static final class FixtureJdbc extends JdbcTemplate {
        @Nullable Object @Nullable [] args;

        @Override
        @NullMarked
        public <T extends @Nullable Object> List<T> query(
                String sql, RowMapper<T> mapper, @Nullable Object @Nullable [] args) {
            this.args = args;
            assertTrue(sql.contains("WHERE released_at IS NULL"));
            assertFalse(sql.contains("erasure_review_holds"));
            assertFalse(sql.contains("reason_code"));
            assertFalse(sql.contains("chat_id"));
            try {
                var rs = mock(ResultSet.class);
                when(rs.getString("organization")).thenReturn("Company");
                when(rs.getString("resource")).thenReturn("DOCUMENT");
                when(rs.getString("kind")).thenReturn("BLOCKED_OPERATION");
                when(rs.getTimestamp("updated_at")).thenReturn(Timestamp.from(Instant.EPOCH));
                when(rs.getObject("id", UUID.class)).thenAnswer(invocation -> UUID.randomUUID());
                var rows = new ArrayList<T>();
                for (int i = 0; i < 26; i++) rows.add(mapper.mapRow(rs, i));
                return rows;
            } catch (SQLException failure) {
                throw new AssertionError(failure);
            }
        }
    }
}
