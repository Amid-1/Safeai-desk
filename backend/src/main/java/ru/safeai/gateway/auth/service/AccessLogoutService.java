package ru.safeai.gateway.auth.service;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import ru.safeai.gateway.auth.exception.AmbiguousAuthCookieException;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.stereotype.Service;
import ru.safeai.gateway.auth.security.SafeAiJwtAuthenticationConverter;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.util.Enumeration;
import java.util.Optional;

/** Logout is CSRF-protected but deliberately does not require a live access token. */
@Service
@RequiredArgsConstructor
public class AccessLogoutService {
    private final JwtDecoder decoder;
    private final SafeAiJwtAuthenticationConverter converter;
    private final RefreshTokenService refreshTokenService;
    private final DefaultBearerTokenResolver bearerResolver = new DefaultBearerTokenResolver();

    /** Verify before trusting sid. Invalid/expired access credentials never authorize a write. */
    public Optional<SafeAiUserPrincipal> verifiedPrincipal(HttpServletRequest request, @Nullable String accessCookie) {
        String raw = accessCookie;
        Enumeration<String> authorization = request.getHeaders(HttpHeaders.AUTHORIZATION);
        if (authorization != null && authorization.hasMoreElements()) {
            authorization.nextElement();
            if (authorization.hasMoreElements()) {
                throw new AmbiguousAuthCookieException();
            }
            try {
                String bearer = bearerResolver.resolve(request);
                if (bearer != null) {
                    raw = bearer;
                }
            } catch (OAuth2AuthenticationException invalidBearer) {
                return Optional.empty();
            }
        }
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            var authentication = converter.convert(decoder.decode(raw));
            return authentication.getPrincipal() instanceof SafeAiUserPrincipal principal
                    ? Optional.of(principal) : Optional.empty();
        } catch (BadJwtException invalidToken) {
            return Optional.empty();
        }
    }

    public Optional<LogoutAuditSubject> revoke(SafeAiUserPrincipal principal) {
        return refreshTokenService.revokeAccessSessionAndReturnSubject(principal);
    }
}
