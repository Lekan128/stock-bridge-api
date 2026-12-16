package com.procurepal_services.stock_bridge_api.imports.handler;

import com.procurepal_services.stock_bridge_api.branch.BranchStockService;
import com.procurepal_services.stock_bridge_api.imports.NameSimilarity;
import com.procurepal_services.stock_bridge_api.product.bulk.ProductRefs;
import com.procurepal_services.stock_bridge_api.product.quality.ProductSetupChecks;
import com.procurepal_services.stock_bridge_api.entity.CompanyCategory;
import com.procurepal_services.stock_bridge_api.product.category.CompanyCategoryService;
import com.procurepal_services.stock_bridge_api.repository.CompanyCategoryRepository;
import com.procurepal_services.stock_bridge_api.companyvendor.ProductVendorService;
import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.CompanyVendor;
import com.procurepal_services.stock_bridge_api.entity.ImportKind;
import com.procurepal_services.stock_bridge_api.entity.ImportMode;
import com.procurepal_services.stock_bridge_api.entity.ImportSession;
import com.procurepal_services.stock_bridge_api.entity.ProductPriceChange;
import com.procurepal_services.stock_bridge_api.entity.MovementType;
import com.procurepal_services.stock_bridge_api.entity.Product;
import com.procurepal_services.stock_bridge_api.entity.ProductVendor;
import com.procurepal_services.stock_bridge_api.entity.StockMovement;
import com.procurepal_services.stock_bridge_api.imports.BatchContext;
import com.procurepal_services.stock_bridge_api.imports.CommitOutcome;
import com.procurepal_services.stock_bridge_api.imports.CommitPreview;
import com.procurepal_services.stock_bridge_api.imports.ImportBatchCache;
import com.procurepal_services.stock_bridge_api.imports.ImportCopy;
import com.procurepal_services.stock_bridge_api.imports.ImportFieldDescriptor;
import com.procurepal_services.stock_bridge_api.imports.ImportFields;
import com.procurepal_services.stock_bridge_api.imports.ImportRowHandler;
import com.procurepal_services.stock_bridge_api.imports.ImportRowState;
import com.procurepal_services.stock_bridge_api.imports.RowContext;
import com.procurepal_services.stock_bridge_api.imports.RowIssue;
import com.procurepal_services.stock_bridge_api.imports.RowValidation;
import com.procurepal_services.stock_bridge_api.imports.UndoOutcome;
import com.procurepal_services.stock_bridge_api.imports.UnresolvedValue;
import com.procurepal_services.stock_bridge_api.imports.ValueMappings;
import com.procurepal_services.stock_bridge_api.imports.ValueResolution;
import com.procurepal_services.stock_bridge_api.marketplace.SellerDirectory;
import com.procurepal_services.stock_bridge_api.selling.SellingPolicy;
import com.procurepal_services.stock_bridge_api.selling.SellingPriceService;
import com.procurepal_services.stock_bridge_api.marketplace.moderation.ProductModerationRules;
import com.procurepal_services.stock_bridge_api.product.bulk.ProductExcelService;
import com.procurepal_services.stock_bridge_api.product.sku.ProductSkuSettingsService;
import com.procurepal_services.stock_bridge_api.product.sku.SkuGenerationService;
import com.procurepal_services.stock_bridge_api.product.unit.InvalidMeasureException;
import com.procurepal_services.stock_bridge_api.product.unit.ProductMeasures;
import com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOfMeasure;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOption;
import com.procurepal_services.stock_bridge_api.product.unit.PackContents;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOfMeasureRole;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOptions;
import com.procurepal_services.stock_bridge_api.repository.ProductRepository;
import com.procurepal_services.stock_bridge_api.repository.ProductVendorRepository;
import com.procurepal_services.stock_bridge_api.repository.StockMovementAllocationRepository;
import com.procurepal_services.stock_bridge_api.repository.StockMovementRepository;
import com.procurepal_services.stock_bridge_api.stock.StockManagementService;
import com.procurepal_services.stock_bridge_api.stock.dto.StockInRequest;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The PRODUCT_CATALOG row handler: "what do we stock?"
 *
 * <p>Answers identity, not events (design 6.7). Runs rarely - onboarding, a new product line, a
 * supplier's updated price list - and the user brings the rows. Everything about it that is not
 * a fact about a row lives in {@code ImportSessionService}; see {@link ImportRowHandler} for why
 * the seam is drawn there.
 *
 * <h2>The three update rules, and why each one is loud</h2>
 * Design 6.3 gives the update path three constraints, all inherited from decisions made
 * elsewhere, and BULK_IMPORT_CONTRACT.md section 8 turns each into a non-negotiable:
 *
 * <ol>
 *   <li><b>{@code quantity_on_hand} is ignored on an update, and the grid says so</b> (8.8).
 *       Quantity moves through the ledger or not at all (design 3), so an update row's quantity
 *       column has nowhere to go. Silently dropping it would be the single most dangerous thing
 *       this feature could do: a user re-importing their supplier's price list with a stock
 *       column would believe they had just corrected their inventory. It is a WARNING with a
 *       pointer to bulk stock-in - never silence, and deliberately not an error, because the
 *       row's other twelve columns are perfectly good and blocking them would punish the user
 *       for a column they did not think about.</li>
 *   <li><b>{@code unit_of_measure} is immutable once the product has any movement</b> (8.12,
 *       MULTI_VENDOR_INVENTORY_DESIGN.md 5.3). An ERROR on that cell with the reason spelled
 *       out, not a silent ignore - because the numbers already in the ledger are denominated in
 *       the old unit and changing it retroactively rewrites history.</li>
 *   <li><b>{@code cost_price} is not directly settable on an update.</b> It is the weighted
 *       average, owned by {@code stockIn}. A {@code cost_price} column on an update row updates
 *       the *vendor line's* {@code lastCostPrice}, which is the thing the user actually meant -
 *       and when the row names no supplier there is no vendor line to put it on, so that gets
 *       said too.</li>
 * </ol>
 *
 * <h2>Opening balance is only ever available on a row that creates a product</h2>
 * Design 6.7 asks for those words exactly. A created row's {@code opening_stock} writes a
 * real {@code IN} movement through {@code StockManagementService.stockIn} - a genuine lot with a
 * vendor and a cost, converging on the same ledger bulk stock-in uses - and an updated row's
 * does nothing at all. So there is exactly one way to add stock to a product that already
 * exists, and nobody ever has to work out which of two tools moves a number.
 *
 * <h2>Both quantity columns count PACKS - UNIT_UX_CONTRACT.md section 9.1</h2>
 * {@code opening_stock} and {@code low_stock_alert_at} are counted in the row's own pack
 * whenever it declares one ({@code pack} + {@code units_per_pack}), and in its stock unit when
 * it does not. Thirty beside a Keg of 50 ml is 1,500 ml. Decimals are accepted, because thirty
 * kegs and a half-full one is a real shelf; a conversion that rounds to zero is refused rather
 * than stored as nothing (section 3.1).
 *
 * <p>{@code cost_price} deliberately does NOT follow - it stays per stock unit, per ml and not
 * per keg (section 9.2). That is why the opening balance below hands {@code stockIn} a quantity
 * already converted and a null {@code unit}: one request cannot carry two bases, and the price
 * is the one that must not be divided.
 */
@Component
@RequiredArgsConstructor
public class ProductCatalogRowHandler implements ImportRowHandler {

    private static final String CACHE_PRODUCTS_BY_SKU = "catalog-products-by-sku";
    private static final String CACHE_MOVEMENT_EXISTS = "catalog-product-has-movements";
    private static final String CACHE_IS_SELLER = "catalog-tenant-is-seller";
    private static final String CACHE_PRICE_PER_PACK = "catalog-selling-price-per-pack";

    /** The note on the ledger row an opening balance writes. Matches the pre-V20 wording exactly. */
    private static final String OPENING_BALANCE_NOTE = "Opening balance (imported)";

    /** Whether this import's person may set selling prices (V52). */
    private final com.procurepal_services.stock_bridge_api.selling.SellingPricePermission sellingPricePermission;
    private final ProductRepository productRepository;
    private final ProductVendorRepository productVendorRepository;
    private final com.procurepal_services.stock_bridge_api.repository.ImportSessionRowRepository importSessionRowRepository;
    private final StockMovementRepository stockMovementRepository;
    /** Undo puts stock back at the branch the import put it at (V51). */
    private final BranchStockService branchStockService;
    private final com.procurepal_services.stock_bridge_api.product.ProductBranchService productBranchService;
    private final com.procurepal_services.stock_bridge_api.repository.BranchRepository branchRepository;
    private final StockMovementAllocationRepository stockMovementAllocationRepository;
    private final StockManagementService stockManagementService;
    private final ProductVendorService productVendorService;
    private final SellerDirectory sellerDirectory;
    /** Every question about what a selling price means here - SELLING_PRICE_PLAN.md section 4.1. */
    private final SellingPolicy sellingPolicy;
    private final SellingPriceService sellingPriceService;
    private final VendorDirectory vendorDirectory;
    private final ProductSkuSettingsService productSkuSettingsService;
    private final SkuGenerationService skuGenerationService;
    private final CompanyCategoryService companyCategoryService;
    private final CompanyCategoryRepository companyCategoryRepository;

    private static final String CACHE_CATEGORIES = "catalog-categories-by-name";
    private static final String CACHE_ACTIVE_PRODUCTS = "catalog-active-products";
    private static final String CACHE_PRODUCTS_BY_ID = "catalog-products-by-id";

    /** How alike two names must be to be worth asking about - "Carot" and "Carrot" are. */
    private static final double CLOSE_NAME_SCORE = 0.8;

    private List<Product> activeProducts(UUID tenantId, ImportBatchCache cache) {
        return cache.get(CACHE_ACTIVE_PRODUCTS, tenantId,
                id -> productRepository.findAllByClientIdAndActiveTrueOrderByNameAsc(id));
    }

    /** Where {@link #snapshotBeforeUpdate} keeps the category a product had, for undo. */
    private static final String BEFORE_CATEGORY_ID = "_category_id";
    /** The typed selling price and its unit (V47) - in the undo snapshot so undo puts them back too. */
    private static final String BEFORE_PRICE_ENTERED = "_unit_price_entered";
    private static final String BEFORE_PRICE_ENTERED_UNIT = "_unit_price_entered_unit";

    @Override
    public ImportKind kind() {
        return ImportKind.PRODUCT_CATALOG;
    }

    // ------------------------------------------------------------------ fields

