package ru.safeai.gateway.auth.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.transaction.TransactionSystemException;
import ru.safeai.gateway.auth.dto.CurrentUserResponse;
import ru.safeai.gateway.auth.dto.LoginRequest;
import ru.safeai.gateway.auth.exception.AuthServiceUnavailableException;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.auth.exception.InvalidRefreshTokenException;
import ru.safeai.gateway.ratelimit.exception.RateLimitExceededException;
import ru.safeai.gateway.ratelimit.exception.RateLimitUnavailableException;
import ru.safeai.gateway.auth.exception.RefreshTokenReuseDetectedException;
import ru.safeai.gateway.common.security.AccessTokenSubject;
import ru.safeai.gateway.common.security.ClientIpResolver;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.ratelimit.LoginRateLimitService;
import ru.safeai.gateway.ratelimit.RefreshRateLimitService;
import ru.safeai.gateway.user.repository.UserRepository;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    private static final UUID SESSION_ID = UUID.fromString("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee");

    private static final UUID USER_ID =
            UUID.fromString(
                    "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
            );

    private static final UUID ORGANIZATION_ID =
            UUID.fromString(
                    "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
            );

    private static final String EMAIL =
            "admin@test.com";

    private static final String IP_ADDRESS =
            "127.0.0.1";

    @Mock
    private AuthenticationManager authenticationManager;

    @Mock
    private LoginSessionTransactionService
            loginSessionTransactionService;

    @Mock
    private RefreshSessionTransactionService
            refreshSessionTransactionService;

    @Mock
    private JwtService jwtService;

    @Mock
    private AuthEventService authEventService;

    @Mock
    private UserRepository userRepository;

    @Mock
    private LoginRateLimitService loginRateLimitService;

    @Mock
    private RefreshRateLimitService refreshRateLimitService;

    @Mock
    private ClientIpResolver clientIpResolver;

    @Mock
    private RefreshTokenService refreshTokenService;

    @Mock
    private AuthCookieService authCookieService;

    @Mock
    private CsrfTokenRepository csrfTokenRepository;

    @Mock
    private LoginSessionResult loginSessionResult;

    @Mock
    private AccessLogoutService accessLogoutService;

    private AuthService authService;

    @BeforeEach
    void setUp() {
        authService =
                new AuthService(
                        authenticationManager,
                        loginSessionTransactionService,
                        refreshSessionTransactionService,
                        jwtService,
                        authEventService,
                        userRepository,
                        loginRateLimitService,
                        refreshRateLimitService,
                        clientIpResolver,
                        refreshTokenService,
                        authCookieService,
                        csrfTokenRepository, accessLogoutService
                );
    }

    @Test
    void malformedEmailIsRejectedBeforeRateLimitAndAuthentication() {
        MockHttpServletRequest httpRequest =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        assertThatThrownBy(() ->
                authService.login(
                        new LoginRequest(
                                "definitely-not-an-email",
                                "legacy-password"
                        ),
                        httpRequest,
                        response
                )
        )
                .isInstanceOf(
                        BadRequestException.class
                )
                .hasMessageContaining(
                        "Некорректный формат email"
                );

        verifyNoInteractions(
                clientIpResolver,
                loginRateLimitService,
                authenticationManager,
                loginSessionTransactionService,
                refreshSessionTransactionService,
                jwtService,
                authEventService,
                refreshTokenService,
                authCookieService,
                csrfTokenRepository
        );
    }

    @Test
    void validLoginCreatesCommittedSessionThenAuditsAndWritesCookies() {
        LoginRequest loginRequest =
                new LoginRequest(
                        " Admin@Test.COM ",
                        "legacy-password"
                );

        MockHttpServletRequest httpRequest =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        SafeAiUserPrincipal principal =
                passwordPrincipal();

        UsernamePasswordAuthenticationToken authentication =
                UsernamePasswordAuthenticationToken
                        .authenticated(
                                principal,
                                null,
                                principal.getAuthorities()
                        );

        AccessTokenSubject tokenSubject =
                accessTokenSubject();

        CurrentUserResponse currentUser =
                currentUserResponse();

        Duration refreshMaxAge =
                Duration.ofDays(
                        30
                );

        when(
                clientIpResolver.resolve(
                        httpRequest
                )
        ).thenReturn(
                IP_ADDRESS
        );

        when(
                authenticationManager.authenticate(
                        any()
                )
        ).thenReturn(
                authentication
        );

        when(
                loginSessionTransactionService.createSession(
                        principal,
                        httpRequest
                )
        ).thenReturn(
                loginSessionResult
        );

        when(
                loginSessionResult.accessTokenSubject()
        ).thenReturn(
                tokenSubject
        );

        when(
                loginSessionResult.currentUser()
        ).thenReturn(
                currentUser
        );

        when(
                loginSessionResult.rawRefreshToken()
        ).thenReturn(
                "refresh-token"
        );

        when(
                loginSessionResult.refreshCookieMaxAge()
        ).thenReturn(
                refreshMaxAge
        );

        when(
                jwtService.generateToken(
                        tokenSubject
                )
        ).thenReturn(
                "access-token"
        );

        LoginRateLimitService.Attempt attempt =
                new LoginRateLimitService.Attempt("email-key", "ip-key", UUID.randomUUID());
        when(loginRateLimitService.checkAllowed(EMAIL, IP_ADDRESS)).thenReturn(attempt);

        CurrentUserResponse result =
                authService.login(
                        loginRequest,
                        httpRequest,
                        response
                );

        assertThat(
                result
        ).isSameAs(
                currentUser
        );

        InOrder order =
                inOrder(
                        clientIpResolver,
                        loginRateLimitService,
                        authenticationManager,
                        loginSessionTransactionService,
                        jwtService,
                        authEventService,
                        csrfTokenRepository,
                        authCookieService
                );

        order.verify(
                clientIpResolver
        ).resolve(
                httpRequest
        );

        order.verify(
                loginRateLimitService
        ).checkAllowed(
                EMAIL,
                IP_ADDRESS
        );

        order.verify(
                authenticationManager
        ).authenticate(
                any(
                        UsernamePasswordAuthenticationToken.class
                )
        );

        order.verify(
                loginSessionTransactionService
        ).createSession(
                principal,
                httpRequest
        );

        order.verify(
                jwtService
        ).generateToken(
                tokenSubject
        );

        order.verify(
                authEventService
        ).loginSuccess(
                currentUser,
                httpRequest
        );

        order.verify(
                loginRateLimitService
        ).onLoginSuccess(attempt);

        order.verify(
                csrfTokenRepository
        ).saveToken(
                null,
                httpRequest,
                response
        );

        order.verify(
                authCookieService
        ).addAccessTokenCookie(
                response,
                "access-token"
        );

        order.verify(
                authCookieService
        ).addRefreshTokenCookie(
                response,
                "refresh-token",
                refreshMaxAge
        );
    }

    @Test
    void badPasswordRecordsAuthenticationFailureWithoutSession() {
        LoginRequest loginRequest =
                new LoginRequest(
                        EMAIL,
                        "wrong-password"
                );

        MockHttpServletRequest httpRequest =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        when(
                clientIpResolver.resolve(
                        httpRequest
                )
        ).thenReturn(
                IP_ADDRESS
        );

        when(
                authenticationManager.authenticate(
                        any()
                )
        ).thenThrow(
                new BadCredentialsException(
                        "Bad credentials"
                )
        );

        assertThatThrownBy(() ->
                authService.login(
                        loginRequest,
                        httpRequest,
                        response
                )
        ).isInstanceOf(
                BadCredentialsException.class
        );

        verify(
                loginRateLimitService
        ).checkAllowed(
                EMAIL,
                IP_ADDRESS
        );

        verify(
                authEventService
        ).loginFailed(
                EMAIL,
                httpRequest
        );

        verify(
                loginRateLimitService,
                never()
        ).onLoginSuccess(nullable(LoginRateLimitService.Attempt.class));

        verifyNoInteractions(
                loginSessionTransactionService,
                jwtService,
                authCookieService,
                csrfTokenRepository
        );
    }

    @Test
    void disabledAccountUsesSameAuthenticationFailurePath() {
        LoginRequest loginRequest =
                new LoginRequest(
                        EMAIL,
                        "password"
                );

        MockHttpServletRequest httpRequest =
                request();

        when(
                clientIpResolver.resolve(
                        httpRequest
                )
        ).thenReturn(
                IP_ADDRESS
        );

        when(
                authenticationManager.authenticate(
                        any()
                )
        ).thenThrow(
                new DisabledException(
                        "disabled"
                )
        );

        assertThatThrownBy(() ->
                authService.login(
                        loginRequest,
                        httpRequest,
                        new MockHttpServletResponse()
                )
        ).isInstanceOf(
                DisabledException.class
        );

        verify(
                authEventService
        ).loginFailed(
                EMAIL,
                httpRequest
        );

        verify(
                loginRateLimitService,
                never()
        ).onLoginSuccess(nullable(LoginRateLimitService.Attempt.class));
    }

    @Test
    void loginAcceptsExistingPasswordEvenIfItDoesNotMatchNewCreationPolicy() {
        LoginRequest loginRequest =
                new LoginRequest(
                        EMAIL,
                        "old"
                );

        MockHttpServletRequest httpRequest =
                request();

        SafeAiUserPrincipal principal =
                passwordPrincipal();

        when(
                clientIpResolver.resolve(
                        httpRequest
                )
        ).thenReturn(
                IP_ADDRESS
        );

        when(
                authenticationManager.authenticate(
                        any()
                )
        ).thenReturn(
                UsernamePasswordAuthenticationToken
                        .authenticated(
                                principal,
                                null,
                                principal.getAuthorities()
                        )
        );

        when(
                loginSessionTransactionService.createSession(
                        principal,
                        httpRequest
                )
        ).thenReturn(
                loginSessionResult
        );

        when(
                loginSessionResult.accessTokenSubject()
        ).thenReturn(
                accessTokenSubject()
        );

        when(
                loginSessionResult.currentUser()
        ).thenReturn(
                currentUserResponse()
        );

        when(
                loginSessionResult.rawRefreshToken()
        ).thenReturn(
                "refresh-token"
        );

        when(
                loginSessionResult.refreshCookieMaxAge()
        ).thenReturn(
                Duration.ofDays(
                        30
                )
        );

        when(
                jwtService.generateToken(
                        any(
                                AccessTokenSubject.class
                        )
                )
        ).thenReturn(
                "access-token"
        );

        authService.login(
                loginRequest,
                httpRequest,
                new MockHttpServletResponse()
        );

        verify(
                authenticationManager
        ).authenticate(
                any(
                        UsernamePasswordAuthenticationToken.class
                )
        );

        verify(
                loginRateLimitService
        ).onLoginSuccess(null);
    }

    @Test
    void transactionCommitFailureDoesNotWriteAuditOrCookies() {
        LoginRequest loginRequest =
                new LoginRequest(
                        EMAIL,
                        "password"
                );

        MockHttpServletRequest httpRequest =
                request();

        SafeAiUserPrincipal principal =
                passwordPrincipal();

        when(
                clientIpResolver.resolve(
                        httpRequest
                )
        ).thenReturn(
                IP_ADDRESS
        );

        when(
                authenticationManager.authenticate(
                        any()
                )
        ).thenReturn(
                UsernamePasswordAuthenticationToken
                        .authenticated(
                                principal,
                                null,
                                principal.getAuthorities()
                        )
        );

        when(
                loginSessionTransactionService.createSession(
                        principal,
                        httpRequest
                )
        ).thenThrow(
                new TransactionSystemException(
                        "commit failed"
                )
        );

        assertThatThrownBy(() ->
                authService.login(
                        loginRequest,
                        httpRequest,
                        new MockHttpServletResponse()
                )
        ).isInstanceOf(
                AuthServiceUnavailableException.class
        );

        verify(
                authEventService,
                never()
        ).loginSuccess(
                any(),
                any()
        );

        verify(
                loginRateLimitService,
                never()
        ).onLoginSuccess(nullable(LoginRateLimitService.Attempt.class));

        verifyNoInteractions(
                jwtService,
                authCookieService,
                csrfTokenRepository
        );
    }

    @Test
    void rateLimitUnavailableIsPropagatedWithoutAuthenticationAttempt() {
        LoginRequest loginRequest =
                new LoginRequest(
                        EMAIL,
                        "password"
                );

        MockHttpServletRequest httpRequest =
                request();

        RateLimitUnavailableException exception =
                new RateLimitUnavailableException(
                        "Redis login rate limit недоступен",
                        new RuntimeException(
                                "Redis unavailable"
                        )
                );

        when(
                clientIpResolver.resolve(
                        httpRequest
                )
        ).thenReturn(
                IP_ADDRESS
        );

        doThrow(
                exception
        ).when(
                loginRateLimitService
        ).checkAllowed(
                EMAIL,
                IP_ADDRESS
        );

        assertThatThrownBy(() ->
                authService.login(
                        loginRequest,
                        httpRequest,
                        new MockHttpServletResponse()
                )
        ).isSameAs(
                exception
        );

        verifyNoInteractions(
                authenticationManager,
                loginSessionTransactionService,
                jwtService,
                authEventService,
                authCookieService,
                csrfTokenRepository
        );

        verify(
                loginRateLimitService,
                never()
        ).onLoginSuccess(nullable(LoginRateLimitService.Attempt.class));
    }

    @Test
    void rateLimitExceededIsPropagatedWithoutDuplicateAuthAudit() {
        LoginRequest loginRequest =
                new LoginRequest(
                        EMAIL,
                        "password"
                );

        MockHttpServletRequest httpRequest =
                request();

        RateLimitExceededException exception =
                new RateLimitExceededException(
                        "Слишком много попыток",
                        Duration.ofSeconds(
                                60
                        )
                );

        when(
                clientIpResolver.resolve(
                        httpRequest
                )
        ).thenReturn(
                IP_ADDRESS
        );

        doThrow(
                exception
        ).when(
                loginRateLimitService
        ).checkAllowed(
                EMAIL,
                IP_ADDRESS
        );

        assertThatThrownBy(() ->
                authService.login(
                        loginRequest,
                        httpRequest,
                        new MockHttpServletResponse()
                )
        ).isSameAs(
                exception
        );

        verifyNoInteractions(
                authenticationManager,
                loginSessionTransactionService,
                jwtService,
                authEventService,
                authCookieService,
                csrfTokenRepository
        );

        verify(
                loginRateLimitService,
                never()
        ).onLoginSuccess(nullable(LoginRateLimitService.Attempt.class));
    }

    @Test
    void successfulRefreshChecksIpLimitBeforeTransactionalRotationAndWritesBothCookies() {
        MockHttpServletRequest request =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        Duration maxAge =
                Duration.ofDays(
                        30
                );

        RefreshSessionResult session =
                new RefreshSessionResult(
                        "new-access-token",
                        "new-refresh-token",
                        maxAge
                );

        when(
                clientIpResolver.resolve(
                        request
                )
        ).thenReturn(
                IP_ADDRESS
        );

        when(
                authCookieService.extractRefreshToken(
                        request
                )
        ).thenReturn(
                "old-refresh-token"
        );

        when(
                refreshSessionTransactionService
                        .rotateAndSign(
                                "old-refresh-token",
                                request
                        )
        ).thenReturn(
                session
        );

        authService.refresh(
                request,
                response
        );

        InOrder order =
                inOrder(
                        clientIpResolver,
                        refreshRateLimitService,
                        authCookieService,
                        refreshSessionTransactionService
                );

        order.verify(
                clientIpResolver
        ).resolve(
                request
        );

        order.verify(
                refreshRateLimitService
        ).checkAllowed(
                IP_ADDRESS
        );

        order.verify(
                authCookieService
        ).extractRefreshToken(
                request
        );

        order.verify(
                refreshSessionTransactionService
        ).rotateAndSign(
                "old-refresh-token",
                request
        );

        order.verify(
                authCookieService
        ).addAccessTokenCookie(
                response,
                "new-access-token"
        );

        order.verify(
                authCookieService
        ).addRefreshTokenCookie(
                response,
                "new-refresh-token",
                maxAge
        );

        verifyNoInteractions(
                refreshTokenService,
                jwtService,
                authEventService
        );
    }

    @Test
    void refreshRateLimitExceededStopsBeforeCookieReadOrDatabaseAndPreservesCookies() {
        MockHttpServletRequest request =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        RateLimitExceededException exception =
                new RateLimitExceededException(
                        "Слишком много запросов обновления сессии",
                        Duration.ofSeconds(
                                45
                        )
                );

        when(
                clientIpResolver.resolve(
                        request
                )
        ).thenReturn(
                IP_ADDRESS
        );

        doThrow(
                exception
        ).when(
                refreshRateLimitService
        ).checkAllowed(
                IP_ADDRESS
        );

        assertThatThrownBy(() ->
                authService.refresh(
                        request,
                        response
                )
        ).isSameAs(
                exception
        );

        InOrder order =
                inOrder(
                        clientIpResolver,
                        refreshRateLimitService
                );

        order.verify(
                clientIpResolver
        ).resolve(
                request
        );

        order.verify(
                refreshRateLimitService
        ).checkAllowed(
                IP_ADDRESS
        );

        verifyNoInteractions(
                authCookieService,
                refreshSessionTransactionService,
                refreshTokenService,
                jwtService,
                authEventService,
                csrfTokenRepository
        );
    }

    @Test
    void refreshRateLimitUnavailableStopsBeforeCookieReadOrDatabaseAndPreservesCookies() {
        MockHttpServletRequest request =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        RateLimitUnavailableException exception =
                new RateLimitUnavailableException(
                        "Redis refresh rate limit недоступен",
                        new IllegalStateException(
                                "redis unavailable"
                        )
                );

        when(
                clientIpResolver.resolve(
                        request
                )
        ).thenReturn(
                IP_ADDRESS
        );

        doThrow(
                exception
        ).when(
                refreshRateLimitService
        ).checkAllowed(
                IP_ADDRESS
        );

        assertThatThrownBy(() ->
                authService.refresh(
                        request,
                        response
                )
        ).isSameAs(
                exception
        );

        verify(
                refreshRateLimitService
        ).checkAllowed(
                IP_ADDRESS
        );

        verifyNoInteractions(
                authCookieService,
                refreshSessionTransactionService,
                refreshTokenService,
                jwtService,
                authEventService,
                csrfTokenRepository
        );
    }

    @Test
    void refreshReuseClearsCookiesWithoutDuplicateBestEffortAudit() {
        MockHttpServletRequest request =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        when(
                clientIpResolver.resolve(
                        request
                )
        ).thenReturn(
                IP_ADDRESS
        );

        RefreshTokenReuseDetectedException exception =
                new RefreshTokenReuseDetectedException(
                        "reuse",
                        USER_ID,
                        ORGANIZATION_ID,
                        UUID.randomUUID()
                );

        when(
                authCookieService.extractRefreshToken(
                        request
                )
        ).thenReturn(
                "refresh-token"
        );

        when(
                refreshSessionTransactionService
                        .rotateAndSign(
                                "refresh-token",
                                request
                        )
        ).thenThrow(
                exception
        );

        assertThatThrownBy(() ->
                authService.refresh(
                        request,
                        response
                )
        ).isSameAs(
                exception
        );

        verify(
                authCookieService
        ).clearAuthCookies(
                response
        );

        verifyNoInteractions(
                authEventService
        );

        verifyNoInteractions(
                refreshTokenService,
                jwtService
        );
    }

    @Test
    void refreshDbOutagePreservesCookiesForRetry() {
        MockHttpServletRequest request =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        when(
                clientIpResolver.resolve(
                        request
                )
        ).thenReturn(
                IP_ADDRESS
        );

        when(
                authCookieService.extractRefreshToken(
                        request
                )
        ).thenReturn(
                "refresh-token"
        );

        when(
                refreshSessionTransactionService
                        .rotateAndSign(
                                "refresh-token",
                                request
                        )
        ).thenThrow(
                new DataAccessResourceFailureException(
                        "database unavailable"
                )
        );

        assertThatThrownBy(() ->
                authService.refresh(
                        request,
                        response
                )
        ).isInstanceOf(
                AuthServiceUnavailableException.class
        );

        verify(
                authCookieService,
                never()
        ).clearAuthCookies(
                response
        );

        verifyNoInteractions(
                authEventService
        );
    }

    @Test
    void logoutRevokesFamilyAuditsAndAlwaysClearsCookies() {
        MockHttpServletRequest request =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        LogoutAuditSubject subject =
                new LogoutAuditSubject(
                        USER_ID,
                        ORGANIZATION_ID,
                        EMAIL
                );

        when(
                authCookieService.extractRefreshToken(
                        request
                )
        ).thenReturn(
                "refresh-token"
        );

        when(
                refreshTokenService
                        .revokeFamilyAndReturnSubject(
                                "refresh-token"
                        )
        ).thenReturn(
                Optional.of(
                        subject
                )
        );

        authService.logout(
                request,
                response
        );

        verify(
                authEventService
        ).logout(
                subject,
                request
        );

        verify(
                authCookieService
        ).clearAuthCookies(
                response
        );

        verify(
                csrfTokenRepository
        ).saveToken(
                null,
                request,
                response
        );
    }

    @Test
    void malformedLogoutTokenRemainsIdempotent() {
        MockHttpServletRequest request =
                request();

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        when(
                authCookieService.extractRefreshToken(
                        request
                )
        ).thenReturn(
                "malformed"
        );

        when(
                refreshTokenService
                        .revokeFamilyAndReturnSubject(
                                "malformed"
                        )
        ).thenThrow(
                new InvalidRefreshTokenException(
                        "invalid"
                )
        );

        authService.logout(
                request,
                response
        );

        verify(
                authEventService,
                never()
        ).logout(
                any(
                        LogoutAuditSubject.class
                ),
                any()
        );

        verify(
                authCookieService
        ).clearAuthCookies(
                response
        );

        verify(
                csrfTokenRepository
        ).saveToken(
                null,
                request,
                response
        );
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest request =
                new MockHttpServletRequest();

        request.setRemoteAddr(
                IP_ADDRESS
        );

        return request;
    }

    private SafeAiUserPrincipal passwordPrincipal() {
        return SafeAiUserPrincipal.passwordPrincipal(
                USER_ID,
                ORGANIZATION_ID,
                EMAIL,
                "encoded-password",
                true,
                0L,
                0L,
                Set.of(
                        new SimpleGrantedAuthority(
                                "ROLE_ADMIN"
                        )
                )
        );
    }

    private AccessTokenSubject accessTokenSubject() {
        return new AccessTokenSubject(
                USER_ID,
                ORGANIZATION_ID,
                0L,
                0L,
                Set.of(
                        "ADMIN"
                ), SESSION_ID
        );
    }

    private CurrentUserResponse currentUserResponse() {
        return new CurrentUserResponse(
                USER_ID,
                ORGANIZATION_ID,
                EMAIL,
                "Demo Admin",
                true,
                Set.of(
                        "ADMIN"
                )
        );
    }
    @Test
    void ambiguousRefreshDoesNotReachSessionTransaction() {
        var request = request();
        var response = new MockHttpServletResponse();
        when(authCookieService.extractRefreshToken(request)).thenThrow(
                new ru.safeai.gateway.auth.exception.AmbiguousAuthCookieException());
        assertThatThrownBy(() -> authService.refresh(request, response))
                .isInstanceOf(InvalidRefreshTokenException.class);
        org.mockito.Mockito.verifyNoInteractions(refreshSessionTransactionService);
        verify(authCookieService).clearAuthCookies(response);
    }

    @Test
    void accessOnlyLogoutRevokesVerifiedSession() {
        var request = request();
        var response = new MockHttpServletResponse();
        var principal = SafeAiUserPrincipal.accessTokenPrincipal(USER_ID, ORGANIZATION_ID,
                0L, 0L, Set.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER")), SESSION_ID);
        when(accessLogoutService.verifiedPrincipal(request, null)).thenReturn(Optional.of(principal));
        when(accessLogoutService.revoke(principal)).thenReturn(Optional.empty());
        authService.logout(request, response);
        verify(accessLogoutService).revoke(principal);
        org.mockito.Mockito.verifyNoInteractions(refreshTokenService);
        verify(authCookieService).clearAuthCookies(response);
    }

    @Test
    void ambiguousLogoutDoesNotRevokeAnArbitrarilySelectedSession() {
        var request = request();
        var response = new MockHttpServletResponse();
        when(authCookieService.extractAccessToken(request)).thenThrow(
                new ru.safeai.gateway.auth.exception.AmbiguousAuthCookieException());
        assertThatThrownBy(() -> authService.logout(request, response))
                .isInstanceOf(InvalidRefreshTokenException.class);
        org.mockito.Mockito.verifyNoInteractions(refreshTokenService, accessLogoutService);
        verify(authCookieService).clearAuthCookies(response);
    }

}
