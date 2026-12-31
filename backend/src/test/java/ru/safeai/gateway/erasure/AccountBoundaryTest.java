// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/AccountBoundaryTest.java
package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import java.net.http.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AccountBoundaryTest {
    private static final String ISSUER = "https://id.invalid/realms/r6";
    private final HttpClient http = mock(HttpClient.class);
    private final MockEnvironment env = new MockEnvironment().withProperty("safeai.r6.isolated","true")
            .withProperty("safeai.r6.issuer",ISSUER).withProperty("safeai.r6.logout-token","fixture")
            .withProperty("safeai.r6.key","account").withProperty("safeai.r6.bao","https://bao.invalid")
            .withProperty("safeai.r6.bao-token","fixture").withProperty("safeai.r6.spki","invalid");

    @BeforeEach void setup() { env.setActiveProfiles("dev"); }
    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }

    @Test void missingOrAmbiguousClaimsAreDenied() {
        var jwt = mock(org.springframework.security.oauth2.jwt.Jwt.class);
        when(jwt.getAudience()).thenReturn(null);
        when(jwt.getClaimAsStringList("amr")).thenReturn(List.of("pwd","otp"));
        assertThrows(SecurityException.class, () -> AccountLifecycleService.readStep(jwt));
        when(jwt.getAudience()).thenReturn(List.of("client","other"));
        assertThrows(SecurityException.class, () -> AccountLifecycleService.readStep(jwt));
        when(jwt.getAudience()).thenReturn(List.of("client"));
        when(jwt.getClaimAsStringList("amr")).thenReturn(null);
        assertThrows(SecurityException.class, () -> AccountLifecycleService.readStep(jwt));
        when(jwt.getClaimAsStringList("amr")).thenReturn(List.of());
        assertThrows(SecurityException.class, () -> AccountLifecycleService.readStep(jwt));
        when(jwt.getClaimAsStringList("amr")).thenReturn(List.of("pwd","otp"));
        assertEquals(Set.of("pwd","otp"),AccountLifecycleService.readStep(jwt).methods());
    }

    @Test void decisionNeverPrintsCredentials() {
        var decision = new AccountDecisionController.Decision("secret-digest","secret-token");
        assertEquals("Decision[redacted]",decision.toString());
    }

    @Test void noProductionOrMixedCredentials() {
        var authority = mock(ErasureCaseAuthority.class);
        assertThrows(IllegalStateException.class,()->new AccountLifecycleController(env,authority));
        env.setActiveProfiles("production");
        assertThrows(IllegalStateException.class,()->new AccountLifecycleService(env,http));
    }

    private final UUID client=UUID.randomUUID();
    private AccountRealm realm() { return new AccountRealm(http,ISSUER,"fixture",client.toString()); }

    @Test void providerFailuresCannotConfirm() throws Exception {
        var service = new AccountLifecycleService(env,http);
        for (var failure : List.of(new HttpTimeoutException("timeout"),new java.net.ConnectException())) {
            doThrow(failure).when(http).send(any(),any());
            assertThrows(failure.getClass(),()->realm().disable(UUID.randomUUID()));
            assertThrows(failure.getClass(),()->service.sign("payload",1));
        }
        var unavailable = mock(HttpResponse.class);
        when(unavailable.statusCode()).thenReturn(503);
        doReturn(unavailable).when(http).send(any(),any());
        assertThrows(SecurityException.class,()->realm().disable(UUID.randomUUID()));
        assertThrows(SecurityException.class,()->service.sign("payload",1));
    }

    @Test void rotatedKeyAndResidualSessionsRejected() throws Exception {
        var service = new AccountLifecycleService(env,http);
        var response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("{\"data\":{\"signature\":\"vault:v2:AA==\"}}");
        doReturn(response).when(http).send(any(),any());
        assertEquals("R6_KEY_VERSION",assertThrows(SecurityException.class,()->service.sign("payload",1)).getMessage());
        var sub = UUID.randomUUID();
        when(response.body()).thenReturn("[{\"id\":\""+client+"\"}]",
                "{\"id\":\""+sub+"\",\"enabled\":false}","[{}]");
        assertEquals("R6_SESSIONS",assertThrows(SecurityException.class,()->realm().verify(sub)).getMessage());
    }

    @Test void offlineSessionRequiresExactUserAndSecondRead() throws Exception {
        var sub=UUID.randomUUID();
        var session=UUID.randomUUID();
        var clients="[{\"id\":\""+client+"\"}]";
        var disabled="{\"id\":\""+sub+"\",\"enabled\":false}";
        var old="[{\"id\":\""+session+"\",\"userId\":\""+sub+"\"}]";
        var response=mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200,200,204,200,204,200,200,204,200,200,200,200);
        when(response.body()).thenReturn(clients,disabled,"",disabled,"","[]",old,"",clients,disabled,"[]","[]");
        doReturn(response).when(http).send(any(),any());
        realm().disable(sub);
        var calls=org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(http,times(12)).send(calls.capture(),any());
        assertEquals("PUT",calls.getAllValues().get(2).method());
        var revoke=calls.getAllValues().get(7);
        assertEquals("DELETE",revoke.method());
        assertTrue(revoke.uri().toString().endsWith("/sessions/"+session+"?isOffline=true"));
    }

    @Test void restChecksCurrentRolesBeforeCallingService() throws Exception {
        var authority = mock(ErasureCaseAuthority.class);
        var service = mock(AccountLifecycleService.class);
        var actor = mock(SafeAiUserPrincipal.class);
        var id = UUID.randomUUID();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                actor,null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        var mvc = MockMvcBuilders.standaloneSetup(new AccountLifecycleController(service,authority),
                new AccountDecisionController(service,authority))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();
        var url = "/api/erasure/requests/account/"+id;
        for (var roles : List.of(List.<String>of(),List.of("SUPER_ADMIN"),List.of("ADMIN","USER"))) {
            when(authority.liveRoles(actor)).thenReturn(roles);
            mvc.perform(get(url)).andExpect(status().isForbidden());
            mvc.perform(post(url+"/approve").contentType("application/json").content("{}"))
                    .andExpect(status().isForbidden());
        }
        verifyNoInteractions(service);
        when(authority.liveRoles(actor)).thenReturn(List.of("ADMIN"));
        when(service.inspect(actor,id)).thenReturn("{}");
        mvc.perform(get(url)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
        verify(service).inspect(actor,id);
    }
}