    /**
     * Thirteen columns, in template order, or twelve for a buying company.
     *
     * <p>{@code unit_price} is omitted entirely for a non-seller, exactly as
     * {@code ProductExcelService.headerNamesFor} already decides for the downloadable template
     * (contract section 5: "unit_price is omitted entirely for a non-seller tenant, as today").
     * The two answers have to agree or a buying company gets a grid column its own template
     * never contained.
     *
     * <p>Reads the tenant through {@code TenantContext}, which the SPI's javadoc explicitly
     * permits and which is the only way a no-argument method can be tenant-correct.
     *
     * <h2>The order is the sheet's order, and the sheet's order is now load bearing</h2>
     * UNIT_UX_CONTRACT.md section 9 regrouped the columns: identity, then how you count it
     * ({@code stock_unit}, {@code pack}, {@code units_per_pack}), then how much
     * ({@code opening_stock}, {@code low_stock_alert_at}, the two prices), then supplier. The
     * counting columns come first because since section 9.1 they DECIDE what the quantity
     * columns mean, and a review grid that showed them in a different order from the spreadsheet
     * the user just uploaded would be describing a different file.
     *
     * <h2>opening_stock_counted_in is gone</h2>
     * It asked which unit the number beside it was in. The row answers that by itself now - a
     * declared pack means packs - so the column was a question whose answer was already two
     * cells to its left, and section 9.1 deletes it outright: no alias, no legacy reading, no
     * fallback. Nothing has reached production, so there is no saved sheet whose bare number
     * needs its old meaning preserved, and that was its only remaining argument.
     */
    @Override
    public List<ImportFieldDescriptor> fields() {
        UUID tenantId = com.procurepal_services.stock_bridge_api.tenant.TenantContext.get();
        boolean showsSellingPrice = sellingPolicy.showsSellingPrice(tenantId);
        boolean requiresSellingPrice = sellingPolicy.requiresSellingPrice(tenantId);
        // See validate()'s and commit()'s own uses of this - kept out of the field descriptor
        // itself would mean the grid still marked the column required and let a user type into
        // it, only to have the value silently discarded.
        boolean skuAutoGenerated = productSkuSettingsService.isEnabled(tenantId);
        List<ImportFieldDescriptor> fields = new ArrayList<>();
        fields.add(ImportFieldDescriptor.of(ImportFields.NAME, "Product name", ImportFieldDescriptor.Type.TEXT, true,
                "What your staff call it."));
        fields.add(ImportFieldDescriptor.of(ImportFields.SKU, "Your code", ImportFieldDescriptor.Type.TEXT,
                !skuAutoGenerated,
                skuAutoGenerated
                        ? "Your own code, if it has one. Leave it empty and we make one for you."
                        : "Your own code for this product. It has to be unique in your catalog."));
        fields.add(ImportFieldDescriptor.text(ImportFields.DESCRIPTION, "Notes",
                "Anything you want shown on the product page."));
        fields.add(ImportFieldDescriptor.text(ImportFields.BARCODE, "Barcode",
                "The barcode on the box, if it has one. Lets you scan it when a delivery arrives."));
        fields.add(ImportFieldDescriptor.text(ImportFields.ALSO_USED_IN, "Also used in",
                "Your own units and what one holds, in its stock unit - Derica=0.6; Cup=0.2."));
        fields.add(ImportFieldDescriptor.text(ImportFields.CATEGORY, "Category",
                "One of your categories, or a new one - we add any you don't have yet."));
        // Kept although new templates no longer carry the column - PACK_ENTRY_REDESIGN.md section
        // 15. ImportColumnMapper only maps a header to a field that is DECLARED here, so dropping
        // this descriptor silently unmapped `stock_unit` / `unit_of_measure` on every file issued
        // before section 15, and those rows then failed to import. On a new-format file it shows
        // the unit the server read out of `contains`.
        fields.add(ImportFieldDescriptor.enumeration(ImportFields.STOCK_UNIT, ImportCopy.Labels.STOCK_UNIT,
                false, "What the amount is measured in - kg, ml, Piece. On a new sheet this is read "
                        + "from the Unit or amount in one pack column; you only need it on an older sheet.",
                RowValues.options(UnitOfMeasure.baseUnits())));
        // Renamed from "Comes in" / "Size of one" (owner, 2026-12-16: the pair read as confusing); old sheets still map.
        fields.add(ImportFieldDescriptor.enumeration(ImportFields.PACK, "Pack (optional)", false,
                "The container you buy and sell it by - Bag, Keg, Carton. Leave it blank if you sell it loose or one at a time.",
                RowValues.options(UnitOfMeasure.packagingUnits())));
        // TEXT, not NUMBER - PACK_ENTRY_REDESIGN.md section 15. The cell carries a number AND its
        // unit ("50 kg"), and may carry a multiplication ("12 x 750 ml") which the server works
        // out. Both halves of what used to be `stock_unit` + `units_per_pack` come from here.
        fields.add(ImportFieldDescriptor.text(ImportFields.UNITS_PER_PACK, "Unit or amount in one pack",
                "With a pack, what is inside one, with the unit. A 50 kg bag: \u201c50 kg\u201d. A pack of "
                        + "twelve 750 ml bottles: \u201c12 x 750 ml\u201d - we do the multiplying. "
                        + "No pack: just the unit, \u201ckg\u201d or \u201cpiece\u201d."));
        // NUMBER rather than INTEGER, on both quantity columns. Section 9.1 accepts decimals
        // because they now count PACKS, and thirty kegs and a half-full one is a real shelf that
        // an integer cannot say. The grid renders the number the user typed; the "= 1,500 ml"
        // underneath it is _base_quantity_text.
        fields.add(ImportFieldDescriptor.of(ImportFields.OPENING_STOCK, "How many you have now",
                ImportFieldDescriptor.Type.NUMBER, false,
                "How much you have right now, counted in packs when this row has one - 30 beside a Keg of "
                        + "50 ml means 30 kegs, not 30 ml. Only used on products we are creating, and it is "
                        + "recorded as an opening stock entry."));
        fields.add(ImportFieldDescriptor.of(ImportFields.LOW_STOCK_ALERT_AT, "Warn me when I have",
                ImportFieldDescriptor.Type.NUMBER, false,
                "We warn you when stock falls to this much, counted the same way as opening stock - in "
                        + "packs if this row has one."));
        fields.add(ImportFieldDescriptor.of(ImportFields.COST_PRICE, "Price you pay for one",
                ImportFieldDescriptor.Type.MONEY, false,
                "What you pay for ONE of whatever the opening stock counts - one keg if this row has a "
                        + "pack, one ml if it does not. On a new product with an opening stock, this becomes "
                        + "that stock's cost."));
        if (showsSellingPrice) {
            // A company's selling price is read like the cost beside it - for ONE pack when the row
            // has one (SELLING_PRICE_PLAN.md section 6.8). A marketplace seller's stays per stock
            // unit, as every sheet it has ever downloaded says.
            fields.add(ImportFieldDescriptor.of(ImportFields.UNIT_PRICE, "Selling price",
                    ImportFieldDescriptor.Type.MONEY, requiresSellingPrice,
                    requiresSellingPrice
                            ? "Your marketplace selling price, for one stock unit - per ml, not per keg."
                            : "What you sell ONE for - one keg if this row has a pack, one ml if it does not. "
                                    + "Optional; blank keeps the price a product already has."));
        }
        fields.add(new ImportFieldDescriptor(ImportFields.VENDOR_NAME, ImportCopy.Labels.SUPPLIER,
                ImportFieldDescriptor.Type.REFERENCE, false, false, false,
                "Who you buy this from. The supplier on a product's row becomes its main supplier.", null, null));
        fields.add(new ImportFieldDescriptor(ImportFields.REF, "Ref", ImportFieldDescriptor.Type.TEXT,
                false, true, false,
                "How a downloaded sheet recognises each product. Leave it alone.", null, null));
        fields.add(ImportFieldDescriptor.text(ImportFields.VENDOR_SKU, ImportCopy.Labels.SUPPLIERS_CODE,
                "That supplier's own code for this product, if it differs from yours."));
        return fields;
    }

    // ---------------------------------------------------------------- validate

    @Override
    public RowValidation validate(RowContext ctx) {
        RowValidation.Builder out = RowValidation.builder();
        boolean requiresSellingPrice = sellingPolicy.requiresSellingPrice(ctx.tenantId());
        boolean skuAutoGenerated = productSkuSettingsService.isEnabled(ctx.tenantId());

        String name = ctx.text(ImportFields.NAME);
        // Automatic SKUs fill only the blanks (owner, 2026-12-08): a code in the sheet is kept, and matches an
        // existing product as it always has; an empty one is made at commit() (reserveGeneratedSkus).
        String sku = ctx.text(ImportFields.SKU);
        String subject = ImportCopy.subject(name, sku);
        out.value(ImportFields.NAME, name);
        out.value(ImportFields.SKU, sku);

        // BULK_IMPORT_CX_PLAN.md task 2.3: a row from "Download my products" carries the Ref of the
        // product it came from, and updates that product - whatever its code now says, and
        // whether or not the company generates codes.
        String ref = ctx.text(ImportFields.REF);
        out.value(ImportFields.REF, ref);
        Product byRef = ProductRefs.decode(ref)
                .map(id -> findById(ctx.tenantId(), ctx.cache(), id))
                .orElse(null);
        if (ref != null && byRef == null) {
            out.warning(ImportFields.NAME, "REF_NOT_FOUND",
                    "We couldn't find the product this row was downloaded from, so it will be added as a new product.");
        }
        Product existing = byRef != null ? byRef : (sku == null ? null : findBySku(ctx.tenantId(), ctx.cache(), sku));
        if (byRef != null && sku != null && !sku.equalsIgnoreCase(byRef.getSku())) {
            Product holder = findBySku(ctx.tenantId(), ctx.cache(), sku);
            if (holder != null && !holder.getId().equals(byRef.getId())) {
                out.error(ImportFields.SKU, "SKU_TAKEN",
                        "The code %s is already used by %s. Give %s a different code, or leave its old one."
                                .formatted(ImportCopy.quote(sku), ImportCopy.quote(holder.getName()),
                                        ImportCopy.quote(byRef.getName())));
            }
        }
        // The continuation convention (design 7.1) means a second row for the same product
        // legitimately carries nothing but supplier columns - no name, no price, no unit. It
        // cannot be recognised from one row, so validateBatch decides it; what this row can do
        // is notice that it looks like one, and hold back the "every product needs a name"
        // complaint that would otherwise be retracted a moment later. Retracting an error is
        // fine internally, but the required-field checks below would have already poisoned the
        // normalized map with nulls the parent row's values should fill.
        boolean looksLikeContinuation = name == null && sku != null && ctx.has(ImportFields.VENDOR_NAME);

        if (sku == null && !skuAutoGenerated) {
            out.error(ImportFields.SKU, "SKU_REQUIRED",
                    "Every product needs its own code so we can tell it apart from the rest of your catalog. "
                            + "Row " + ctx.excelRow() + " has none.");
        }
        if (name == null && !looksLikeContinuation) {
            out.error(ImportFields.NAME, "NAME_REQUIRED",
                    "Every product needs a name - what should we call " + ImportCopy.quote(sku == null ? "this row" : sku) + "?");
        }

        out.value(ImportFields.DESCRIPTION, ctx.text(ImportFields.DESCRIPTION));
        out.value(ImportFields.BARCODE, ctx.text(ImportFields.BARCODE));
        validateCategory(ctx, out, subject);

        // --- mode (design 6.3). Decided before the columns are read, because whether a column
        // is even looked at depends on whether this row creates or updates.
        boolean creating = byRef == null && resolveMode(ctx, out, existing, subject, looksLikeContinuation);

        BigDecimal sellingPrice;
        if (requiresSellingPrice && creating && !looksLikeContinuation) {
            sellingPrice = RowValues.money(ctx, out, ImportFields.UNIT_PRICE, "Selling price", subject);
            if (sellingPrice == null && ctx.text(ImportFields.UNIT_PRICE) == null) {
                out.error(ImportFields.UNIT_PRICE, "UNIT_PRICE_REQUIRED",
                        "Every product you list needs a selling price. What are you selling " + subject + " for?");
            }
        } else {
            sellingPrice = RowValues.money(ctx, out, ImportFields.UNIT_PRICE, "Selling price", subject);
        }

        BigDecimal costPrice = RowValues.money(ctx, out, ImportFields.COST_PRICE, "Cost price", subject);

        // These four label strings are user-facing: RowValues.unitCode splices them into "%s is
        // %s, which belongs in the %s column rather than here". They are section 1's locked names
        // rather than literals, so the sentence names each column the same way the grid header
        // and the spreadsheet comment do - "Pack" and "Stock unit", never "Packaging" or "unit of
        // measure" (both banned spellings for these two concepts).
        //
        // Read BEFORE the two quantity columns, and that order is section 9.1 in code: what
        // opening_stock and low_stock_alert_at COUNT depends on whether this row declared a pack.
        String packagingUnit = RowValues.unitCode(ctx, out, ImportFields.PACK,
                UnitOfMeasureRole.PACKAGING, ImportCopy.Labels.PACK, ImportCopy.Labels.AMOUNT_IN_ONE_PACK, subject);

        // PACK_ENTRY_REDESIGN.md section 15: one cell answers what used to be two columns. A file
        // still carrying its own `stock_unit` column - every template issued before section 15 -
        // is read from that instead, so no saved sheet changes meaning.
        String unitOfMeasure;
        BigDecimal packagingSize;
        // Shape decided by the COLUMN, not by whether the value parses - the same rule
        // ProductExcelService uses. A pre-section-15 file has its own stock_unit column and a bare
        // number here; reading that "50" as an unreadable phrase would error on a file that is fine.
        String rawContains = ctx.text(ImportFields.UNITS_PER_PACK);
        if (rawContains != null && !ctx.fileHasColumn(ImportFields.STOCK_UNIT)) {
            Optional<PackContents> contents = PackContents.parse(rawContains);
            if (contents.isEmpty()) {
                out.error(ImportFields.UNITS_PER_PACK, "CONTAINS_UNREADABLE",
                        ImportCopy.containsUnreadable(rawContains));
                unitOfMeasure = null;
                packagingSize = null;
            } else {
                unitOfMeasure = contents.get().unit().code();
                packagingSize = contents.get().packSize();
                // Canonical spelling back into the cell: parses to the same thing on every later
                // pass, and is what packSizeOf reads at commit.
                out.value(ImportFields.UNITS_PER_PACK, PackContents.format(packagingSize, unitOfMeasure));
            }
            // Normalized so every later reader - the commit, the snapshot, the undo - sees the
            // two values it always saw, from the one cell that now carries both.
            out.value(ImportFields.STOCK_UNIT, unitOfMeasure);
        } else {
            unitOfMeasure = RowValues.unitCode(ctx, out, ImportFields.STOCK_UNIT,
                    UnitOfMeasureRole.BASE, ImportCopy.Labels.STOCK_UNIT, ImportCopy.Labels.PACK, subject);
            packagingSize = RowValues.decimal(
                    ctx, out, ImportFields.UNITS_PER_PACK, ImportCopy.Labels.AMOUNT_IN_ONE_PACK, subject);
        }

        validatePackagingCoherence(ctx, out, subject, unitOfMeasure, packagingUnit, packagingSize);
        validateMeasures(ctx, out, existing, unitOfMeasure, packagingUnit);
        warnAboutImplausibleSetup(ctx, out, name == null ? subject : name, unitOfMeasure, packagingUnit, packagingSize);
        if (creating && !looksLikeContinuation && name != null) {
            warnAboutPossibleDuplicate(ctx, out, name);
        }

        UnitOption countedIn = countedIn(unitOfMeasure, packagingUnit, packagingSize);
        BigDecimal quantity = quantityColumn(ctx, out, ImportFields.OPENING_STOCK,
                ImportCopy.Labels.OPENING_STOCK, subject, countedIn, unitOfMeasure, true);
        quantityColumn(ctx, out, ImportFields.LOW_STOCK_ALERT_AT,
                ImportCopy.Labels.LOW_STOCK_ALERT_AT, subject, countedIn, unitOfMeasure, false);

        validateVendorColumns(ctx, out, subject, costPrice, creating);
        warnAboutSellingBelowCost(ctx, out, existing, sellingPrice, costPrice, countedIn,
                name == null ? subject : ImportCopy.quote(name));

        if (!creating && existing != null) {
            applyUpdateRules(ctx, out, existing, subject, quantity, unitOfMeasure, costPrice, countedIn);
            warnAboutPriceChange(out, existing, costPrice, countedIn);
            out.resolvedTo(existing.getId(), existing.getName());
        }

        return out.build();
    }

