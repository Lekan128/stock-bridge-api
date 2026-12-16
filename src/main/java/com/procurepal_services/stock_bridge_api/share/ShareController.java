package com.procurepal_services.stock_bridge_api.share;

import com.procurepal_services.stock_bridge_api.auth.ApiError;
import com.procurepal_services.stock_bridge_api.security.AuthenticatedUserPrincipal;
import com.procurepal_services.stock_bridge_api.tenant.TenantContext;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Share products, the seller's side (GADGET_SELLERS_PLAN.md §9.8). Anyone signed in may read whether it's on and the
 * links (the product form needs the switch; the links are the company's own shop window). Sharing needs SHARE_PRODUCTS;
 * the switch, a link's name, its prices, its number and turning it off need MANAGE_COMPANY_PROFILE, like every switch.
 */
@RestController
@RequestMapping("/api/share")
@RequiredArgsConstructor
public class ShareController {

    private final ShareService shareService;

    public record OnRequest(boolean on) {}

    public record NameRequest(String name) {}

    @GetMapping("/settings")
    @PreAuthorize("isAuthenticated()")
    public ShareService.Settings settings() {
        return shareService.settings(TenantContext.get());
    }

    @PutMapping("/settings")
    @PreAuthorize("hasAuthority('MANAGE_COMPANY_PROFILE')")
    public ShareService.Settings setOn(@RequestBody OnRequest request) {
        return shareService.setOn(TenantContext.get(), request.on());
    }

    @PostMapping("/branches/{branchId}/catalogue")
    @PreAuthorize("hasAuthority('SHARE_PRODUCTS')")
    public ShareService.BranchLink share(@PathVariable UUID branchId, @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return shareService.share(TenantContext.get(), branchId, principal.getUserId());
    }

    @PutMapping("/branches/{branchId}/catalogue")
    @PreAuthorize("hasAuthority('MANAGE_COMPANY_PROFILE')")
    public ShareService.BranchLink change(@PathVariable UUID branchId, @RequestBody ShareService.LinkChange change) {
        return shareService.change(TenantContext.get(), branchId, change);
    }

    @PutMapping("/branches/{branchId}/catalogue/name")
    @PreAuthorize("hasAuthority('MANAGE_COMPANY_PROFILE')")
    public ShareService.BranchLink rename(@PathVariable UUID branchId, @RequestBody NameRequest request,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return shareService.rename(TenantContext.get(), branchId, request.name(), principal.getUserId());
    }

    @ExceptionHandler(ShareException.class)
    public ResponseEntity<ApiError> handle(ShareException exception) {
        return ResponseEntity.status(exception.status()).body(new ApiError(exception.getMessage()));
    }
}
