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
    private final SharedLinkService sharedLinkService;

    public record PreviewRequest(UUID branchId, java.util.List<UUID> productIds) {}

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

    // ------------------------------------------------------------------------------------------------ picked products

    @PostMapping("/links/preview")
    @PreAuthorize("hasAuthority('SHARE_PRODUCTS')")
    public java.util.List<SharedLinkService.Item> preview(@RequestBody PreviewRequest request,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return sharedLinkService.preview(TenantContext.get(), request.branchId(),
                request.productIds() == null ? java.util.List.of() : request.productIds(), principal.getUserId());
    }

    @PostMapping("/links")
    @PreAuthorize("hasAuthority('SHARE_PRODUCTS')")
    public SharedLinkService.LinkDetail create(@RequestBody SharedLinkService.LinkInput input,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return sharedLinkService.create(TenantContext.get(), input, principal.getUserId(), mayPrice(principal));
    }

    /** Links still working at a branch (or every branch the person sees); {@code q} finds them by name. */
    @GetMapping("/links")
    @PreAuthorize("hasAuthority('SHARE_PRODUCTS')")
    public java.util.List<SharedLinkService.LinkSummary> working(@org.springframework.web.bind.annotation.RequestParam(required = false) UUID branchId,
            @org.springframework.web.bind.annotation.RequestParam(required = false) String q,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return sharedLinkService.working(TenantContext.get(), branchId, q, principal.getUserId());
    }

    @GetMapping("/links/{id}")
    @PreAuthorize("hasAuthority('SHARE_PRODUCTS')")
    public SharedLinkService.LinkDetail detail(@PathVariable UUID id, @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return sharedLinkService.detail(TenantContext.get(), id, principal.getUserId());
    }

    @PutMapping("/links/{id}")
    @PreAuthorize("hasAuthority('SHARE_PRODUCTS')")
    public SharedLinkService.LinkDetail change(@PathVariable UUID id, @RequestBody SharedLinkService.LinkInput input,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return sharedLinkService.change(TenantContext.get(), id, input, principal.getUserId(), mayPrice(principal));
    }

    @PostMapping("/links/{id}/end")
    @PreAuthorize("hasAuthority('SHARE_PRODUCTS')")
    public ResponseEntity<Void> end(@PathVariable UUID id, @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        sharedLinkService.end(TenantContext.get(), id, principal.getUserId());
        return ResponseEntity.noContent().build();
    }

    /** Prices typed for a link need Change selling prices (§9.8); without it the link shows today's prices. */
    private static boolean mayPrice(AuthenticatedUserPrincipal principal) {
        return principal.getAuthorities().stream().anyMatch(authority -> "CHANGE_SELLING_PRICES".equals(authority.getAuthority()));
    }

    @ExceptionHandler(ShareException.class)
    public ResponseEntity<ApiError> handle(ShareException exception) {
        return ResponseEntity.status(exception.status()).body(new ApiError(exception.getMessage()));
    }
}
