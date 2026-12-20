package com.procurepal_services.stock_bridge_api.product;

import com.procurepal_services.stock_bridge_api.product.unit.UnitOptions;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOption;
import com.procurepal_services.stock_bridge_api.product.unit.InvalidMeasureException;
import com.procurepal_services.stock_bridge_api.product.unit.ProductMeasures;
import com.procurepal_services.stock_bridge_api.product.unit.ProductMeasure;
import com.procurepal_services.stock_bridge_api.selling.SellingPricePermission;
import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.CompanyVendor;
import com.procurepal_services.stock_bridge_api.entity.Product;
import com.procurepal_services.stock_bridge_api.entity.ProductPriceChange;
import com.procurepal_services.stock_bridge_api.expected.ExpectedDeliveryService;
import com.procurepal_services.stock_bridge_api.marketplace.SellerDirectory;
import com.procurepal_services.stock_bridge_api.selling.SellingPolicy;
import com.procurepal_services.stock_bridge_api.selling.SellingPriceService;
import com.procurepal_services.stock_bridge_api.marketplace.moderation.ProductModerationRules;
import com.procurepal_services.stock_bridge_api.marketplace.moderation.ProductModerationService;
import com.procurepal_services.stock_bridge_api.product.bulk.ProductExcelService;
import com.procurepal_services.stock_bridge_api.product.bulk.ProductTemplateContext;
import com.procurepal_services.stock_bridge_api.entity.ProductVendor;
import com.procurepal_services.stock_bridge_api.entity.ProductVendorPack;
import com.procurepal_services.stock_bridge_api.product.bulk.ProductVendorSnapshot;
import com.procurepal_services.stock_bridge_api.product.dto.CreateProductRequest;
import com.procurepal_services.stock_bridge_api.product.dto.ProductResponse;
import com.procurepal_services.stock_bridge_api.product.dto.UpdateProductRequest;
import com.procurepal_services.stock_bridge_api.product.sku.ProductSkuSettingsService;
import com.procurepal_services.stock_bridge_api.product.sku.SkuGenerationService;
import com.procurepal_services.stock_bridge_api.product.sku.dto.ProductSkuSettingsResponse;
import com.procurepal_services.stock_bridge_api.product.sku.dto.SkuPreviewResponse;
import com.procurepal_services.stock_bridge_api.product.sku.dto.UpdateProductSkuSettingsRequest;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOfMeasure;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOfMeasureRole;
import com.procurepal_services.stock_bridge_api.repository.CompanyVendorRepository;
import com.procurepal_services.stock_bridge_api.repository.ProductRepository;
import com.procurepal_services.stock_bridge_api.repository.ProductVendorPackRepository;
import com.procurepal_services.stock_bridge_api.repository.ProductVendorRepository;
import com.procurepal_services.stock_bridge_api.repository.StockMovementRepository;
import com.procurepal_services.stock_bridge_api.security.AuthenticatedUserPrincipal;
import com.procurepal_services.stock_bridge_api.stock.StockManagementService;
import com.procurepal_services.stock_bridge_api.stock.dto.StockInRequest;
import com.procurepal_services.stock_bridge_api.storage.S3ImageService;
import com.procurepal_services.stock_bridge_api.storage.UploadResult;
import com.procurepal_services.stock_bridge_api.tenant.TenantContext;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * All reads/writes go through ProductRepository's tenant-scoped methods (or
 * ProductSpecifications, which adds an explicit client_id predicate) - see
 * UserManagementService for the same principle applied to users.
 *
 * <h2>This is also a SELLER's catalogue editor</h2>
 * The same endpoints serve a buying company managing its private stock list and a
 * vendor managing the products it sells, because to the tenant they are the same
 * screen. Moderation therefore has to be applied here rather than on a separate
 * vendor-only surface, and it has to be applied CONDITIONALLY - a buying company must
 * never be dragged into a review queue for editing its own napkin count. The condition
 * lives in {@link ProductModerationRules}; this class only calls it.
 */
@Service
@RequiredArgsConstructor
public class ProductManagementService {

    /**
     * The note on every {@code StockMovement} an import's opening balance writes, spelled exactly
     * as BULK_IMPORT_DESIGN.md section 3 specifies. Fixed rather than composed because it is
     * user-facing text on the movement history, and because it is the string anything looking for
     * "stock that came in from a spreadsheet rather than a delivery" will match on.
     */

    /** Where a new product's opening stock lands (V52). */
    /** Who may set a selling price (V52). */
    private final SellingPricePermission sellingPricePermission;
    private final com.procurepal_services.stock_bridge_api.selling.BranchPriceService branchPriceService;
    private final NeedsALookService needsALookService;
    private final com.procurepal_services.stock_bridge_api.branch.BranchStockService branchStockService;
    private final com.procurepal_services.stock_bridge_api.branch.BranchAccessService branchAccessService;
    private final com.procurepal_services.stock_bridge_api.product.category.CompanyCategoryService companyCategoryService;
    private final com.procurepal_services.stock_bridge_api.product.group.ProductGroupService productGroupService;
    private final com.procurepal_services.stock_bridge_api.repository.CompanyCategoryRepository companyCategoryRepository;
    private final ProductRepository productRepository;
    private final com.procurepal_services.stock_bridge_api.repository.ClientRepository clientRepository;
    private final ProductBranchService productBranchService;
    private final EveryBranchStockQuery everyBranchStockQuery;
    private final org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate jdbc;
    private final S3ImageService s3ImageService;
    private final ProductExcelService productExcelService;
    private final SellerDirectory sellerDirectory;
    /** Every question about what a selling price means here - SELLING_PRICE_PLAN.md section 4.1. */
    private final SellingPolicy sellingPolicy;
    /** The one writer of a product's selling price, and its change log (section 4.5). */
    private final SellingPriceService sellingPriceService;
    private final ProductModerationService productModerationService;
    /**
     * V19: the buyer-side product<->vendor join - see {@code ProductVendor}. Used here only to
     * populate {@code ProductResponse.preferredVendorName}; every other vendor-management
     * operation (adding a line, editing cost/packaging, toggling preferred) lives in
     * {@code companyvendor.ProductVendorService} instead.
     */
    private final ProductVendorRepository productVendorRepository;
    private final ProductVendorPackRepository productVendorPackRepository;
    /** Backs the V19 {@code unitOfMeasure} immutability guard in {@link #update}. */
    private final StockMovementRepository stockMovementRepository;
    /**
     * Reused, not reimplemented, for {@code CreateProductRequest.initialVendor}: {@code stockIn}
     * already owns the ledger write, the weighted-average cost recalculation and the
     * find-or-create {@code ProductVendor} line, and a second copy of that logic here would be
     * the one that drifts. See {@link #create}.
     */
    private final StockManagementService stockManagementService;
    /** Links a new product's suppliers, several at once, each with its pack and price (2026-11-10). */
    private final com.procurepal_services.stock_bridge_api.companyvendor.ProductVendorService productVendorService;
    /**
     * The tenant's own supplier directory. Two uses, both added with the per-tenant template: the
     * {@code vendor_name} dropdown a template is generated with, and resolving what an imported
     * row's {@code vendor_name} cell refers to. Read-only from here - creating a directory entry
     * is {@code CompanyVendorService}'s job, and an import must never create one silently (see
     * {@link #openingBalanceVendorId}).
     */
    private final CompanyVendorRepository companyVendorRepository;
    private final ProductSkuSettingsService productSkuSettingsService;
    private final ExpectedDeliveryService expectedDeliveryService;
    private final SkuGenerationService skuGenerationService;

    @Transactional(readOnly = true)
    public Page<ProductResponse> list(String search, Boolean active, Pageable pageable) {
        return list(search, active, null, null, pageable);
    }

    @Transactional(readOnly = true)
    public Page<ProductResponse> list(String search, Boolean active, UUID categoryId, Pageable pageable) {
        return list(search, active, categoryId, null, pageable);
    }

    @Transactional(readOnly = true)
    public Page<ProductResponse> list(
            String search, Boolean active, UUID categoryId, StockStatus stockStatus, Pageable pageable) {
        return list(search, active, categoryId, stockStatus, null, pageable);
    }

    /** {@code hasSellingPrice}: see {@code ProductSpecifications.forTenant}. */
    @Transactional(readOnly = true)
    public Page<ProductResponse> list(
            String search, Boolean active, UUID categoryId, StockStatus stockStatus, Boolean hasSellingPrice, Pageable pageable) {
        UUID tenantId = requireTenantId();
        Page<Product> page = productRepository.findAll(
                ProductSpecifications.forTenant(tenantId, search, active, categoryId, stockStatus, hasSellingPrice), pageable);
        Map<UUID, String> preferredVendorNames = preferredVendorNamesFor(tenantId, page.getContent());
        Map<UUID, Boolean> hasMultiplePacks = hasMultiplePacksFor(page.getContent());
        // Task 3.1's "and 10 coming", in one query for the page rather than one per row - the
        // same reason the preferred vendors above are batched.
        Map<UUID, BigDecimal> expected = expectedDeliveryService.outstandingByProduct(
                tenantId, page.getContent().stream().map(Product::getId).toList());
        return page.map(product -> ProductResponse.from(
                        product,
                        preferredVendorNames.get(product.getId()),
                        null,
                        hasMultiplePacks.getOrDefault(product.getId(), false))
                .withExpectedQuantity(expected.get(product.getId())));
    }

