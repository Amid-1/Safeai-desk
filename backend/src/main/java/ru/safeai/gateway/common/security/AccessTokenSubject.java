package ru.safeai.gateway.common.security;

import java.util.Set;
import java.util.UUID;

/**
 * Минимальная security-нагрузка для выпуска access JWT.
 *
 * <p>PII вроде email намеренно не включается: access token содержит только
 * идентификаторы и данные, необходимые для авторизации и немедленной
 * инвалидизации security state.</p>
 *
 * <p>Security invariant: subject содержит ровно одну системную роль.</p>
 */
public record AccessTokenSubject(
        UUID userId,
        UUID organizationId,
        long tokenVersion,
        long organizationAuthVersion,
        Set<String> roles,
        UUID sessionId
) {

    public AccessTokenSubject(
            UUID userId,
            UUID organizationId,
            long tokenVersion,
            long organizationAuthVersion,
            Set<String> roles,
            UUID sessionId
    ) {
        this.userId = AccessJwtPolicy.requireNonNil(userId, "userId");

        this.organizationId = AccessJwtPolicy.requireNonNil(organizationId, "organizationId");
        this.sessionId = AccessJwtPolicy.requireNonNil(sessionId, "sessionId");

        this.tokenVersion =
                SecurityIdentityValidator.requireNonNegativeVersion(
                        tokenVersion,
                        "tokenVersion"
                );

        this.organizationAuthVersion =
                SecurityIdentityValidator.requireNonNegativeVersion(
                        organizationAuthVersion,
                        "organizationAuthVersion"
                );

        this.roles = SecurityIdentityValidator.normalizeRoleNames(roles);
    }

    @Override
    public String toString() {
        return "AccessTokenSubject[userId=<redacted>, organizationId=<redacted>, "
                + "sessionId=<redacted>, tokenVersion=" + tokenVersion
                + ", organizationAuthVersion=" + organizationAuthVersion
                + ", roles=" + roles + "]";
    }
}
