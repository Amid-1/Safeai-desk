// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/AccountLifecycleController.java
package ru.safeai.gateway.erasure;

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
@ConditionalOnProperty(name="safeai.r6.api-enabled",havingValue="true")
@PreAuthorize("hasAnyRole('USER','ADMIN') and !hasRole('SUPER_ADMIN')")
public class AccountLifecycleController {
    private final AccountLifecycleService service;
    private final ErasureCaseAuthority authority;

    AccountLifecycleController(AccountLifecycleService service, ErasureCaseAuthority authority) {
        this.service = service;
        this.authority = authority;
    }

    @org.springframework.beans.factory.annotation.Autowired
    AccountLifecycleController(Environment env, ErasureCaseAuthority authority) {
        if (env.containsProperty("safeai.r6.verifier-password") || env.containsProperty("safeai.r6.bao-token")
                || env.containsProperty("safeai.r6.worker-password") || env.containsProperty("safeai.r6.dispatch-password")
                || env.getProperty("safeai.r6.verifier-enabled",Boolean.class,false))
            throw new IllegalStateException("R6_SEPARATION");
        this.service = new AccountLifecycleService(env);
        this.authority = authority;
    }

    private void check(SafeAiUserPrincipal actor) {
        var roles = authority.liveRoles(actor);
        if (roles.size()!=1 || !Set.of("USER","ADMIN").contains(roles.getFirst()))
            throw new SecurityException("R6_ACTOR");
    }

    public record Proposal(UUID request, UUID successor) {}
    @PostMapping
    public Map<String,UUID> propose(@AuthenticationPrincipal SafeAiUserPrincipal actor,@RequestBody Proposal data) {
        check(actor);
        return Map.of("id",service.propose(actor,data.request(),data.successor()));
    }

    @GetMapping("/options")
    public ResponseEntity<String> options(@AuthenticationPrincipal SafeAiUserPrincipal actor) {
        check(actor);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                .body(service.options(actor));
    }

    @GetMapping("/{id}")
    public ResponseEntity<String> inspect(@AuthenticationPrincipal SafeAiUserPrincipal actor,@PathVariable UUID id) {
        check(actor);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                .body(service.inspect(actor,id));
    }

    @ExceptionHandler({SecurityException.class,org.springframework.security.access.AccessDeniedException.class})
    public ResponseEntity<Void> forbidden() { return ResponseEntity.status(HttpStatus.FORBIDDEN).build(); }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Void> denied() { return ResponseEntity.status(HttpStatus.CONFLICT).build(); }
}
