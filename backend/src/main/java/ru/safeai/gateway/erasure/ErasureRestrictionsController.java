// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ErasureRestrictionsController.java
package ru.safeai.gateway.erasure;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

@RestController
public class ErasureRestrictionsController {
    private final ErasureRestrictionReads reads;

    public ErasureRestrictionsController(ErasureRestrictionReads reads) {
        this.reads = reads;
    }

    @GetMapping("/api/admin/erasure/restrictions")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public ErasureRestrictionReads.Page restrictions(
            @AuthenticationPrincipal SafeAiUserPrincipal actor,
            @RequestParam(name = "resource", defaultValue = "ALL") String resource,
            @RequestParam(name = "page", defaultValue = "0") int page
    ) {
        return reads.restrictions(actor, resource, page);
    }
}