    /**
     * The "Also used in" cell (UNITS_PLAN.md Part 5): "Derica=0.6; Cup=0.2", each size in the row's stock unit. Read
     * and checked here, by the same rules the product form uses, and written back in its canonical spelling.
     */
    private void validateMeasures(
            RowContext ctx, RowValidation.Builder out, Product existing, String unitOfMeasure, String packagingUnit) {
        String cell = ctx.text(ImportFields.ALSO_USED_IN);
        if (cell == null) {
            return;
        }
        String stockUnit = unitOfMeasure != null ? unitOfMeasure : existing == null ? null : existing.getUnitOfMeasure();
        String pack = packagingUnit != null ? packagingUnit : existing == null ? null : existing.getPackagingUnit();
        try {
            List<ProductMeasure> measures = ProductMeasures.validate(ProductMeasures.parse(cell), stockUnit, pack);
            out.value(ImportFields.ALSO_USED_IN, ProductMeasures.format(measures));
        } catch (InvalidMeasureException unusable) {
            out.error(ImportFields.ALSO_USED_IN, "MEASURES_INVALID", unusable.getMessage());
        }
    }

    /** The row's measures, as validate left them; none when the cell was blank. */
    private static List<ProductMeasure> measuresOf(ImportRowState state) {
        String cell = state.text(ImportFields.ALSO_USED_IN);
        return cell == null ? List.of() : ProductMeasures.parse(cell);
    }

    // ---------------------------------------------------------- sense checks (task 1.7)

    /** A length unit on groceries, a bag of 12 mg: legal, and almost always a slip. Warnings only. */
    private void warnAboutImplausibleSetup(
            RowContext ctx, RowValidation.Builder out, String productName,
            String unitOfMeasure, String packagingUnit, BigDecimal packagingSize) {
        String unitColumn = ctx.fileHasColumn(ImportFields.STOCK_UNIT) ? ImportFields.STOCK_UNIT : ImportFields.UNITS_PER_PACK;
        ProductSetupChecks.lengthUnitWarning(productName, unitOfMeasure)
                .ifPresent(message -> out.warning(unitColumn, "UNIT_LOOKS_WRONG", message));
        ProductSetupChecks.packSizeWarning(productName, unitOfMeasure, packagingUnit, packagingSize)
                .ifPresent(message -> out.warning(ImportFields.UNITS_PER_PACK, "PACK_LOOKS_TOO_SMALL", message));
    }

    /**
     * A new product whose name is one the company already has - "Carrot" when there are Carrots -
     * or one letter away from it. Said out loud so the same thing is not added twice; still only a
     * warning, because two genuinely different products can share a name.
     */
    private void warnAboutPossibleDuplicate(RowContext ctx, RowValidation.Builder out, String name) {
        String wanted = foldName(name);
        Product exact = null;
        Product close = null;
        double closeScore = 0;
        for (Product product : activeProducts(ctx.tenantId(), ctx.cache())) {
            String candidate = foldName(product.getName());
            if (candidate.equals(wanted)) {
                exact = product;
                break;
            }
            if (Math.abs(candidate.length() - wanted.length()) <= 3 && !candidate.isEmpty()
                    && candidate.charAt(0) == wanted.charAt(0)) {
                double score = NameSimilarity.score(candidate, wanted);
                if (score >= CLOSE_NAME_SCORE && score > closeScore) {
                    close = product;
                    closeScore = score;
                }
            }
        }
        if (exact != null) {
            out.warning(ImportFields.NAME, "POSSIBLE_DUPLICATE",
                    "You already have a product called %s (code %s). If this is the same product, leave this row out "
                            .formatted(ImportCopy.quote(exact.getName()), exact.getSku())
                            + "and add any new pack or supplier on that product's page; if it is a different one, "
                            + "give it a name you can tell apart.");
        } else if (close != null) {
            out.warning(ImportFields.NAME, "POSSIBLE_DUPLICATE",
                    "%s looks very like %s (code %s), which you already have. Check it is not the same product."
                            .formatted(ImportCopy.quote(name), ImportCopy.quote(close.getName()), close.getSku()));
        }
    }

    /**
     * A selling price below what the product costs: a WARNING, never an error, with both figures
     * (SELLING_PRICE_PLAN.md section 6.8). Selling at a loss is sometimes the plan - clearing old
     * stock - so the row still imports; what must not happen is a typo of ₦480 for ₦4,800 going in
     * unseen. Compared per what the row counts (a carton beside a carton): the row's own cost when
     * it gives one, else what the product already costs.
     */
    private void warnAboutSellingBelowCost(RowContext ctx, RowValidation.Builder out, Product existing,
            BigDecimal sellingPrice, BigDecimal costPrice, UnitOption countedIn, String subject) {
        if (sellingPrice == null || countedIn == null || !sellingPricePerPack(ctx.tenantId(), ctx.cache())) {
            return;
        }
        BigDecimal costEach = costPrice != null
                ? costPrice
                : existing != null && existing.getCostPrice() != null
                        ? existing.getCostPrice().multiply(countedIn.factorToStockUnit())
                        : null;
        if (costEach == null || sellingPrice.compareTo(costEach) >= 0) {
            return;
        }
        String per = perWhat(countedIn);
        out.warning(ImportFields.UNIT_PRICE, "BELOW_COST",
                "%s would sell for %s %s - less than the %s %s you pay. Fine if you mean to; otherwise check the price."
                        .formatted(subject, ImportCopy.money(sellingPrice), per, ImportCopy.money(costEach), per));
    }

    private boolean sellingPricePerPack(UUID tenantId, ImportBatchCache cache) {
        return cache.get(CACHE_PRICE_PER_PACK, tenantId, sellingPolicy::sheetSellingPricePerPack);
    }

    /** An update row's price far from what the product has been costing. */
    private void warnAboutPriceChange(
            RowValidation.Builder out, Product existing, BigDecimal costPrice, UnitOption countedIn) {
        if (costPrice == null || countedIn == null || existing.getCostPrice() == null) {
            return;
        }
        BigDecimal factor = countedIn.factorToStockUnit();
        BigDecimal perStockUnit = costPrice.divide(factor, 6, java.math.RoundingMode.HALF_UP);
        ProductSetupChecks.priceWarning(
                        perStockUnit, existing.getCostPrice(), costPrice,
                        existing.getCostPrice().multiply(factor), perWhat(countedIn))
                .ifPresent(message -> out.warning(ImportFields.COST_PRICE, "PRICE_LOOKS_WRONG", message));
    }

    /** "a bag" for a pack, "per kg" for a stock unit - how a price is said out loud. */
    static String perWhat(UnitOption option) {
        if (option.isPack()) {
            String label = option.label();
            int of = label.indexOf(" of ");
            String container = (of > 0 ? label.substring(0, of) : label).toLowerCase(Locale.ROOT);
            return (container.matches("^[aeiou].*") ? "an " : "a ") + container;
        }
        String symbol = option.label();
        return "per " + (symbol == null || symbol.isBlank() ? "unit" : symbol);
    }

