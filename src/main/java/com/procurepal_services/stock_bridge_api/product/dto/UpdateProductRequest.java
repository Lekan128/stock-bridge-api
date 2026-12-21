package com.procurepal_services.stock_bridge_api.product.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * All fields optional/nullable - only non-null ones are applied. removeImage
 * lets a caller clear image_url without providing a replacement file; it's
 * ignored if a new image file part is also present (the new upload wins).
 *
 * <h2>V19: no companyVendorId/clearCompanyVendor here any more</h2>
 * Both existed only because a product had at most one supplier, via the single {@code
 * company_vendor_id} FK this whole feature removed - see
 * MULTI_VENDOR_INVENTORY_DESIGN.md section 5.1. Managing a product's suppliers - adding one,
 * editing a line's cost/packaging, toggling which is preferred - is no longer a product-edit
 * concern at all; it lives at {@code GET/PATCH /api/products/{id}/vendors[/{vendorId}]}
 * ({@code companyvendor.ProductVendorService}). {@code unitOfMeasure} also gained a NEW
 * cross-field rule here - see below - now that the base unit can no longer be silently changed
 * out from under a product's history.
 *
 * <h2>unitOfMeasure is immutable once the product has any StockMovement</h2>
 * A non-null {@code unitOfMeasure} in this request is rejected with {@code
 * UnitOfMeasureImmutableException} if the product already has recorded stock movements - see
 * {@code Product.unitOfMeasure}'s own javadoc for why. {@code packagingUnit}/{@code
 * packagingSize} are unaffected and stay editable any time.
 *
 * <h2>unitPrice: patch semantics, but a seller may never end up with none</h2>
 * A non-null unitPrice is applied exactly like every other patch field here - but for a
 * SELLER's product ({@code ClientType.VENDOR}, or the platform owner acting as one),
 * {@code ProductManagementService.update} then checks the RESULTING row: if it is a seller's
 * product and {@code unitPrice} is still null after this update - whether because the row
 * already had none and this request did not supply one, or because it never had one to begin
 * with - that fails with {@code UnitPriceRequiredException}. A non-seller's unitPrice, if a
 * stale client still sends one, is discarded rather than applied or rejected; see
 * {@link CreateProductRequest} for the full reasoning, which applies here unchanged.
 *
 * <h2>unitOfMeasure, packagingUnit, packagingSize: patch semantics, checked on the result</h2>
 * Same non-null-is-applied rule as every other field here, and the same three-field model as
 * {@link CreateProductRequest}: {@code unitOfMeasure} is what the product is measured in,
 * {@code packagingUnit}/{@code packagingSize} say how it is packaged and how much one package
 * holds. Both cross-field rules are checked against the RESULTING state after whichever of the
 * three this request supplies is applied - not the request in isolation - which is what makes
 * them correct for this DTO's patch semantics: a request supplying only one field of a pair is
 * fine as long as the product already carries the other from before.
 *
 * <ul>
 *   <li>{@code packagingUnit} and {@code packagingSize} must end up both set or both unset.
 *       Sending a blank {@code packagingUnit} clears it to null (matching how brand and unit
 *       of measure have always behaved on the marketplace-details route), so clearing a
 *       previously-paired packaging unit without also clearing its size runs straight into
 *       this check.</li>
 *   <li>Whenever the resulting {@code packagingUnit}/{@code packagingSize} are set,
 *       {@code unitOfMeasure} must also be non-null in the resulting state - clearing
 *       {@code unitOfMeasure} while packaging is still in place from before is rejected the
 *       same way as never having set a {@code unitOfMeasure} at all.</li>
 * </ul>
 *
 * <h2>costPrice is gone - it can never be patched directly</h2>
 * Same reasoning as {@link CreateProductRequest}'s own removal, applied to the patch side:
 * per MULTI_VENDOR_INVENTORY_DESIGN.md section 5.3, {@code costPrice} is purely derived, a
 * weighted-average {@code StockManagementService.stockIn} recalculates on every stock-in from
 * a vendor - not a value this DTO's usual "non-null is applied" patch semantics may ever move.
 * Letting an update silently clobber it would erase the ledger's weighted average with no
 * ledger entry and no audit trail, exactly the loophole this removal closes.
 */
