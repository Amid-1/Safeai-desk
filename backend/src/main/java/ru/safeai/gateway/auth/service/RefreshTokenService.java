package ru.safeai.gateway.auth.service;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.safeai.gateway.auth.entity.RefreshTokenEntity;
import ru.safeai.gateway.auth.entity.RefreshTokenRevocationReason;
import ru.safeai.gateway.auth.repository.RefreshTokenRepository;
import ru.safeai.gateway.auth.exception.ExpiredRefreshTokenException;
import ru.safeai.gateway.auth.exception.InvalidRefreshTokenException;
import ru.safeai.gateway.auth.exception.RefreshTokenReuseDetectedException;
import ru.safeai.gateway.common.security.AccessTokenSubject;
import ru.safeai.gateway.common.security.ClientIpResolver;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.user.entity.UserEntity;
import ru.safeai.gateway.user.mapper.UserRoleMapper;
import ru.safeai.gateway.user.repository.UserRepository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class RefreshTokenService {

    private static final int MAX_USER_AGENT_LENGTH =
            512;

    private static final int MAX_EMAIL_LENGTH =
            255;

    private static final int REFRESH_TOKEN_BYTES =
            64;

    private static final int MAX_RAW_REFRESH_TOKEN_LENGTH =
            256;

    private static final Pattern BASE64_URL_PATTERN =
            Pattern.compile(
                    "^[A-Za-z0-9_-]+$"
            );

    private static final SecureRandom SECURE_RANDOM =
            new SecureRandom();

    private final RefreshTokenRepository
            refreshTokenRepository;

    private final UserRepository
            userRepository;

    private final ClientIpResolver
            clientIpResolver;

    private final AuthCookieProperties
            authCookieProperties;

    /**
     * Required audit path for refresh-token reuse.
     *
     * <p>It is intentionally part of the rotation transaction. Do not move
     * this back to AuthService as a post-commit best-effort side effect.</p>
     */
    private final RefreshReuseAuditService
            refreshReuseAuditService;

    private final Clock
            clock;

    public record RefreshTokenRotationResult(
            AccessTokenSubject accessTokenSubject,
            String rawRefreshToken,
            Duration refreshCookieMaxAge
    ) {
        public RefreshTokenRotationResult {
            Objects.requireNonNull(
                    accessTokenSubject,
                    "accessTokenSubject не должен быть null"
            );

            validateTokenResult(
                    rawRefreshToken,
                    "rawRefreshToken",
                    refreshCookieMaxAge,
                    "refreshCookieMaxAge"
            );
        }
        @Override
        public @NonNull String toString() {
            return "RefreshTokenRotationResult["
                    + "accessTokenSubject=<redacted>, "
                    + "rawRefreshToken=<redacted>, refreshCookieMaxAge="
                    + refreshCookieMaxAge
                    + "]";
        }
    }

    public record CreatedRefreshToken(
            UUID id,
            UUID familyId,
            String rawToken,
            Duration cookieMaxAge
    ) {
        public CreatedRefreshToken {
            Objects.requireNonNull(
                    id,
                    "id не должен быть null"
            );

            Objects.requireNonNull(familyId, "familyId не должен быть null");
            validateTokenResult(
                    rawToken,
                    "rawToken",
                    cookieMaxAge,
                    "cookieMaxAge"
            );
        }
        @Override
        public @NonNull String toString() {
            return "CreatedRefreshToken["
                    + "id=<redacted>, familyId=<redacted>, "
                    + "rawToken=<redacted>, cookieMaxAge="
                    + cookieMaxAge
                    + "]";
        }
    }

    @Transactional(
            propagation = Propagation.MANDATORY
    )
    public CreatedRefreshToken createForLogin(
            UserEntity user,
            HttpServletRequest request,
            Instant now
    ) {
        Objects.requireNonNull(
                user,
                "user не должен быть null"
        );

        Objects.requireNonNull(
                request,
                "request не должен быть null"
        );

        Objects.requireNonNull(
                now,
                "now не должен быть null"
        );

        Instant familyExpiresAt =
                now.plus(
                        authCookieProperties
                                .refreshTokenAbsoluteMaxAge()
                );

        return createToken(
                user,
                request,
                UUID.randomUUID(),
                now,
                now,
                familyExpiresAt
        );
    }

    /**
     * Strict one-time rotation is intentionally preserved.
     *
     * <p>Cross-tab duplicate refresh is prevented on the frontend coordinator,
     * not weakened here with a server-side replay grace window.</p>
     *
     * <p>For ROTATED-token reuse, family termination and
     * SECURITY_REFRESH_REUSE_DETECTED audit intent are persisted in this same
     * transaction. The controlled reuse exception is listed in noRollbackFor,
     * so both writes commit atomically before the exception reaches the HTTP
     * layer.</p>
     */
    @Transactional(
            noRollbackFor = {
                    InvalidRefreshTokenException.class,
                    ExpiredRefreshTokenException.class,
                    RefreshTokenReuseDetectedException.class
            }
    )
    public RefreshTokenRotationResult rotate(
            String rawToken,
            HttpServletRequest request
    ) {
        Objects.requireNonNull(
                request,
                "request не должен быть null"
        );

        validateRawToken(
                rawToken
        );

        // Lock order: organization FOR SHARE -> user FOR UPDATE -> token
        // FOR UPDATE. The scalar discovery query does not acquire row locks.
        LockedRefreshToken locked = lockTokenInSecurityOrder(hash(rawToken));

        // Capture time after acquiring locks: a concurrent rotation may have
        // created a successor while this transaction was waiting.
        Instant now =
                clock.instant();
        RefreshTokenEntity oldToken = locked.token();
        UserEntity user = locked.user();
        UUID userId = user.getId();
        UUID familyId = oldToken.getTokenFamilyId();

        oldToken.setLastUsedAt(now);

        UUID organizationId =
                user.getOrganization()
                        .getId();

        if (oldToken.getRevokedAt()
                != null) {

            if (oldToken.getRevocationReason()
                    == RefreshTokenRevocationReason.ROTATED) {

                terminateFamily(
                        familyId,
                        now,
                        RefreshTokenRevocationReason
                                .REUSE_DETECTED
                );

                /*
                 * Required evidence is written before the controlled
                 * noRollbackFor exception leaves this transaction.
                 */
                refreshReuseAuditService.recordRequired(
                        userId,
                        organizationId,
                        familyId,
                        request
                );

                throw new RefreshTokenReuseDetectedException(
                        "Обнаружено повторное использование refresh token",
                        userId,
                        organizationId,
                        familyId
                );
            }

            throw new InvalidRefreshTokenException(
                    "Refresh token отозван"
            );
        }

        if (!oldToken.getExpiresAt()
                .isAfter(
                        now
                )
                || !oldToken.getFamilyExpiresAt()
                .isAfter(
                        now
                )) {

            terminateFamily(
                    familyId,
                    now,
                    RefreshTokenRevocationReason.EXPIRED
            );

            throw new ExpiredRefreshTokenException(
                    "Refresh token истек"
            );
        }

        if (!user.isEnabled()) {
            terminateForSecurityState(
                    familyId,
                    now,
                    RefreshTokenRevocationReason
                            .USER_DISABLED
            );
        }

        if (!user.getOrganization()
                .isEnabled()) {

            terminateForSecurityState(
                    familyId,
                    now,
                    RefreshTokenRevocationReason
                            .ORGANIZATION_DISABLED
            );
        }

        if (oldToken.getIssuedTokenVersion()
                != user.getTokenVersion()) {

            terminateForSecurityState(
                    familyId,
                    now,
                    RefreshTokenRevocationReason
                            .SECURITY_STATE_CHANGED
            );
        }

        if (oldToken
                .getIssuedOrganizationAuthVersion()
                != user.getOrganization()
                .getAuthVersion()) {

            terminateForSecurityState(
                    familyId,
                    now,
                    RefreshTokenRevocationReason
                            .SECURITY_STATE_CHANGED
            );
        }

        oldToken.setRevokedAt(
                now
        );

        oldToken.setRevocationReason(
                RefreshTokenRevocationReason.ROTATED
        );

        CreatedRefreshToken replacement =
                createToken(
                        user,
                        request,
                        familyId,
                        now,
                        oldToken.getFamilyCreatedAt(),
                        oldToken.getFamilyExpiresAt()
                );

        oldToken.setReplacedByTokenId(
                replacement.id()
        );

        return new RefreshTokenRotationResult(
                toAccessTokenSubject(
                        user, familyId
                ),
                replacement.rawToken(),
                replacement.cookieMaxAge()
        );
    }

    @Transactional
    public Optional<LogoutAuditSubject>
    revokeFamilyAndReturnSubject(
            String rawToken
    ) {
        validateRawToken(
                rawToken
        );

        Optional<LockedRefreshToken> lockedToken =
                findLockedTokenInSecurityOrder(hash(rawToken));
        if (lockedToken.isEmpty()) {
            return Optional.empty();
        }

        // A concurrent refresh may create a successor before these locks
        // become available. Revocation time must be captured afterwards.
        Instant now =
                clock.instant();

        RefreshTokenEntity token = lockedToken.get().token();
        UserEntity user = lockedToken.get().user();

        if (token.getRevokedAt()
                != null
                && token.getRevocationReason()
                != RefreshTokenRevocationReason.ROTATED) {

            return Optional.empty();
        }

        UUID familyId =
                token.getTokenFamilyId();


        LogoutAuditSubject subject =
                new LogoutAuditSubject(
                        user.getId(),
                        user.getOrganization()
                                .getId(),
                        canonicalEmail(
                                user.getEmail()
                        )
                );

        terminateFamily(
                familyId,
                now,
                RefreshTokenRevocationReason.LOGOUT
        );

        return Optional.of(
                subject
        );
    }

    /** Called only with a verified access JWT; same lock order as refresh and logout. */
    @Transactional
    public Optional<LogoutAuditSubject> revokeAccessSessionAndReturnSubject(SafeAiUserPrincipal principal) {
        UUID sessionId = principal.getSessionId();
        if (sessionId == null || userRepository.lockOrganizationForAuthentication(
                principal.getOrganizationId()).isEmpty()) {
            return Optional.empty();
        }
        Optional<UserEntity> current = userRepository.findByIdForSecurityUpdate(principal.getId());
        if (current.isEmpty()) {
            return Optional.empty();
        }
        UserEntity user = current.get();
        if (!principal.getOrganizationId().equals(user.getOrganization().getId())
                || principal.getTokenVersion() != user.getTokenVersion()
                || principal.getOrganizationAuthVersion() != user.getOrganization().getAuthVersion()) {
            return Optional.empty();
        }
        int affected = refreshTokenRepository.terminateActiveSession(
                user.getId(), sessionId, principal.getTokenVersion(),
                principal.getOrganizationAuthVersion(), clock.instant(), RefreshTokenRevocationReason.LOGOUT);
        return affected == 0 ? Optional.empty() : Optional.of(new LogoutAuditSubject(
                user.getId(), user.getOrganization().getId(), canonicalEmail(user.getEmail())));
    }

    private record LockedRefreshToken(RefreshTokenEntity token, UserEntity user) {
    }

    /**
     * Discover ids without locks; then lock organization -> user -> token.
     * A concurrent deletion, token replacement or identity change between
     * the discovery and the locked read is rejected, never trusted.
     */
    private LockedRefreshToken lockTokenInSecurityOrder(String tokenHash) {
        return findLockedTokenInSecurityOrder(tokenHash).orElseThrow(() ->
                new InvalidRefreshTokenException("Refresh token не найден"));
    }

    private Optional<LockedRefreshToken> findLockedTokenInSecurityOrder(
            String tokenHash) {
        var candidates = refreshTokenRepository.findLockIdentityByTokenHash(tokenHash);
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        if (candidates.size() != 1 || candidates.getFirst().length != 2) {
            throw new IllegalStateException("Invalid refresh-token identity projection");
        }
        UUID userId = (UUID) candidates.getFirst()[0];
        UUID organizationId = (UUID) candidates.getFirst()[1];

        // This lock participates in the active JPA transaction and is held
        // until commit, including controlled noRollbackFor exceptions.
        if (userRepository.lockOrganizationForAuthentication(organizationId).isEmpty()) {
            throw new InvalidRefreshTokenException("Refresh token organization missing");
        }
        UserEntity lockedUser = userRepository.findByIdForSecurityUpdate(userId)
                .orElseThrow(() -> new InvalidRefreshTokenException(
                        "Refresh token user missing"));
        if (!organizationId.equals(lockedUser.getOrganization().getId())) {
            throw new InvalidRefreshTokenException("Refresh token security scope changed");
        }
        RefreshTokenEntity lockedToken = refreshTokenRepository
                .findByTokenHashForUpdate(tokenHash)
                .orElseThrow(() -> new InvalidRefreshTokenException(
                        "Refresh token no longer exists"));
        if (!userId.equals(lockedToken.getUser().getId())) {
            throw new InvalidRefreshTokenException("Refresh token ownership changed");
        }
        return Optional.of(new LockedRefreshToken(lockedToken, lockedUser));
    }

    private void terminateForSecurityState(
            UUID familyId,
            Instant revokedAt,
            RefreshTokenRevocationReason reason
    ) {
        terminateFamily(
                familyId,
                revokedAt,
                reason
        );

        throw new InvalidRefreshTokenException(
                "Security state пользователя изменилось"
        );
    }

    private void terminateFamily(
            UUID familyId,
            Instant revokedAt,
            RefreshTokenRevocationReason reason
    ) {
        Objects.requireNonNull(
                familyId,
                "familyId не должен быть null"
        );

        Objects.requireNonNull(
                revokedAt,
                "revokedAt не должен быть null"
        );

        Objects.requireNonNull(
                reason,
                "reason не должен быть null"
        );

        int affectedRows =
                refreshTokenRepository
                        .terminateFamily(
                                familyId,
                                revokedAt,
                                reason
                        );

        if (affectedRows == 0) {
            log.warn(
                    "Refresh-token family termination affected no rows: "
                            + "familyId={}, reason={}",
                    familyId,
                    reason
            );

            return;
        }

        log.debug(
                "Refresh-token family terminated: familyId={}, "
                        + "affectedRows={}, reason={}",
                familyId,
                affectedRows,
                reason
        );
    }

    private CreatedRefreshToken createToken(
            UserEntity user,
            HttpServletRequest request,
            UUID tokenFamilyId,
            Instant now,
            Instant familyCreatedAt,
            Instant familyExpiresAt
    ) {
        Objects.requireNonNull(
                user,
                "user не должен быть null"
        );

        Objects.requireNonNull(
                request,
                "request не должен быть null"
        );

        Objects.requireNonNull(
                tokenFamilyId,
                "tokenFamilyId не должен быть null"
        );

        Objects.requireNonNull(
                now,
                "now не должен быть null"
        );

        Objects.requireNonNull(
                familyCreatedAt,
                "familyCreatedAt не должен быть null"
        );

        Objects.requireNonNull(
                familyExpiresAt,
                "familyExpiresAt не должен быть null"
        );

        if (!familyExpiresAt.isAfter(
                familyCreatedAt
        )) {
            throw new IllegalStateException(
                    "familyExpiresAt должен быть позже familyCreatedAt"
            );
        }

        Instant idleExpiresAt =
                now.plus(
                        authCookieProperties
                                .refreshTokenMaxAge()
                );

        Instant expiresAt =
                idleExpiresAt.isBefore(
                        familyExpiresAt
                )
                        ? idleExpiresAt
                        : familyExpiresAt;

        if (!expiresAt.isAfter(
                now
        )) {
            throw new ExpiredRefreshTokenException(
                    "Абсолютный срок refresh session истек"
            );
        }

        String rawToken =
                generateRawRefreshToken();

        UUID tokenId =
                UUID.randomUUID();

        RefreshTokenEntity entity =
                new RefreshTokenEntity();

        entity.setId(
                tokenId
        );

        entity.setUser(
                user
        );

        entity.setTokenHash(
                hash(
                        rawToken
                )
        );

        entity.setIssuedTokenVersion(
                user.getTokenVersion()
        );

        entity.setIssuedOrganizationAuthVersion(
                user.getOrganization()
                        .getAuthVersion()
        );

        entity.setTokenFamilyId(
                tokenFamilyId
        );

        entity.setCreatedAt(
                now
        );

        entity.setExpiresAt(
                expiresAt
        );

        entity.setFamilyCreatedAt(
                familyCreatedAt
        );

        entity.setFamilyExpiresAt(
                familyExpiresAt
        );

        entity.setCreatedByIp(
                clientIpResolver.resolve(
                        request
                )
        );

        entity.setUserAgent(
                truncateUserAgent(
                        request.getHeader(
                                "User-Agent"
                        )
                )
        );

        refreshTokenRepository.save(
                entity
        );

        return new CreatedRefreshToken(
                tokenId, tokenFamilyId,
                rawToken,
                cookieMaxAge(
                        now,
                        expiresAt
                )
        );
    }

    private AccessTokenSubject toAccessTokenSubject(
            UserEntity user, UUID familyId
    ) {
        return new AccessTokenSubject(
                user.getId(),
                user.getOrganization()
                        .getId(),
                user.getTokenVersion(),
                user.getOrganization()
                        .getAuthVersion(),
                UserRoleMapper.toRoleNames(
                        user
                ), familyId
        );
    }

    private void validateRawToken(
            String rawToken
    ) {
        Objects.requireNonNull(
                rawToken,
                "rawToken не должен быть null"
        );

        if (rawToken.isBlank()) {
            throw new InvalidRefreshTokenException(
                    "Refresh token не передан"
            );
        }

        if (rawToken.length()
                > MAX_RAW_REFRESH_TOKEN_LENGTH
                || !BASE64_URL_PATTERN.matcher(
                rawToken
        ).matches()) {

            throw new InvalidRefreshTokenException(
                    "Некорректный формат refresh token"
            );
        }
    }

    private String generateRawRefreshToken() {
        byte[] bytes =
                new byte[
                        REFRESH_TOKEN_BYTES
                        ];

        SECURE_RANDOM.nextBytes(
                bytes
        );

        return Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                        bytes
                );
    }

    private String hash(
            String rawToken
    ) {
        try {
            MessageDigest digest =
                    MessageDigest.getInstance(
                            "SHA-256"
                    );

            return HexFormat.of()
                    .formatHex(
                            digest.digest(
                                    rawToken.getBytes(
                                            StandardCharsets.UTF_8
                                    )
                            )
                    );
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(
                    "SHA-256 is not available",
                    exception
            );
        }
    }

    private Duration cookieMaxAge(
            Instant now,
            Instant expiresAt
    ) {
        long seconds =
                Duration.between(
                        now,
                        expiresAt
                )
                        .toSeconds();

        return Duration.ofSeconds(
                Math.max(
                        1,
                        seconds
                )
        );
    }

    private String canonicalEmail(
            String email
    ) {
        Objects.requireNonNull(
                email,
                "email не должен быть null"
        );

        String canonical =
                email.trim()
                        .toLowerCase(
                                Locale.ROOT
                        );

        if (canonical.isBlank()
                || canonical.length()
                > MAX_EMAIL_LENGTH) {

            throw new IllegalStateException(
                    "Некорректный email пользователя"
            );
        }

        return canonical;
    }

    private @Nullable String truncateUserAgent(
            @Nullable String value
    ) {
        if (value == null
                || value.isBlank()) {
            return null;
        }

        String trimmed =
                value.trim();

        return trimmed.length()
                <= MAX_USER_AGENT_LENGTH
                ? trimmed
                : trimmed.substring(
                        0,
                        MAX_USER_AGENT_LENGTH
                );
    }

    private static void validateTokenResult(
            String token,
            String tokenFieldName,
            Duration maxAge,
            String maxAgeFieldName
    ) {
        requireText(
                token,
                tokenFieldName
        );

        requirePositiveDuration(
                maxAge,
                maxAgeFieldName
        );
    }

    private static void requireText(
            String value,
            String fieldName
    ) {
        Objects.requireNonNull(
                value,
                fieldName
                        + " не должен быть null"
        );

        if (value.isBlank()) {
            throw new IllegalArgumentException(
                    fieldName
                            + " не должен быть пустым"
            );
        }
    }

    private static void requirePositiveDuration(
            Duration value,
            String fieldName
    ) {
        Objects.requireNonNull(
                value,
                fieldName
                        + " не должен быть null"
        );

        if (value.isZero()
                || value.isNegative()) {
            throw new IllegalArgumentException(
                    fieldName
                            + " должен быть положительным"
            );
        }
    }
}

