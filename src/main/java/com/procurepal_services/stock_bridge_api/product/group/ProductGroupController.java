package com.procurepal_services.stock_bridge_api.product.group;

import com.procurepal_services.stock_bridge_api.auth.ApiError;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductGroupRequest;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductGroupResponse;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductPlacement;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductGroupSettings;
import com.procurepal_services.stock_bridge_api.tenant.TenantContext;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Product groups (V119): reading needs VIEW_PRODUCTS, changing them MANAGE_PRODUCTS, the switch MANAGE_COMPANY_PROFILE. */
@RestController
@RequestMapping("/api/product-groups")
@RequiredArgsConstructor
public class ProductGroupController {

    private final ProductGroupService productGroupService;

    @GetMapping("/settings")
    @PreAuthorize("hasAuthority('VIEW_PRODUCTS') or hasAuthority('MANAGE_COMPANY_PROFILE')")
    public ProductGroupSettings settings() {
        return new ProductGroupSettings(productGroupService.isOn(TenantContext.get()));
    }

    @PutMapping("/settings")
    @PreAuthorize("hasAuthority('MANAGE_COMPANY_PROFILE')")
    public ProductGroupSettings updateSettings(@RequestBody ProductGroupSettings request) {
        return new ProductGroupSettings(productGroupService.setOn(request.on()));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('VIEW_PRODUCTS')")
    public List<ProductGroupResponse> list() {
        return productGroupService.list();
    }

    @PostMapping
    @PreAuthorize("hasAuthority('MANAGE_PRODUCTS')")
    public ResponseEntity<ProductGroupResponse> create(@Valid @RequestBody ProductGroupRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(productGroupService.create(request.name()));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('MANAGE_PRODUCTS')")
    public ProductGroupResponse rename(@PathVariable UUID id, @Valid @RequestBody ProductGroupRequest request) {
        return productGroupService.rename(id, request.name());
    }

    /** Every product of this group into another; this one is then removed. */
    @PostMapping("/{id}/move-to/{targetId}")
    @PreAuthorize("hasAuthority('MANAGE_PRODUCTS')")
    public ProductGroupResponse moveTo(@PathVariable UUID id, @PathVariable UUID targetId) {
        return productGroupService.moveTo(id, targetId);
    }

    /** What's in this group: tapping a group on Settings › Groups. */
    @GetMapping("/{id}/products")
    @PreAuthorize("hasAuthority('VIEW_PRODUCTS')")
    public List<ProductPlacement.Member> products(@PathVariable UUID id) {
        return productGroupService.products(id);
    }

    /** Ticked products into this group (§9.10); each leaves the group it was in. */
    @PostMapping("/{id}/products")
    @PreAuthorize("hasAuthority('MANAGE_PRODUCTS')")
    public ProductPlacement.Placed place(@PathVariable UUID id, @RequestBody ProductPlacement request) {
        return productGroupService.place(id, request.productIds());
    }

    /** Which of these products are in a group now (POST: the list can be long). */
    @PostMapping("/of-products")
    @PreAuthorize("hasAuthority('VIEW_PRODUCTS')")
    public List<ProductPlacement.InGroup> groupsOf(@RequestBody ProductPlacement request) {
        return productGroupService.groupsOf(request.productIds());
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('MANAGE_PRODUCTS')")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        productGroupService.delete(id);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(ProductGroupException.class)
    public ResponseEntity<ApiError> handle(ProductGroupException ex) {
        return ResponseEntity.status(ex.status()).body(new ApiError(ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleValidation(MethodArgumentNotValidException ex) {
        return ResponseEntity.badRequest().body(new ApiError("A group needs a name of up to 80 characters."));
    }
}