public record UpdateProductRequest(
        String name,
        String sku,
        String description,
        @DecimalMin(value = "0", inclusive = true) BigDecimal unitPrice,
        @Min(0) Integer lowStockThreshold,
        Boolean active,
        Boolean removeImage,
        String unitOfMeasure,
        String packagingUnit,
        @DecimalMin(value = "0", inclusive = true) BigDecimal packagingSize,
        UUID categoryId,
        Boolean clearCategory,
        /** The barcode on the box (task 3.3). Absent leaves it alone; blank clears it. */
        @Size(max = 64) String barcode,
        /** Which of the product's units {@code unitPrice} is per (V47); absent is the stock unit. */
        String unitPriceUnit,
        /**
         * True takes the selling price off (V47) - a company that no longer sells this product. A
         * marketplace seller's price can never be taken off; the request is refused for them.
         */
        Boolean clearUnitPrice,
        /**
         * The product's own units, the whole list (UNITS_PLAN.md Part 1-3); absent leaves them as they are. One left
         * out that has been used is hidden rather than removed, so what was typed in it still reads.
         */
        java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
        /** Where stock-outs and counts start for this product (Part 2): a measure, a unit or a pack key. Blank clears. */
        String usedInUnit,
        /** The units a count of it opens in (V84), the whole list; absent leaves them, empty goes back to the default. */
        java.util.List<String> countIn,
        /** A made-here item's rough cost to make one (V90); absent leaves it, with {@code clearEstimatedCost} to take it off. */
        @DecimalMin(value = "0", inclusive = true) BigDecimal estimatedCost,
        Boolean clearEstimatedCost,
        /** Which branches it is for (V92): absent leaves them; {@code allBranches} true is every branch. */
        java.util.List<UUID> branchIds,
        Boolean allBranches,
        /**
         * V107: its own price at these branches, typed per {@code unitPriceUnit}; a null price takes the branch back to
         * the main price. Absent leaves every branch's as it is.
         */
        java.util.List<CreateProductRequest.BranchPriceInput> branchPrices,
        /** Its group (V119); clearGroup takes it out of its group. Both absent: left as it is. */
        UUID groupId,
        Boolean clearGroup,
        /** "Show on shared catalogue" (V120); absent leaves it. */
        Boolean onCatalogue,
        /**
         * V123 (SELL_IN_UNITS_PLAN.md): the units it is sold in, the whole list, the first what a sale opens in. Absent
         * leaves them; empty is every unit again.
         */
        java.util.List<String> sellIn,
        /**
         * V123: a price typed for one of a unit other than {@code unitPriceUnit}'s, the whole map; absent leaves them,
         * empty takes them all off (worked out from the main price again).
         */
        java.util.Map<String, @DecimalMin(value = "0", inclusive = true) BigDecimal> unitPrices) {

    /** The shape before sell in (V123). */
    public UpdateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold, Boolean active,
            Boolean removeImage, String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, UUID categoryId,
            Boolean clearCategory, String barcode, String unitPriceUnit, Boolean clearUnitPrice,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures, String usedInUnit,
            java.util.List<String> countIn, BigDecimal estimatedCost, Boolean clearEstimatedCost,
            java.util.List<UUID> branchIds, Boolean allBranches,
            java.util.List<CreateProductRequest.BranchPriceInput> branchPrices, UUID groupId, Boolean clearGroup,
            Boolean onCatalogue) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure, packagingUnit,
                packagingSize, categoryId, clearCategory, barcode, unitPriceUnit, clearUnitPrice, measures, usedInUnit,
                countIn, estimatedCost, clearEstimatedCost, branchIds, allBranches, branchPrices, groupId, clearGroup,
                onCatalogue, null, null);
    }

    /** The shape before Share products (V120). */
    public UpdateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold, Boolean active,
            Boolean removeImage, String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, UUID categoryId,
            Boolean clearCategory, String barcode, String unitPriceUnit, Boolean clearUnitPrice,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures, String usedInUnit,
            java.util.List<String> countIn, BigDecimal estimatedCost, Boolean clearEstimatedCost,
            java.util.List<UUID> branchIds, Boolean allBranches,
            java.util.List<CreateProductRequest.BranchPriceInput> branchPrices, UUID groupId, Boolean clearGroup) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure, packagingUnit,
                packagingSize, categoryId, clearCategory, barcode, unitPriceUnit, clearUnitPrice, measures, usedInUnit,
                countIn, estimatedCost, clearEstimatedCost, branchIds, allBranches, branchPrices, groupId, clearGroup, null);
    }

    /** The shape before groups (V119). */
    public UpdateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold, Boolean active,
            Boolean removeImage, String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, UUID categoryId,
            Boolean clearCategory, String barcode, String unitPriceUnit, Boolean clearUnitPrice,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures, String usedInUnit,
            java.util.List<String> countIn, BigDecimal estimatedCost, Boolean clearEstimatedCost,
            java.util.List<UUID> branchIds, Boolean allBranches,
            java.util.List<CreateProductRequest.BranchPriceInput> branchPrices) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure, packagingUnit,
                packagingSize, categoryId, clearCategory, barcode, unitPriceUnit, clearUnitPrice, measures, usedInUnit,
                countIn, estimatedCost, clearEstimatedCost, branchIds, allBranches, branchPrices, null, null);
    }

    /** The shape before prices per branch (V107). */
    public UpdateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold, Boolean active,
            Boolean removeImage, String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, UUID categoryId,
            Boolean clearCategory, String barcode, String unitPriceUnit, Boolean clearUnitPrice,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures, String usedInUnit,
            java.util.List<String> countIn, BigDecimal estimatedCost, Boolean clearEstimatedCost,
            java.util.List<UUID> branchIds, Boolean allBranches) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure, packagingUnit,
                packagingSize, categoryId, clearCategory, barcode, unitPriceUnit, clearUnitPrice, measures, usedInUnit,
                countIn, estimatedCost, clearEstimatedCost, branchIds, allBranches, null);
    }

    /** The shape before a product's branches (V92). */
    public UpdateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold, Boolean active,
            Boolean removeImage, String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, UUID categoryId,
            Boolean clearCategory, String barcode, String unitPriceUnit, Boolean clearUnitPrice,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures, String usedInUnit,
            java.util.List<String> countIn, BigDecimal estimatedCost, Boolean clearEstimatedCost) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure, packagingUnit,
                packagingSize, categoryId, clearCategory, barcode, unitPriceUnit, clearUnitPrice, measures, usedInUnit,
                countIn, estimatedCost, clearEstimatedCost, null, null);
    }

    /** The shape before made-here items (V90). */
    public UpdateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            Boolean active,
            Boolean removeImage,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            UUID categoryId,
            Boolean clearCategory,
            String barcode,
            String unitPriceUnit,
            Boolean clearUnitPrice,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit,
            java.util.List<String> countIn) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure, packagingUnit,
                packagingSize, categoryId, clearCategory, barcode, unitPriceUnit, clearUnitPrice, measures, usedInUnit,
                countIn, (BigDecimal) null, (Boolean) null);
    }

    /** The shape before the count units (V84). */
    public UpdateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            Boolean active,
            Boolean removeImage,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            UUID categoryId,
            Boolean clearCategory,
            String barcode,
            String unitPriceUnit,
            Boolean clearUnitPrice,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure,
                packagingUnit, packagingSize, categoryId, clearCategory, barcode, unitPriceUnit, clearUnitPrice,
                measures, usedInUnit, null);
    }

    /** The shape before a product's own units (V82). */
    public UpdateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            Boolean active,
            Boolean removeImage,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            UUID categoryId,
            Boolean clearCategory,
            String barcode,
            String unitPriceUnit,
            Boolean clearUnitPrice) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure,
                packagingUnit, packagingSize, categoryId, clearCategory, barcode, unitPriceUnit, clearUnitPrice, null,
                null);
    }

    /** The shape before the price unit (V47) - a price per stock unit, never cleared. */
    public UpdateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            Boolean active,
            Boolean removeImage,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            UUID categoryId,
            Boolean clearCategory,
            String barcode) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure,
                packagingUnit, packagingSize, categoryId, clearCategory, barcode, null, null);
    }

    /** The shape before the barcode (task 3.3) - leaves it as it is. */
    public UpdateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            Boolean active,
            Boolean removeImage,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            UUID categoryId,
            Boolean clearCategory) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure,
                packagingUnit, packagingSize, categoryId, clearCategory, null);
    }

    /** The shape before company categories (V32) - leaves the category as it is. */
    public UpdateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            Boolean active,
            Boolean removeImage,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize) {
        this(name, sku, description, unitPrice, lowStockThreshold, active, removeImage, unitOfMeasure,
                packagingUnit, packagingSize, null, null, null);
    }
}
