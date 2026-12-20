package com.procurepal_services.stock_bridge_api.product.dto;

import com.procurepal_services.stock_bridge_api.branch.dto.BranchFigure;
import com.procurepal_services.stock_bridge_api.entity.Product;
import com.procurepal_services.stock_bridge_api.product.StockStatus;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOption;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOptions;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record ProductResponse(
        UUID id,
        String name,
        String sku,
        // Task 3.3: the barcode on the box, when the product has one.
        String barcode,
        String description,
        BigDecimal unitPrice,
        BigDecimal costPrice,
        BigDecimal quantityOnHand,
        // Bought from the marketplace and paid for, but not yet confirmed as received - so it is
        // NOT part of quantityOnHand and must never be presented as usable stock. It becomes
        // on-hand only when the buyer marks the order received, which writes a real IN movement.
        int incomingQuantity,
        // Task 3.1: how much of this is on an OPEN expected delivery and has not arrived yet,
        // counted in the unit each expectation was written in. Deliberately NOT added to
        // incomingQuantity above: that one is paid for through the marketplace and settled, this
        // one is a promise a supplier made on the phone. Null unless the caller asked for it -
        // only the list and the product page pay for the extra query.
        BigDecimal expectedQuantity,
        // The ProcurePal catalog product this row was created from, when it was created by a
        // marketplace purchase rather than by hand. Null for anything the tenant added themselves.
        UUID sourceProductId,
        // V19: replaces companyVendorId/companyVendorName/companyVendorKind, which assumed a
        // product has at most one supplier - the bottleneck this whole feature removes. A
        // product may now have any number of ProductVendor lines (see that entity and
        // MULTI_VENDOR_INVENTORY_DESIGN.md section 5.1); this is only the NAME of whichever one
        // is currently preferred (Product.getPreferredVendor()), denormalised onto the response
        // the same way the old companyVendorName was, so a product list can show "from Ada
        // Millers" without a second request per row. Null when the product has no vendors at
        // all. The full vendor list, with cost/packaging/quantity per line, lives at
        // GET /api/products/{id}/vendors - this field is a display convenience, not a
        // replacement for that endpoint.
        String preferredVendorName,
        Integer lowStockThreshold,
        // brand is READ-ONLY here: /api/products has never written it and still does not - a
        // seller sets it through the marketplace-details route (their own at
        // /api/vendor/catalogue/**, ProcurePal's at /api/marketplace/admin/**), which is
        // where the moderation re-trigger for it lives. It is reported here because the
        // product FORM is one screen: a vendor editing a listing has to see the brand they
        // already have before deciding whether to change it, and the alternative was a
        // second fetch of the catalogue page to render one text box. Null on most rows and
        // permanently so for a buying company's private stock, which has no brand at all.
        //
        // unitOfMeasure, packagingUnit and packagingSize are WRITABLE here (create/update all
        // apply them) - unlike brand, they moved onto this same request rather than staying on
        // the marketplace-details route, open to a buying company's own stock exactly as much
        // as a seller's listing. unitOfMeasure is what the product is measured in;
        // packagingUnit/packagingSize say how it is packaged and how much one package holds -
        // e.g. unitOfMeasure=KG, packagingUnit=BAG, packagingSize=50 is "a 50kg bag". See
        // ProductManagementService and UnitOfMeasure/UnitOfMeasureRole.
        String brand,
        String unitOfMeasure,
        String packagingUnit,
        BigDecimal packagingSize,
        String imageUrl,
        // V21 / UNIT_UX_CONTRACT.md section 2.3: the closed list of units a quantity for THIS
        // product may be entered in - its stock unit, its own pack, and the same-category base
        // units that have a static conversion factor. Steps 1, 2 and 4 of the contract's
        // algorithm; no supplier pack, which is what ProductVendorResponse.unitOptions adds once
        // a supplier has been chosen.
        //
        // Every quantity entry point draws its options from here and from nothing else - the
        // stock-in and stock-out toggles, the import review grid's "counted in" cell, both
        // spreadsheets' validation. That is contract non-negotiable 1 ("no quantity field
        // anywhere offers a unit with no conversion factor") made structural rather than
        // remembered: the old modals each built their own ~30-code list, the service accepted
        // two of them, and picking any of the other twenty-eight was a guaranteed 400
        // (UNIT_UX_REMEDIATION_PLAN.md section 3, P1-1). There is now one list and the server
        // owns it.
        //
        // Never null and never empty: a product with no unitOfMeasure at all - the pre-V17 row
        // that never got one - still gets a single-entry set labelled "units", because a form
        // has to render something and "nothing to count in" is not a state a picker can show.
        // Computed from fields already on the entity, so a page of products costs no extra
        // query. See UnitOptions for the algorithm, in its one place.
        List<UnitOption> unitOptions,
        boolean active,
        boolean isLowStock,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        List<String> warnings,
        // True when this product's own pack (above) is one of more than one distinct
        // (container, size) shape in play for it - its own plus every one of its vendors'
        // `ProductVendorPack` rows (MULTI_PACK_PER_VENDOR_DESIGN.md section 4.1). A product's
        // own pack stays deliberately singular by design (that design's section 3), but a reader
        // of THIS field alone has no way to tell "the only pack" from "the default among several,
        // the rest living on the Vendors tab" - which is exactly the ambiguity a product page
        // surfaced (the Apple/Carrot review, 2026-09-06). False, never null, for a product with
        // no pack of its own: the field the caller would annotate with it does not render either.
        boolean hasMultiplePacks,
        // The company's own category (V32), or null when uncategorised.
        UUID categoryId,
        String categoryName,
        // V47: the selling price exactly as typed and the unit it is per ("5,000" per "CARTON"),
        // when that was not the stock unit. A sale in that unit pre-fills from it; unitPrice above
        // stays the per-stock-unit figure. Absent when the price was typed per stock unit.
        BigDecimal unitPriceEntered,
        String unitPriceEnteredUnit,
        // Multiple branches (V52): the product page's "At other branches" (MULTI_BRANCH_UX_PLAN.md
        // section 5.9) - each branch the person sees. quantityOnHand above stays the company's.
        // Absent at a one-branch company and on every response but the product page.
        List<BranchFigure> branchStock,
        // Areas inside a branch (V60, STOCK_AREAS_PART_1.md): "Store 30 · Kitchen 6" - each open area that
        // keeps stock, at each branch the person sees that has more than one. Absent otherwise.
        List<com.procurepal_services.stock_bridge_api.branch.dto.AreaFigure> areaStock,
        // UNITS_PLAN.md Part 1-2 (V82): the product's own units ("1 Derica = 0.6 kg"), hidden ones flagged, and
        // where a stock-out or count starts for it. unitOptions above already offers the visible measures.
        List<com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure> measures,
        String usedInUnit,
        // V84: the units a count of it opens in, as unit keys. Empty: its pack and its stock unit.
        List<String> countIn,
        // V123 (SELL_IN_UNITS_PLAN.md): the units it is sold in, as unit keys, the first what a sale opens in (empty:
        // every unit); and a price typed for one of a unit other than the main price's, by unit key.
        List<String> sellIn,
        java.util.Map<String, BigDecimal> unitPrices,
        // V90 (selling till Step 4): made here, not kept in stock - and its rough cost to make one.
        boolean madeHere,
        BigDecimal estimatedCost,
        // V92: which branches it is for - all of them, or these. Filled where the caller knows them; absent otherwise.
        boolean forAllBranches,
        List<UUID> forBranchIds,
        // V107: its own price in each set of branch prices that has one (BRANCH_PRICES_PLAN.md); absent otherwise. A
        // branch whose set isn't here uses unitPrice, the main price.
        List<com.procurepal_services.stock_bridge_api.selling.BranchPriceService.ListPrice> branchPrices,
        // V119: its group (the same product in other sizes or colours); absent when on its own.
        UUID groupId,
        String groupName,
        // V120: shown on the branch's shared catalogue (true unless the product is kept off it).
        boolean onCatalogue) {

    /** The same product with its own prices at branches (V107); null or empty leaves it absent. */
    public ProductResponse withBranchPrices(List<com.procurepal_services.stock_bridge_api.selling.BranchPriceService.ListPrice> prices) {
        return new ProductResponse(id, name, sku, barcode, description, unitPrice, costPrice, quantityOnHand, incomingQuantity,
                expectedQuantity, sourceProductId, preferredVendorName, lowStockThreshold, brand, unitOfMeasure, packagingUnit,
                packagingSize, imageUrl, unitOptions, active, isLowStock, createdAt, updatedAt, warnings, hasMultiplePacks,
                categoryId, categoryName, unitPriceEntered, unitPriceEnteredUnit, branchStock, areaStock, measures, usedInUnit,
                countIn, sellIn, unitPrices, madeHere, estimatedCost, forAllBranches, forBranchIds, prices == null || prices.isEmpty() ? null : prices, groupId, groupName, onCatalogue);
    }

    /** The same product, saying which branches it is for (V92). */
    public ProductResponse withBranches(List<UUID> branches) {
        return new ProductResponse(id, name, sku, barcode, description, unitPrice, costPrice, quantityOnHand, incomingQuantity,
                expectedQuantity, sourceProductId, preferredVendorName, lowStockThreshold, brand, unitOfMeasure, packagingUnit,
                packagingSize, imageUrl, unitOptions, active, isLowStock, createdAt, updatedAt, warnings, hasMultiplePacks,
                categoryId, categoryName, unitPriceEntered, unitPriceEnteredUnit, branchStock, areaStock, measures, usedInUnit,
                countIn, sellIn, unitPrices, madeHere, estimatedCost, forAllBranches, branches, branchPrices, groupId, groupName, onCatalogue);
    }

    /**
     * The no-vendor-info overload. Deliberately does NOT touch {@code product.getVendors()}/
     * {@code getPreferredVendor()} - that association is LAZY (see {@code Product.vendors}'
     * javadoc), and calling it here unconditionally would turn every list-of-products response
     * into an N+1 the moment anyone iterates a page and maps each row through this method. Use
     * {@link #from(Product, String, List)} when the caller has already resolved the preferred
     * vendor's name some other way (a targeted or batched query - see
     * {@code ProductManagementService.list}/{@code .get} for the two patterns).
     *
     * <p>{@code hasMultiplePacks} is always {@code false} through every overload below except
     * {@link #from(Product, String, List, boolean)} for the same N+1 reason: it takes a query
     * against {@code product_vendor_packs} to know, so only a caller that has already run
     * {@code ProductManagementService}'s batched or single-product check may report it truthfully.
     * A product fresh off a create/update, or reported back from a stock mutation, cannot yet
     * have more than one vendor pack in any real workflow, so {@code false} here is accurate, not
     * merely a placeholder.
     */
    public static ProductResponse from(Product product) {
        return from(product, null, null);
    }

    public static ProductResponse from(Product product, List<String> warnings) {
        return from(product, null, warnings);
    }

    public static ProductResponse from(Product product, String preferredVendorName, List<String> warnings) {
        return from(product, preferredVendorName, warnings, false);
    }

    public static ProductResponse from(
            Product product, String preferredVendorName, List<String> warnings, boolean hasMultiplePacks) {
        boolean lowStock = StockStatus.isLowStock(product.getQuantityOnHand(), product.getLowStockThreshold());
        return new ProductResponse(
                product.getId(),
                product.getName(),
                product.getSku(),
                product.getBarcode(),
                product.getDescription(),
                product.getUnitPrice(),
                product.getCostPrice(),
                product.getQuantityOnHand(),
                product.getIncomingQuantity(),
                null,
                product.getSourceProductId(),
                preferredVendorName,
                product.getLowStockThreshold(),
                product.getBrand(),
                product.getUnitOfMeasure(),
                product.getPackagingUnit(),
                product.getPackagingSize(),
                product.getImageUrl(),
                UnitOptions.forProduct(product),
                product.isActive(),
                lowStock,
                product.getCreatedAt(),
                product.getUpdatedAt(),
                warnings,
                hasMultiplePacks,
                product.getCompanyCategory() == null ? null : product.getCompanyCategory().getId(),
                product.getCompanyCategory() == null ? null : product.getCompanyCategory().getName(),
                product.getUnitPriceEntered(),
                product.getUnitPriceEnteredUnit(),
                null,
                null,
                product.getMeasures() == null ? List.of() : List.copyOf(product.getMeasures()),
                product.getUsedInUnit(),
                product.getCountIn() == null ? List.of() : List.copyOf(product.getCountIn()),
                product.getSellIn() == null ? List.of() : List.copyOf(product.getSellIn()),
                product.getUnitPrices() == null ? java.util.Map.of() : java.util.Map.copyOf(product.getUnitPrices()),
                product.isMadeHere(),
                product.getEstimatedCost(),
                product.isForAllBranches(),
                null,
                null,
                product.getProductGroup() == null ? null : product.getProductGroup().getId(),
                product.getProductGroup() == null ? null : product.getProductGroup().getName(),
                product.isOnCatalogue());
    }

    /**
     * The same product with its "and this much is coming" figure filled in. A copy rather than a
     * setter because this is a record, and the figure comes from one batched query the callers
     * that need it run once for a whole page.
     */
    public ProductResponse withExpectedQuantity(BigDecimal expected) {
        return new ProductResponse(
                id, name, sku, barcode, description, unitPrice, costPrice, quantityOnHand, incomingQuantity,
                expected, sourceProductId, preferredVendorName, lowStockThreshold, brand, unitOfMeasure,
                packagingUnit, packagingSize, imageUrl, unitOptions, active, isLowStock, createdAt, updatedAt,
                warnings, hasMultiplePacks, categoryId, categoryName, unitPriceEntered, unitPriceEnteredUnit,
                branchStock, areaStock, measures, usedInUnit, countIn, sellIn, unitPrices, madeHere, estimatedCost, forAllBranches, forBranchIds, branchPrices, groupId, groupName, onCatalogue);
    }

    /**
     * The product as one branch holds it (Phase 4): that branch's figure, level and low flag, as the
     * phone's catalogue reads a row at a branch. {@code branchStock} still lists every branch it sees.
     */
    public ProductResponse atBranch(BranchFigure figure) {
        return new ProductResponse(
                id, name, sku, barcode, description, unitPrice, costPrice, figure.quantityOnHand(), incomingQuantity,
                expectedQuantity, sourceProductId, preferredVendorName, figure.lowStockThreshold(), brand, unitOfMeasure,
                packagingUnit, packagingSize, imageUrl, unitOptions, active, figure.isLowStock(), createdAt, updatedAt,
                warnings, hasMultiplePacks, categoryId, categoryName, unitPriceEntered, unitPriceEnteredUnit,
                branchStock, areaStock, measures, usedInUnit, countIn, sellIn, unitPrices, madeHere, estimatedCost, forAllBranches, forBranchIds, branchPrices, groupId, groupName, onCatalogue);
    }

    /** The same product with its figure at each branch the person sees (V52) - the product page only. */
    public ProductResponse withBranchStock(List<BranchFigure> figures) {
        return new ProductResponse(
                id, name, sku, barcode, description, unitPrice, costPrice, quantityOnHand, incomingQuantity,
                expectedQuantity, sourceProductId, preferredVendorName, lowStockThreshold, brand, unitOfMeasure,
                packagingUnit, packagingSize, imageUrl, unitOptions, active, isLowStock, createdAt, updatedAt,
                warnings, hasMultiplePacks, categoryId, categoryName, unitPriceEntered, unitPriceEnteredUnit,
                figures, areaStock, measures, usedInUnit, countIn, sellIn, unitPrices, madeHere, estimatedCost, forAllBranches, forBranchIds, branchPrices, groupId, groupName, onCatalogue);
    }

    /** The same product with its figure in each area (V60) of the branches the person sees that have areas. */
    public ProductResponse withAreaStock(List<com.procurepal_services.stock_bridge_api.branch.dto.AreaFigure> figures) {
        return new ProductResponse(
                id, name, sku, barcode, description, unitPrice, costPrice, quantityOnHand, incomingQuantity,
                expectedQuantity, sourceProductId, preferredVendorName, lowStockThreshold, brand, unitOfMeasure,
                packagingUnit, packagingSize, imageUrl, unitOptions, active, isLowStock, createdAt, updatedAt,
                warnings, hasMultiplePacks, categoryId, categoryName, unitPriceEntered, unitPriceEnteredUnit,
                branchStock, figures, measures, usedInUnit, countIn, sellIn, unitPrices, madeHere, estimatedCost, forAllBranches, forBranchIds, branchPrices, groupId, groupName, onCatalogue);
    }
}