    /**
     * The list for a person at a multi-branch company (Phase 4, MULTI_BRANCH_BUILD_PLAN.md section 6):
     * at {@code branchId}, the stock filter and each row's figure are that branch's; with no branch,
     * the company's, LOW meaning low somewhere they see. Every row carries the branches' figures, as
     * the phone's catalogue rows do. A one-branch company gets exactly the list it always had.
     */
    @Transactional(readOnly = true)
    public Page<ProductResponse> list(
            String search, Boolean active, UUID categoryId, StockStatus stockStatus, Boolean hasSellingPrice,
            Pageable pageable, UUID userId, UUID branchId) {
        UUID tenantId = requireTenantId();
        if (userId == null || !branchStockService.isMultiBranch(tenantId)) {
            return withAreaStock(list(search, active, categoryId, stockStatus, hasSellingPrice, pageable), userId);
        }
        List<UUID> scope = branchAccessService.stockScope(userId, branchId);
        Page<Product> page = branchId != null
                ? productRepository.findAll(
                        ProductSpecifications.atBranch(tenantId, search, active, categoryId, stockStatus, hasSellingPrice, branchId),
                        pageable)
                : stockStatus == StockStatus.LOW || stockStatus == StockStatus.OK
                        ? everyBranchStockQuery.page(tenantId, search, active, categoryId, stockStatus, hasSellingPrice, scope, pageable)
                        : productRepository.findAll(
                                ProductSpecifications.forTenant(tenantId, search, active, categoryId, stockStatus, hasSellingPrice),
                                pageable);
        Map<UUID, String> preferredVendorNames = preferredVendorNamesFor(tenantId, page.getContent());
        Map<UUID, Boolean> hasMultiplePacks = hasMultiplePacksFor(page.getContent());
        Map<UUID, BigDecimal> expected = expectedDeliveryService.outstandingByProduct(
                tenantId, page.getContent().stream().map(Product::getId).toList());
        Map<UUID, Integer> thresholds = new java.util.HashMap<>();
        page.getContent().forEach(product -> thresholds.put(product.getId(), product.getLowStockThreshold()));
        Map<UUID, List<com.procurepal_services.stock_bridge_api.branch.dto.BranchFigure>> figures =
                branchStockService.figures(tenantId, thresholds.keySet(), branchAccessService.openViewBranchIds(userId), thresholds);
        Map<UUID, List<com.procurepal_services.stock_bridge_api.selling.BranchPriceService.ListPrice>> branchPrices =
                branchPriceService.pricesOf(tenantId, thresholds.keySet(), branchAccessService.openViewBranchIds(userId));
        return withAreaStock(page.map(product -> {
            ProductResponse response = ProductResponse.from(
                            product, preferredVendorNames.get(product.getId()), null,
                            hasMultiplePacks.getOrDefault(product.getId(), false))
                    .withExpectedQuantity(expected.get(product.getId()))
                    .withBranchPrices(branchPrices.get(product.getId()));
            List<com.procurepal_services.stock_bridge_api.branch.dto.BranchFigure> rows =
                    figures == null ? null : figures.get(product.getId());
            if (rows == null) {
                return response;
            }
            response = response.withBranchStock(rows);
            if (branchId != null) {
                for (var figure : rows) {
                    if (figure.branchId().equals(branchId)) {
                        return response.atBranch(figure);
                    }
                }
            }
            return response;
        }), userId);
    }

    /**
     * Each product of {@code page} with its figure in each area (V60, STOCK_AREAS_PART_1.md) of the
     * branches {@code userId} sees that have more than one. The page as it is when none has.
     */
    private Page<ProductResponse> withAreaStock(Page<ProductResponse> page, UUID userId) {
        if (userId == null || page.isEmpty()) {
            return page;
        }
        Map<UUID, List<com.procurepal_services.stock_bridge_api.branch.dto.AreaFigure>> figures =
                branchStockService.areaFigures(
                        page.getContent().stream().map(ProductResponse::id).toList(),
                        branchAccessService.openViewBranchIds(userId));
        return figures == null ? page : page.map(response -> response.withAreaStock(figures.get(response.id())));
    }

    @Transactional(readOnly = true)
    public ProductResponse get(UUID id) {
        return get(id, null);
    }

    /** Low-stock levels per branch (V52), for branches this person sees, at a multi-branch company. */
    @Transactional
    public void setBranchThresholds(UUID id, List<ProductController.BranchThreshold> thresholds, UUID userId) {
        UUID tenantId = requireTenantId();
        Product product = findTenantProductOrThrow(id);
        if (!branchStockService.isMultiBranch(tenantId)) {
            throw new com.procurepal_services.stock_bridge_api.branch.BranchChangeRefusedException(
                    "Your company has one branch: set the product's own low-stock level instead.");
        }
        List<UUID> visible = branchAccessService.viewBranchIds(userId);
        for (ProductController.BranchThreshold threshold : thresholds) {
            if (threshold.branchId() == null || !visible.contains(threshold.branchId())) {
                throw new com.procurepal_services.stock_bridge_api.branch.BranchNotFoundException();
            }
            branchStockService.setThreshold(tenantId, product.getId(), threshold.branchId(), threshold.lowStockThreshold());
        }
    }

    /**
     * The product page: {@link #get(UUID)} plus the product at each branch {@code userId} sees (V52,
     * MULTI_BRANCH_UX_PLAN.md section 5.9), at a company with more than one.
     */
    @Transactional(readOnly = true)
    public ProductResponse get(UUID id, UUID userId) {
        UUID tenantId = requireTenantId();
        Product product = findTenantProductOrThrow(id);
        String preferredVendorName = productVendorRepository
                .findByClientIdAndProductIdAndIsPreferredTrue(tenantId, id)
                .map(vendor -> vendor.getCompanyVendor().getName())
                .orElse(null);
        boolean hasMultiplePacks = hasMultiplePacksFor(List.of(product)).getOrDefault(id, false);
        ProductResponse response = ProductResponse.from(product, preferredVendorName, null, hasMultiplePacks)
                .withExpectedQuantity(
                        expectedDeliveryService.outstandingByProduct(tenantId, List.of(id)).get(id))
                .withBranches(productBranchService.branchesOf(id))
                .withBranchPrices(branchPriceService.pricesOf(product.getClientId(), List.of(id)).get(id));
        if (userId == null) {
            return response;
        }
        java.util.Map<UUID, List<com.procurepal_services.stock_bridge_api.branch.dto.AreaFigure>> areas =
                branchStockService.areaFigures(List.of(id), branchAccessService.openViewBranchIds(userId));
        if (areas != null) {
            response = response.withAreaStock(branchStockService.withLastCounted(id, areas.get(id)));
        }
        java.util.Map<UUID, Integer> threshold = new java.util.HashMap<>();
        threshold.put(id, product.getLowStockThreshold());
        java.util.Map<UUID, List<com.procurepal_services.stock_bridge_api.branch.dto.BranchFigure>> figures =
                branchStockService.figures(tenantId, List.of(id), branchAccessService.openViewBranchIds(userId), threshold);
        if (figures == null) {
            return response;
        }
        // The product page's extras (section 6): when each branch last counted it, and its own level.
        java.util.Map<UUID, java.time.OffsetDateTime> lastCounted = new java.util.HashMap<>();
        java.util.Map<UUID, Integer> ownLevels = new java.util.HashMap<>();
        jdbc.query("""
                SELECT branch_id, MAX(occurred_at) AS counted FROM stock_movements
                WHERE client_id = :clientId AND product_id = :productId AND is_count GROUP BY branch_id
                """, new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                        .addValue("clientId", tenantId).addValue("productId", id),
                rs -> {
                    lastCounted.put(rs.getObject("branch_id", UUID.class),
                            rs.getTimestamp("counted").toInstant().atOffset(java.time.ZoneOffset.UTC));
                });
        jdbc.query("""
                SELECT branch_id, low_stock_threshold FROM branch_stock
                WHERE product_id = :productId AND low_stock_threshold IS NOT NULL
                """, new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("productId", id),
                rs -> {
                    ownLevels.put(rs.getObject("branch_id", UUID.class), rs.getInt("low_stock_threshold"));
                });
        return response.withBranchStock(figures.get(id).stream()
                .map(figure -> figure.withDetail(lastCounted.get(figure.branchId()), ownLevels.get(figure.branchId())))
                .toList());
    }

    /**
     * Batched, not per-row: {@code Product.vendors} is a LAZY association specifically so a
     * page of products never pays for loading it unless something explicitly asks - see that
     * field's javadoc. One query for the whole page, with {@code companyVendor} eagerly joined,
     * rather than one query per row.
     */
    private Map<UUID, String> preferredVendorNamesFor(UUID tenantId, List<Product> products) {
        if (products.isEmpty()) {
            return Map.of();
        }
        List<UUID> productIds = products.stream().map(Product::getId).toList();
        return productVendorRepository.findPreferredByClientIdAndProductIdIn(tenantId, productIds).stream()
                .collect(Collectors.toMap(
                        vendor -> vendor.getProduct().getId(), vendor -> vendor.getCompanyVendor().getName()));
    }

