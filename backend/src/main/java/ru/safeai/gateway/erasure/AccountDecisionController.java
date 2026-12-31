// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/AccountDecisionController.java
package ru.safeai.gateway.erasure;

import org.jspecify.annotations.NonNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import java.util.*;

@RestController
@RequestMapping("/api/erasure/requests/account")
@ConditionalOnProperty(name="safeai.r6.verifier-enabled",havingValue="true")
@PreAuthorize("hasAnyRole('USER','ADMIN') and !hasRole('SUPER_ADMIN')")
public class AccountDecisionController {
    private final AccountLifecycleService service;
    private final ErasureCaseAuthority authority;

    AccountDecisionController(AccountLifecycleService service, ErasureCaseAuthority authority) {
        this.service = service;
        this.authority = authority;
    }

    @org.springframework.beans.factory.annotation.Autowired
    AccountDecisionController(Environment env, ErasureCaseAuthority authority) {
        if (env.containsProperty("safeai.r6.api-password") || env.containsProperty("safeai.r6.worker-password")
                || env.containsProperty("safeai.r6.dispatch-password")) throw new IllegalStateException("R6_SEPARATION");
        this.service = new AccountLifecycleService(env);
        this.authority = authority;
    }

    private void check(SafeAiUserPrincipal actor) {
        var roles = authority.liveRoles(actor);
        if (roles.size()!=1 || !Set.of("USER","ADMIN").contains(roles.getFirst()))
            throw new SecurityException("R6_ACTOR");
    }

    public record Decision(String digest, String token) {
        @Override public @NonNull String toString() { return "Decision[redacted]"; }
    }

    @PostMapping("/{id}/challenge")
    public Map<String,String> challenge(@AuthenticationPrincipal SafeAiUserPrincipal actor,@PathVariable UUID id,
                                        @RequestBody Decision data) throws Exception {
        check(actor);
        return service.step(actor,id,data.digest());
    }

    @PostMapping("/{id}/approve")
    public Map<String,Boolean> approve(@AuthenticationPrincipal SafeAiUserPrincipal actor,@PathVariable UUID id,
                                      @RequestBody Decision data) throws Exception {
        check(actor);
        service.approve(actor,id,data.digest(),data.token());
        return Map.of("accepted",true);
    }

    @ExceptionHandler({SecurityException.class,org.springframework.security.access.AccessDeniedException.class})
    public ResponseEntity<Void> forbidden() { return ResponseEntity.status(HttpStatus.FORBIDDEN).build(); }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Void> denied() { return ResponseEntity.status(HttpStatus.CONFLICT).build(); }
}
