package ru.safeai.gateway.erasure;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

@RestController
public class ErasurePermissionsController {
    private final ErasurePermissions permissions;

    public ErasurePermissionsController(ErasurePermissions permissions) {
        this.permissions = permissions;
    }

    @GetMapping("/api/admin/erasure/permissions")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public ErasurePermissions.Page permissions(@AuthenticationPrincipal SafeAiUserPrincipal actor,
            @RequestParam(name = "authority", defaultValue = "ALL") String authority,
            @RequestParam(name = "query", defaultValue = "") String query,
            @RequestParam(name = "page", defaultValue = "0") int page) {
        return permissions.directory(actor, authority, query, page);
    }
}
