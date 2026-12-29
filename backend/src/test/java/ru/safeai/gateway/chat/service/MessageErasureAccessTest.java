package ru.safeai.gateway.chat.service;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.exception.ResourceNotFoundException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MessageErasureAccessTest {
    private static final String FLAG = "safeai.erasure.message.requests.enabled";

    private MessageErasureRequests service(MockEnvironment environment) {
        return new MessageErasureRequests(mock(), mock(), mock(), environment);
    }

    private SafeAiUserPrincipal owner() {
        return SafeAiUserPrincipal.accessTokenPrincipal(UUID.randomUUID(), UUID.randomUUID(), 0, 0,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @Test
    void disabledByDefault() {
        var env = new MockEnvironment();
        env.setActiveProfiles("local");
        var service = service(env);
        assertFalse(service.capability(owner()).requestsEnabled());
        assertFalse(service.capability(owner()).executionAvailable());
        assertThrows(ResourceNotFoundException.class, () -> service.status(owner(), UUID.randomUUID(), UUID.randomUUID()));
        assertThrows(ResourceNotFoundException.class, () ->
                service.change(owner(), UUID.randomUUID(), UUID.randomUUID(), false, "*", "invalid"));
        env.setProperty(FLAG, "true");
        assertTrue(service(env).capability(owner()).requestsEnabled());
    }

    @Test
    void rejectsElevatedOrDisabledActors() {
        var env = new MockEnvironment().withProperty(FLAG, "true");
        env.setActiveProfiles("test");
        var service = service(env);
        var actor = mock(SafeAiUserPrincipal.class);
        when(actor.authorityNames()).thenReturn(List.of("ROLE_ADMIN"));
        assertThrows(ForbiddenOperationException.class, () -> service.capability(actor));
        when(actor.isEnabled()).thenReturn(true);
        when(actor.authorityNames()).thenReturn(List.of("ROLE_ADMIN", "ROLE_SUPER_ADMIN"));
        assertThrows(ForbiddenOperationException.class, () -> service.capability(actor));
        assertThrows(ForbiddenOperationException.class, () -> service.status(actor, UUID.randomUUID(), UUID.randomUUID()));
        when(actor.authorityNames()).thenReturn(List.of());
        assertThrows(ForbiddenOperationException.class, () -> service.capability(actor));
    }

    @Test
    void productionCannotEnableRequests() {
        var env = new MockEnvironment().withProperty(FLAG, "true");
        for (String profile : List.of("prod", "staging", "production")) {
            env.setActiveProfiles(profile);
            assertFalse(service(env).capability(owner()).requestsEnabled());
        }
        for (String profile : List.of("prod", "staging", "production")) {
            env.setActiveProfiles("local", profile);
            assertFalse(service(env).capability(owner()).requestsEnabled());
        }
    }
}
