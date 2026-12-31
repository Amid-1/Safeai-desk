package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ErasurePermissionsTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ErasureCaseAuthority authority = mock(ErasureCaseAuthority.class);
    private final ErasureReviewService reviews = mock(ErasureReviewService.class);
    private final SafeAiUserPrincipal actor = mock(SafeAiUserPrincipal.class);

    private ErasurePermissions directory(boolean requests, boolean approvals) {
        return new ErasurePermissions(jdbc,
                new ErasureWorkspaceReads(jdbc, authority, reviews, requests, approvals), reviews);
    }

    @Test
    void requiresLiveRegistryAccessBeforeQueriesOrFilterValidation() {
        var service = directory(true, true);
        when(authority.liveRoles(actor)).thenReturn(List.of("USER"));
        assertThrows(ForbiddenOperationException.class, () -> service.directory(actor, "invalid", "", 0));
        when(authority.liveRoles(actor)).thenReturn(List.of("SUPER_ADMIN"));
        assertThrows(ForbiddenOperationException.class, () -> service.directory(actor, "ALL", "", 0));
        when(authority.liveRoles(actor)).thenReturn(List.of("ADMIN"));
        assertThrows(ForbiddenOperationException.class,
                () -> directory(false, false).directory(actor, "ALL", "", 0));
        verifyNoInteractions(jdbc, reviews);
    }

    @Test
    void invalidFilterAndOffsetAreRejectedBeforeQuery() {
        var service = directory(true, false);
        when(authority.liveRoles(actor)).thenReturn(List.of("ADMIN"));
        assertThrows(BadRequestException.class, () -> service.directory(actor, "UNKNOWN", "", 0));
        assertThrows(BadRequestException.class, () -> service.directory(actor, "ALL", "x".repeat(161), 0));
        assertThrows(BadRequestException.class, () -> service.directory(actor, "ALL", "", -1));
        assertThrows(BadRequestException.class, () -> service.directory(actor, "ALL", "", 10_001));
        verifyNoInteractions(jdbc, reviews);
    }

    @Test
    void disabledApprovalsLeaveInventoryVisibleButActorCannotDecideOrHold() {
        when(authority.liveRoles(actor)).thenReturn(List.of("ADMIN"));
        when(actor.getOrganizationId()).thenReturn(UUID.randomUUID());
        var result = directory(true, false).directory(actor, "NONE", "", 5);
        assertEquals("TENANT", result.scope());
        assertFalse(result.approvalsEnabled());
        assertFalse(result.reviewer());
        assertFalse(result.legal());
        assertFalse(result.hasNext());
        assertTrue(result.items().isEmpty());
        verifyNoInteractions(reviews);
    }
}
