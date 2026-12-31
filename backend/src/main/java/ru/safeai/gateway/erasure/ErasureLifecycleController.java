package ru.safeai.gateway.erasure;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

@RestController
public class ErasureLifecycleController {
    private final ErasureLifecycleSummary summary;

    public ErasureLifecycleController(ErasureLifecycleSummary summary) {
        this.summary = summary;
    }

    @GetMapping("/api/admin/erasure/lifecycle")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public ErasureLifecycleSummary.Summary lifecycle(@AuthenticationPrincipal SafeAiUserPrincipal actor) {
        return summary.read(actor);
    }
}