    private static String foldName(String name) {
        return name == null ? "" : name.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    /**
     * The mode table from design 6.3, and the one place a SKU collision stops being a hard error.
     *
     * <pre>
     *   CREATE_ONLY       existing -> error on that row      new -> create
     *   CREATE_OR_UPDATE  existing -> update changed fields  new -> create
     *   UPDATE_ONLY       existing -> update                 new -> error on that row
     * </pre>
     *
     * <p>Today's behaviour is the top-left cell, and it is what makes "re-upload my supplier's
     * updated price list" - the most natural recurring workflow this feature has - impossible.
     * The decision is made once, explicitly, at upload, rather than guessed per row.
     *
     * @return true when this row will create a product.
     */
    private boolean resolveMode(
            RowContext ctx, RowValidation.Builder out, Product existing, String subject, boolean looksLikeContinuation) {
        ImportMode mode = ctx.mode();
        if (existing != null) {
            if (mode == ImportMode.CREATE_ONLY && !looksLikeContinuation) {
                out.error(ImportFields.SKU, "SKU_EXISTS",
                        // Names the option by its on-screen label ("Update it") and the place it
                        // actually lives. The review screen has no mode switch - it is chosen on
                        // the upload page - so "switch it at the top of this page" sent people
                        // looking for a control that is not there.
                        "%s is already in your catalog under this code. To change it, use Download my products, "
                                .formatted(existing.getName())
                                + "edit that sheet and upload it back - or remove this row.");
            }
            return false;
        }
        if (mode == ImportMode.UPDATE_ONLY) {
            out.error(ImportFields.SKU, "SKU_NOT_FOUND",
                    "There is no product in your catalog with this code, and this import only updates products "
                            + "you already have. Upload the file again and choose “Skip it” or “Update it” to add "
                            + subject + ".");
        }
        return true;
    }

    /**
     * Packaging coherence, mirroring the manual path's three rules exactly
     * ({@code requirePackagingUnitAndSizePaired}, {@code requirePackagingImpliesUnitOfMeasure}).
     *
     * <p>Presence is tested from the raw cell rather than the resolved value, so an unreadable
     * packaging code does not ALSO produce a misleading "requires a unit of measure" complaint
     * against a column that was in fact filled in correctly. Two errors for one mistake is how a
     * review screen loses a user's trust.
     */
    private void validatePackagingCoherence(
            RowContext ctx,
            RowValidation.Builder out,
            String subject,
            String unitOfMeasure,
            String packagingUnit,
            BigDecimal packagingSize) {
        boolean packagingUnitProvided = ctx.has(ImportFields.PACK);
        // PACK_ENTRY_REDESIGN.md section 15. On the old sheet each fact had its own cell, so "was
        // the cell filled" was the right question. On the new one `contains` carries both the unit
        // and the size, and is filled even for a product bought loose ("piece") - so the answer has
        // to come from what it PARSED to. An unreadable `contains` already raised its own error;
        // counting it as "provided" stops the same cell earning a second, less useful one here.
        boolean newShape = ctx.has(ImportFields.UNITS_PER_PACK) && !ctx.fileHasColumn(ImportFields.STOCK_UNIT);
        boolean unitProvided = newShape || ctx.has(ImportFields.STOCK_UNIT);
        boolean packagingSizeProvided;
        if (!newShape) {
            packagingSizeProvided = ctx.has(ImportFields.UNITS_PER_PACK);
        } else if (unitOfMeasure == null) {
            // Unreadable - already reported. Agree with the pack cell so no mismatch fires on top.
            packagingSizeProvided = packagingUnitProvided;
        } else {
            packagingSizeProvided = packagingSize != null;
        }

        if (packagingUnitProvided != packagingSizeProvided) {
            if (packagingUnitProvided) {
                String packName = ImportCopy.unitLabel(packagingUnit == null ? "pack" : packagingUnit);
                out.error(ImportFields.UNITS_PER_PACK, "PACKAGING_SIZE_REQUIRED", newShape
                        ? "What is inside one %s of %s? Write it with the unit - \u201c50 kg\u201d, or \u201c12 x 750 ml\u201d."
                                .formatted(packName.toLowerCase(java.util.Locale.ROOT), subject)
                        : "How many stock units are in one %s of %s? A pack needs a size to be useful."
                                .formatted(packName, subject));
            } else {
                out.error(ImportFields.PACK, "PACKAGING_UNIT_REQUIRED",
                        "%s says there are %s units in a pack, but not what kind of pack. Bag, carton, drum?"
                                .formatted(subject, ImportCopy.count(packagingSize)));
            }
        }
        if (!unitProvided && (packagingUnitProvided || packagingSizeProvided)) {
            out.error(ImportFields.STOCK_UNIT, "UNIT_REQUIRED_FOR_PACKAGING",
                    // "Stock unit", not "measured in" - UNIT_UX_CONTRACT.md section 1 locks the
                    // name and bans that spelling. The error also names the column's own label,
                    // so the sentence points at the cell the user has to fill rather than
                    // describing it in different words than the grid header does.
                    "Before we can record how %s is packed, we need to know its stock unit - what every "
                            .formatted(subject)
                            + "quantity of it is counted in.");
        }
        // Reachable only since COUNT units began serving either role: "a Piece of 34 Pieces".
        // The BASE/PACKAGING split used to make this impossible by construction, so relaxing it
        // means stating the invariant instead of inheriting it. A pack of itself converts nothing.
        if (packagingUnit != null && packagingUnit.equalsIgnoreCase(unitOfMeasure)) {
            out.error(ImportFields.PACK, "PACKAGING_UNIT_SAME_AS_STOCK_UNIT",
                    "%s is counted in %s, so it cannot also be packed in %s - name the container they come in, "
                            .formatted(subject, ImportCopy.unitLabel(unitOfMeasure), ImportCopy.unitLabel(packagingUnit))
                            + "or leave the pack columns empty.");
        }
    }

    /**
     * One of the two quantity columns, read under UNIT_UX_CONTRACT.md section 9.1: <b>packs when
     * this row declares one, stock units when it does not</b>.
     *
     * <h2>What this replaced, twice</h2>
     * A cross-field <em>warning</em> used to live here - "12 kg, did you mean 12 bags (480 kg)?",
     * fired when {@code opening_stock <= packaging_size}. It was a guess standing in for a fact,
     * and its predicate was unsound in both directions: it interrogated somebody who genuinely
     * had 12 kg and said nothing at all to somebody who typed 60 meaning 60 bags, because 60 is
     * greater than 40. Loud on the cheap mistake, silent on the expensive one.
     *
     * <p>That warning was replaced by an {@code opening_stock_counted_in} column, on the
     * reasoning that a quantity whose unit is inferred from a neighbour is exactly what section 1
     * exists to forbid. Sound reasoning, wrong instrument. A user then said, unprompted, what the
     * number had meant to them all along - "opening_stock is the amount of the packaging unit the
     * company wants to add... 30 bags of 80 kg rice = 2,400 kg" - and they were right, and they
     * had independently arrived at NetSuite's purchase-unit / sale-unit split. The unit is not
     * being inferred from a neighbour; the neighbour IS the declaration, the same way "30 bags"
     * declares its unit in English. So the column asked a question the row had already answered,
     * and section 9.1 deletes it.
     *
     * <h2>Decimals, and the two refusals</h2>
     * The entered number may be fractional - {@code RowValues.wholeNumber} is the wrong parser
     * for a count of packs, because thirty kegs and a half-full one is a real shelf. Conversion
     * rounds HALF_UP at scale 0, section 3.1's rounding, since every stored quantity column is an
     * integer. Two results are refused rather than stored: an overflow (two billion bags of
     * fifty is a mistyped cell, and {@code stock_movements.quantity} is an int, so a commit would
     * otherwise fail mid-file), and a conversion that rounds to <b>zero</b>, which section 3.1
     * requires be a refusal and never a silent nothing.
     *
     * <h2>What is stored, and what is shown under it</h2>
     * The normalized value is the number the user TYPED, in packs - not the converted figure.
     * The review grid renders that cell and lets them edit it, and replacing their 30 with 1,500
     * would be answering a question they did not ask. Non-negotiable 3 is met the way the
     * stock-in grid meets it: {@code _base_quantity_text} carries the "= 1,500 ml" that renders
     * beneath. Every consumer downstream converts through {@link #stockUnitsOf}, which applies
     * this same factor once.
     *
     * @param primary whether this is the column whose conversion the grid echoes. Only
     *     {@code opening_stock} gets the echo; a second "= 250 ml" under the alert threshold
     *     would be two conversions competing for one line of space.
     * @return the number as typed, in {@code countedIn}'s terms, or null when the cell was blank
     *     or unusable.
     */
    private BigDecimal quantityColumn(
            RowContext ctx,
            RowValidation.Builder out,
            String field,
            String label,
            String subject,
            UnitOption countedIn,
            String stockUnitCode,
            boolean primary) {
        BigDecimal entered = RowValues.decimal(ctx, out, field, label, subject);
        if (entered == null) {
            return null;
        }
        BigDecimal stockUnits = toStockUnits(countedIn, entered);
        if (stockUnits == null) {
            out.error(field, "NUMBER_TOO_LARGE",
                    "%s is larger than we can record for %s.".formatted(label, subject));
            out.value(field, null);
            return null;
        }
        if (stockUnits.signum() == 0 && entered.signum() > 0) {
            out.error(field, "ROUNDS_TO_ZERO",
                    "%s of %s is too little to record - the smallest amount is 0.001 %s."
                            .formatted(ImportCopy.count(entered), spokenOf(countedIn), symbolOrUnits(stockUnitCode)));
            out.value(field, null);
            return null;
        }
        if (primary && !countedIn.isStockUnit() && stockUnits.signum() > 0) {
            out.value(ImportFields.BASE_QUANTITY_TEXT, ImportCopy.baseQuantityText(stockUnits, stockUnitCode));
        }
        return entered;
    }

    /**
     * Which unit a row's quantities are counted in - section 9.1's rule expressed as section
     * 2.1's set rather than as a fresh {@code if}.
     *
     * <p>"The pack when the row declares one, the stock unit when it does not" is exactly what
     * {@code UnitOptions.defaultOption} already means: section 2.1 defines {@code isDefault} as
     * the product's own pack if it has one, else the stock unit. Asking the set rather than
     * re-deriving the rule is what keeps this sheet, the product form and the stock modals from
     * ever disagreeing about what a number means - the single failure the whole remediation
     * exists to undo.
     *
     * <p>Scoped to the ROW, deliberately, and not widened to the stored product on an update.
     * Section 9.1 says "whenever the row declares one", and the row is what the person was
     * looking at when they typed. Our own export always writes the pack columns, so the
     * export-edit-reupload path always declares; a partial supplier price-list that mentions
     * neither pack column is saying "stock units", which is the same thing it has always said.
     */
    private UnitOption countedIn(String stockUnitCode, String packagingUnit, BigDecimal unitsPerPack) {
        List<UnitOption> options = UnitOptions.forProduct(stockUnitCode, packagingUnit, unitsPerPack);
        return UnitOptions.defaultOption(options)
                .or(() -> UnitOptions.stockUnitOption(options))
                .orElseGet(() -> new UnitOption(UnitOptions.NO_STOCK_UNIT_CODE, UnitOptions.NO_STOCK_UNIT_LABEL,
                        BigDecimal.ONE, true, true, false));
    }

    /** {@link #countedIn} for a row that has already been validated. */
    private UnitOption countedIn(ImportRowState state) {
        return countedIn(
                state.text(ImportFields.STOCK_UNIT),
                state.text(ImportFields.PACK),
                packSizeOf(state));
    }

    /**
     * A validated row's quantity column in STOCK units - the one conversion every commit-side
     * consumer goes through, so that the ledger, the product's alert threshold and the preview
     * total cannot disagree about what "30" meant.
     */
    /**
     * A money column read as "per whatever this row is counted in", converted to the per-stock-unit
     * figure everything downstream stores - contract section 3.2's division, the price twin of
     * {@link #stockUnitsOf}.
     *
     * <h2>Why this exists, and what it replaces</h2>
     * Section 9.2 originally anchored {@code cost_price} to the STOCK UNIT on entry as well as in
     * storage, and recorded that as a deliberate divergence from Odoo (whose vendor pricelist price
     * is per Purchase UoM) and NetSuite (whose Purchase Price is per purchase unit), both of which
     * let you type the per-pack figure and convert for you. The argument was comparability across
     * suppliers with different packs.
     *
     * <p>It did not survive contact with a real sheet. A row read <b>45 baskets</b> of mango beside
     * <b>78,000</b>, and the screen dutifully echoed "= N2,340,000.00 / basket" - arithmetically
     * perfect, since 78,000 x 30 is exactly that, and completely wrong, because 78,000 was the price
     * of ONE basket. The row was stating its quantity in packs and its price per stock unit: the
     * mixed basis this whole remediation exists to remove, sitting in two adjacent cells.
     *
     * <p>So entry follows the pack, like every other number on the row, and storage stays per stock
     * unit, which is what actually delivers the comparability the old rule was reaching for. This is
     * also what the STOCK-IN sheet has always done - its {@code cost_per_unit} is "per whatever this
     * row's counted_in says" - so the two sheets now agree instead of contradicting each other.
     */
    private BigDecimal perStockUnitPriceOf(ImportRowState state, String field) {
        BigDecimal entered = decimalOf(state, field);
        if (entered == null) {
            return null;
        }
        return countedIn(state).toStockUnitPrice(entered);
    }

    private BigDecimal stockUnitsOf(ImportRowState state, String field) {
        BigDecimal entered = decimalOf(state, field);
        return entered == null ? null : toStockUnits(countedIn(state), entered);
    }

    /** {@link #stockUnitsOf} for a low-stock level, which stays a whole number of the stock unit. */
    private Integer wholeStockUnitsOf(ImportRowState state, String field) {
        BigDecimal stockUnits = stockUnitsOf(state, field);
        return stockUnits == null ? null : stockUnits.setScale(0, java.math.RoundingMode.HALF_UP).intValueExact();
    }

    /**
     * {@code round(entered x factorToStockUnit)}, HALF_UP scale 0 - contract section 3.1 - with
     * the overflow turned into an answer rather than an exception.
     *
     * <h2>Why the arithmetic is here at all</h2>
     * It should be {@code UnitOption.toStockUnitQuantity}, and for an integer entry it is exactly
     * that method's result, digit for digit. That method takes an {@code int}, and section 9.1
     * accepts decimals, so a count of 30.5 kegs has nowhere to go through it. The factor is still
     * M1's - derived once by {@code UnitOptions} from the row's own declaration and never
     * recomputed here - so what is duplicated is one multiply and one rounding mode, not the
     * decision this remediation exists to keep single.
     *
     * <p>The right fix is a {@code toStockUnitQuantity(BigDecimal)} overload on {@code UnitOption}
     * that this method and {@code StockInRowHandler.toStockUnits} both delegate to.
     * {@code product/unit/**} is not this module's to write, so it is named here instead of done.
     *
     * @return the amount in stock units, or null when it does not fit an int.
     */
    private static BigDecimal toStockUnits(UnitOption option, BigDecimal entered) {
        BigDecimal converted = option.toStockUnitQuantity(entered);
        // numeric(14, 3), and a level must still fit an int.
        if (converted.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
            return null;
        }
        return converted;
    }

    /** "kegs", "kg" - one option as it reads inside a sentence. */
    private static String spokenOf(UnitOption option) {
        String phrase = UnitOptions.spokenPhrase(option);
        int of = phrase.indexOf(" of ");
        return of > 0 ? phrase.substring(0, of) : phrase;
    }

    /** The stock unit's short symbol, or section 2.1's "units" for a product that has none. */
    private static String symbolOrUnits(String stockUnitCode) {
        String symbol = UnitOptions.symbolOf(stockUnitCode);
        return symbol.isEmpty() ? UnitOptions.NO_STOCK_UNIT_LABEL : symbol;
    }

    /**
     * The vendor trio. {@code vendor_sku} and {@code is_preferred_vendor} hang off
     * {@code vendor_name}: a supplier's code, or a "this is my main supplier" flag, with no
     * supplier named is not a partly-filled row, it is a row whose author meant something we
     * cannot guess.
     *
     * <p>An unmatched supplier name is a WARNING and not an error, on purpose. It is a question
     * for the resolution card above the grid (design 6.4), and the frontend's Continue button is
     * gated on {@code errorCount === 0} - so making it an error would mean an unanswered
     * supplier question blocks the whole import, when the honest answer is "we will import these
     * rows without a supplier unless you tell us otherwise". Saying that out loud is what keeps
     * it from being a silent drop.
     */
    private void validateVendorColumns(
            RowContext ctx, RowValidation.Builder out, String subject, BigDecimal costPrice, boolean creating) {
        String vendorName = ctx.text(ImportFields.VENDOR_NAME);
        String vendorSku = ctx.text(ImportFields.VENDOR_SKU);
        out.value(ImportFields.VENDOR_NAME, vendorName);
        out.value(ImportFields.VENDOR_SKU, vendorSku);

        if (vendorName == null) {
            if (vendorSku != null) {
                out.error(ImportFields.VENDOR_SKU, "VENDOR_SKU_NEEDS_VENDOR",
                        "This row gives a supplier's own code for %s but does not say which supplier.".formatted(subject));
            }
            return;
        }

        Optional<ValueResolution> resolution = ctx.resolution(ImportFields.VENDOR_NAME);
        if (resolution.isPresent()) {
            return;
        }
        if (vendorDirectory.match(ctx.tenantId(), ctx.cache(), vendorName) == null) {
            out.warning(ImportFields.VENDOR_NAME, "VENDOR_UNKNOWN",
                    "%s is not one of your suppliers yet. Answer the supplier question above and we will link "
                            .formatted(ImportCopy.quote(vendorName))
                            + "every row that names them - otherwise " + subject + " is imported without a supplier.");
        }
    }

    /** Design 6.3's three update rules. See the class javadoc for why each one is loud. */
    private void applyUpdateRules(
            RowContext ctx,
            RowValidation.Builder out,
            Product existing,
            String subject,
            BigDecimal quantity,
            String unitOfMeasure,
            BigDecimal costPrice,
            UnitOption countedIn) {
        BigDecimal factor = countedIn == null ? BigDecimal.ONE : countedIn.factorToStockUnit();

        // (1) Stock is not changed from this sheet, and the grid says so - but only when the row
        // actually asks for a different figure. A downloaded sheet carries today's stock on every
        // row, and warning about all of them would bury the one that changed.
        if (quantity != null && quantity.signum() > 0
                && !sameNumber(quantity, existing.getQuantityOnHand().divide(factor, 3, java.math.RoundingMode.HALF_UP))) {
            out.warning(ImportFields.OPENING_STOCK, "QUANTITY_IGNORED_ON_UPDATE",
                    "Stock can't be changed from this sheet, so this number is ignored. Use Record a delivery for "
                            + "what arrived, or a stock adjustment after a count.");
        }

        // (2) unit_of_measure is immutable once the product has any movement. Contract 8.12.
        // A product with no unit yet may be given one (task 1.8's fix, from a sheet).
        if (unitOfMeasure != null
                && existing.getUnitOfMeasure() != null
                && !Objects.equals(unitOfMeasure, existing.getUnitOfMeasure())
                && hasMovements(ctx.tenantId(), ctx.cache(), existing.getId())) {
            String current = ImportCopy.unitLabel(existing.getUnitOfMeasure());
            out.error(ImportFields.STOCK_UNIT, "UNIT_IMMUTABLE",
                    "%s has already had stock recorded in %s, so we cannot change its stock unit - "
                            .formatted(existing.getName(), current == null ? "its current unit" : current)
                            + "everything already in the ledger is counted that way. Add a separate product if you "
                            + "now buy it in " + ImportCopy.unitLabel(unitOfMeasure) + ".");
        }

        // (3) cost_price is the weighted average and belongs to stockIn. On an update row it
        // sets the vendor line's lastCostPrice instead - which is the thing the user meant - and
        // there is nowhere to put it when the row names no supplier.
        if (costPrice != null && ctx.text(ImportFields.VENDOR_NAME) == null
                && !(existing.getCostPrice() != null && sameNumber(costPrice, existing.getCostPrice().multiply(factor)))) {
            out.warning(ImportFields.COST_PRICE, "COST_PRICE_NEEDS_VENDOR",
                    "%s already has a cost worked out from what you have actually paid, so this column only ".formatted(subject)
                            + "updates a supplier's price. Name the supplier on this row and we will update theirs.");
        }
    }

    /** Equal to the cent - what a spreadsheet round trip preserves. */
    private static boolean sameNumber(BigDecimal left, BigDecimal right) {
        return left.setScale(2, java.math.RoundingMode.HALF_UP).compareTo(right.setScale(2, java.math.RoundingMode.HALF_UP)) == 0;
    }

    private Product findById(UUID tenantId, ImportBatchCache cache, UUID id) {
        return cache.get(CACHE_PRODUCTS_BY_ID, id, key -> productRepository.findByIdAndClientId(id, tenantId).orElse(null));
    }

    // ----------------------------------------------------------- validateBatch

    /**
     * Duplicate SKUs, continuation rows and the preferred-supplier flag - the three rules no
     * single row can decide.
     *
     * <h2>Design 7.1's convention, and the error it narrows</h2>
     * "Multiple vendors for one product = repeat the SKU on consecutive rows, with only the
     * vendor columns filled on the continuation rows." This is Odoo's one-to-many import
     * convention exactly, and it means the flat "duplicate SKU within file" error M2's parser
     * still raises has to be narrowed here: a repeated SKU naming a *different* supplier is a
     * second vendor line, and a repeated SKU with the same supplier, or none, stays an error.
     *
     * <p>The discriminator is supplier identity rather than physical row adjacency. The spec
     * describes the convention as consecutive rows because that is how people write them, but it
     * states the *rule* in terms of the supplier - and a file whose rows for one product are
     * separated by a blank line the reader dropped, or sorted by supplier rather than by
     * product, is still unambiguous. Requiring adjacency would reject a legible file on a
     * technicality; requiring a distinct supplier rejects exactly the ambiguous case and nothing
     * else.
     *
     * <p>Continuation rows carrying non-supplier values get a warning rather than silence. The
     * parent row owns the product's details, so a name or price on a continuation row is not
     * read - and a user who typed one needs to be told, or they will believe they changed
     * something.
     *
     * <h2>Multiple main suppliers</h2>
     * An error, matching {@code uq_product_vendors_preferred}, the partial unique index. Left to
     * the database it would surface as a constraint violation half way through the commit
     * transaction, which rolls back the whole import and names a constraint rather than a row.
     */
    @Override
    public void validateBatch(BatchContext ctx) {
        warnAboutRepeatedNames(ctx);
        checkBarcodes(ctx);
        Map<String, List<ImportRowState>> bySku = new LinkedHashMap<>();
        for (ImportRowState state : ctx.states()) {
            String sku = state.text(ImportFields.SKU);
            if (sku == null) {
                continue;
            }
            bySku.computeIfAbsent(sku.toUpperCase(Locale.ROOT), key -> new ArrayList<>()).add(state);
        }

        for (List<ImportRowState> group : bySku.values()) {
            if (group.size() == 1) {
                continue;
            }
            ImportRowState parent = group.get(0);
            Set<String> vendorsSeen = new LinkedHashSet<>();
            String parentVendor = foldedVendor(parent);
            if (parentVendor != null) {
                vendorsSeen.add(parentVendor);
            }

            for (ImportRowState state : group.subList(1, group.size())) {
                String vendor = foldedVendor(state);
                if (vendor == null || !vendorsSeen.add(vendor)) {
                    state.addError(RowIssue.error(ImportFields.SKU, "DUPLICATE_SKU",
                            "This row repeats the code from row %d. If it is the same product from a second supplier, "
                                    .formatted(parent.excelRow())
                                    + "name that supplier; otherwise it is a duplicate and we would create the same "
                                    + "product twice."));
                    continue;
                }

                // A genuine second supplier. Retract the required-field complaints validate()
                // raised for the columns this row is not expected to carry - the parent row owns
                // them - and nest it in the grid.
                state.setContinuationOf(parent.excelRow());
                state.clearErrors(ImportFields.NAME, "NAME_REQUIRED");
                state.clearErrors(ImportFields.UNIT_PRICE, "UNIT_PRICE_REQUIRED");
                state.clearErrors(ImportFields.SKU, "SKU_EXISTS");
                state.clearErrors(ImportFields.SKU, "SKU_NOT_FOUND");
                warnAboutIgnoredColumns(state, parent);

            }
        }
    }

    /** Two rows in one file adding a product with the same name - almost always one product twice. */
    /**
     * A barcode identifies exactly one product in a company - {@code uq_products_client_barcode},
     * the partial unique index (task 3.3). Checked here for the same reason the preferred-supplier
     * rule is: left to the database it surfaces as a constraint violation half way through the
     * commit, which rolls back the whole import and names an index rather than a row.
     *
     * <p>Two rows sharing one, and a row claiming one another product already has, are both
     * errors. A row that is simply updating the product that already owns that barcode is not.
     */
    private void checkBarcodes(BatchContext ctx) {
        Map<String, ImportRowState> seen = new LinkedHashMap<>();
        for (ImportRowState state : ctx.states()) {
            String barcode = state.text(ImportFields.BARCODE);
            if (barcode == null || barcode.isBlank()) {
                continue;
            }
            String key = barcode.trim().toUpperCase(Locale.ROOT);
            ImportRowState first = seen.putIfAbsent(key, state);
            if (first != null) {
                state.addError(RowIssue.error(ImportFields.BARCODE, "DUPLICATE_BARCODE",
                        "Row %d already has this barcode. A barcode can only be on one product, or a scan would not know which."
                                .formatted(first.excelRow())));
                continue;
            }
            Product owner = productRepository
                    .findByClientIdAndBarcodeAndActiveTrue(ctx.tenantId(), barcode.trim())
                    .orElse(null);
            if (owner != null && !owner.getId().equals(state.getResolvedEntityId())) {
                state.addError(RowIssue.error(ImportFields.BARCODE, "BARCODE_TAKEN",
                        "%s already has this barcode. A barcode can only be on one product."
                                .formatted(owner.getName())));
            }
        }
    }

    private void warnAboutRepeatedNames(BatchContext ctx) {
        Map<String, ImportRowState> firstByName = new LinkedHashMap<>();
        for (ImportRowState state : ctx.states()) {
            if (state.isSkipped() || state.getResolvedEntityId() != null) {
                continue;
            }
            String name = state.text(ImportFields.NAME);
            if (name == null) {
                continue;
            }
            ImportRowState first = firstByName.putIfAbsent(foldName(name), state);
            if (first != null) {
                state.addWarning(RowIssue.warning(ImportFields.NAME, "NAME_REPEATED_IN_FILE",
                        "Row %d also adds a product called %s. If they are the same product, leave one out."
                                .formatted(first.excelRow(), ImportCopy.quote(name))));
            }
        }
    }

    private void warnAboutIgnoredColumns(ImportRowState state, ImportRowState parent) {
        List<String> ignorable = List.of(
                ImportFields.NAME, ImportFields.DESCRIPTION, ImportFields.UNIT_PRICE,
                ImportFields.OPENING_STOCK, ImportFields.LOW_STOCK_ALERT_AT,
                ImportFields.STOCK_UNIT, ImportFields.PACK, ImportFields.UNITS_PER_PACK);
        for (String field : ignorable) {
            if (state.value(field) != null) {
                state.addWarning(RowIssue.warning(field, "CONTINUATION_COLUMN_IGNORED",
                        "Only the supplier columns are read on this row - the product's own details come from row %d."
                                .formatted(parent.excelRow())));
                return;
            }
        }
    }

    private String foldedVendor(ImportRowState state) {
        return ValueMappings.normalizeKey(state.text(ImportFields.VENDOR_NAME));
    }

    // -------------------------------------------------------- unresolvedValues

    /**
     * Supplier names nothing matches, collapsed to one question each.
     *
     * <p>Only suppliers. Unit codes are deliberately NOT surfaced here even though design 6.4
     * lists them, because M2's forgiving parse already absorbs almost all of them and whatever
     * survives is answered better as a cell error carrying a suggestion and a
     * {@code bulkFixCount} - which is contract section 4's {@code [Fix all 12 "KGS" rows]}
     * affordance, the same one decision applied to the same twelve rows. Asking the same
     * question in two places on one screen is worse than asking it well in one.
     */
    /**
     * Only {@code vendor_name}. It is the one column this handler asks a question about, and
     * {@link #resolveVendor} handles all five arms of the answer - so the engine's generic
     * LITERAL/BLANK substitution must stay off it. Every other column is an ordinary value and
     * takes the generic path, which is what makes the unit column's bulk fix work at all.
     */
    @Override
    public java.util.Set<String> selfResolvedColumns() {
        return java.util.Set.of(ImportFields.VENDOR_NAME);
    }

    @Override
    public List<UnresolvedValue> unresolvedValues(BatchContext ctx) {
        boolean mayCreate = hasAuthority("MANAGE_VENDORS");
        Map<String, List<Integer>> rowsByValue = new LinkedHashMap<>();
        Map<String, String> originalSpelling = new LinkedHashMap<>();

        for (ImportRowState state : ctx.states()) {
            if (state.isSkipped()) {
                continue;
            }
            String vendorName = state.text(ImportFields.VENDOR_NAME);
            if (vendorName == null) {
                continue;
            }
            String folded = ValueMappings.normalizeKey(vendorName);
            if (vendorDirectory.match(ctx.tenantId(), ctx.cache(), vendorName) != null) {
                continue;
            }
            originalSpelling.putIfAbsent(folded, vendorName);
            rowsByValue.computeIfAbsent(folded, key -> new ArrayList<>()).add(state.excelRow());
        }

        List<UnresolvedValue> unresolved = new ArrayList<>();
        for (Map.Entry<String, List<Integer>> entry : rowsByValue.entrySet()) {
            String value = originalSpelling.get(entry.getKey());
            unresolved.add(new UnresolvedValue(
                    ImportFields.VENDOR_NAME,
                    "Supplier",
                    value,
                    entry.getValue().size(),
                    // Capped: a name on four thousand rows does not need four thousand numbers
                    // on the wire, and the card only ever shows the first handful.
                    entry.getValue().stream().limit(50).toList(),
                    UnresolvedValue.Kind.VENDOR,
                    vendorDirectory.suggestionsFor(ctx.tenantId(), ctx.cache(), value),
                    mayCreate,
                    true,
                    false,
                    ctx.valueMappings().resolutionFor(ImportFields.VENDOR_NAME, value).orElse(null)));
        }
        return unresolved;
    }

    // ---------------------------------------------------------------- preview

    @Override
    public CommitPreview preview(BatchContext ctx) {
        Tally tally = tally(ctx);
        int total = tally.creates + tally.updates;

        CommitPreview.Builder preview = CommitPreview.builder()
                .headline("Import %s from %s".formatted(ImportCopy.rows(total), ctx.session().getOriginalFilename()))
                .confirmLabel("Import " + ImportCopy.rows(total))
                // Worded from design 9.4's mock, which is also contract section 4's example.
                .line("create", "Create", tally.creates,
                        ImportCopy.qualified(tally.creates, "new", "product", "products"))
                .line("update", "Update", tally.updates,
                        ImportCopy.qualified(tally.updates, "existing", "product", "products"))
                .line("skip", "Skip", tally.skipped, ImportCopy.rows(tally.skipped) + " you marked as skipped")
                .line("vendors", "Suppliers", tally.vendorsToCreate,
                        ImportCopy.qualified(tally.vendorsToCreate, "new", "supplier", "suppliers")
                                + " will be added to your directory")
                .line("categories", "Categories", tally.categoriesToCreate,
                        ImportCopy.qualified(tally.categoriesToCreate, "new", "category", "categories")
                                + " will be added");

        // The Stock line exists because design 3's fix means an import now touches the ledger,
        // and design 9.4 is explicit that a user must not discover that afterwards.
        if (tally.openingProducts > 0) {
            preview.always("stock", "Stock", tally.openingProducts,
                    "Opening balance of %s recorded across %s"
                            .formatted(quantityPhrase(tally), ImportCopy.products(tally.openingProducts)));
        }
        // Multi-branch (UX section 5.14): a price set here is the price at every branch - said before
        // the import, not discovered after. Only when the person's prices will actually be applied.
        int branches = branchCount(ctx.tenantId());
        if (tally.priced > 0 && branches > 1 && sellingPricePermission.allows(ctx.actingUserId())) {
            preview.always("prices", "Prices", tally.priced,
                    "%s, at all %d branches".formatted(
                            tally.priced == 1 ? "1 price is set" : tally.priced + " prices are set", branches));
        }
        if (total == 0) {
            preview.blockedReason("There is nothing left to import - every row is either skipped or still has "
                    + "something to fix.");
        }
        return preview.build();
    }

    /**
     * The opening-balance total, in ledger terms - UNIT_UX_CONTRACT.md section 6.3 applied to the
     * catalog import.
     *
     * <h2>What this used to say, and why it was the same defect as P0-4</h2>
     * It summed every row's opening stock into one number and then labelled it with the single
     * unit if the file happened to use one, else the bare word "units". A catalog of rice in
     * kilograms and cartons of oil previewed as "3,400 units" - a quantity that is not recorded
     * anywhere, cannot be checked against anything, and reads as though we had understood the
     * file. Section 6.3 forbids exactly that: "a bare sum of mixed entered quantities must not
     * appear anywhere", and the catalog import is named in the following sentence.
     *
     * <p>The totals are in stock units even though the cells are in packs, and that is section
     * 6.3's rule rather than a convenience: "a bare sum of mixed entered quantities must not
     * appear anywhere", and since section 9.1 a column of bare numbers on a catalog file IS
     * mixed - thirty kegs on one row, six hundred pieces on the next. Each stock unit gets its
     * own total, converted through the same factor the commit will use.
     *
     * <p>There is no bracketed "(190 kegs)" half at the summary level, and its absence is
     * deliberate: it would have to name a different pack for every row it summed. The per-row
     * pairing non-negotiable 3 asks for lives on the row, as {@code _base_quantity_text}.
     */
    private String quantityPhrase(Tally tally) {
        return ImportCopy.quantityTotals(tally.openingByStockUnit);
    }

    private int branchCount(java.util.UUID clientId) {
        return (int) branchRepository.findAllByClientId(clientId).stream().filter(branch -> branch.isActive()).count();
    }

    private static final class Tally {
        int creates;
        int updates;
        int skipped;
        int vendorsToCreate;
        int categoriesToCreate;
        int openingProducts;
        /** Rows that set a selling price: one price serves every branch (multi-branch section 5.14). */
        int priced;
        /** Stock-unit symbol to the opening stock counted in it. Insertion-ordered by file order. */
        final Map<String, BigDecimal> openingByStockUnit = new LinkedHashMap<>();
    }

    private Tally tally(BatchContext ctx) {
        Tally tally = new Tally();
        for (ImportRowState state : ctx.states()) {
            if (state.isSkipped()) {
                tally.skipped++;
                continue;
            }
            if (!state.isCommittable() || state.getContinuationOf() != null) {
                continue;
            }
            if (state.text(ImportFields.UNIT_PRICE) != null) {
                tally.priced++;
            }
            if (state.getResolvedEntityId() == null) {
                tally.creates++;
                // Summed in LEDGER terms - section 6.3 - which since section 9.1 means
                // converting the row's pack count first. A preview that added up bags and
                // millilitres because both cells happen to hold a bare number would be the exact
                // "bare sum of mixed entered quantities" 6.3 forbids.
                BigDecimal quantity = stockUnitsOf(state, ImportFields.OPENING_STOCK);
                if (quantity != null && quantity.signum() > 0) {
                    tally.openingProducts++;
                    tally.openingByStockUnit.merge(
                            symbolOrUnits(state.text(ImportFields.STOCK_UNIT)), quantity, BigDecimal::add);
                }
            } else {
                tally.updates++;
            }
        }
        tally.vendorsToCreate = (int) distinctCreateNewVendors(ctx).size();
        tally.categoriesToCreate = newCategoryNames(ctx).size();
        return tally;
    }

    /** Category names the file uses that the company does not have yet, once each. */
    private Set<String> newCategoryNames(BatchContext ctx) {
        Set<String> existing = new java.util.HashSet<>();
        companyCategoryRepository.findAllByClientIdOrderByNameAsc(ctx.tenantId())
                .forEach(category -> existing.add(category.getName().toLowerCase(Locale.ROOT)));
        Set<String> wanted = new LinkedHashSet<>();
        for (ImportRowState state : ctx.states()) {
            if (state.isSkipped() || !state.isCommittable() || state.getContinuationOf() != null) {
                continue;
            }
            String name = state.text(ImportFields.CATEGORY);
            if (name != null && !existing.contains(name.trim().toLowerCase(Locale.ROOT))) {
                wanted.add(name.trim().toLowerCase(Locale.ROOT));
            }
        }
        return wanted;
    }

    private Map<String, ValueResolution> distinctCreateNewVendors(BatchContext ctx) {
        Map<String, ValueResolution> wanted = new LinkedHashMap<>();
        for (ImportRowState state : ctx.states()) {
            if (!state.isCommittable()) {
                continue;
            }
            String vendorName = state.text(ImportFields.VENDOR_NAME);
            if (vendorName == null) {
                continue;
            }
            ctx.valueMappings()
                    .resolutionFor(ImportFields.VENDOR_NAME, vendorName)
                    .filter(ValueResolution::isCreateNew)
                    .ifPresent(resolution -> wanted.putIfAbsent(ValueMappings.normalizeKey(vendorName), resolution));
        }
        return wanted;
    }

    // ----------------------------------------------------------------- commit

    /**
     * One transaction, all-or-nothing, every written row stamped (design 6.5).
     *
     * <p>Order is load-bearing. Suppliers are created first because a product's vendor line
     * needs one; products next; vendor lines after that, so a continuation row's supplier
     * attaches to a product that exists; opening balances last, because
     * {@code StockManagementService.stockIn} refuses a receipt with no supplier on a product that
     * already has vendor lines, and those lines have just been written.
     *
     * <p>Nothing here reimplements stock logic. Design 8.2's instruction - "each valid row is a
     * {@code StockInRequest} against {@code StockManagementService.stockIn()}... do not
     * reimplement any of it" - applies to the opening balance exactly as it does to bulk
     * stock-in, so unit conversion, the weighted-average cost and the cached rollups are all the
     * existing code's.
     */
    @Override
    public CommitOutcome commit(BatchContext ctx) {
        UUID batchId = ctx.session().getId();
        Map<String, CompanyVendor> createdVendors = createResolvedVendors(ctx);
        reserveGeneratedSkus(ctx);

        int created = 0;
        int updated = 0;
        int skipped = 0;
        int movements = 0;

        Map<Integer, Product> productsByExcelRow = new LinkedHashMap<>();

        for (ImportRowState state : ctx.states()) {
            if (state.isSkipped()) {
                state.setOutcome(ImportFields.OUTCOME_SKIPPED);
                state.setOutcomeMessage("You marked this row as skipped.");
                skipped++;
                continue;
            }
            if (!state.isCommittable()) {
                // Unreachable on a normal commit - the engine refuses to start one while any row
                // still has a blocking error - but recorded rather than assumed away, so the
                // report of a run that somehow got here is still complete.
                state.setOutcome(ImportFields.OUTCOME_FAILED);
                state.setOutcomeMessage("This row still had something to fix.");
                continue;
            }
            if (state.getContinuationOf() != null) {
                // Folded into its parent; the vendor pass below picks it up.
                state.setOutcome(ImportFields.OUTCOME_SKIPPED);
                state.setOutcomeMessage("Added as a second supplier for the product on row %d."
                        .formatted(state.getContinuationOf()));
                skipped++;
                continue;
            }

            if (state.getResolvedEntityId() == null) {
                Product product = createProduct(ctx, state, batchId);
                productsByExcelRow.put(state.excelRow(), product);
                state.setOutcome(ImportFields.OUTCOME_CREATED);
                state.setOutcomeMessage("Created.");
                created++;
            } else {
                Product product = productRepository
                        .findByIdAndClientId(state.getResolvedEntityId(), ctx.tenantId())
                        .orElseThrow(() -> new IllegalStateException(
                                "Row " + state.excelRow() + " resolved to a product that is no longer there"));
                snapshotBeforeUpdate(state, product);
                updateProduct(ctx, state, product);
                productsByExcelRow.put(state.excelRow(), product);
                state.setOutcome(ImportFields.OUTCOME_UPDATED);
                state.setOutcomeMessage("Updated.");
                updated++;
            }
        }
        productRepository.flush();

        for (ImportRowState state : ctx.states()) {
            if (!state.isCommittable() || state.isSkipped()) {
                continue;
            }
            Integer parentRow = state.getContinuationOf();
            Product product = productsByExcelRow.get(parentRow == null ? state.excelRow() : parentRow);
            if (product != null) {
                applyVendorLine(ctx, state, product, createdVendors);
            }
        }

        for (ImportRowState state : ctx.states()) {
            if (!state.isCommittable() || state.isSkipped() || state.getContinuationOf() != null) {
                continue;
            }
            if (!ImportFields.OUTCOME_CREATED.equals(state.getOutcome())) {
                continue;
            }
            Product product = productsByExcelRow.get(state.excelRow());
            if (recordOpeningBalance(ctx, state, product, createdVendors, batchId)) {
                movements++;
            }
        }

        int total = created + updated;
        List<CommitPreview.Line> lines = new ArrayList<>();
        if (created > 0) {
            lines.add(new CommitPreview.Line("create", "Created", created, ImportCopy.products(created) + " created"));
        }
        if (updated > 0) {
            lines.add(new CommitPreview.Line("update", "Updated", updated, ImportCopy.products(updated) + " updated"));
        }
        if (skipped > 0) {
            lines.add(new CommitPreview.Line("skip", "Skipped", skipped, ImportCopy.rows(skipped) + " skipped"));
        }
        if (!createdVendors.isEmpty()) {
            lines.add(new CommitPreview.Line("vendors", "Suppliers", createdVendors.size(),
                    ImportCopy.suppliers(createdVendors.size()) + " added to your directory"));
        }
        if (movements > 0) {
            lines.add(new CommitPreview.Line("stock", "Stock", movements,
                    "Opening stock recorded for " + ImportCopy.products(movements)));
        }
        return new CommitOutcome(
                "Imported " + ImportCopy.rows(total), lines, created, updated, skipped, 0,
                createdVendors.size(), 0, movements);
    }

    private Map<String, CompanyVendor> createResolvedVendors(BatchContext ctx) {
        Map<String, CompanyVendor> created = new LinkedHashMap<>();
        for (Map.Entry<String, ValueResolution> entry : distinctCreateNewVendors(ctx).entrySet()) {
            String name = entry.getValue().payloadText("name");
            if (name == null) {
                continue;
            }
            CompanyVendor vendor = vendorDirectory.createInline(name);
            created.put(entry.getKey(), vendor);
            // The pass cache said "no such supplier" a moment ago and would keep saying it.
            ctx.cache().invalidate("vendors-by-name", ctx.tenantId());
        }
        return created;
    }

    /**
     * One locked reservation for the whole batch (see {@code
     * SkuGenerationService.generateAndReserveBlock}), not one round trip per creating row. A
     * no-op when the tenant does not have auto-generation on - {@code validate()} left every
     * row's {@code sku} exactly as the file supplied it in that case, and {@link #createProduct}
     * needs nothing new to read.
     *
     * <p>Writes straight into each row's {@link ImportRowState#getNormalized()}, the same idiom
     * {@link #snapshotBeforeUpdate} uses - so {@link #createProduct}'s existing {@code
     * state.text(ImportFields.SKU)} picks up the generated value with no logic of its own, exactly
     * as it already does for a file-supplied one.
     */
    private void reserveGeneratedSkus(BatchContext ctx) {
        if (!productSkuSettingsService.isEnabled(ctx.tenantId())) {
            return;
        }
        List<ImportRowState> creatingStates = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (ImportRowState state : ctx.states()) {
            // Only the blanks: a row that brought its own code keeps it.
            if (isCreatingRow(state) && state.text(ImportFields.SKU) == null) {
                creatingStates.add(state);
                names.add(state.text(ImportFields.NAME));
            }
        }
        if (creatingStates.isEmpty()) {
            return;
        }
        List<String> generatedSkus = skuGenerationService.generateAndReserveBlock(ctx.tenantId(), names);
        // A code typed in this same sheet isn't saved yet, so the generator can't see it: never hand it out twice.
        Set<String> typed = new java.util.HashSet<>();
        for (ImportRowState state : ctx.states()) {
            String own = state.text(ImportFields.SKU);
            if (own != null && !creatingStates.contains(state)) {
                typed.add(own.toLowerCase(java.util.Locale.ROOT));
            }
        }
        for (int i = 0; i < creatingStates.size(); i++) {
            String sku = generatedSkus.get(i);
            while (typed.contains(sku.toLowerCase(java.util.Locale.ROOT))) {
                sku = skuGenerationService.generateAndReserveOne(ctx.tenantId(), names.get(i));
            }
            creatingStates.get(i).getNormalized().put(ImportFields.SKU, sku);
        }
    }

    /** The exact predicate {@link #commit}'s own loop uses to decide "this row calls {@link #createProduct}". */
    private boolean isCreatingRow(ImportRowState state) {
        return !state.isSkipped() && state.isCommittable() && state.getContinuationOf() == null
                && state.getResolvedEntityId() == null;
    }

    private Product createProduct(BatchContext ctx, ImportRowState state, UUID batchId) {
        // One lookup, two questions: the price (SellingPolicy) and the moderation status below.
        Client owner = sellerDirectory.findSellerOfRecord(ctx.tenantId()).orElse(null);
        // A sheet's selling prices need CHANGE_SELLING_PRICES (V52, UX section 5.14); without it the row
        // still imports, without its price.
        boolean keepsSellingPrice = sellingPolicy.showsSellingPrice(owner)
                && sellingPricePermission.allows(ctx.actingUserId());
        boolean perPack = keepsSellingPrice && sellingPricePerPack(ctx.tenantId(), ctx.cache());
        Product created = productRepository.saveAndFlush(Product.builder()
                .name(state.text(ImportFields.NAME))
                .sku(state.text(ImportFields.SKU))
                .description(state.text(ImportFields.DESCRIPTION))
                .barcode(state.text(ImportFields.BARCODE))
                .unitPrice(keepsSellingPrice && !perPack ? decimalOf(state, ImportFields.UNIT_PRICE) : null)
                .costPrice(perStockUnitPriceOf(state, ImportFields.COST_PRICE))
                // Zero, always. Contract section 8.1: no quantity reaches quantity_on_hand
                // without a StockMovement, and the opening-balance stockIn below is the only
                // thing allowed to move it.
                .quantityOnHand(BigDecimal.ZERO)
                .incomingQuantity(0)
                // Section 9.1: the cell counts packs when the row declares one, and
                // products.low_stock_threshold is compared against quantity_on_hand, which is in
                // stock units. Converting here rather than storing what was typed is what stops
                // a 5-keg alert firing at 5 ml.
                .lowStockThreshold(wholeStockUnitsOf(state, ImportFields.LOW_STOCK_ALERT_AT))
                .measures(new ArrayList<>(measuresOf(state)))
                .unitOfMeasure(state.text(ImportFields.STOCK_UNIT))
                .packagingUnit(state.text(ImportFields.PACK))
                .packagingSize(packSizeOf(state))
                .active(true)
                .approvalStatus(ProductModerationRules.initialStatusFor(owner))
                .companyCategory(categoryFor(ctx, state))
                .importBatchId(batchId)
                .build());
        // For the branch the sheet was uploaded for (V92); the main branch when it names none (V94).
        productBranchService.add(created, ctx.session().getBranchId());
        if (perPack && decimalOf(state, ImportFields.UNIT_PRICE) != null) {
            // Per what the row counts, and kept as typed: "5,000 a carton" stays 5,000 a carton.
            sellingPriceService.apply(created, decimalOf(state, ImportFields.UNIT_PRICE), sellingPriceUnitOf(state));
        }
        return created;
    }

    /** The unit a row's selling price is per: its pack's code when it counts packs, else null (the stock unit). */
    private String sellingPriceUnitOf(ImportRowState state) {
        UnitOption option = countedIn(state);
        return option.isStockUnit() ? null : option.code();
    }

    /**
     * The pre-update snapshot undo reads back.
     *
     * <p>M1's note names the gap this fills: {@code products.import_batch_id} is set on CREATE
     * only, so "created by this batch" is a column but "touched by this batch" is not, and an
     * update's undo has to consult the row snapshot for the second set. The snapshot is of the
     * *entity before the change*, not of the file - the file is what it was changed to.
     *
     * <p>Only the fields this handler is capable of changing are captured. Snapshotting the whole
     * product would make an undo silently revert something a different feature changed in the
     * meantime, which is a far worse outcome than an undo that reverts slightly less.
     */
    private void snapshotBeforeUpdate(ImportRowState state, Product product) {
        Map<String, Object> before = new LinkedHashMap<>();
        before.put(BEFORE_CATEGORY_ID,
                product.getCompanyCategory() == null ? null : product.getCompanyCategory().getId().toString());
        before.put(ImportFields.NAME, product.getName());
        before.put(ImportFields.SKU, product.getSku());
        before.put(ImportFields.DESCRIPTION, product.getDescription());
        before.put(ImportFields.BARCODE, product.getBarcode());
        before.put(ImportFields.ALSO_USED_IN, product.getMeasures() == null ? List.of() : product.getMeasures().stream()
                .map(measure -> Map.of("name", measure.name(), "size", measure.size().toPlainString(),
                        "hidden", measure.hiddenNow()))
                .toList());
        before.put(ImportFields.UNIT_PRICE, product.getUnitPrice() == null ? null : product.getUnitPrice().toPlainString());
        before.put(BEFORE_PRICE_ENTERED, product.getUnitPriceEntered() == null ? null : product.getUnitPriceEntered().toPlainString());
        before.put(BEFORE_PRICE_ENTERED_UNIT, product.getUnitPriceEnteredUnit());
        before.put(ImportFields.LOW_STOCK_ALERT_AT, product.getLowStockThreshold());
        before.put(ImportFields.STOCK_UNIT, product.getUnitOfMeasure());
        before.put(ImportFields.PACK, product.getPackagingUnit());
        before.put(ImportFields.UNITS_PER_PACK,
                product.getPackagingSize() == null ? null : product.getPackagingSize().toPlainString());
        state.getNormalized().put(ImportFields.BEFORE, before);
    }

    /**
     * Applies only the columns the file actually carried. A blank cell on an update row means
     * "I did not say anything about this", not "set it to nothing" - a supplier's price list
     * with no description column must not wipe every description in the catalog.
     *
     * <p>{@code quantityOnHand} and {@code costPrice} are conspicuously absent. See the class
     * javadoc.
     */
    private void updateProduct(BatchContext ctx, ImportRowState state, Product product) {
        boolean keepsSellingPrice = sellingPolicy.showsSellingPrice(ctx.tenantId());

        String sku = state.text(ImportFields.SKU);
        if (state.text(ImportFields.REF) != null && sku != null && !sku.equalsIgnoreCase(product.getSku())
                && !productSkuSettingsService.isEnabled(ctx.tenantId())) {
            product.setSku(sku);
        }

        if (state.text(ImportFields.NAME) != null) {
            product.setName(state.text(ImportFields.NAME));
        }
        if (state.text(ImportFields.DESCRIPTION) != null) {
            product.setDescription(state.text(ImportFields.DESCRIPTION));
        }
        if (state.text(ImportFields.BARCODE) != null) {
            product.setBarcode(state.text(ImportFields.BARCODE));
        }
        // A sheet adds or re-weighs the units it names and never takes one off (UNITS_PLAN.md Part 5): a blank cell, or
        // one left out, says nothing about it. Taking one off is the product page's, where a used one is kept hidden.
        if (state.text(ImportFields.ALSO_USED_IN) != null) {
            List<ProductMeasure> merged = new ArrayList<>(product.getMeasures() == null ? List.of() : product.getMeasures());
            for (ProductMeasure named : measuresOf(state)) {
                merged.removeIf(measure -> measure.name().equalsIgnoreCase(named.name()));
                merged.add(named);
            }
            product.setMeasures(merged);
        }
        Integer alertAt = wholeStockUnitsOf(state, ImportFields.LOW_STOCK_ALERT_AT);
        if (alertAt != null) {
            product.setLowStockThreshold(alertAt);
        }
        if (state.text(ImportFields.STOCK_UNIT) != null) {
            product.setUnitOfMeasure(state.text(ImportFields.STOCK_UNIT));
        }
        if (state.text(ImportFields.PACK) != null) {
            product.setPackagingUnit(state.text(ImportFields.PACK));
        }
        if (packSizeOf(state) != null) {
            product.setPackagingSize(packSizeOf(state));
        }
        // After the pack, so a price per carton is converted by the carton this row describes.
        SellingPriceService.Snapshot priceBefore = SellingPriceService.Snapshot.of(product);
        if (keepsSellingPrice && decimalOf(state, ImportFields.UNIT_PRICE) != null
                && sellingPricePermission.allows(ctx.actingUserId())) {
            // Through the one writer, so the typed price and the change log stay in step (V47).
            sellingPriceService.apply(product, decimalOf(state, ImportFields.UNIT_PRICE),
                    sellingPricePerPack(ctx.tenantId(), ctx.cache()) ? sellingPriceUnitOf(state) : null);
        } else {
            // A pack that changed size re-derives the per-unit price from the typed one, as the form does.
            sellingPriceService.reconcile(product);
        }
        sellingPriceService.recordIfChanged(product, priceBefore, ProductPriceChange.Source.IMPORT, ctx.actingUserId());
        CompanyCategory category = categoryFor(ctx, state);
        if (category != null) {
            product.setCompanyCategory(category);
        }
    }

    /**
     * The row's category, found by name or created - once per name per commit, however many rows
     * name it. Null when the row names none.
     */
    private CompanyCategory categoryFor(BatchContext ctx, ImportRowState state) {
        String name = state.text(ImportFields.CATEGORY);
        if (name == null) {
            return null;
        }
        return ctx.cache().get(CACHE_CATEGORIES, name.trim().toLowerCase(Locale.ROOT),
                key -> companyCategoryService.findOrCreate(ctx.tenantId(), name));
    }

    /** A category name is free text, within the length a category may have. */
    private void validateCategory(RowContext ctx, RowValidation.Builder out, String subject) {
        String category = ctx.text(ImportFields.CATEGORY);
        if (category != null && category.trim().length() > CompanyCategory.NAME_MAX_LENGTH) {
            out.error(ImportFields.CATEGORY, "CATEGORY_TOO_LONG",
                    "Category names can be at most %d characters - shorten the one given for %s."
                            .formatted(CompanyCategory.NAME_MAX_LENGTH, subject));
            out.value(ImportFields.CATEGORY, category);
            return;
        }
        out.value(ImportFields.CATEGORY, category == null ? null : category.trim());
    }

    /**
     * Creates or updates the {@code ProductVendor} line this row names.
     *
     * <p>Written directly rather than through {@code ProductVendorService.findOrCreateForReceipt}
     * because that method is about a *receipt* and rolls a delivered quantity into the line's
     * cached rollups. A catalog row that names a supplier without a quantity is asserting a
     * relationship, not recording a delivery, and passing zero through the receipt path to get
     * the find-or-create would be using it for something it does not mean. Rows that DO carry an
     * opening balance still go through it, from {@link #recordOpeningBalance}.
     */
    private void applyVendorLine(
            BatchContext ctx, ImportRowState state, Product product, Map<String, CompanyVendor> createdVendors) {
        CompanyVendor vendor = resolveVendor(ctx, state, createdVendors);
        if (vendor == null) {
            return;
        }
        ProductVendor line = productVendorRepository
                .findByClientIdAndProductIdAndCompanyVendorId(ctx.tenantId(), product.getId(), vendor.getId())
                .orElse(null);
        if (line == null) {
            long existingLines = productVendorRepository.countByClientIdAndProductId(ctx.tenantId(), product.getId());
            line = ProductVendor.builder()
                    .product(product)
                    .companyVendor(vendor)
                    // First line on a product is automatically preferred - the same rule
                    // MULTI_VENDOR_INVENTORY_DESIGN.md 5.1/7.3 states and findOrCreateForReceipt
                    // already implements, restated here rather than diverged from.
                    .isPreferred(existingLines == 0)
                    .quantityOnHandFromVendor(BigDecimal.ZERO)
                    .totalQuantityReceived(BigDecimal.ZERO)
                    .build();
            // Persisted before its pack is touched below - a pack's FK needs a parent id, and
            // vendorSku/lastCostPrice no longer live on this row itself (V24).
            line = productVendorRepository.saveAndFlush(line);
        }
        // vendorSku/lastCostPrice moved onto this vendor's default pack
        // (MULTI_PACK_PER_VENDOR_DESIGN.md section 4.2); a catalog row has no notion of "which
        // pack", so - like every other pre-V24 caller of this row - it means the default one.
        BigDecimal costPrice = perStockUnitPriceOf(state, ImportFields.COST_PRICE);
        productVendorService.applyDefaultPackFields(line, state.text(ImportFields.VENDOR_SKU), costPrice);

        // BULK_IMPORT_CX_PLAN.md task 1.6: the supplier named on a product's own row is its main
        // supplier. A continuation row (an older sheet's second supplier) never takes it over.
        if (state.getContinuationOf() == null && !line.isPreferred()) {
            // Demote first, flush, then promote. uq_product_vendors_preferred is a partial
            // unique index and two preferred rows existing even momentarily inside the
            // transaction trips it.
            productVendorRepository
                    .findByClientIdAndProductIdAndIsPreferredTrue(ctx.tenantId(), product.getId())
                    .ifPresent(current -> {
                        current.setPreferred(false);
                        productVendorRepository.saveAndFlush(current);
                    });
            line.setPreferred(true);
            productVendorRepository.saveAndFlush(line);
        }
    }

    private CompanyVendor resolveVendor(
            BatchContext ctx, ImportRowState state, Map<String, CompanyVendor> createdVendors) {
        String vendorName = state.text(ImportFields.VENDOR_NAME);
        if (vendorName == null) {
            return null;
        }
        Optional<ValueResolution> resolution =
                ctx.valueMappings().resolutionFor(ImportFields.VENDOR_NAME, vendorName);
        if (resolution.isPresent()) {
            ValueResolution answer = resolution.get();
            if (answer.isBlank() || answer.isSkipRows()) {
                return null;
            }
            if (answer.isCreateNew()) {
                return createdVendors.get(ValueMappings.normalizeKey(vendorName));
            }
            if (answer.isExisting()) {
                return companyVendorById(ctx, answer.id());
            }
            if (answer.isLiteral()) {
                vendorName = answer.value();
            }
        }
        return vendorDirectory.match(ctx.tenantId(), ctx.cache(), vendorName);
    }

    private CompanyVendor companyVendorById(BatchContext ctx, UUID id) {
        return vendorDirectory.byFoldedName(ctx.tenantId(), ctx.cache()).values().stream()
                .filter(vendor -> vendor.getId().equals(id))
                .findFirst()
                .orElse(null);
    }

    /**
     * The opening balance - design 3's fix, and the reason a catalog import touches the ledger.
     *
     * <p>Only ever on a row that creates a product (design 6.7, stated in exactly those words).
     * Goes through {@code stockIn} rather than setting {@code quantityOnHand}, which is contract
     * section 8.1's non-negotiable: no quantity reaches that column without a movement.
     *
     * @return true if a movement was written.
     */
    private boolean recordOpeningBalance(
            BatchContext ctx,
            ImportRowState state,
            Product product,
            Map<String, CompanyVendor> createdVendors,
            UUID batchId) {
        // In STOCK units, converted once, here. Section 9.1's cell counts packs.
        BigDecimal quantity = stockUnitsOf(state, ImportFields.OPENING_STOCK);
        if (product == null || quantity == null || quantity.signum() <= 0) {
            return false;
        }
        CompanyVendor vendor = resolveVendor(ctx, state, createdVendors);
        if (vendor == null) {
            // A continuation row may have added a supplier even though the parent named none: the opening
            // stock is theirs, as it always was.
            vendor = productVendorRepository
                    .findByClientIdAndProductIdAndIsPreferredTrue(ctx.tenantId(), product.getId())
                    .map(ProductVendor::getCompanyVendor)
                    .orElse(null);
        }
        stockManagementService.stockIn(
                product.getId(),
                new StockInRequest(
                        quantity,
                        // The quantity above is ALREADY in stock units and the unit below is
                        // therefore null - factor 1, stockIn converts nothing. That is not a
                        // shortcut, it is the only shape that can carry this row.
                        //
                        // A StockInRequest has ONE unit for both of its numbers: the quantity is
                        // per that unit and the price is per that unit (section 3.2). Section 9.1
                        // puts the catalog row's quantity in PACKS while section 9.2 keeps its
                        // cost_price per STOCK UNIT - deliberately, because a per-stock-unit cost
                        // is the only figure comparable across suppliers whose packs differ. A
                        // mixed-basis pair like that cannot travel through one `unit` field:
                        // passing "KEG" would make stockIn divide a price that is already per ml
                        // by fifty, which is P0-1 in the opposite direction.
                        //
                        // (It would also refuse 30.5 kegs outright - StockInRequest.quantity is
                        // an Integer, and section 9.1 accepts decimals. Widening that field to a
                        // BigDecimal is M1's call and would let this call site hand over what the
                        // user typed, which is what StockMovement's entered_quantity/entered_unit
                        // display columns want; until then those two stay null for a catalog
                        // opening balance, and the review grid carries the echo instead.)
                        perStockUnitPriceOf(state, ImportFields.COST_PRICE),
                        OPENING_BALANCE_NOTE,
                        null,
                        vendor == null ? null : vendor.getId(),
                        null,
                        null,
                        OffsetDateTime.now(),
                        null,
                        null)
                        // Opening quantities land at the branch the sheet was uploaded for (V52).
                        .withBranchId(ctx.session().getBranchId()),
                ctx.actingUserId(),
                batchId);
        return true;
    }

    // ------------------------------------------------------------------- undo

    /**
     * Deactivate what it created, put back what it changed, or say why not (design 6.6).
     *
     * <h2>What blocks it</h2>
     * A created product that has since been transacted on. Note carefully what that does
     * <em>not</em> mean: a product created by an import with an opening balance always has a
     * movement - the one the import itself wrote - so "has any movement" would block every undo
     * of the case this feature exists for. What blocks is a movement from outside this batch, or
     * an opening lot that has been drawn from, because unpicking a real sale to make a button
     * work is precisely what contract section 8.10 forbids.
     *
     * <h2>Deactivate, not delete</h2>
     * {@code products.import_batch_id} is {@code ON DELETE RESTRICT} against the session, orders
     * and movements point at products, and a product id may already be sitting in someone's cart.
     * Deactivation is what "undo" honestly means for a catalog row, and it is what design 6.6
     * asks for.
     */
    @Override
    public UndoOutcome undo(ImportSession session) {
        UUID tenantId = session.getClientId();
        UUID batchId = session.getId();

        List<Product> createdProducts = productRepository.findAllByClientIdAndImportBatchId(tenantId, batchId);
        List<StockMovement> batchMovements =
                stockMovementRepository.findAllByClientIdAndImportBatchIdOrderByOccurredAtAsc(tenantId, batchId);

        List<UndoOutcome.Blocker> blockers = new ArrayList<>();
        for (Product product : createdProducts) {
            if (stockMovementRepository.countMovementsOutsideBatch(product.getId(), tenantId, batchId) > 0) {
                blockers.add(new UndoOutcome.Blocker(0, product.getName(), "Stock has moved since",
                        product.getId().toString()));
            }
        }
        for (StockMovement movement : batchMovements) {
            if (movement.getMovementType() == MovementType.IN
                    // Ever drawn on, not "drawn on now": a cancelled sale nets to zero (V46).
                    && stockMovementAllocationRepository.existsByInMovementId(movement.getId())) {
                blockers.add(new UndoOutcome.Blocker(0, movement.getProduct().getName(), "Already sold from",
                        movement.getProduct().getId().toString()));
            }
        }
        if (!blockers.isEmpty()) {
            return UndoOutcome.blocked(
                    // See StockInRowHandler.undo for why this says "all at once" and not
                    // "as a batch" - contract section 8.6 bans the word the spec's own example
                    // sentence happens to use.
                    "%s from this import %s already had stock move since, so it can't be undone all at once. "
                            .formatted(ImportCopy.products(blockers.size()), blockers.size() == 1 ? "has" : "have")
                            + "You can deactivate them one at a time instead.",
                    blockers);
        }

        int movementsReversed = reverseMovements(tenantId, batchId, batchMovements);
        for (Product product : createdProducts) {
            product.setActive(false);
        }
        int reverted = revertUpdatedProducts(session, tenantId);

        List<CommitPreview.Line> lines = new ArrayList<>();
        if (!createdProducts.isEmpty()) {
            lines.add(new CommitPreview.Line("create", "Deactivated", createdProducts.size(),
                    ImportCopy.products(createdProducts.size()) + " this import created were switched off"));
        }
        if (reverted > 0) {
            lines.add(new CommitPreview.Line("update", "Restored", reverted,
                    ImportCopy.products(reverted) + " were put back the way they were"));
        }
        if (movementsReversed > 0) {
            lines.add(new CommitPreview.Line("stock", "Stock", movementsReversed,
                    "Opening stock was reversed for " + ImportCopy.products(movementsReversed)));
        }
        return UndoOutcome.done("This import has been undone.", lines, createdProducts.size(), reverted, movementsReversed);
    }

    /**
     * Compensating {@code ADJUSTMENT} rows, never deletions (contract section 8.10). The ledger
     * is the record of what we believed and when; a reversal is another fact about the world,
     * not an erasure of the first one.
     */
    private int reverseMovements(UUID tenantId, UUID batchId, List<StockMovement> batchMovements) {
        int reversed = 0;
        for (StockMovement movement : batchMovements) {
            if (movement.getMovementType() != MovementType.IN) {
                continue;
            }
            Product product = productRepository
                    .findByIdAndClientIdForUpdate(movement.getProduct().getId(), tenantId)
                    .orElse(null);
            if (product == null) {
                continue;
            }
            branchStockService.apply(
                    product, movement.getBranchId(), branchStockService.areaOf(movement), movement.getQuantity().negate());
            stockMovementRepository.save(StockMovement.builder()
                    .product(product)
                    .branchId(movement.getBranchId())
                    .movementType(MovementType.ADJUSTMENT)
                    .quantity(movement.getQuantity().negate())
                    .note("Reversing an import that was undone")
                    .companyVendor(movement.getCompanyVendor())
                    .occurredAt(OffsetDateTime.now())
                    .importBatchId(batchId)
                    .build());
            if (movement.getCompanyVendor() != null) {
                productVendorRepository
                        .findByClientIdAndProductIdAndCompanyVendorId(
                                tenantId, product.getId(), movement.getCompanyVendor().getId())
                        .ifPresent(line -> {
                            line.setQuantityOnHandFromVendor(
                                    line.getQuantityOnHandFromVendor().subtract(movement.getQuantity()));
                            line.setTotalQuantityReceived(line.getTotalQuantityReceived().subtract(movement.getQuantity()));
                        });
            }
            reversed++;
        }
        return reversed;
    }

    private int revertUpdatedProducts(ImportSession session, UUID tenantId) {
        int reverted = 0;
        for (com.procurepal_services.stock_bridge_api.entity.ImportSessionRow row : rowsOf(session)) {
            Map<String, Object> normalized = row.getNormalized();
            if (normalized == null || !(normalized.get(ImportFields.BEFORE) instanceof Map<?, ?> snapshot)) {
                continue;
            }
            if (row.getResolvedEntityId() == null) {
                continue;
            }
            Product product = productRepository.findByIdAndClientId(row.getResolvedEntityId(), tenantId).orElse(null);
            if (product == null) {
                continue;
            }
            product.setName(asString(snapshot.get(ImportFields.NAME)));
            if (snapshot.get(ImportFields.SKU) != null) {
                product.setSku(asString(snapshot.get(ImportFields.SKU)));
            }
            product.setDescription(asString(snapshot.get(ImportFields.DESCRIPTION)));
            // Only snapshots taken since barcodes existed carry the key; older ones leave it be,
            // so an undo of an older import does not quietly strip a barcode added since.
            if (snapshot.containsKey(ImportFields.BARCODE)) {
                product.setBarcode(asString(snapshot.get(ImportFields.BARCODE)));
            }
            // Only snapshots taken since a product's own units existed (V82) carry them.
            if (snapshot.get(ImportFields.ALSO_USED_IN) instanceof List<?> before) {
                List<ProductMeasure> restored = new ArrayList<>();
                for (Object entry : before) {
                    if (entry instanceof Map<?, ?> measure) {
                        restored.add(new ProductMeasure(String.valueOf(measure.get("name")),
                                new BigDecimal(String.valueOf(measure.get("size"))),
                                Boolean.TRUE.equals(measure.get("hidden")) ? Boolean.TRUE : null));
                    }
                }
                product.setMeasures(restored);
            }
            SellingPriceService.Snapshot priceBefore = SellingPriceService.Snapshot.of(product);
            product.setUnitPrice(asDecimal(snapshot.get(ImportFields.UNIT_PRICE)));
            // A snapshot from before V47 has no typed price; the product had none then either.
            product.setUnitPriceEntered(asDecimal(snapshot.get(BEFORE_PRICE_ENTERED)));
            product.setUnitPriceEnteredUnit(asString(snapshot.get(BEFORE_PRICE_ENTERED_UNIT)));
            sellingPriceService.recordIfChanged(product, priceBefore, ProductPriceChange.Source.IMPORT_UNDO, null);
            product.setLowStockThreshold(asInteger(snapshot.get(ImportFields.LOW_STOCK_ALERT_AT)));
            product.setUnitOfMeasure(asString(snapshot.get(ImportFields.STOCK_UNIT)));
            product.setPackagingUnit(asString(snapshot.get(ImportFields.PACK)));
            product.setPackagingSize(asDecimal(snapshot.get(ImportFields.UNITS_PER_PACK)));
            // Only snapshots taken since categories existed carry the key; older ones leave it be.
            if (snapshot.containsKey(BEFORE_CATEGORY_ID)) {
                String categoryId = asString(snapshot.get(BEFORE_CATEGORY_ID));
                product.setCompanyCategory(categoryId == null
                        ? null
                        : companyCategoryRepository.findByIdAndClientId(UUID.fromString(categoryId), tenantId).orElse(null));
            }
            reverted++;
        }
        return reverted;
    }

    /**
     * Rows are reached by session id, and that is safe for exactly the reason M1 gave.
     *
     * <p>{@code ImportSessionRow} has no by-id-alone finder on purpose: rows carry no
     * {@code client_id}, and the only thing enforcing tenancy on them is having loaded the
     * session through the tenant-scoped session repository first. The engine has already done
     * that - {@code undo} is only ever reached through a session the caller was proven to own -
     * so a lookup by that session's id inherits its tenancy rather than bypassing it.
     */
    private List<com.procurepal_services.stock_bridge_api.entity.ImportSessionRow> rowsOf(ImportSession session) {
        return importSessionRowRepository.findAllBySessionIdOrderByExcelRowAsc(session.getId());
    }

    // ----------------------------------------------------------------- helpers

    private Product findBySku(UUID tenantId, ImportBatchCache cache, String sku) {
        return cache.get(CACHE_PRODUCTS_BY_SKU, sku.toUpperCase(Locale.ROOT),
                key -> productRepository.findByClientIdAndSku(tenantId, sku).orElse(null));
    }

    private boolean hasMovements(UUID tenantId, ImportBatchCache cache, UUID productId) {
        return Boolean.TRUE.equals(cache.get(CACHE_MOVEMENT_EXISTS, productId,
                id -> stockMovementRepository.existsByProductIdAndClientId(id, tenantId)));
    }

    /** Whether the caller holds an authority, for the permission-gated inline-creation offers. */
    static boolean hasAuthority(String authority) {
        var authentication = org.springframework.security.core.context.SecurityContextHolder.getContext()
                .getAuthentication();
        return authentication != null
                && authentication.getAuthorities().stream()
                        .anyMatch(granted -> authority.equals(granted.getAuthority()));
    }

    /**
     * The pack size on a row, whichever sheet it came from - PACK_ENTRY_REDESIGN.md section 15.
     *
     * <p>An older sheet leaves a NUMBER here. A new one leaves the `contains` phrase, normalized
     * by {@link #validate} to its canonical spelling ("50 ml", never "12 x 750 ml"), which is
     * what keeps re-validation idempotent: the phrase parses back to the same unit and size on
     * every pass. Reading it with a plain {@code asDecimal} is the bug this replaces - "50 ml" is
     * not a decimal, so the pack silently vanished and thirty kegs of 50 ml committed as 30 ml.
     */
    private static BigDecimal packSizeOf(ImportRowState state) {
        Object value = state.value(ImportFields.UNITS_PER_PACK);
        if (!(value instanceof String text)) {
            return asDecimal(value);
        }
        try {
            return new BigDecimal(text.trim());
        } catch (NumberFormatException phrase) {
            return PackContents.parse(text).map(PackContents::packSize).orElse(null);
        }
    }

    private static BigDecimal decimalOf(ImportRowState state, String field) {
        return asDecimal(state.value(field));
    }

    private static Integer intOf(ImportRowState state, String field) {
        return asInteger(state.value(field));
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static BigDecimal asDecimal(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        return new BigDecimal(value.toString());
    }

    private static Integer asInteger(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        return Integer.valueOf(value.toString());
    }
}
