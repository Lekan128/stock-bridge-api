package com.procurepal_services.stock_bridge_api.product.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * <h2>V19: companyVendorId is gone; initialVendor replaces it</h2>
 * The old bare {@code companyVendorId} field assumed a product has at most one supplier - the
 * single-FK bottleneck MULTI_VENDOR_INVENTORY_DESIGN.md exists to remove. {@link #initialVendor}
 * is its replacement: optional, and when present it both links the new product to a supplier
 * from this company's OWN directory AND records the opening stock received from them, in one
 * screen - "full product form: name, SKU, base unit of measure, default packaging, then first
 * vendor + cost + quantity in the same screen (this IS the first ProductVendor row, not a
 * separate step)" (design doc section 7.1). When absent, product creation behaves exactly as
 * before V19: zero stock, no vendor - most buying companies logging their own napkin count
 * never fill this in, and nothing forces them to.
 *
 * <p>{@code companyVendorId} inside {@link InitialVendor} is resolved against the caller's OWN
 * tenant before it is stored, the same {@code CompanyVendorLookup} pattern
 * {@code ProductManagementService.resolveVendor}'s own javadoc warns is load-bearing - a vendor
 * id belonging to another company must be a field error, never a link.
 *
 * <h2>unitPrice is conditionally required, and not by an annotation</h2>
 * {@code @NotNull} does not appear on this field anymore, deliberately: whether a selling
 * price is required depends on WHO is calling, not on the shape of the request, and Bean
 * Validation cannot see that - it would need a lookup against {@code SellerDirectory} to know
 * whether this tenant is a buying company or a marketplace seller ({@code ClientType.VENDOR},
 * or the platform owner acting as one). That lookup already happens in
 * {@code ProductManagementService.create} to decide the initial moderation status, so the same
 * result answers this question too: a seller with no unitPrice is refused there
 * ({@code UnitPriceRequiredException}), while a buying company's unitPrice - if a stale client
 * still sends one - is silently discarded rather than stored, since a company has no selling
 * price for the field to mean.
 *
 * <h2>unitOfMeasure, packagingUnit and packagingSize: three fields, two independent axes</h2>
 * {@code unitOfMeasure} is what the product is fundamentally MEASURED in (a weight, volume,
 * length, or the generic "piece"); {@code packagingUnit} is how it is packaged/sold, if at
 * all (a Bag, Carton, Box); {@code packagingSize} says how many of {@code unitOfMeasure} one
 * {@code packagingUnit} holds. "A 50kg bag" is {@code unitOfMeasure="KG"},
 * {@code packagingUnit="BAG"}, {@code packagingSize=50} - all three together, not a bare
 * {@code unitOfMeasure="BAG"} with a count and no unit. Each is the CODE from the fixed
 * catalog in {@code product.unit.UnitOfMeasure} (e.g. {@code "KG"}, {@code "BAG"}), validated
 * with {@link com.procurepal_services.stock_bridge_api.product.unit.UnitOfMeasure#fromCode}
 * and stored as that code, not its display label - and role-checked: {@code unitOfMeasure}
 * must resolve to a {@code BASE}-role code, {@code packagingUnit} to a {@code PACKAGING}-role
 * one (see {@code product.unit.UnitOfMeasureRole}).
 *
 * <p>Two rules govern how the three combine, both enforced by the service layer rather than
 * Bean Validation (they are cross-field): {@code packagingUnit} and {@code packagingSize}
 * travel together - either both set or neither, never one alone - and whenever either is set,
 * {@code unitOfMeasure} must ALSO be set, since {@code packagingSize} is meaningless without
 * knowing what unit it is counting. {@code unitOfMeasure} alone, with no packaging, is fully
 * valid - a product sold loose, e.g. {@code unitOfMeasure="LITER"}. All three omitted is also
 * fine; nothing here is required. Open to EITHER tenant kind, unlike unitPrice - a buying
 * company logging its own stock benefits from a structured unit exactly as much as a seller
 * does.
 *
 * <h2>costPrice is gone - it is never a value a caller supplies</h2>
 * Per MULTI_VENDOR_INVENTORY_DESIGN.md section 5.3, {@code Product.costPrice} is a computed
 * weighted-average over purchase history (AVCO, same as Odoo/NetSuite), recalculated by
 * {@code StockManagementService.stockIn} on every stock-in - never a field a user types. A
 * bare {@code costPrice} argument here would have been redundant with {@link
 * InitialVendor#cost} at best (the weighted average of a starting quantity of 0 always
 * resolves to exactly the vendor's cost, so it was already silently overwritten whenever
 * {@code initialVendor} was present) and an unearned, unaudited number at worst (whenever it
 * was not). A product created with no {@code initialVendor} simply has no cost price at all
 * until its first real stock-in - the same "absent until purchased" state this field's
 * removal now makes the ONLY way to end up there.
 *
 * <h2>sku is conditionally required, and not by an annotation</h2>
 * {@code @NotBlank} does not appear on this field anymore, for the same reason it never
 * appeared on {@code unitPrice}: whether a SKU is required depends on a runtime tenant
 * setting ({@code ProductSkuSettingsService.isEnabled}), not on the shape of the request, and
 * Bean Validation cannot see that. {@code ProductManagementService.create} checks it: when
 * automatic SKU generation is on for the tenant, this field is ignored entirely (the server
 * generates and reserves the SKU itself - see {@code SkuGenerationService}); when it is off, a
 * blank value is rejected with {@code SkuRequiredException}, same as {@code @NotBlank} used to.
 */
public record CreateProductRequest(
        @NotBlank String name,
        String sku,
        String description,
        @DecimalMin(value = "0", inclusive = true) BigDecimal unitPrice,
        @Min(0) Integer lowStockThreshold,
        String unitOfMeasure,
        String packagingUnit,
        @DecimalMin(value = "0", inclusive = true) BigDecimal packagingSize,
        @Valid InitialVendor initialVendor,
        UUID categoryId,
        /** The barcode on the box (task 3.3). Optional, and unique per company where given. */
        @Size(max = 64) String barcode,
        /**
         * Which of the product's units {@code unitPrice} is per (V47) - "CARTON" for "5,000 a carton".
         * Absent is the stock unit, which is what every caller before it meant.
         */
        String unitPriceUnit,
        /** The product's own units, each with what one holds (UNITS_PLAN.md Part 1): "1 Derica = 0.6 kg". */
        java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
        /** Where stock-outs and counts start for this product (Part 2): a measure, a unit or a pack key. */
        String usedInUnit,
        /** The units a count of it opens in (V84), as unit keys. Absent or empty: its pack and its stock unit. */
        java.util.List<String> countIn,
        /**
         * Its suppliers, as many as are known, each with the pack it comes in from them and what it costs (owner,
         * 2026-11-10: "add multiple suppliers to a product at once"). The first is the preferred one. Nothing is
         * received: that's {@code openingStock}.
         */
        @Size(max = 20) java.util.List<@Valid SupplierLink> suppliers,
        /** What's on the shelf as it's added, and from which supplier if any - separate from the suppliers above. */
        @Valid OpeningStock openingStock,
        /**
         * Made here, not kept in stock (V90, selling till Step 4). Needs the company's "Sell things you make"; takes
         * no units, suppliers, opening stock or low-stock level.
         */
        Boolean madeHere,
        /** A made-here item's rough cost to make one. Optional. */
        @DecimalMin(value = "0", inclusive = true) BigDecimal estimatedCost,
        /**
         * Which branches it is for (V92): these, or every branch with {@code allBranches}. Absent: the only branch at
         * a one-branch company; every branch at a company with several (a caller from before branches were chosen).
         */
        java.util.List<UUID> branchIds,
        Boolean allBranches,
        /** V107: its own price at branches with their own prices, typed per {@code unitPriceUnit}; blank uses the main. */
        java.util.List<BranchPriceInput> branchPrices,
        /** "Add another like this" (GADGET_SELLERS_PLAN.md §5): with no photo sent, use this product's photo. */
        UUID photoFromProductId,
        /** Its group (V119), or none. */
        UUID groupId,
        /** "Show on shared catalogue" (V120); absent is on. */
        Boolean onCatalogue,
        /**
         * V123 (SELL_IN_UNITS_PLAN.md): the units it is sold in, as unit keys, the first what a sale opens in. Absent or
         * empty: every unit.
         */
        java.util.List<String> sellIn,
        /** V123: a price typed for one of a unit other than {@code unitPriceUnit}'s, by unit key; blank ones worked out. */
        java.util.Map<String, @DecimalMin(value = "0", inclusive = true) BigDecimal> unitPrices) {

    /** The shape before sell in (V123). */
    public CreateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold,
            String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, InitialVendor initialVendor,
            UUID categoryId, String barcode, String unitPriceUnit,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit, java.util.List<String> countIn, java.util.List<SupplierLink> suppliers,
            OpeningStock openingStock, Boolean madeHere, BigDecimal estimatedCost, java.util.List<UUID> branchIds,
            Boolean allBranches, java.util.List<BranchPriceInput> branchPrices, UUID photoFromProductId, UUID groupId,
            Boolean onCatalogue) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, countIn, suppliers, openingStock,
                madeHere, estimatedCost, branchIds, allBranches, branchPrices, photoFromProductId, groupId, onCatalogue,
                null, null);
    }

    /** The shape before Share products (V120). */
    public CreateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold,
            String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, InitialVendor initialVendor,
            UUID categoryId, String barcode, String unitPriceUnit,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit, java.util.List<String> countIn, java.util.List<SupplierLink> suppliers,
            OpeningStock openingStock, Boolean madeHere, BigDecimal estimatedCost, java.util.List<UUID> branchIds,
            Boolean allBranches, java.util.List<BranchPriceInput> branchPrices, UUID photoFromProductId, UUID groupId) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, countIn, suppliers, openingStock,
                madeHere, estimatedCost, branchIds, allBranches, branchPrices, photoFromProductId, groupId, null);
    }

    public CreateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold,
            String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, InitialVendor initialVendor,
            UUID categoryId, String barcode, String unitPriceUnit,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit, java.util.List<String> countIn, java.util.List<SupplierLink> suppliers,
            OpeningStock openingStock, Boolean madeHere, BigDecimal estimatedCost, java.util.List<UUID> branchIds,
            Boolean allBranches, java.util.List<BranchPriceInput> branchPrices) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, countIn, suppliers, openingStock,
                madeHere, estimatedCost, branchIds, allBranches, branchPrices, null, null);
    }

    public CreateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold,
            String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, InitialVendor initialVendor,
            UUID categoryId, String barcode, String unitPriceUnit,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit, java.util.List<String> countIn, java.util.List<SupplierLink> suppliers,
            OpeningStock openingStock, Boolean madeHere, BigDecimal estimatedCost, java.util.List<UUID> branchIds,
            Boolean allBranches, java.util.List<BranchPriceInput> branchPrices, UUID photoFromProductId) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, countIn, suppliers, openingStock,
                madeHere, estimatedCost, branchIds, allBranches, branchPrices, photoFromProductId, null);
    }

    /** One branch's own price for this product (V107, BRANCH_PRICES_PLAN.md); a null price uses the main price. */
    public record BranchPriceInput(@jakarta.validation.constraints.NotNull UUID branchId,
            @DecimalMin(value = "0", inclusive = true) BigDecimal price,
            /** V123: its own prices per unit at this branch, by unit key; absent leaves them, empty takes them off. */
            java.util.Map<String, @DecimalMin(value = "0", inclusive = true) BigDecimal> unitPrices) {

        /** Before a price per unit (V123). */
        public BranchPriceInput(UUID branchId, BigDecimal price) {
            this(branchId, price, null);
        }
    }

    /** The shape before prices per branch (V107). */
    public CreateProductRequest(
            String name, String sku, String description, BigDecimal unitPrice, Integer lowStockThreshold,
            String unitOfMeasure, String packagingUnit, BigDecimal packagingSize, InitialVendor initialVendor,
            UUID categoryId, String barcode, String unitPriceUnit,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit, java.util.List<String> countIn, java.util.List<SupplierLink> suppliers,
            OpeningStock openingStock, Boolean madeHere, BigDecimal estimatedCost, java.util.List<UUID> branchIds,
            Boolean allBranches) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, countIn, suppliers, openingStock,
                madeHere, estimatedCost, branchIds, allBranches, null);
    }

    /** The shape before a product's branches (V92). */
    public CreateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            InitialVendor initialVendor,
            UUID categoryId,
            String barcode,
            String unitPriceUnit,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit,
            java.util.List<String> countIn,
            java.util.List<SupplierLink> suppliers,
            OpeningStock openingStock,
            Boolean madeHere,
            BigDecimal estimatedCost) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, countIn, suppliers, openingStock,
                madeHere, estimatedCost, null, null);
    }

    /** The shape before made-here items (V90). */
    public CreateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            InitialVendor initialVendor,
            UUID categoryId,
            String barcode,
            String unitPriceUnit,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit,
            java.util.List<String> countIn,
            java.util.List<SupplierLink> suppliers,
            OpeningStock openingStock) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, countIn, suppliers, openingStock,
                (Boolean) null, (BigDecimal) null);
    }

    /** The same product, for every branch (V92) - the demo's, sold at both of its branches. */
    public CreateProductRequest forAllBranches() {
        return new CreateProductRequest(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit,
                packagingSize, initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, countIn, suppliers,
                openingStock, madeHere, estimatedCost, null, true);
    }

    public boolean isMadeHere() {
        return Boolean.TRUE.equals(madeHere);
    }

    /** One supplier of the product: its pack from them, and its price per stock unit, both optional. */
    public record SupplierLink(
            @NotNull UUID companyVendorId,
            String vendorSku,
            @DecimalMin(value = "0", inclusive = true) BigDecimal cost,
            String packagingUnit,
            @DecimalMin(value = "0", inclusive = true) BigDecimal packagingSize) {
    }

    /**
     * Stock on the shelf as the product is added, in the stock unit. {@code companyVendorId} says who it was bought
     * from (one of the suppliers above, whose pack and price it takes); absent, from nobody named.
     */
    public record OpeningStock(@NotNull @Positive BigDecimal quantity, UUID companyVendorId, UUID branchId) {
    }

    /** The shape before several suppliers at once (2026-11-10). */
    public CreateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            InitialVendor initialVendor,
            UUID categoryId,
            String barcode,
            String unitPriceUnit,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit,
            java.util.List<String> countIn) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, countIn, null, null);
    }

    /** The shape before the count units (V84). */
    public CreateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            InitialVendor initialVendor,
            UUID categoryId,
            String barcode,
            String unitPriceUnit,
            java.util.List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
            String usedInUnit) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, measures, usedInUnit, null);
    }

    /** The shape before a product's own units (V82). */
    public CreateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            InitialVendor initialVendor,
            UUID categoryId,
            String barcode,
            String unitPriceUnit) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, unitPriceUnit, null, null, null);
    }

    /** The shape before the price unit (V47) - a price per stock unit. */
    public CreateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            InitialVendor initialVendor,
            UUID categoryId,
            String barcode) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, barcode, null);
    }

    /** The shape before the barcode (task 3.3). */
    public CreateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            InitialVendor initialVendor,
            UUID categoryId) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, categoryId, null);
    }

    /** The shape before company categories (V32) - no category. */
    public CreateProductRequest(
            String name,
            String sku,
            String description,
            BigDecimal unitPrice,
            Integer lowStockThreshold,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize,
            InitialVendor initialVendor) {
        this(name, sku, description, unitPrice, lowStockThreshold, unitOfMeasure, packagingUnit, packagingSize,
                initialVendor, null);
    }

    /**
     * The product's first supplier line, filled in on the same screen as the product itself -
     * see the class javadoc. {@code quantity} is in base units of the product's own {@code
     * unitOfMeasure} (no separate {@code unit} toggle here, unlike {@code StockInRequest}: this
     * form is filling in the product's OWN base unit at the same time, so there is no
     * already-configured packaging unit yet to enter the quantity in). {@code packagingUnit}/
     * {@code packagingSize} describe THIS delivery and also seed the vendor line's own
     * defaults - see {@code ProductVendorService.findOrCreateForReceipt}.
     */
    public record InitialVendor(
            @NotNull UUID companyVendorId,
            String vendorSku,
            @NotNull @DecimalMin(value = "0", inclusive = true) BigDecimal cost,
            @NotNull @Positive Integer quantity,
            String packagingUnit,
            @DecimalMin(value = "0", inclusive = true) BigDecimal packagingSize,
            // Multiple branches (V52): where the opening stock is. Absent means the company's only
            // branch, or the one branch the person works at.
            UUID branchId) {

        /** The shape before {@code branchId} (multiple branches, Phase 1). */
        public InitialVendor(
                UUID companyVendorId,
                String vendorSku,
                BigDecimal cost,
                Integer quantity,
                String packagingUnit,
                BigDecimal packagingSize) {
            this(companyVendorId, vendorSku, cost, quantity, packagingUnit, packagingSize, null);
        }
    }
}
