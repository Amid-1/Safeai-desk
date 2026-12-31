package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class ReviewAppointmentControllerTest {
    private final SafeAiUserPrincipal actor = mock(SafeAiUserPrincipal.class);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ErasureCaseAuthority authority = mock(ErasureCaseAuthority.class);
    private final ErasureReviewActorProof proof = mock(ErasureReviewActorProof.class);
    private final UUID org = UUID.randomUUID();
    private final UUID person = UUID.randomUUID();

    @Test
    void rejectsDisabledTenantAndSelfEvenWithValidCommand() {
        var cmd = new ReviewAppointmentController.Command(org, person, "LEGAL", "GRANT", 0L);
        var controller = new ReviewAppointmentController(db, authority, proof, true);
        assertThrows(ForbiddenOperationException.class, () -> controller.appointment(actor, cmd));
        when(authority.platformSuperAdmin(actor)).thenReturn(true);
        when(actor.getId()).thenReturn(person);
        assertThrows(ForbiddenOperationException.class, () -> controller.appointment(actor, cmd));
        when(actor.getId()).thenReturn(UUID.randomUUID());
        assertThrows(ForbiddenOperationException.class,
                () -> new ReviewAppointmentController(db, authority, proof, false).appointment(actor, cmd));
        verifyNoInteractions(proof, db);
    }

    @Test
    void rejectsUnknownAuthoritiesAndInvalidVersionBeforeSigning() {
        when(authority.platformSuperAdmin(actor)).thenReturn(true);
        when(actor.getId()).thenReturn(UUID.randomUUID());
        var controller = new ReviewAppointmentController(db, authority, proof, true);
        assertThrows(BadRequestException.class, () -> controller.appointment(actor,
                new ReviewAppointmentController.Command(org, person, "ADMIN", "GRANT", 0L)));
        assertThrows(BadRequestException.class, () -> controller.appointment(actor,
                new ReviewAppointmentController.Command(org, person, "REVIEW", "REVOKE", -1L)));
        verifyNoInteractions(proof, db);
    }

    @Test
    void localEventsRequireLiveRegistryScopeAndStrictFilter() {
        var workspace = mock(ErasureWorkspaceReads.class);
        var controller = new LocalErasureEventsController(db, workspace, proof, true);
        when(workspace.capabilities(actor)).thenReturn(
                new ErasureWorkspaceReads.Capabilities(false, false, true, true, true, true),
                new ErasureWorkspaceReads.Capabilities(false, true, true, false, true, false));
        assertThrows(ForbiddenOperationException.class, () -> controller.events(actor, "MESSAGE", 0));
        assertThrows(BadRequestException.class, () -> controller.events(actor, "ALL", 0));
        assertThrows(BadRequestException.class, () -> controller.events(actor, "MESSAGE", -1));
        verifyNoInteractions(proof, db);
    }
}
