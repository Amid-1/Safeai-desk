package ru.safeai.gateway.auth.service;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import ru.safeai.gateway.auth.exception.AmbiguousAuthCookieException;
import ru.safeai.gateway.auth.security.SafeAiJwtAuthenticationConverter;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AccessLogoutServiceTest {
    private final JwtDecoder decoder = mock(JwtDecoder.class);
    private final RefreshTokenService refresh = mock(RefreshTokenService.class);
    private final AccessLogoutService service = new AccessLogoutService(decoder,
            new SafeAiJwtAuthenticationConverter(), refresh);
    private final UUID user = UUID.randomUUID();
    private final UUID org = UUID.randomUUID();
    private final UUID family = UUID.randomUUID();

    @Test
    void signedCookieCanIdentifyFamilyWithoutLiveAuthenticationContext() {
        when(decoder.decode("cookie-token")).thenReturn(jwt());
        var principal = service.verifiedPrincipal(new MockHttpServletRequest(), "cookie-token").orElseThrow();
        assertThat(principal.getSessionId()).isEqualTo(family);
        assertThat(principal.getId()).isEqualTo(user);
        service.revoke(principal);
        verify(refresh).revokeAccessSessionAndReturnSubject(principal);
    }

    @Test
    void bearerTakesPriorityOverCookie() {
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer signed-token");
        when(decoder.decode("signed-token")).thenReturn(jwt());
        assertThat(service.verifiedPrincipal(request, "cookie-token")).isPresent();
        verify(decoder, never()).decode("cookie-token");
        verifyNoInteractions(refresh);
    }

    @Test
    void duplicateAuthorizationHeadersFailWithoutUsingEitherCredential() {
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer first");
        request.addHeader("Authorization", "Bearer second");
        assertThatThrownBy(() -> service.verifiedPrincipal(request, "cookie-token"))
                .isInstanceOf(AmbiguousAuthCookieException.class);
        verifyNoInteractions(decoder, refresh);
    }

    @Test
    void badJwtCannotIdentifyFamilyButInfrastructureErrorIsNotSwallowed() {
        var request = new MockHttpServletRequest();
        when(decoder.decode("bad")).thenThrow(new BadJwtException("invalid"));
        when(decoder.decode("unavailable")).thenThrow(new JwtException("unavailable"));
        assertThat(service.verifiedPrincipal(request, "bad")).isEmpty();
        assertThatThrownBy(() -> service.verifiedPrincipal(request, "unavailable"))
                .isInstanceOf(JwtException.class);
        assertThat(service.verifiedPrincipal(request, null)).isEmpty();
        verifyNoInteractions(refresh);
    }

    @Test
    void absentBlankAndMalformedBearerNeverAuthorizeRevocation() {
        var request = new MockHttpServletRequest();
        assertThat(service.verifiedPrincipal(request, null)).isEmpty();
        assertThat(service.verifiedPrincipal(request, " ")).isEmpty();
        request.addHeader("Authorization", "Bearer invalid token");
        assertThat(service.verifiedPrincipal(request, "cookie-token")).isEmpty();
        verifyNoInteractions(decoder, refresh);
    }

    private Jwt jwt() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        return Jwt.withTokenValue("signed-token").header("alg", "RS256")
                .subject(user.toString()).issuedAt(now).expiresAt(now.plusSeconds(60))
                .claim("jti", UUID.randomUUID().toString()).claim("sid", family.toString())
                .claim("userId", user.toString()).claim("organizationId", org.toString())
                .claim("tokenVersion", 0L).claim("organizationAuthVersion", 0L)
                .claim("roles", List.of("USER")).build();
    }
}