    /**
     * Batched, same N+1-avoidance shape as {@link #preferredVendorNamesFor}: one query against
     * {@code product_vendor_packs} for the whole page rather than one per row.
     *
     * <p>A product "has multiple packs" when more than one distinct (container, size) shape is
     * in play for it - its own catalog pack (a fact independent of any vendor,
     * MULTI_PACK_PER_VENDOR_DESIGN.md section 3) plus every one of its vendors' packs. A product
     * whose only pack is its own, with zero vendor-specific overrides, reports {@code false} -
     * that field is not "a default among several", it is the only one.
     */
    public Map<UUID, Boolean> hasMultiplePacksFor(List<Product> products) {
        if (products.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Set<String>> shapesByProduct = new HashMap<>();
        for (Product product : products) {
            if (product.getPackagingUnit() == null) continue;
            shapesByProduct
                    .computeIfAbsent(product.getId(), id -> new HashSet<>())
                    .add(packShapeKey(product.getPackagingUnit(), product.getPackagingSize()));
        }
        List<UUID> productIds = products.stream().map(Product::getId).toList();
        for (ProductVendorPackRepository.PackShape shape :
                productVendorPackRepository.findPackShapesByProductIdIn(productIds)) {
            shapesByProduct
                    .computeIfAbsent(shape.getProductId(), id -> new HashSet<>())
                    .add(packShapeKey(shape.getPackagingUnit(), shape.getPackagingSize()));
        }
        Map<UUID, Boolean> result = new HashMap<>();
        shapesByProduct.forEach((id, shapes) -> result.put(id, shapes.size() > 1));
        return result;
    }

    private static String packShapeKey(String packagingUnit, BigDecimal packagingSize) {
        String unit = packagingUnit == null ? "NONE" : packagingUnit;
        String size = packagingSize == null ? "" : packagingSize.stripTrailingZeros().toPlainString();
        return unit + "|" + size;
    }

    @Transactional(readOnly = true)
    public ProductSkuSettingsResponse getSkuSettings() {
        return productSkuSettingsService.get(requireTenantId());
    }

    @Transactional
    public ProductSkuSettingsResponse updateSkuSettings(UpdateProductSkuSettingsRequest request) {
        return productSkuSettingsService.update(requireTenantId(), request);
    }

    @Transactional(readOnly = true)
    public SkuPreviewResponse previewSku() {
        SkuGenerationService.Preview preview = skuGenerationService.preview(requireTenantId());
        return new SkuPreviewResponse(preview.sku(), preview.nextSequence());
    }

    @Transactional(readOnly = true)
    public List<ProductResponse> lowStock() {
        return productRepository.findLowStockByClientId(requireTenantId()).stream()
                .map(ProductResponse::from)
                .toList();
    }

    /**
     * The low-stock products by id, as {@link #lowStock(UUID, UUID)} judges them (low here at a branch, low
     * anywhere in All branches) - for the stock sheet's and Record a delivery's "Low stock" choice. Null
     * at a one-branch company, where the old company-wide rule is the same thing.
     */
    @Transactional(readOnly = true)
    public List<UUID> lowStockIds(UUID userId, UUID branchId) {
        UUID tenantId = requireTenantId();
        if (userId == null || !branchStockService.isMultiBranch(tenantId)) {
            return null;
        }
        return everyBranchStockQuery.lowAt(tenantId, branchAccessService.stockScope(userId, branchId), LOW_STOCK_LIMIT)
                .stream().map(Product::getId).toList();
    }

    /** How many alerts the Low stock page lists at most at a chain; past this it says to filter Inventory. */
    static final int LOW_STOCK_LIMIT = 2000;

    /**
     * Low stock at a multi-branch company (Phase 4 gap): at a branch, what is low there, with that
     * branch's figures; in All branches, what is low at any branch the person sees, each with its
     * per-branch figures so the page can group by branch. Elsewhere, {@link #lowStock()} as before.
     */
    @Transactional(readOnly = true)
    public List<ProductResponse> lowStock(UUID userId, UUID branchId) {
        UUID tenantId = requireTenantId();
        if (userId == null || !branchStockService.isMultiBranch(tenantId)) {
            return lowStock();
        }
        List<Product> products = everyBranchStockQuery.lowAt(
                tenantId, branchAccessService.stockScope(userId, branchId), LOW_STOCK_LIMIT);
        Map<UUID, Integer> thresholds = new java.util.HashMap<>();
        products.forEach(product -> thresholds.put(product.getId(), product.getLowStockThreshold()));
        Map<UUID, List<com.procurepal_services.stock_bridge_api.branch.dto.BranchFigure>> figures =
                branchStockService.figures(tenantId, thresholds.keySet(), branchAccessService.openViewBranchIds(userId), thresholds);
        return products.stream().map(product -> {
            ProductResponse response = ProductResponse.from(product);
            List<com.procurepal_services.stock_bridge_api.branch.dto.BranchFigure> rows =
                    figures == null ? null : figures.get(product.getId());
            if (rows == null) {
                return response;
            }
            response = response.withBranchStock(rows);
            if (branchId != null) {
                for (var figure : rows) {
                    if (figure.branchId().equals(branchId)) {
                        return response.atBranch(figure);
                    }
                }
            }
            return response;
        }).toList();
    }

    /** Delegates to {@link #create(CreateProductRequest, MultipartFile, UUID)} with no acting user. */
    @Transactional
    public ProductResponse create(CreateProductRequest request, MultipartFile image) {
        return create(request, image, null);
    }

    /**
     * @param actingUserId attributed on the opening {@code StockMovement} when {@code
     *     request.initialVendor()} is present - see {@code StockMovement.createdBy}. The
     *     pre-V19 {@code ProductController} calls the two-argument overload above, which passes
     *     null here (a movement with no {@code createdBy}, same as any other system-attributed
     *     write); a controller that has the authenticated principal available should call this
     *     overload directly instead.
     */
    @Transactional
    public ProductResponse create(CreateProductRequest request, MultipartFile image, UUID actingUserId) {
        UUID tenantId = requireTenantId();
        // Made here, not kept in stock (V90): only where "Sell things you make" is on, and with nothing about stock.
        boolean madeHere = request.isMadeHere();
        if (madeHere && !clientRepository.findById(tenantId).map(Client::isSellsMadeHere).orElse(false)) {
            throw new MadeHereException("Turn on \"Sell things you make\" in Settings to add things you make.");
        }

        // See CreateProductRequest's "sku is conditionally required" javadoc: whichever branch
        // runs, request.sku() plays no further part below - `sku` is the one value this method
        // actually uses.
        // Automatic SKUs fill only the blanks (owner, 2026-12-08): a SKU someone typed is kept, so a company's own
        // codes survive; an empty one is made from the pattern, like RICE-0001.
        String sku;
        if (request.sku() != null && !request.sku().isBlank()) {
            assertSkuAvailable(tenantId, request.sku().trim(), null);
            sku = request.sku().trim();
        } else if (productSkuSettingsService.isEnabled(tenantId)) {
            sku = skuGenerationService.generateAndReserveOne(tenantId, request.name());
        } else {
            throw new SkuRequiredException();
        }

        // One lookup answers three questions: initialStatusFor below (moderation), and the two
        // selling-price questions here - see the class javadoc on "this is also a SELLER's
        // catalogue editor" and SellingPolicy for why those two are asked separately.
        Client owner = sellerDirectory.findSellerOfRecord(tenantId).orElse(null);
        boolean keepsSellingPrice = sellingPolicy.showsSellingPrice(owner);

        // A seller's product IS a listing - the selling price is the entire reason a buyer
        // would look at it - so it may never be created without one. A tenant with no
        // selling price at all has request.unitPrice() simply discarded below rather than
        // rejected, since there is nothing meaningful for the field to mean on stock it only
        // uses, even if a stale client still sends it.
        if (sellingPolicy.requiresSellingPrice(owner) && request.unitPrice() == null) {
            throw new UnitPriceRequiredException();
        }

        // A made-here item (V90) is sold one at a time: "Piece", unless another unit was chosen (owner, 2026-11-17).
        String unitOfMeasure = resolveUnitOfMeasure(
                madeHere && (request.unitOfMeasure() == null || request.unitOfMeasure().isBlank()) ? "PIECE" : request.unitOfMeasure());
        String packagingUnit = resolvePackagingUnit(request.packagingUnit());
        requirePackagingUnitAndSizePaired(packagingUnit, request.packagingSize());
        requirePackagingImpliesUnitOfMeasure(unitOfMeasure, packagingUnit, request.packagingSize());

        // V19: no .companyVendor(...) builder call any more - Product has no such field. A
        // supplier is now linked via ProductVendor, either below (initialVendor) or, for a
        // product created with none, later through ProductVendorService/StockManagementService.
        Product product = Product.builder()
                .name(request.name())
                .sku(sku)
                .barcode(assertBarcodeAvailable(tenantId, request.barcode(), null))
                .description(request.description())
                .lowStockThreshold(madeHere ? null : request.lowStockThreshold())
                .unitOfMeasure(unitOfMeasure)
                .packagingUnit(madeHere ? null : packagingUnit)
                .packagingSize(madeHere ? null : request.packagingSize())
                // UNITS_PLAN.md Part 1: the product's own units, each with what one holds.
                .measures(madeHere ? new ArrayList<>() : new ArrayList<>(ProductMeasures.validate(request.measures(), unitOfMeasure, packagingUnit)))
                .madeHere(madeHere)
                .estimatedCost(madeHere ? request.estimatedCost() : null)
                .quantityOnHand(BigDecimal.ZERO)
                .incomingQuantity(0)
                .active(true)
                // Stated rather than left to the column's PENDING default, so the
                // platform owner's auto-approval is a rule somebody can find. For a
                // vendor this is PENDING and the product enters the moderation queue;
                // for an ordinary buying company it is also PENDING and is never read
                // by anything - see ProductModerationRules.
                .approvalStatus(ProductModerationRules.initialStatusFor(owner))
                .companyCategory(request.categoryId() == null ? null : companyCategoryService.require(request.categoryId()))
                .productGroup(request.groupId() == null ? null : productGroupService.require(request.groupId()))
                .onCatalogue(!Boolean.FALSE.equals(request.onCatalogue()))
                .build();
        product.setUsedInUnit(usedInUnit(product, request.usedInUnit()));
        product.setCountIn(new ArrayList<>(countIn(product, request.countIn())));
        // After the units are set: a price typed per carton is converted by this product's own pack.
        // Without CHANGE_SELLING_PRICES (V52) the product is created without a price - "No price yet",
        // which selling already allows - rather than refused: the rest of what was typed is still wanted.
        boolean branchPricesOn = branchPriceService.isOn(tenantId);
        if (keepsSellingPrice && sellingPricePermission.allows(actingUserId) && !branchPricesOn) {
            sellingPriceService.apply(product, request.unitPrice(), request.unitPriceUnit());
        }
        // Sell in other units (V123): what it is sold in, and a price per unit beside the main one. A marketplace
        // seller's listing has the one price; per unit it is for a company's own till.
        if (keepsSellingPrice && !sellingPolicy.requiresSellingPrice(owner)) {
            product.setSellIn(new ArrayList<>(com.procurepal_services.stock_bridge_api.selling.UnitPrices.sellIn(product, request.sellIn())));
            if (sellingPricePermission.allows(actingUserId) && !branchPricesOn) {
                product.setUnitPrices(new java.util.LinkedHashMap<>(com.procurepal_services.stock_bridge_api.selling.UnitPrices.prices(
                        product, request.unitPrices(), product.getSellIn())));
            }
        }

        List<String> warnings = new ArrayList<>();
        if (hasContent(image)) {
            applyImage(product, image, warnings);
        } else if (request.photoFromProductId() != null) {
            // "Add another like this" (GADGET_SELLERS_PLAN.md §5): the same stored photo, by its URL, and only from this
            // company's own products. Removing a photo later only clears that product's URL, so sharing one is safe.
            productRepository.findById(request.photoFromProductId())
                    .filter(source -> tenantId.equals(source.getClientId()))
                    .map(Product::getImageUrl)
                    .ifPresent(product::setImageUrl);
        }

        // Flushed, not merely saved: request.initialVendor() below (when present) writes a
        // StockMovement through StockManagementService.stockIn in the SAME transaction, and
        // that service locks the product row with a SELECT ... FOR UPDATE against the database
        // - it must already be able to find this row. Same reasoning
        // IncomingStockService.matchOrCreateBuyerProduct's own saveAndFlush documents.
        product = productRepository.saveAndFlush(product);
        // Which branches it is for (V92): as chosen. A caller that doesn't say (an older app): the branch it gets
        // opening stock at, below, else the main branch at commit (V94) - every product has a branch.
        if (Boolean.TRUE.equals(request.allBranches())) {
            productBranchService.set(product, true, List.of());
        } else if (request.branchIds() != null && !request.branchIds().isEmpty()) {
            productBranchService.set(product, false, request.branchIds());
        }
        product = productRepository.saveAndFlush(product);
        if (keepsSellingPrice && branchPricesOn) {
            applyBranchPrices(product, branchPricesOrOne(product, request.branchPrices(), request.unitPrice()),
                    request.unitPriceUnit(), actingUserId);
        }

        String preferredVendorName = null;
        // Its suppliers, several at once (2026-11-10): each linked with its pack and price, nothing received. The
        // first is preferred, as the first linked always is.
        java.util.Map<UUID, CreateProductRequest.SupplierLink> linked = new java.util.LinkedHashMap<>();
        for (CreateProductRequest.SupplierLink link : request.suppliers() == null || madeHere ? List.<CreateProductRequest.SupplierLink>of() : request.suppliers()) {
            if (linked.containsKey(link.companyVendorId())) {
                continue;
            }
            String linkPack = resolvePackagingUnit(link.packagingUnit());
            requirePackagingUnitAndSizePaired(linkPack, link.packagingSize());
            productVendorService.findOrCreateForReceipt(
                    product, link.companyVendorId(), link.vendorSku() == null || link.vendorSku().isBlank() ? null : link.vendorSku().trim(), link.cost(), linkPack,
                    linkPack == null ? null : link.packagingSize(), BigDecimal.ZERO, true);
            linked.put(link.companyVendorId(), link);
        }
        // What's on the shelf now, separately: from one of them (their pack and price), or from nobody named.
        if (request.openingStock() != null && !madeHere) {
            CreateProductRequest.OpeningStock opening = request.openingStock();
            CreateProductRequest.SupplierLink from =
                    opening.companyVendorId() == null ? null : linked.get(opening.companyVendorId());
            UUID openingBranchId = branchStockService.resolveForWrite(opening.branchId(), actingUserId);
            branchAccessService.requireMayRecordAt(actingUserId, openingBranchId);
            // Stock on the shelf at a branch: the product is for that branch too.
            productBranchService.add(product, openingBranchId);
            String fromPack = from == null ? null : resolvePackagingUnit(from.packagingUnit());
            stockManagementService.stockIn(
                    product.getId(),
                    new StockInRequest(
                            opening.quantity(),
                            from == null ? null : from.cost(),
                            "Opening stock",
                            null,
                            opening.companyVendorId(),
                            fromPack,
                            fromPack == null ? null : from.packagingSize(),
                            null,
                            false,
                            null,
                            null,
                            openingBranchId,
                            null),
                    actingUserId);
        }
        if (!linked.isEmpty() || request.openingStock() != null) {
            preferredVendorName = productVendorRepository
                    .findByClientIdAndProductIdAndIsPreferredTrue(tenantId, product.getId())
                    .map(vendor -> vendor.getCompanyVendor().getName())
                    .orElse(null);
        }
        if (request.initialVendor() != null && !madeHere) {
            CreateProductRequest.InitialVendor initialVendor = request.initialVendor();
            // Reused, not reimplemented: stockIn already owns the ledger write, the weighted-
            // average cost recalculation (trivial here since quantityOnHand starts at zero -
            // the new cost IS initialVendor.cost()) and the find-or-create ProductVendor line,
            // which this - the product's very first vendor - makes preferred automatically.
            // "unit" is left null: initialVendor.quantity() is already in the product's own
            // unitOfMeasure, there being no other configured unit yet to offer a toggle for.
            // initialVendor.cost() is therefore already per stock unit, factor 1, and stockIn's
            // V21 price conversion is an identity on this path - contract non-negotiable 8.
            //
            // saveAsSupplierDefault = TRUE, the one place in the codebase that passes it. The
            // guard it opts out of (contract section 3.4) exists to stop a DELIVERY silently
            // redefining a supplier's standing pack; this is not a delivery, it is the form on
            // which the user is configuring the product and its first supplier together, and
            // initialVendor.packagingUnit()/packagingSize() are fields they filled in for
            // exactly that purpose. Defaulting to false here would mean a pack typed on the
            // create-product screen vanished on save - a different broken promise, in the
            // opposite direction.
            // Where the opening stock is (V52): named, or the person's only branch - and they must
            // work there, as for any stock-in they record.
            UUID openingBranchId = branchStockService.resolveForWrite(initialVendor.branchId(), actingUserId);
            branchAccessService.requireMayRecordAt(actingUserId, openingBranchId);
            productBranchService.add(product, openingBranchId);
            stockManagementService.stockIn(
                    product.getId(),
                    new StockInRequest(
                            initialVendor.quantity(),
                            initialVendor.cost(),
                            "Opening stock",
                            null,
                            initialVendor.companyVendorId(),
                            initialVendor.packagingUnit(),
                            initialVendor.packagingSize(),
                            null,
                            true).withBranchId(openingBranchId),
                    actingUserId);
            preferredVendorName = productVendorRepository
                    .findByClientIdAndProductIdAndIsPreferredTrue(tenantId, product.getId())
                    .map(vendor -> vendor.getCompanyVendor().getName())
                    .orElse(null);
        }

        return ProductResponse.from(product, preferredVendorName, warnings.isEmpty() ? null : warnings)
                .withBranches(productBranchService.branchesOf(product.getId()))
                .withBranchPrices(branchPriceService.pricesOf(product.getClientId(), List.of(product.getId())).get(product.getId()));
    }

    /** Delegates to {@link #update(UUID, UpdateProductRequest, MultipartFile, AuthenticatedUserPrincipal)} with no principal - the sku-override permission check treats that as "not permitted." */
    @Transactional
    public ProductResponse update(UUID id, UpdateProductRequest request, MultipartFile image) {
        return update(id, request, image, null);
    }

    @Transactional
    public ProductResponse update(
            UUID id, UpdateProductRequest request, MultipartFile image, AuthenticatedUserPrincipal principal) {
        Product product = findTenantProductOrThrow(id);

        // Same lookup create() makes, against the product's own tenant rather than the
        // caller's TenantContext - the two are the same id here (findTenantProductOrThrow
        // already scoped the row to the caller), but naming it this way says what the
        // question actually is: does the OWNER of this row sell.
        Client owner = sellerDirectory.findSellerOfRecord(product.getClientId()).orElse(null);
        boolean keepsSellingPrice = sellingPolicy.showsSellingPrice(owner);
        boolean requiresSellingPrice = sellingPolicy.requiresSellingPrice(owner);

        // Snapshot the identity fields BEFORE any mutation, so the moderation check at
        // the bottom compares what the listing was against what it became. Captured
        // even for tenants that are not sellers - it is seven string/decimal reads, and
        // making it conditional would mean two code paths through this method.
        String beforeName = product.getName();
        String beforeSku = product.getSku();
        String beforeDescription = product.getDescription();
        String beforeBrand = product.getBrand();
        String beforeImageUrl = product.getImageUrl();
        String beforeUnitOfMeasure = product.getUnitOfMeasure();
        String beforePackagingUnit = product.getPackagingUnit();
        BigDecimal beforePackagingSize = product.getPackagingSize();

        if (request.sku() != null && !request.sku().equals(product.getSku())) {
            // Auto-generation locks the field client-side, but the server is the actual
            // enforcement - see SkuOverrideNotPermittedException. Disabled tenants are
            // unaffected: any MANAGE_PRODUCTS holder may still edit sku freely, exactly as
            // before this feature existed.
            if (productSkuSettingsService.isEnabled(product.getClientId()) && !hasSkuOverrideAuthority(principal)) {
                throw new SkuOverrideNotPermittedException();
            }
            assertSkuAvailable(product.getClientId(), request.sku(), id);
            product.setSku(request.sku());
        }
        if (request.name() != null) {
            product.setName(request.name());
        }
        if (request.description() != null) {
            product.setDescription(request.description());
        }
        // Task 3.3: absent leaves it alone, blank clears it - the only way to take a barcode off a
        // product that was given the wrong one, and what frees it for the product that owns it.
        if (request.barcode() != null) {
            product.setBarcode(request.barcode().isBlank()
                    ? null
                    : assertBarcodeAvailable(product.getClientId(), request.barcode(), id));
        }
        SellingPriceService.Snapshot priceBefore = SellingPriceService.Snapshot.of(product);
        // Which branches it is for (V92): every branch, or exactly the ones sent; absent leaves them.
        if (Boolean.TRUE.equals(request.allBranches())) {
            productBranchService.set(product, true, List.of());
        } else if (request.branchIds() != null) {
            productBranchService.set(product, false, request.branchIds());
        }
        if (request.lowStockThreshold() != null && !product.isMadeHere()) {
            product.setLowStockThreshold(request.lowStockThreshold());
        }
        // A made-here item's rough cost to make one (V90).
        if (product.isMadeHere() && Boolean.TRUE.equals(request.clearEstimatedCost())) {
            product.setEstimatedCost(null);
        } else if (product.isMadeHere() && request.estimatedCost() != null) {
            product.setEstimatedCost(request.estimatedCost());
        }
        if (request.active() != null) {
            product.setActive(request.active());
        }
        if (request.unitOfMeasure() != null) {
            // V19: unitOfMeasure is the unit every historical StockMovement quantity is
            // implicitly recorded in, so it may never actually CHANGE once any movement
            // exists - see Product.unitOfMeasure's javadoc. Resolved against the fixed unit
            // list first (same InvalidUnitOfMeasureException as always for a bad code, since
            // that failure is unconditional), then compared to the RESOLVED existing value -
            // resending the same unit the product already has is a no-op, not a violation, so
            // only an actual change trips the guard.
            String resolvedUnitOfMeasure = resolveUnitOfMeasure(request.unitOfMeasure());
            // A product saved before units existed (null) may be given its first one even with
            // stock recorded - that is the one-time fix of task 1.8, and it names what the
            // numbers already in the ledger were counted in. Changing a unit it HAS stays refused.
            if (product.getUnitOfMeasure() != null
                    && !Objects.equals(resolvedUnitOfMeasure, product.getUnitOfMeasure())
                    && stockMovementRepository.existsByProductIdAndClientId(id, product.getClientId())) {
                throw new UnitOfMeasureImmutableException();
            }
            product.setUnitOfMeasure(resolvedUnitOfMeasure);
        }
        if (request.packagingUnit() != null) {
            product.setPackagingUnit(resolvePackagingUnit(request.packagingUnit()));
        }
        if (request.packagingSize() != null) {
            product.setPackagingSize(request.packagingSize());
        }
        // UNITS_PLAN.md Part 1-3: the product's own units, after the stock unit and pack they're measured against.
        if (request.measures() != null) {
            product.setMeasures(new ArrayList<>(mergedMeasures(product, request.measures())));
        }
        if (request.usedInUnit() != null) {
            product.setUsedInUnit(usedInUnit(product, request.usedInUnit()));
        } else if (product.getUsedInUnit() != null
                && UnitOptions.resolveKey(UnitOptions.forProduct(product), product.getUsedInUnit()).isEmpty()) {
            // Its unit was taken off or hidden: stock-outs start in the stock unit again.
            product.setUsedInUnit(null);
        }
        if (request.countIn() != null) {
            product.setCountIn(new ArrayList<>(countIn(product, request.countIn())));
        } else if (product.getCountIn() != null && !product.getCountIn().isEmpty()) {
            // A count unit taken off or hidden drops out; none left is the default again.
            List<UnitOption> options = UnitOptions.forProduct(product);
            product.setCountIn(new ArrayList<>(product.getCountIn().stream()
                    .filter(key -> UnitOptions.resolveKey(options, key).isPresent()).toList()));
        }
        // The selling price, after the units: a price typed per carton converts by the pack as it
        // now stands, and a pack that changed size re-derives the per-piece price from what was
        // typed (SellingPriceService.reconcile). A tenant with no selling price at all has a stale
        // client still sending one silently ignored rather than applied or rejected.
        // A change of price - not the current one sent back with the rest of the form - needs
        // CHANGE_SELLING_PRICES (V52, UX section 5.14). A pack resize re-deriving it is not one.
        // Prices per branch on (V107): the one price is only a copy of the main branch's, never typed into.
        boolean branchPricesOn = keepsSellingPrice && branchPriceService.isOn(product.getClientId());
        boolean changesPrice = !branchPricesOn && Boolean.TRUE.equals(request.clearUnitPrice())
                || (!branchPricesOn && request.unitPrice() != null
                        && !SellingPricePermission.isCurrent(product, request.unitPrice(), request.unitPriceUnit()));
        if (keepsSellingPrice && changesPrice) {
            sellingPricePermission.require(principal == null ? null : principal.getUserId());
        }
        if (keepsSellingPrice && branchPricesOn) {
            sellingPriceService.reconcile(product);
        } else if (keepsSellingPrice) {
            if (Boolean.TRUE.equals(request.clearUnitPrice()) && !requiresSellingPrice) {
                sellingPriceService.apply(product, null, null);
            } else if (request.unitPrice() != null) {
                sellingPriceService.apply(product, request.unitPrice(), request.unitPriceUnit());
            } else {
                sellingPriceService.reconcile(product);
            }
        }
        // A seller's product may never be LEFT without a price by this patch: either the
        // request just cleared/omitted it and none was there before, or it never had one
        // to begin with. Checked against the RESULTING value, immediately after the only
        // block that can change it, rather than deferred to the bottom of the method.
        if (requiresSellingPrice && product.getUnitPrice() == null) {
            throw new UnitPriceRequiredException();
        }
        sellingPriceService.recordIfChanged(
                product, priceBefore, ProductPriceChange.Source.FORM, principal == null ? null : principal.getUserId());
        // Sell in other units (V123, SELL_IN_UNITS_PLAN.md): what it is sold in, then each unit's own price. Units it no
        // longer has drop out of both, as count_in does. Typing a different price for a unit is a change of price.
        if (keepsSellingPrice && !requiresSellingPrice) {
            product.setSellIn(new ArrayList<>(request.sellIn() != null
                    ? com.procurepal_services.stock_bridge_api.selling.UnitPrices.sellIn(product, request.sellIn())
                    : com.procurepal_services.stock_bridge_api.selling.UnitPrices.keepSellIn(product)));
            if (!branchPricesOn) {
                java.util.Map<String, BigDecimal> unitPricesBefore = new java.util.LinkedHashMap<>(
                        product.getUnitPrices() == null ? java.util.Map.of() : product.getUnitPrices());
                java.util.Map<String, BigDecimal> kept =
                        com.procurepal_services.stock_bridge_api.selling.UnitPrices.keepPrices(product, unitPricesBefore);
                java.util.Map<String, BigDecimal> unitPricesAfter = request.unitPrices() != null
                        ? com.procurepal_services.stock_bridge_api.selling.UnitPrices.prices(product, request.unitPrices(), product.getSellIn())
                        : kept;
                if (!sameUnitPrices(kept, unitPricesAfter)) {
                    sellingPricePermission.require(principal == null ? null : principal.getUserId());
                }
                product.setUnitPrices(new java.util.LinkedHashMap<>(unitPricesAfter));
                sellingPriceService.recordUnitPrices(product, null, kept, unitPricesAfter, product.getUnitPrice(),
                        principal == null ? null : principal.getUserId());
            }
        }
        if (branchPricesOn) {
            List<com.procurepal_services.stock_bridge_api.product.dto.CreateProductRequest.BranchPriceInput> inputs =
                    request.branchPrices() != null || request.unitPrice() == null
                            || SellingPricePermission.isCurrent(product, request.unitPrice(), request.unitPriceUnit())
                    ? request.branchPrices()
                    : branchPricesOrOne(product, null, request.unitPrice());
            applyBranchPrices(product, inputs,
                    request.unitPriceUnit() != null ? request.unitPriceUnit() : product.getUnitPriceEnteredUnit(),
                    principal == null ? null : principal.getUserId());
        }
        if (Boolean.TRUE.equals(request.clearCategory())) {
            product.setCompanyCategory(null);
        } else if (request.categoryId() != null) {
            product.setCompanyCategory(companyCategoryService.require(request.categoryId()));
        }
        if (Boolean.TRUE.equals(request.clearGroup())) {
            product.setProductGroup(null);
        } else if (request.groupId() != null) {
            product.setProductGroup(productGroupService.require(request.groupId()));
        }
        if (request.onCatalogue() != null) {
            product.setOnCatalogue(request.onCatalogue());
        }
        // Both checked against the RESULTING state, not the request: a patch that supplies
        // only one of the packagingUnit/packagingSize pair is fine so long as the product
        // already carries the other, and a patch that clears one (a blank packagingUnit
        // resolves to null above) while leaving the other in place is exactly as ambiguous as
        // never having set both together. Likewise a patch that clears unitOfMeasure while
        // packaging is still in place from before is rejected by the second check, exactly as
        // if packaging had been sent alone from the start.
        requirePackagingUnitAndSizePaired(product.getPackagingUnit(), product.getPackagingSize());
        requirePackagingImpliesUnitOfMeasure(
                product.getUnitOfMeasure(), product.getPackagingUnit(), product.getPackagingSize());
        // V19: no companyVendorId/clearCompanyVendor handling here any more - see
        // UpdateProductRequest's class javadoc. Vendor management moved to
        // companyvendor.ProductVendorService.

        List<String> warnings = new ArrayList<>();
        if (hasContent(image)) {
            applyImage(product, image, warnings);
        } else if (Boolean.TRUE.equals(request.removeImage())) {
            product.setImageUrl(null);
        }

        // Last, after the image has been applied, because a swapped photo is one of the
        // edits that most obviously invalidates a review. Price, cost, stock threshold
        // and the active flag are all changed above and deliberately do NOT reach this
        // check - see ProductModerationRules for the ruling and its reasoning.
        // packagingSize/packagingUnit join unitOfMeasure here as of the V18 split: a 25kg bag
        // quietly becoming a 50kg one, or a "Bag" quietly becoming a "Carton" at the same
        // unitOfMeasure and size, are both exactly the kind of identity change the other five
        // fields are guarded against.
        if (ProductModerationRules.invalidatesApproval(
                beforeName, product.getName(),
                beforeSku, product.getSku(),
                beforeDescription, product.getDescription(),
                beforeBrand, product.getBrand(),
                beforeImageUrl, product.getImageUrl(),
                beforeUnitOfMeasure, product.getUnitOfMeasure(),
                beforePackagingUnit, product.getPackagingUnit(),
                beforePackagingSize, product.getPackagingSize())) {
            productModerationService.onListingContentChanged(product);
        }

        String preferredVendorName = productVendorRepository
                .findByClientIdAndProductIdAndIsPreferredTrue(product.getClientId(), id)
                .map(vendor -> vendor.getCompanyVendor().getName())
                .orElse(null);
        // Edited: whatever it was on the small line to be checked for has been seen (BRANCH_PRICES_PLAN.md 9.2).
        needsALookService.edited(product.getId(), principal == null ? null : principal.getUserId());
        return ProductResponse.from(product, preferredVendorName, warnings.isEmpty() ? null : warnings)
                .withBranches(productBranchService.branchesOf(product.getId()))
                .withBranchPrices(branchPriceService.pricesOf(product.getClientId(), List.of(product.getId())).get(product.getId()));
    }

    /**
     * A product's own prices at branches (V107, BRANCH_PRICES_PLAN.md), each typed per {@code unit} like the main
     * price. The form sends every box back: only a different price is a change, and only a change needs
     * CHANGE_SELLING_PRICES and D3 (someone who sees every branch that price is used at).
     */
    private void applyBranchPrices(Product product,
            List<com.procurepal_services.stock_bridge_api.product.dto.CreateProductRequest.BranchPriceInput> inputs,
            String unit, UUID userId) {
        if (inputs == null || inputs.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (var input : inputs) {
            if (branchPriceService.isCurrentAt(product, input.branchId(), input.price(), unit)) {
                continue;
            }
            sellingPricePermission.require(userId);
            branchPriceService.setAtBranch(product, input.branchId(), input.price(), unit, userId);
            changed = true;
        }
        // Its own prices per unit at each branch (V123), beside that branch's main price - the unit of which is the
        // one the main price is typed per, so it isn't one of them.
        if (changed) {
            com.procurepal_services.stock_bridge_api.selling.SellingPriceService.Snapshot one = branchPriceService.onePrice(product.getId());
            if (one != null) {
                product.setUnitPrice(one.unitPrice());
                product.setUnitPriceEntered(one.entered());
                product.setUnitPriceEnteredUnit(one.enteredUnit());
            }
        }
        for (var input : inputs) {
            if (input.unitPrices() == null || input.price() == null) {
                continue;
            }
            java.util.Map<String, BigDecimal> wanted = com.procurepal_services.stock_bridge_api.selling.UnitPrices.prices(
                    product, input.unitPrices(), product.getSellIn());
            if (branchPriceService.unitPricesCurrentAt(product, input.branchId(), wanted)) {
                continue;
            }
            sellingPricePermission.require(userId);
            branchPriceService.setUnitPricesAtBranch(product, input.branchId(), wanted, userId);
            changed = true;
        }
        if (changed) {
            product.setUnitPrices(new java.util.LinkedHashMap<>(branchPriceService.oneUnitPrices(product.getId())));
            // The entity is saved again after this: it carries the one price the branch prices now give it.
            com.procurepal_services.stock_bridge_api.selling.SellingPriceService.Snapshot one = branchPriceService.onePrice(product.getId());
            if (one != null) {
                product.setUnitPrice(one.unitPrice());
                product.setUnitPriceEntered(one.entered());
                product.setUnitPriceEnteredUnit(one.enteredUnit());
            }
        }
    }

    /**
     * An older app sends one price with the switch on (V107): it lands at the main branch, as that branch's price -
     * the one the product's single price copies. Branch boxes sent take its place.
     */
    private List<com.procurepal_services.stock_bridge_api.product.dto.CreateProductRequest.BranchPriceInput> branchPricesOrOne(
            Product product, List<com.procurepal_services.stock_bridge_api.product.dto.CreateProductRequest.BranchPriceInput> given,
            BigDecimal one) {
        if (given != null && !given.isEmpty()) {
            return given;
        }
        UUID main = branchPriceService.mainBranch(product.getClientId());
        return one == null || main == null ? List.of()
                : List.of(new com.procurepal_services.stock_bridge_api.product.dto.CreateProductRequest.BranchPriceInput(main, one));
    }

    @Transactional
    public void deactivate(UUID id) {
        findTenantProductOrThrow(id).setActive(false);
    }

    /**
     * Undoes {@link #deactivate}. Deactivation is a soft delete - the row, its stock
     * ledger and its supplier lines all survive it - so the product simply stops
     * appearing in active lists, and there was until now no way back short of an
     * {@code active: true} on the multipart PUT, which means re-submitting the whole
     * form (and, for a seller, re-satisfying {@link UnitPriceRequiredException}) just
     * to flip one boolean.
     *
     * <h2>Deliberately does not touch approval status</h2>
     * {@code active} is not one of the fields {@code ProductModerationRules
     * .invalidatesApproval} watches, and that is the correct reading rather than an
     * omission: nothing a buyer sees about the listing changed while it was away, so
     * a product that was APPROVED before it was deactivated is APPROVED again the
     * moment it comes back, and one that was PENDING or REJECTED stays exactly where
     * it was in the queue. Deactivating and reactivating is therefore not a way to
     * launder a rejected listing back into the catalog.
     *
     * <h2>Idempotent, and no error for an already-active product</h2>
     * Reactivating something already active is a no-op that answers 204, matching
     * {@link #deactivate}'s own tolerance of a second call. "Make sure this is on" is
     * what the caller means, and failing the second click of a button whose first
     * click succeeded would be a worse answer than doing nothing.
     */
    @Transactional
    public void activate(UUID id) {
        findTenantProductOrThrow(id).setActive(true);
    }

    /**
     * <h2>Why the export now carries the vendor columns too</h2>
     * The export and the template are deliberately the same column set, because the most common
     * thing a tenant does with these two files is "export what we have, edit it, upload it back".
     * A column present on the template but absent from the export is a column that silently
     * empties itself on every round trip - and since {@code vendor_name} now maintains the
     * product's supplier line on import, an export without it would mean re-uploading your own
     * catalog wipes its vendor attribution. Filled from the SAME batched preferred-vendor query
     * {@link #list} uses, for the N+1 reason {@link #preferredVendorNamesFor} states.
     */
    @Transactional(readOnly = true)
    public byte[] exportActiveProducts() {
        return exportActiveProducts(null, null);
    }

    /**
     * At a multi-branch company the stock column is the branch's figure (or, in All branches, what the
     * branches this person sees hold together) - the figure the Inventory screen shows them, and never
     * the company's total for somebody who sees one branch (D-U3).
     */
    @Transactional(readOnly = true)
    public byte[] exportActiveProducts(UUID userId, UUID branchId) {
        UUID tenantId = requireTenantId();
        List<Product> products = productRepository.findAll(ProductSpecifications.forTenant(tenantId, null, true));
        Map<UUID, BigDecimal> quantities = null;
        if (userId != null && branchStockService.isMultiBranch(tenantId)) {
            List<UUID> scope = branchAccessService.stockScope(userId, branchId);
            Map<UUID, BigDecimal> held = new java.util.HashMap<>();
            jdbc.query("""
                    SELECT product_id, SUM(quantity_on_hand) AS held FROM branch_stock
                    WHERE client_id = :clientId AND branch_id = ANY(:scope) GROUP BY product_id
                    """, new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                            .addValue("clientId", tenantId)
                            .addValue("scope", scope.toArray(UUID[]::new)),
                    rs -> {
                        held.put(rs.getObject("product_id", UUID.class), rs.getBigDecimal("held"));
                    });
            quantities = held;
        }
        // The seller flag is resolved here rather than inside ProductExcelService for the reason
        // generateTemplate states, and for the same reason the two files must agree on it: the
        // export IS the template once it has your products in it.
        return productExcelService.exportProducts(
                products, preferredVendorSnapshotsFor(tenantId, products), sellingPolicy.showsSellingPrice(tenantId),
                sellingPolicy.sheetSellingPricePerPack(tenantId), quantities);
    }

    /**
     * "Add prices in a sheet" (SELLING_PRICE_PLAN.md section 6.8): the active products with no selling
     * price yet - or every active product, with {@code all} - as a short sheet to fill in and upload
     * back. Day one with 400 products is the case it is for. A company that does not record sales
     * has no selling price to add: 409, via {@code SellingNotAvailableException}.
     */
    @Transactional(readOnly = true)
    public byte[] exportPrices(boolean all) {
        UUID tenantId = requireTenantId();
        if (!sellingPolicy.sheetSellingPricePerPack(tenantId)) {
            throw new com.procurepal_services.stock_bridge_api.selling.SellingNotAvailableException();
        }
        List<Product> products = productRepository
                .findAll(ProductSpecifications.forTenant(tenantId, null, true),
                        org.springframework.data.domain.Sort.by("name"))
                .stream()
                .filter(product -> all || product.getUnitPrice() == null)
                .toList();
        return productExcelService.exportPrices(products, preferredVendorSnapshotsFor(tenantId, products));
    }

    /**
     * The three exported vendor columns per product, flattened off the same one-query-per-page
     * read {@link #preferredVendorNamesFor} performs. Only the PREFERRED line is exported: a
     * spreadsheet row is one product, and a product with four suppliers cannot put four of them
     * in one cell. The multi-vendor case round-trips through the continuation-row convention
     * (BULK_IMPORT_DESIGN.md section 7.1) on the way IN; exporting it that way as well would mean
     * an export whose row count does not match the catalog's product count, which is a surprise
     * nobody asked for.
     */
    private Map<UUID, ProductVendorSnapshot> preferredVendorSnapshotsFor(UUID tenantId, List<Product> products) {
        if (products.isEmpty()) {
            return Map.of();
        }
        List<UUID> productIds = products.stream().map(Product::getId).toList();
        List<ProductVendor> preferred = productVendorRepository.findPreferredByClientIdAndProductIdIn(tenantId, productIds);
        // Batched, same N+1-avoidance reasoning findPreferredByClientIdAndProductIdIn already
        // states for itself - vendorSku moved onto ProductVendorPack (V24) and is no longer a
        // field this join fetches directly.
        // Collectors.toMap rejects a null VALUE (Objects.requireNonNull inside its accumulator),
        // and a pack's vendorSku is routinely null - the common case is a vendor line with no
        // code recorded at all - so this collects by hand rather than via toMap.
        Map<UUID, String> vendorSkuByVendorId = new HashMap<>();
        Map<UUID, BigDecimal> lastCostByVendorId = new HashMap<>();
        for (ProductVendorPack pack : productVendorPackRepository
                .findAllByProductVendorIdInAndIsDefaultTrue(preferred.stream().map(ProductVendor::getId).toList())) {
            vendorSkuByVendorId.put(pack.getProductVendor().getId(), pack.getVendorSku());
            lastCostByVendorId.put(pack.getProductVendor().getId(), pack.getLastCostPrice());
        }
        return preferred.stream()
                .collect(Collectors.toMap(
                        vendor -> vendor.getProduct().getId(),
                        vendor -> new ProductVendorSnapshot(
                                vendor.getCompanyVendor().getName(), vendorSkuByVendorId.get(vendor.getId()),
                                vendor.isPreferred(), lastCostByVendorId.get(vendor.getId()))));
    }

    /**
     * Resolves the caller's seller status and delegates - keeps ProductExcelService free of
     * tenant/security concerns (see its class javadoc) by handing it a plain boolean instead
     * of letting it reach into SellerDirectory/TenantContext itself. A company's template has
     * no unit_price column at all; a seller's keeps it as a required column.
     */
    @Transactional(readOnly = true)
    public byte[] generateTemplate() {
        UUID tenantId = requireTenantId();
        boolean showsSellingPrice = sellingPolicy.showsSellingPrice(tenantId);
        // V20: the template is per-tenant in a second way now. The tenant's own supplier names go
        // into the vendor_name dropdown (BULK_IMPORT_DESIGN.md section 5.2) - a user who picks
        // "Dangote Nigeria Plc" off a list never generates an unresolved-vendor row for it, which
        // is a question they never get asked and a repair they never have to make. The lookup
        // lives here, not in ProductExcelService, for the same reason isSeller does: that class
        // stays free of tenant and security concerns and is handed plain data instead.
        List<String> vendorNames = companyVendorRepository
                .findAllByClientIdAndActiveTrueOrderByNameAsc(tenantId)
                .stream()
                .map(CompanyVendor::getName)
                .toList();
        List<String> categoryNames = companyCategoryRepository.findAllByClientIdOrderByNameAsc(tenantId).stream()
                .map(com.procurepal_services.stock_bridge_api.entity.CompanyCategory::getName)
                .toList();
        return productExcelService.generateTemplate(new ProductTemplateContext(
                showsSellingPrice, vendorNames, productSkuSettingsService.isEnabled(tenantId), categoryNames,
                sellingPolicy.sheetSellingPricePerPack(tenantId)));
    }

    private void applyImage(Product product, MultipartFile image, List<String> warnings) {
        UploadResult result = s3ImageService.uploadProductImage(image);
        if (result.success()) {
            product.setImageUrl(result.url());
        } else {
            warnings.add("Image upload failed: " + result.failureReason() + " - product saved without an image.");
        }
    }

    private void assertSkuAvailable(UUID tenantId, String sku, UUID excludingProductId) {
        productRepository.findByClientIdAndSku(tenantId, sku).ifPresent(existing -> {
            if (!existing.getId().equals(excludingProductId)) {
                throw new SkuTakenException(sku);
            }
        });
    }

    /** V23's escape hatch for {@link #update} - see {@code SkuOverrideNotPermittedException} and the migration's role rationale. */
    private boolean hasSkuOverrideAuthority(AuthenticatedUserPrincipal principal) {
        return principal != null
                && principal.getAuthorities().stream()
                        .anyMatch(granted -> "PRODUCT_SKU_OVERRIDE".equals(granted.getAuthority()));
    }

    /**
     * Validates a submitted unit-of-measure code against the fixed catalog and normalizes it
     * to that catalog's CODE (never its display label) for storage - "kg", "Kg" and "KG" must
     * all land on the same stored value, or two callers describing the same unit would produce
     * rows that read as different products. Also requires the resolved code's
     * {@link com.procurepal_services.stock_bridge_api.product.unit.UnitOfMeasure#role()} to be
     * {@link UnitOfMeasureRole#BASE} - see that enum for why a product's {@code unitOfMeasure}
     * and {@code packagingUnit} draw from disjoint halves of the same catalog. A code that
     * exists but is PACKAGING-role (e.g. "BAG" submitted here) is rejected with the same
     * message as a code that does not exist at all - from this field's perspective both are
     * simply "not a valid unit of measure".
     *
     * <p>Blank or null is "not provided" and returns null rather than a validation failure -
     * matching how {@link UnitOfMeasure#fromCode} itself treats blank input, and matching how
     * brand/unitOfMeasure have always been cleared on the marketplace-details route (an empty
     * string clears the field). It is {@link #requirePackagingImpliesUnitOfMeasure} that decides
     * whether a null result here is actually acceptable at the call site.
     */
    private String resolveUnitOfMeasure(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return UnitOfMeasure.fromCode(code)
                .filter(unit -> unit.canServeAs(UnitOfMeasureRole.BASE))
                .map(UnitOfMeasure::code)
                .orElseThrow(() -> new InvalidUnitOfMeasureException(code));
    }

    /**
     * {@code resolveUnitOfMeasure}'s counterpart for {@code packagingUnit}: same normalization,
     * same blank-is-null treatment, same "not on the list" handling - but requires
     * {@link UnitOfMeasureRole#PACKAGING} instead of {@code BASE}, and names the field
     * "pack" in the exception message (UNIT_UX_CONTRACT.md section 1) so a caller can tell the two validation
     * failures apart even though they share one exception class.
     */
    /**
     * The product's own units as asked (UNITS_PLAN.md Part 1-3), checked: a size changed counts from now on only - every
     * movement keeps what it was - and one left out that has been typed in somewhere is kept hidden rather than removed,
     * so last week's "5 Derica" still reads (D-U4).
     */
    private List<ProductMeasure> mergedMeasures(Product product, List<ProductMeasure> requested) {
        List<ProductMeasure> kept = new ArrayList<>(
                ProductMeasures.validate(requested, product.getUnitOfMeasure(), product.getPackagingUnit()));
        java.util.Set<String> named = new java.util.HashSet<>();
        kept.forEach(measure -> named.add(measure.name().toLowerCase(java.util.Locale.ROOT)));
        for (ProductMeasure before : product.getMeasures() == null ? List.<ProductMeasure>of() : product.getMeasures()) {
            if (!named.contains(before.name().toLowerCase(java.util.Locale.ROOT)) && measureUsed(product, before.name())) {
                kept.add(before.hide());
            }
        }
        return kept;
    }

    /** Whether anything has been recorded in this measure of the product: a movement, a move, an ask or a waybill. */
    private boolean measureUsed(Product product, String name) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM stock_movements WHERE product_id = :productId AND lower(entered_unit) = :name)
                    OR EXISTS (SELECT 1 FROM area_move_lines WHERE product_id = :productId AND lower(entered_unit) = :name)
                    OR EXISTS (SELECT 1 FROM stock_request_lines WHERE product_id = :productId AND lower(entered_unit) = :name)
                    OR EXISTS (SELECT 1 FROM stock_transfer_lines WHERE product_id = :productId AND lower(entered_unit) = :name)
                """, new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                        .addValue("productId", product.getId())
                        .addValue("name", name.toLowerCase(java.util.Locale.ROOT)), Boolean.class));
    }

    /**
     * Where stock-outs and counts start for the product (Part 2), as one of its own units: "Derica", "KG", or a pack
     * key. Blank is the stock unit (null).
     */
    private String usedInUnit(Product product, String requested) {
        if (requested == null || requested.isBlank()) {
            return null;
        }
        return UnitOptions.resolveKey(UnitOptions.forProduct(product), requested.trim())
                .filter(option -> !option.isStockUnit())
                .map(UnitOptions::key)
                .orElseThrow(() -> new InvalidMeasureException("“" + requested.trim() + "” isn't one of this product's units."));
    }

    /**
     * The units a count of the product opens in (V84), each one of its units, as unit keys, in the order given and
     * once each. Empty: its pack and its stock unit.
     */
    /** Two sets of prices per unit hold the same prices (V123). */
    private static boolean sameUnitPrices(java.util.Map<String, BigDecimal> a, java.util.Map<String, BigDecimal> b) {
        if (a.size() != b.size()) {
            return false;
        }
        return a.entrySet().stream().allMatch(entry -> {
            BigDecimal other = b.get(entry.getKey());
            return other != null && other.compareTo(entry.getValue()) == 0;
        });
    }

    private List<String> countIn(Product product, List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        List<UnitOption> options = UnitOptions.forProduct(product);
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
        for (String raw : requested) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            keys.add(UnitOptions.resolveKey(options, raw.trim())
                    .map(UnitOptions::key)
                    .orElseThrow(() -> new InvalidMeasureException("“" + raw.trim() + "” isn't one of this product's units.")));
        }
        return List.copyOf(keys);
    }

    private String resolvePackagingUnit(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return UnitOfMeasure.fromCode(code)
                .filter(unit -> unit.canServeAs(UnitOfMeasureRole.PACKAGING))
                .map(UnitOfMeasure::code)
                .orElseThrow(() -> new InvalidUnitOfMeasureException(code, "pack"));
    }

    /**
     * packagingUnit and packagingSize describe one fact together - how much one packaging unit
     * actually holds - so a product may never end up with exactly one of the two set. Takes
     * the RESULTING pair - after whatever a create or update request supplied has already been
     * applied - not the request's raw fields, which is what makes this correct for update()'s
     * patch semantics: a request supplying only one of the pair is fine as long as the product
     * already carries the other from before.
     */
    private void requirePackagingUnitAndSizePaired(String packagingUnit, BigDecimal packagingSize) {
        if ((packagingUnit == null) != (packagingSize == null)) {
            throw new PackagingUnitAndSizeRequiredTogetherException();
        }
    }

    /**
     * packagingSize is a COUNT of unitOfMeasure, so packaging may never be set on a product
     * with no unitOfMeasure to quantify - see {@link PackagingRequiresUnitOfMeasureException}.
     * One-directional, unlike {@link #requirePackagingUnitAndSizePaired}: unitOfMeasure may
     * always stand alone (a product sold loose), it is only packaging that requires it. Takes
     * the RESULTING state, same patch-safe timing as the pairing check - called after that
     * check has already confirmed packagingUnit/packagingSize are both-or-neither, so testing
     * either one here is equivalent, but both are named for readability at the call sites.
     */
    private void requirePackagingImpliesUnitOfMeasure(
            String unitOfMeasure, String packagingUnit, BigDecimal packagingSize) {
        if (unitOfMeasure == null && (packagingUnit != null || packagingSize != null)) {
            throw new PackagingRequiresUnitOfMeasureException();
        }
        // The invariant the BASE/PACKAGING split used to guarantee by accident. Now that COUNT
        // units serve either role (UnitOfMeasure.canServeAs), "a Piece of 34 Pieces" is
        // expressible and has to be refused explicitly - a pack of itself converts nothing.
        if (packagingUnit != null && packagingUnit.equalsIgnoreCase(unitOfMeasure)) {
            throw new PackagingUnitSameAsStockUnitException(
                    UnitOfMeasure.fromCode(packagingUnit).map(UnitOfMeasure::label).orElse(packagingUnit));
        }
    }

    private boolean hasContent(MultipartFile file) {
        return file != null && !file.isEmpty();
    }

    // V19: resolveVendor(UUID companyVendorId) removed along with products.company_vendor_id.
    // The equivalent tenant-scoping lookup for a supplier id now lives in
    // ProductVendorService.findOrCreateForReceipt (via CompanyVendorLookup, same pattern this
    // method used) and in CreateProductRequest.InitialVendor's own resolution through
    // StockManagementService.stockIn.

    private Product findTenantProductOrThrow(UUID id) {
        return productRepository.findByIdForCurrentTenant(id).orElseThrow(ProductNotFoundException::new);
    }

    /**
     * The barcode, trimmed, once it is known that no other product in this company has it. Null
     * and blank pass straight through: most products have no barcode, and the partial unique index
     * is built so any number of them can coexist.
     */
    private String assertBarcodeAvailable(UUID tenantId, String barcode, UUID selfId) {
        if (barcode == null || barcode.isBlank()) {
            return null;
        }
        String clean = barcode.trim();
        productRepository.findByClientIdAndBarcodeAndActiveTrue(tenantId, clean)
                .filter(other -> !other.getId().equals(selfId))
                .ifPresent(other -> {
                    throw new BarcodeTakenException(clean, other.getName());
                });
        return clean;
    }

    /** The product this barcode is on, for a scan. */
    @Transactional(readOnly = true)
    public Product requireByBarcode(String barcode) {
        return productRepository
                .findByClientIdAndBarcodeAndActiveTrue(requireTenantId(), barcode == null ? "" : barcode.trim())
                .orElseThrow(() -> new ProductNotFoundException(
                        "No product in your catalog has that barcode yet."));
    }

    private UUID requireTenantId() {
        UUID tenantId = TenantContext.get();
        if (tenantId == null) {
            throw new IllegalStateException("No tenant context set");
        }
        return tenantId;
    }

}
