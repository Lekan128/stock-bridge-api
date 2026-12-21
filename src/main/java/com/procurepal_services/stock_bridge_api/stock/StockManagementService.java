package com.procurepal_services.stock_bridge_api.stock;

import com.procurepal_services.stock_bridge_api.branch.BranchStockService;
import com.procurepal_services.stock_bridge_api.branch.BranchStockService.AreaUse;
import com.procurepal_services.stock_bridge_api.companyvendor.ProductVendorService;
import com.procurepal_services.stock_bridge_api.entity.CompanyVendor;
import com.procurepal_services.stock_bridge_api.entity.CostBasis;
import com.procurepal_services.stock_bridge_api.entity.MovementType;
import com.procurepal_services.stock_bridge_api.entity.OutReason;
import com.procurepal_services.stock_bridge_api.entity.Product;
import com.procurepal_services.stock_bridge_api.entity.StockMovement;
import com.procurepal_services.stock_bridge_api.entity.StockMovementAllocation;
import com.procurepal_services.stock_bridge_api.entity.User;
import com.procurepal_services.stock_bridge_api.product.ProductNotFoundException;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOfMeasure;
import com.procurepal_services.stock_bridge_api.product.unit.Quantities;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOption;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOptions;
import com.procurepal_services.stock_bridge_api.repository.ProductRepository;
import com.procurepal_services.stock_bridge_api.repository.ProductVendorPackRepository;
import com.procurepal_services.stock_bridge_api.repository.ProductVendorRepository;
import com.procurepal_services.stock_bridge_api.repository.StockMovementAllocationRepository;
import com.procurepal_services.stock_bridge_api.repository.StockMovementRepository;
import com.procurepal_services.stock_bridge_api.repository.UserRepository;
import com.procurepal_services.stock_bridge_api.stock.dto.AllocationResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.ProductLotResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.StockAdjustmentRequest;
import com.procurepal_services.stock_bridge_api.stock.dto.StockCountRequest;
import com.procurepal_services.stock_bridge_api.stock.dto.StockInRequest;
import com.procurepal_services.stock_bridge_api.stock.dto.StockMovementResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.StockMovementSummaryResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.StockMutationResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.StockOutRequest;
import com.procurepal_services.stock_bridge_api.tenant.TenantContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every mutating method here locks the product row (ProductRepository's
 * PESSIMISTIC_WRITE query) before reading quantity_on_hand, so a concurrent
 * stock-in/out/adjustment against the same product blocks instead of racing
 * on a read-modify-write - the second transaction sees the first one's
 * committed quantity once its lock is granted, never a stale value. This was
 * chosen over an atomic `UPDATE ... WHERE quantity_on_hand >= ?` because the
 * product row needs to be loaded as a managed entity anyway (to return it in
 * the response, and to update it via the same Hibernate Session that writes
 * the ledger row in one transaction) - a lock on that same read is simpler
 * than a separate conditional-update statement plus a follow-up read, for
 * inventory volumes where lock contention isn't a real throughput concern.
 *
 * <h2>V19: costing and stock-out allocation</h2>
 * {@code stockIn} now recalculates {@code Product.costPrice} as a weighted average on every
 * call (MULTI_VENDOR_INVENTORY_DESIGN.md section 5.3/6) and, once a {@code companyVendorId} is
 * supplied, finds-or-creates the corresponding {@code ProductVendor} line via {@link
 * ProductVendorService}. {@code stockOut} now allocates against specific {@code IN} movements
 * (lots) via {@link StockMovementAllocation} rather than only checking the cached counter - true
 * per-shipment FIFO by default, or an explicit caller-supplied allocation list for the
 * "advanced" manual override (design doc section 6). {@code Product.quantityOnHand} stays the
 * fast cached counter it always was; the lot ledger is the source of truth underneath it, not a
 * replacement for it.
 *
 * <h2>V21: quantity and price are converted by the SAME factor, or neither is</h2>
 * Read {@link #resolveEntry} before changing anything in {@code stockIn}/{@code stockOut}. Until
 * V21 this class converted the quantity half of an entry into base units and passed the price
 * half through untouched, so "20 bags at &#8358;45,000 per bag" on a 50 kg-bag product recorded
 * 1,000 kg at &#8358;45,000 <em>per kg</em> - a fifty-fold error, written silently by
 * {@link #recomputeWeightedAverageCost} and by {@code ProductVendor.lastCostPrice}, and then
 * compounded into every later weighted average (UNIT_UX_REMEDIATION_PLAN.md section 3, P0-1).
 *
 * <p>There is now exactly one place a request's {@code unit} is interpreted -
 * {@link #resolveEntry} - it resolves against the product's derived unit set rather than a
 * hand-rolled comparison, and it returns the quantity and the price already converted by the one
 * factor it found. Everything downstream of it consumes only per-stock-unit figures:
 * {@code Product.costPrice}, {@code ProductVendor.lastCostPrice},
 * {@code StockMovement.unitPriceAtTime} and the cheaper-vendor hint (UNIT_UX_CONTRACT.md section
 * 3.2). What the user actually typed is preserved on the movement's {@code entered*} columns as
 * a display fact that nothing computes from (section 3.3).
 *
 * <p>A request that omits {@code unit} resolves to the stock unit, whose factor is 1, and both
 * conversions become identities - which is why closing a fifty-fold hole changed no existing
 * caller (contract non-negotiable 8).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockManagementService {

    private final ProductRepository productRepository;
    private final StockMovementRepository stockMovementRepository;
    private final StockMovementAllocationRepository stockMovementAllocationRepository;
    private final ProductVendorRepository productVendorRepository;
    private final UserRepository userRepository;
    private final StockWritePermissionGuard stockWritePermissionGuard;
    /**
     * Owns the {@code ProductVendor} find-or-create/receipt bookkeeping and the cheaper-vendor
     * comparison - see that class for why this logic lives there rather than being duplicated
     * here.
     */
    private final ProductVendorService productVendorService;
    /** What a write changed that a void (D8) can't read back off the movement - see V39. */
    private final StockWriteUndoStore stockWriteUndoStore;
    private final ProductVendorPackRepository productVendorPackRepository;
    private final com.procurepal_services.stock_bridge_api.selling.SellingPolicy sellingPolicy;
    private final com.procurepal_services.stock_bridge_api.selling.SalesReportService salesReportService;
    private final com.procurepal_services.stock_bridge_api.selling.SalePaymentService salePaymentService;
    private final com.procurepal_services.stock_bridge_api.product.ProductBranchService productBranchService;
    private final com.procurepal_services.stock_bridge_api.product.MadeWithService madeWithService;
    private final com.procurepal_services.stock_bridge_api.selling.PaymentAccountService paymentAccountService;
    private final com.procurepal_services.stock_bridge_api.selling.CashDayService cashDayService;
    private final com.procurepal_services.stock_bridge_api.selling.BillLineRecorder billLineRecorder;
    private final com.procurepal_services.stock_bridge_api.selling.ChargeService chargeService;
    private final org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate costJdbc;
    /**
     * Where each write lands and the only way a stock figure moves (V51, multiple branches) - see that
     * class for why a one-branch company's figure is still {@code Product.quantityOnHand}.
     */
    private final BranchStockService branchStockService;
    private final com.procurepal_services.stock_bridge_api.selling.BranchPriceService branchPriceService;
    private final MoveRows moveRows;

    /**
     * Records a delivery. Weighted-average cost is recalculated unconditionally (guarding the
     * divide-by-zero/no-prior-cost case by simply taking the new price - see {@link
     * #recomputeWeightedAverageCost}); the {@code ProductVendor} line is found-or-created only
     * when {@code request.companyVendorId()} is supplied. It is optional whatever suppliers the product has
     * (STOCK_SHEETS_AND_AREA_COUNT_PLAN.md Part 3, owner 2026-11-08): a delivery from nobody in particular
     * moves the cost and makes a lot, and counts towards no supplier. The first stock-in that DOES name
     * one creates that supplier's line, automatically preferred when it is the first.
     *
     * <h2>V20: occurredAt, and why it is validated here rather than by an annotation</h2>
     * {@code request.occurredAt()} is when the delivery actually happened; null means now, which
     * is what every pre-V20 caller said implicitly. It is the one thing that makes bulk stock-in
     * of last month's purchases sort correctly in FIFO - see {@code StockMovement.occurredAt} for
     * the full reasoning and {@link #resolveOccurredAt} for the not-in-the-future rule and the
     * day of clock-skew grace it deliberately allows.
     */
    @Transactional
    public StockMutationResponse stockIn(UUID productId, StockInRequest request, UUID actingUserId) {
        return stockIn(productId, request, actingUserId, null);
    }

    /**
     * Converts a quantity expressed in {@code unit} into this product's stock-unit quantity,
     * via the exact same {@link #resolveEntry} resolution {@link #stockIn}/{@code stockOut} use
     * for the ledger itself - null/blank {@code unit} for "already the stock unit", an unknown
     * or unconvertible one for {@link InvalidStockUnitException}, never a silent guess.
     *
     * <p>For a caller that has to move a bare quantity between two DIFFERENT products'
     * {@code incomingQuantity} counters before a {@link #stockIn} call ever runs - see
     * {@code IncomingStockService.receive}'s marketplace-receipt relink, where the order line's
     * unit is the SELLER's catalog product's, not necessarily the buyer-chosen product's it is
     * now being counted against.
     *
     * @param packagingUnit/{@code packagingSize} the same per-request pack EXTENSION {@link
     *     #resolveEntry} itself takes - null when the buyer hasn't had to define one, or the
     *     conversion they just supplied for a unit their chosen product doesn't already accept.
     */
    public BigDecimal toStockUnitQuantity(
            Product product, BigDecimal quantity, String unit, String packagingUnit, BigDecimal packagingSize) {
        return resolveEntry(product, quantity, null, unit, packagingUnit, packagingSize).baseQuantity();
    }

    /** {@link #toStockUnitQuantity(Product, BigDecimal, String, String, BigDecimal)} with no pack extension. */
    public BigDecimal toStockUnitQuantity(Product product, BigDecimal quantity, String unit) {
        return toStockUnitQuantity(product, quantity, unit, null, null);
    }

    /**
     * Stock-in, stamped with the import that caused it - the one addition BULK_IMPORT_DESIGN.md
     * section 8.2 asks for ("the only additions are the batch transaction and the
     * {@code import_batch_id} stamp"), and deliberately the only change this class needed to
     * serve bulk stock-in. Unit conversion, vendor resolution, ProductVendor creation for a new
     * pairing, the cached rollups and the weighted-average cost recalculation are all reused
     * exactly as they are; section 8.2 is explicit that none of it is to be reimplemented.
     *
     * <p>An overload rather than a field on {@link StockInRequest} because the stamp is
     * provenance, not input: it is written by the engine that owns the batch, and putting it on
     * the request DTO would make it forgeable by any caller of the HTTP endpoint. It is also not
     * settable after the fact - {@code StockMovement.importBatchId} is {@code updatable = false},
     * so a movement's provenance is fixed at insert and cannot be quietly re-attributed later,
     * which is exactly what makes the undo in section 6.6 trustworthy.
     *
     * <h2>V21: the unit basis of every number this method touches</h2>
     * {@code request.quantity()} and {@code request.unitPrice()} are both expressed in whatever
     * {@code request.unit()} names - bags, tonnes, kg - and BOTH are converted by the one factor
     * {@link #resolveEntry} resolves, never one without the other. What is written is therefore:
     * {@code StockMovement.quantity} and {@code Product.quantityOnHand} in the product's stock
     * unit; {@code StockMovement.unitPriceAtTime}, {@code Product.costPrice} and
     * {@code ProductVendor.lastCostPrice} as money per ONE stock unit; and the entry as typed,
     * untouched, on the movement's {@code entered*} columns for display only. See
     * UNIT_UX_CONTRACT.md sections 3.1-3.3.
     *
     * @param importBatchId the {@code import_sessions.id} this receipt belongs to, or null for
     *     every ordinary hand-entered stock-in.
     */
    @Transactional
    public StockMutationResponse stockIn(
            UUID productId, StockInRequest request, UUID actingUserId, UUID importBatchId) {
        Product product = keptInStock(lockProductOrThrow(productId));
        UUID tenantId = requireTenantId();
        UUID branchId = branchStockService.resolveForWrite(request.branchId(), actingUserId);
        // Stock arriving at a branch makes the product for that branch (V92), like a waybill delivering it.
        productBranchService.add(product, branchId);
        UUID areaId = branchStockService.resolveAreaForWrite(branchId, request.areaId(), AreaUse.RECEIVE, actingUserId);
        OffsetDateTime occurredAt = resolveOccurredAt(request.occurredAt());

        ResolvedEntry entry = resolveEntry(
                product,
                request.quantity(),
                request.unitPrice(),
                request.unit(),
                request.packagingUnit(),
                request.packagingSize());
        BigDecimal quantityBaseUnits = entry.baseQuantity();
        boolean absorbed = request.isRecordedOffline() && countedAfter(productId, branchId, areaId, occurredAt);

        // No supplier is an answer (STOCK_SHEETS_AND_AREA_COUNT_PLAN.md Part 3): the delivery's price still moves the
        // product's cost and its lot; it just counts towards no supplier's figures or hints.

        boolean vendorIsNewToProduct = false;
        ProductVendorService.PackChange packChange = null;
        StockMutationResponse.CheaperVendorHint cheaperVendorHint = null;
        CompanyVendor companyVendor = null;
        if (request.companyVendorId() != null) {
            ProductVendorService.ReceiptResult receipt = productVendorService.findOrCreateForReceipt(
                    product,
                    request.companyVendorId(),
                    request.vendorSku(),
                    // Per STOCK UNIT, not per the unit typed - contract section 3.2. Passing
                    // request.unitPrice() here is exactly what made lastCostPrice mean "per bag"
                    // on one row and "per kg" on the next (P0-1/P0-2).
                    entry.basePrice(),
                    request.packagingUnit(),
                    request.packagingSize(),
                    quantityBaseUnits,
                    // Contract section 3.4 / non-negotiable 7: this delivery's pack becomes the
                    // supplier's standing default ONLY on an explicit opt-in. Absent means false.
                    request.savesAsSupplierDefault());
            vendorIsNewToProduct = receipt.vendorIsNewToProduct();
            packChange = receipt.packChange();
            companyVendor = receipt.vendor().getCompanyVendor();
            if (entry.basePrice() != null) {
                // Both sides of this comparison are now per stock unit: the candidate vendors'
                // tiers and lastCostPrice already were, and this receipt's price now is too.
                // Comparing a per-bag figure against per-kg ones is what made the hint fire
                // essentially at random before (P0-2).
                ProductVendorService.CheaperVendorHint hint = productVendorService.cheaperVendorHint(
                        productId, request.companyVendorId(), quantityBaseUnits, entry.basePrice());
                cheaperVendorHint = hint == null
                        ? null
                        : new StockMutationResponse.CheaperVendorHint(
                                hint.companyVendorId(), hint.companyVendorName(), hint.unitPrice(), hint.savingsPerUnit());
            }
        }

        BigDecimal priorCostPrice = product.getCostPrice();
        // Company-wide, before the figure moves (D-B6): one product, one average, whichever branch.
        product.setCostPrice(recomputeWeightedAverageCost(product, quantityBaseUnits, entry.basePrice()));
        if (!absorbed) {
            branchStockService.apply(product, branchId, areaId, quantityBaseUnits);
        }

        StockMovement movement = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(branchId)
                .areaId(areaId)
                .movementType(MovementType.IN)
                .quantity(quantityBaseUnits)
                .unitPriceAtTime(entry.basePrice())
                .note(request.note())
                .createdBy(reference(actingUserId))
                .companyVendor(companyVendor)
                .packagingUnit(request.packagingUnit())
                .packagingSize(request.packagingSize())
                .occurredAt(occurredAt)
                .importBatchId(importBatchId)
                .enteredUnit(entry.enteredUnit())
                .enteredQuantity(entry.enteredQuantity())
                .enteredUnitPrice(entry.enteredUnitPrice())
                .build());
        if (absorbed) {
            recordAbsorbedByLaterCount(product, branchId, areaId, quantityBaseUnits.negate(), occurredAt, actingUserId);
        } else if (importBatchId == null) {
            // Undoable for two minutes (D8) - unless undoing it would also have to unpick a
            // supplier set up, or a pack saved, by this very delivery.
            String reason = vendorIsNewToProduct
                    ? "This was the first delivery from this supplier for this product, so undoing it would also remove"
                            + " the supplier. Record a count to correct the figure."
                    : packChange != null && (packChange.created() || packChange.madeDefault())
                            ? "This delivery saved a pack for the supplier, so it can't be undone. Record a count to"
                                    + " correct the figure."
                            : null;
            // The snapshot row references the movement, which JPA has not written yet.
            stockMovementRepository.flush();
            stockWriteUndoStore.record(
                    movement.getId(),
                    tenantId,
                    actingUserId,
                    priorCostPrice,
                    packChange == null ? null : packChange.packId(),
                    packChange == null ? null : packChange.priorLastCostPrice(),
                    packChange == null ? null : packChange.priorVendorSku(),
                    reason);
        }

        return StockMutationResponse.ofStockIn(product, movement, vendorIsNewToProduct, cheaperVendorHint);
    }

    /**
     * When the delivery happened. Null means now - the honest answer for a stock-in recorded as
     * it happens, and what every caller that predates V20 was implicitly saying.
     *
     * <h2>The day of grace is skew, not slack</h2>
     * A future delivery date is rejected, because a delivery cannot have arrived on a date that
     * has not happened yet and a forward-dated lot would sort last in FIFO forever - drawn from
     * never, while its stock sat on the books. But the boundary is tomorrow, not this instant,
     * and the day between them is clock and timezone skew rather than tolerance: a {@code
     * received_date} cell is a DATE, so it arrives as midnight in somebody's timezone, and a
     * user's own machine may be minutes or hours ahead of this server. Refusing those means
     * telling a user that today is in the future. What the rule actually exists to catch is a
     * mistyped year, and one day catches that exactly as well.
     *
     * <p>The other half of BULK_IMPORT_DESIGN.md section 8.4 - "warn, not block, beyond some
     * distance in the past" - is deliberately not here. That is a warning on a review row, which
     * is the import session's job to compose and the user's to dismiss; a stock-in service that
     * refused old dates would be refusing the very thing bulk stock-in exists to record. The
     * database's {@code chk_stock_movements_occurred_at_not_future} is the backstop under this
     * check, not a substitute for it - a raw CHECK violation names a column, and design doc 9.6
     * is explicit that a column name is never an error subject.
     */
    private OffsetDateTime resolveOccurredAt(OffsetDateTime requested) {
        if (requested == null) {
            return OffsetDateTime.now();
        }
        if (requested.isAfter(OffsetDateTime.now().plusDays(1))) {
            throw new FutureOccurredAtException();
        }
        return requested;
    }

    /**
     * {@code newCost = (oldQty x oldCost + inQty x inPrice) / (oldQty + inQty)}
     * (MULTI_VENDOR_INVENTORY_DESIGN.md section 5.3/6). When there is nothing to blend against
     * (no prior quantity, or no prior cost recorded) the new price simply becomes the cost -
     * dividing by zero would otherwise be undefined, and "the only price on record is what we
     * just paid" is the correct answer in that case anyway. When this delivery's own price is
     * absent (a stock-in recorded with no {@code unitPrice}, e.g. a free sample or a correction),
     * the prior cost is left untouched rather than blending a null in as zero, which would drag
     * the average down for no economic reason.
     *
     * <h2>Every one of these four numbers is per stock unit, and that is new</h2>
     * {@code product.getCostPrice()} and the returned value are money per ONE stock unit;
     * {@code inQuantityBaseUnits} and {@code product.getQuantityOnHand()} are counts of that same
     * unit. {@code inPriceBaseUnits} must therefore ALSO be per stock unit - it is
     * {@link ResolvedEntry#basePrice()}, never {@code request.unitPrice()}.
     *
     * <p>That parameter is the whole of P0-1 (UNIT_UX_REMEDIATION_PLAN.md section 3). It used to
     * receive the price exactly as typed while {@code inQuantityBaseUnits} arrived converted, so
     * a delivery of "20 bags at &#8358;45,000 per bag" blended &#8358;45,000 against 1,000 kg and
     * set the catalog cost price to &#8358;45,000 per kg - fifty times the truth, silently, and
     * then averaged into every later delivery so the error never washed out. The rename in this
     * signature is deliberate: the old name said nothing about basis, and the basis was the bug.
     *
     * <p>Blending is done at the incoming price's own scale and the result rounded to 2, the
     * column's scale - contract section 3.2's "do the arithmetic at scale 6 first, persist at
     * each column's own scale".
     */
    private BigDecimal recomputeWeightedAverageCost(Product product, BigDecimal inQuantityBaseUnits, BigDecimal inPriceBaseUnits) {
        if (inPriceBaseUnits == null) {
            return product.getCostPrice();
        }
        BigDecimal oldQty = product.getQuantityOnHand();
        BigDecimal oldCost = product.getCostPrice();
        if (oldQty.signum() <= 0 || oldCost == null) {
            return inPriceBaseUnits;
        }
        BigDecimal oldValue = oldCost.multiply(oldQty);
        BigDecimal inValue = inPriceBaseUnits.multiply(inQuantityBaseUnits);
        BigDecimal totalQty = oldQty.add(inQuantityBaseUnits);
        return oldValue.add(inValue).divide(totalQty, 2, RoundingMode.HALF_UP);
    }

    /**
     * Simple by default, advanced on request (design doc section 6/8). When {@code
     * request.allocations()} is null/empty, the candidate lots are drawn oldest-first via {@link
     * #resolveFifoAllocations}; when present, {@link #resolveManualAllocations} validates and
     * uses exactly those lot/quantity pairs instead. Either way, every candidate {@code IN}
     * movement for this product is row-locked first via {@link
     * StockMovementRepository#findInMovementsForUpdate} - see that method's javadoc for why the
     * lock has to happen before any remaining-balance number is trusted.
     *
     * <h2>V21: the unit basis of every number here</h2>
     * {@code request.quantity()} and {@code request.unitPrice()} are in whatever
     * {@code request.unit()} names and are both converted by the same factor
     * ({@link #resolveEntry}); {@code request.allocations()[].quantity} is - and stays - in the
     * product's STOCK unit with no unit of its own, because a lot's remaining balance is a
     * base-unit figure and rounding each line separately could not be made to sum back to the
     * request's own total (see {@code StockOutRequest}'s javadoc). No pack override is accepted
     * and none ever was: which supplier's stock a sale draws from is unknown until FIFO resolves
     * it, so stock-out can only offer the PRODUCT's units (design doc section 5.3).
     */
    @Transactional
    public StockMutationResponse stockOut(UUID productId, StockOutRequest request, UUID actingUserId) {
        return stockOut(productId, request, actingUserId, AreaUse.TAKE);
    }

    /**
     * {@link #stockOut(UUID, StockOutRequest, UUID)} for a stock-out the system makes rather than a
     * person - a marketplace dispatch - which leaves from the delivery area when it names none (D-E10).
     */
    @Transactional
    public StockMutationResponse stockOut(UUID productId, StockOutRequest request, UUID actingUserId, AreaUse areaUse) {
        return stockOut(productId, request, actingUserId, areaUse, null);
    }

    /**
     * @param usedAreaId the area this stock was given to, when it uses what it's given (V63, D-E7): the row
     *     says "Used at Housekeeping". Set only by a move ({@code AreaMoveService}), never from a request.
     */
    private StockMutationResponse stockOut(
            UUID productId, StockOutRequest request, UUID actingUserId, AreaUse areaUse, UUID usedAreaId) {
        return stockOut(productId, request, actingUserId, areaUse, usedAreaId, false);
    }

    /**
     * @param forMove written by settling a move (Part 4) at its sending area, which the person confirming
     *     needn't work in - the move was checked when it was made, and the confirmation against its own area.
     */
    private StockMutationResponse stockOut(
            UUID productId, StockOutRequest request, UUID actingUserId, AreaUse areaUse, UUID usedAreaId, boolean forMove) {
        Product product = lockProductOrThrow(productId);
        if (product.isMadeHere()) {
            return madeHereSale(product, request, actingUserId);
        }
        UUID tenantId = requireTenantId();
        UUID branchId = branchStockService.resolveForWrite(request.branchId(), actingUserId);
        // A product not for this branch is not sold, counted or adjusted here (V92).
        productBranchService.requireFor(product, branchId);
        // A table's bill line (V99) comes from where it's made or kept, whoever takes the order: a waiter at the Front
        // desk sends a Heineken from the Bar. The waiter still has to work at the branch (resolveForWrite above).
        UUID areaId = branchStockService.resolveAreaForWrite(branchId, request.areaId(), areaUse,
                forMove || request.billLine() != null ? null : actingUserId);
        boolean sold = SaleFacts.reasonOf(request) == OutReason.SALE;
        // V103: nothing is sold from a store room; its stock is moved to an area that sells first.
        if (sold) {
            branchStockService.requireSellsFrom(areaId);
        }

        ResolvedEntry entry = resolveEntry(
                product, request.quantity(), SaleFacts.enteredPrice(request), request.unit(), null, null);
        BigDecimal quantityBaseUnits = entry.baseQuantity();
        OffsetDateTime occurredAt = resolveOccurredAt(request.occurredAt());
        // A sale from before a later stock count, arriving late from an offline phone: the count
        // already saw the shelf without these goods, so the shelf figure must not move again - and
        // the ceiling below, which guards today's figure, does not apply to it.
        boolean absorbed = request.isRecordedOffline() && countedAfter(productId, branchId, areaId, occurredAt);

        // The authoritative ceiling is still the cached figure, not the lot ledger - see the class
        // javadoc's "cached counter, lot ledger is the source of truth underneath it, not a
        // replacement" and the reasoning below for why the ledger alone cannot be trusted as the
        // ceiling yet. Since V51 it is this branch's figure: a one-branch company's is
        // Product.quantityOnHand itself, exactly as before (BranchStockService). Since V60 it is this
        // area's, at a branch that has several - the Kitchen can't sell what is in the Store.
        BigDecimal available = branchStockService.quantityAt(product, branchId, areaId);
        if (!absorbed && quantityBaseUnits.compareTo(available) > 0) {
            throw new InsufficientStockException(available, quantityBaseUnits, unitSymbol(product))
                    .elsewhere(sold ? branchStockService.heldWhereNotSold(product, branchId, areaId, unitSymbol(product)) : null);
        }

        List<StockMovement> lockedLotsOldestFirst =
                stockMovementRepository.findInMovementsForUpdate(productId, tenantId, branchId);

        List<LotDraw> draws = (request.allocations() == null || request.allocations().isEmpty())
                ? resolveFifoAllocations(lockedLotsOldestFirst, quantityBaseUnits)
                : resolveManualAllocations(
                        lockedLotsOldestFirst, request.allocations(), quantityBaseUnits, unitSymbol(product));

        // V46: what the stock this used had cost, read off the lots BEFORE they are drawn - each
        // delivery's own price (FIFO), the product's average where a delivery has none. And, for a
        // sale, what it went for, exactly as charged. See SaleFacts for every rule.
        SaleFacts.Cost cost = SaleFacts.costOf(
                draws.stream().map(draw -> new SaleFacts.Draw(draw.lot(), draw.quantity())).toList(),
                quantityBaseUnits,
                product.getCostPrice());
        OutReason reason = SaleFacts.reasonOf(request);
        boolean sale = reason == OutReason.SALE;

        if (!absorbed) {
            branchStockService.apply(product, branchId, areaId, quantityBaseUnits.negate());
        }

        StockMovement outMovement = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(branchId)
                .areaId(areaId)
                .movementType(MovementType.OUT)
                .occurredAt(occurredAt)
                .quantity(quantityBaseUnits)
                .unitPriceAtTime(entry.basePrice())
                .note(request.note())
                .createdBy(reference(actingUserId))
                .enteredUnit(entry.enteredUnit())
                .enteredQuantity(entry.enteredQuantity())
                .enteredUnitPrice(entry.enteredUnitPrice())
                .outReason(reason)
                .usedAreaId(usedAreaId)
                // A sale sent without an id is a sale of its own; one sent with it joins its basket.
                .saleId(sale ? (request.saleId() != null ? request.saleId() : UUID.randomUUID()) : null)
                .saleAmount(sale ? SaleFacts.saleAmount(request) : null)
                .usualPriceAtTime(sale ? branchPriceService.usualAt(product, branchId, entry.option()) : null)
                .costAmount(cost.amount())
                .costBasis(cost.basis())
                .build());
        if (sale) {
            if (request.paymentMethod() == com.procurepal_services.stock_bridge_api.selling.SalePaymentMethod.SPLIT) {
                throw new com.procurepal_services.stock_bridge_api.product.MadeWithException("Choose cash, transfer or card.");
            }
            // Stage C (V99): a line sent to a table's bill - its bill must still be open; it carries no payment.
            if (request.billLine() != null) {
                stockMovementRepository.flush();
                billLineRecorder.record(tenantId, request, outMovement.getId(), outMovement.getSaleId(), branchId, actingUserId);
            }
            // Selling till Step 1: the sale's first line to arrive records how it was paid.
            salePaymentService.recordIfAbsent(
                    tenantId, outMovement.getSaleId(), branchId, request.paymentMethod(), saleAccount(request, branchId), actingUserId);
            // Step 10 (V100): a counter sale's charges and taxes - fixed at its first line, kept up with its lines.
            stockMovementRepository.flush();
            chargeService.afterSaleLine(tenantId, outMovement.getSaleId(), branchId, outMovement.getId());
            reopenDrawer(request, branchId, areaId, actingUserId);
        }

        List<StockMutationResponse.AllocationBreakdown> breakdown = new ArrayList<>();
        for (LotDraw draw : draws) {
            stockMovementAllocationRepository.save(StockMovementAllocation.builder()
                    .outMovement(outMovement)
                    .inMovement(draw.lot())
                    .quantity(draw.quantity())
                    .build());

            CompanyVendor lotVendor = draw.lot().getCompanyVendor();
            if (lotVendor != null) {
                productVendorRepository
                        .findByClientIdAndProductIdAndCompanyVendorId(tenantId, productId, lotVendor.getId())
                        .ifPresent(vendor -> productVendorService.recordAllocationDrawdown(vendor, draw.quantity()));
            }

            breakdown.add(new StockMutationResponse.AllocationBreakdown(
                    draw.lot().getId(),
                    lotVendor == null ? null : lotVendor.getId(),
                    lotVendor == null ? null : lotVendor.getName(),
                    draw.quantity(),
                    draw.lot().getCreatedAt(),
                    draw.lot().getOccurredAt(),
                    // Composed here, by the same method the lot picker's rows use, so the
                    // receipt names a delivery with the exact phrase the user clicked on.
                    ProductLotResponse.label(
                            draw.lot().getOccurredAt(), lotVendor == null ? null : lotVendor.getName())));
        }

        if (absorbed) {
            recordAbsorbedByLaterCount(product, branchId, areaId, quantityBaseUnits, occurredAt, actingUserId);
        } else {
            // Undoable for two minutes (D8): the lots it drew from are on its allocation rows.
            stockMovementRepository.flush();
            stockWriteUndoStore.record(outMovement.getId(), tenantId, actingUserId, null, null, null, null, null);
        }

        return StockMutationResponse.ofStockOut(product, outMovement, breakdown);
    }

    /**
     * A stock count (A4, decision D1): {@code countedQuantity} was on the shelf at {@code countedAt}.
     *
     * <p>Today's figure is that count carried forward by everything recorded as happening after
     * it - so a count made on a phone that was offline, arriving after another phone's sales,
     * does not erase them. Online, with nothing after "now", this is exactly the old absolute
     * adjustment.
     *
     * <p>A count older than one already recorded is superseded: the shelf has been looked at since,
     * and the newer look wins. The product comes back unchanged with no movement, which is how the
     * caller can tell. A count that finds exactly what the books say is still recorded (as a zero
     * difference), because later writes are judged against it.
     */
    @Transactional
    public StockMutationResponse count(UUID productId, StockCountRequest request, UUID actingUserId) {
        Product product = keptInStock(lockProductOrThrow(productId));
        UUID branchId = branchStockService.resolveForWrite(request.branchId(), actingUserId);
        // A product not for this branch is not sold, counted or adjusted here (V92).
        productBranchService.requireFor(product, branchId);
        UUID areaId = branchStockService.resolveAreaForWrite(branchId, request.areaId(), AreaUse.TAKE, actingUserId);
        OffsetDateTime countedAt = resolveOccurredAt(request.countedAt());
        if (countedAfter(productId, branchId, areaId, countedAt)) {
            return StockMutationResponse.of(product, null);
        }
        BigDecimal carriedForward = netChangeAfter(productId, branchId, areaId, countedAt);
        // Sales recorded after the count can exceed it (the count was wrong, or stock arrived
        // unrecorded); the shelf cannot hold less than nothing.
        BigDecimal target = Quantities.max(BigDecimal.ZERO, request.countedQuantity().add(carriedForward));
        BigDecimal delta = target.subtract(branchStockService.quantityAt(product, branchId, areaId));

        // Where stock is worked with (a kitchen, Part 3.5, D-E13), what a count finds short is what was used:
        // a Used stock-out, costed off the lots like any other, that is also this count. Elsewhere, or when
        // the sheet says it went missing this time, the count's adjustment as ever. More is never "used".
        String note = request.note() == null || request.note().isBlank() ? "Stock count" : request.note();
        // Used only where stock is used bit by bit (owner, 2026-11-09): a Store's shortfall is always missing, whatever
        // the sheet sent. A Kitchen's can be recorded as missing for one count.
        boolean usedHere = branchStockService.isAreaMode(branchId) && branchStockService.isShortUsed(areaId);
        boolean shortUsed = delta.signum() < 0 && usedHere && request.shortAs() != StockCountRequest.ShortAs.MISSING;
        // Counted here now, whatever it found (STOCK_SHEETS_AND_AREA_COUNT_PLAN.md Part 5).
        branchStockService.markCounted(product, branchId, areaId, countedAt, request.countedAs());
        if (shortUsed) {
            StockMovement used = recordUsedByCount(product, branchId, areaId, delta.negate(), countedAt, note, actingUserId);
            return StockMutationResponse.of(product, used);
        }
        branchStockService.apply(product, branchId, areaId, delta);

        StockMovement movement = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(branchId)
                .areaId(areaId)
                .movementType(MovementType.ADJUSTMENT)
                .quantity(delta)
                .count(true)
                .occurredAt(countedAt)
                .note(note)
                .createdBy(reference(actingUserId))
                .build());
        // Undoable for two minutes (D8): the difference it made is the movement's own quantity.
        stockMovementRepository.flush();
        stockWriteUndoStore.record(movement.getId(), requireTenantId(), actingUserId, null, null, null, null, null);
        return StockMutationResponse.of(product, movement);
    }

    /**
     * A count's shortfall where stock is worked with (Part 3.5): {@code quantity} used at the area, drawn off the
     * branch's oldest lots and costed as a stock-out is, marked as the count it is - so a later count, a late
     * offline write and the "already counted" check treat it exactly as a count. Undone like any stock-out.
     */
    private StockMovement recordUsedByCount(
            Product product, UUID branchId, UUID areaId, BigDecimal quantity, OffsetDateTime countedAt, String note,
            UUID actingUserId) {
        UUID tenantId = requireTenantId();
        List<StockMovement> lots = stockMovementRepository.findInMovementsForUpdate(product.getId(), tenantId, branchId);
        List<LotDraw> draws = resolveFifoAllocations(lots, quantity);
        SaleFacts.Cost cost = SaleFacts.costOf(
                draws.stream().map(draw -> new SaleFacts.Draw(draw.lot(), draw.quantity())).toList(),
                quantity,
                product.getCostPrice());
        branchStockService.apply(product, branchId, areaId, quantity.negate());
        StockMovement used = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(branchId)
                .areaId(areaId)
                .movementType(MovementType.OUT)
                .outReason(OutReason.USED)
                .quantity(quantity)
                .count(true)
                .occurredAt(countedAt)
                .note(note)
                .createdBy(reference(actingUserId))
                .costAmount(cost.amount())
                .costBasis(cost.basis())
                .build());
        for (LotDraw draw : draws) {
            stockMovementAllocationRepository.save(StockMovementAllocation.builder()
                    .outMovement(used)
                    .inMovement(draw.lot())
                    .quantity(draw.quantity())
                    .build());
            CompanyVendor lotVendor = draw.lot().getCompanyVendor();
            if (lotVendor != null) {
                productVendorRepository
                        .findByClientIdAndProductIdAndCompanyVendorId(tenantId, product.getId(), lotVendor.getId())
                        .ifPresent(vendor -> productVendorService.recordAllocationDrawdown(vendor, draw.quantity()));
            }
        }
        stockMovementRepository.flush();
        stockWriteUndoStore.record(used.getId(), tenantId, actingUserId, null, null, null, null, null);
        return used;
    }

    /**
     * Records that a late write from an offline phone was already reflected in a stock count taken
     * after it (A4): the movement itself stays in the ledger - lots, costs and history need it - and
     * this adjustment cancels its effect on the shelf figure, so the ledger still adds up.
     *
     * @param effect the signed change this adjustment makes: minus a late delivery, plus a late sale.
     */
    private void recordAbsorbedByLaterCount(
            Product product, UUID branchId, UUID areaId, BigDecimal effect, OffsetDateTime occurredAt, UUID actingUserId) {
        stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(branchId)
                .areaId(areaId)
                .movementType(MovementType.ADJUSTMENT)
                .quantity(effect)
                .occurredAt(occurredAt)
                .note("Already in a later stock count: recorded on a phone while offline, before that count")
                .createdBy(reference(actingUserId))
                .build());
    }

    /**
     * Whether the shelf a write happened at was counted after {@code after}: the branch's, or - at a
     * branch with several areas (V60) - that area's alone, since a count of the Kitchen says nothing
     * about the Store.
     */
    private boolean countedAfter(UUID productId, UUID branchId, UUID areaId, OffsetDateTime after) {
        if (!branchStockService.isAreaMode(branchId)) {
            return stockMovementRepository.existsCountAfter(productId, branchId, after);
        }
        return stockMovementRepository.existsCountAfterInArea(
                productId, branchId, areaId, branchStockService.originalAreaId(branchId), after);
    }

    /** What a count taken at {@code after} is carried forward by: the branch's later writes, or the area's. */
    private BigDecimal netChangeAfter(UUID productId, UUID branchId, UUID areaId, OffsetDateTime after) {
        if (!branchStockService.isAreaMode(branchId)) {
            return stockMovementRepository.netChangeAfter(productId, branchId, after);
        }
        // Moves between areas (V63) are not ledger rows: the area's moves in and out are added beside it.
        return stockMovementRepository.netChangeAfterInArea(
                        productId, branchId, areaId, branchStockService.originalAreaId(branchId), after)
                .add(branchStockService.moveNetAfter(productId, branchId, areaId, after));
    }

    // --------------------------------------------------------------------- moves between areas (V63)

    /** What one line of a move between areas came to: in stock units, as typed, and a give's stock-out. */
    public record AreaMovePiece(BigDecimal quantity, String enteredUnit, BigDecimal enteredQuantity, UUID usedMovementId) {
    }

    /**
     * One line of a move between two areas of a branch (STOCK_AREAS_PART_2.md). To an area that keeps
     * stock: the sending area's figure down, the receiving one's up, nothing else (lots, costs and the
     * branch's figure stay). To one that uses what it's given: a stock-out at the sending area, reason
     * USED, tagged with the area - FIFO, cost and usage reports as for any Used stock-out.
     *
     * <p>A late line from an offline phone, at an area counted after it happened: the count already saw
     * it, so that side gets the same "already in a later stock count" adjustment a late stock-in or
     * stock-out gets, and every figure still adds up. The caller locks nothing; products are locked here,
     * one at a time, and the caller passes lines in product-id order so every write takes them in one
     * order.
     */
    @Transactional
    public AreaMovePiece moveBetweenAreas(
            UUID productId,
            UUID branchId,
            UUID fromAreaId,
            UUID toAreaId,
            boolean toKeepsStock,
            BigDecimal quantity,
            String unit,
            OffsetDateTime occurredAt,
            boolean recordedOffline,
            String note,
            UUID actingUserId) {
        if (!toKeepsStock) {
            StockMutationResponse out = stockOut(productId,
                    new StockOutRequest(quantity, null, note, unit, null, occurredAt, recordedOffline, OutReason.USED,
                            null, null, branchId, fromAreaId),
                    actingUserId, AreaUse.TAKE, toAreaId);
            StockMovement movement = stockMovementRepository.findById(out.movement().id()).orElseThrow();
            return new AreaMovePiece(movement.getQuantity(), movement.getEnteredUnit(), movement.getEnteredQuantity(),
                    movement.getId());
        }
        Product product = keptInStock(lockProductOrThrow(productId));
        ResolvedEntry entry = resolveEntry(product, quantity, null, unit, null, null);
        BigDecimal base = entry.baseQuantity();
        OffsetDateTime at = resolveOccurredAt(occurredAt);
        boolean late = recordedOffline;
        boolean fromCounted = late && countedAfter(productId, branchId, fromAreaId, at);
        // The sending area's figure is the ceiling, as for a stock-out - unless a later count there already
        // saw this stock gone, in which case today's figure no longer has it to give.
        BigDecimal available = branchStockService.quantityAt(product, branchId, fromAreaId);
        if (!fromCounted && base.compareTo(available) > 0) {
            throw new InsufficientStockException(available, base, unitSymbol(product)).forProduct(productId);
        }
        branchStockService.moveBetweenAreas(product, branchId, fromAreaId, toAreaId, base);
        if (fromCounted) {
            absorbIntoLaterCount(product, branchId, fromAreaId, base, at, actingUserId);
        }
        if (late && countedAfter(productId, branchId, toAreaId, at)) {
            absorbIntoLaterCount(product, branchId, toAreaId, base.negate(), at, actingUserId);
        }
        return new AreaMovePiece(base, entry.enteredUnit(), entry.enteredQuantity(), null);
    }

    /**
     * One line of a move to an area that confirms (Part 4, STOCK_AREAS_PART_4.md): it leaves the sending area
     * now - handed over - and waits, in no area's figure and still in the branch's, until it is settled. The
     * sending area's figure is the ceiling, as for any move; a late line a later count there already saw gone
     * is put back as that count's adjustment, as {@link #moveBetweenAreas} does.
     */
    @Transactional
    public AreaMovePiece holdForMove(
            UUID productId,
            UUID branchId,
            UUID fromAreaId,
            BigDecimal quantity,
            String unit,
            OffsetDateTime occurredAt,
            boolean recordedOffline,
            UUID actingUserId) {
        Product product = keptInStock(lockProductOrThrow(productId));
        ResolvedEntry entry = resolveEntry(product, quantity, null, unit, null, null);
        BigDecimal base = entry.baseQuantity();
        OffsetDateTime at = resolveOccurredAt(occurredAt);
        boolean fromCounted = recordedOffline && countedAfter(productId, branchId, fromAreaId, at);
        BigDecimal available = branchStockService.quantityAt(product, branchId, fromAreaId);
        if (!fromCounted && base.compareTo(available) > 0) {
            throw new InsufficientStockException(available, base, unitSymbol(product)).forProduct(productId);
        }
        branchStockService.holdInArea(product, branchId, fromAreaId, base.negate());
        if (fromCounted) {
            absorbIntoLaterCount(product, branchId, fromAreaId, base, at, actingUserId);
        }
        return new AreaMovePiece(base, entry.enteredUnit(), entry.enteredQuantity(), null);
    }

    /**
     * {@code quantity} of {@code productId} in {@code unit} (its stock unit when absent) as the stock unit, and as
     * typed - for a record that names an amount without moving any stock: a request (Part 5).
     */
    @Transactional
    public AreaMovePiece inStockUnits(UUID productId, BigDecimal quantity, String unit) {
        UUID clientId = requireTenantId();
        Product product = productRepository.findById(productId)
                .filter(found -> clientId.equals(found.getClientId()))
                .orElseThrow(ProductNotFoundException::new);
        ResolvedEntry entry = resolveEntry(product, quantity, null, unit, null, null);
        return new AreaMovePiece(entry.baseQuantity(), entry.enteredUnit(), entry.enteredQuantity(), null);
    }

    /** What settling a waiting line wrote: the Used stock-out where what arrived was used there, else null. */
    public record SettledLine(UUID usedMovementId) {
    }

    /**
     * A waiting line settled (Part 4): confirmed - {@code got} arrived, the rest stayed behind or was damaged -
     * or cancelled ({@code got} 0, nothing damaged). The hold goes back to the sending area first; then what
     * arrived goes on into the receiving area, or, where it's used there ({@code keep} false: an area that uses
     * what it's given, or a "used straight away" line), is a Used stock-out at the sending area tagged with the
     * receiving one, as a give is (D-E7); what was damaged is a Damaged stock-out at the sending area (D-A9).
     * Late from an offline phone, behind a count that already saw it: that side is put back as the count's
     * adjustment, as for every late write.
     */
    @Transactional
    public SettledLine settleWaitingLine(
            UUID productId,
            UUID branchId,
            UUID fromAreaId,
            UUID toAreaId,
            BigDecimal quantity,
            BigDecimal got,
            boolean keep,
            OutReason restOut,
            OffsetDateTime occurredAt,
            boolean recordedOffline,
            String usedNote,
            String restNote,
            UUID actingUserId) {
        Product product = keptInStock(lockProductOrThrow(productId));
        OffsetDateTime at = resolveOccurredAt(occurredAt);
        branchStockService.holdInArea(product, branchId, fromAreaId, quantity);
        BigDecimal rest = quantity.subtract(got);
        UUID used = null;
        if (got.signum() > 0 && keep) {
            branchStockService.moveBetweenAreas(product, branchId, fromAreaId, toAreaId, got);
            if (recordedOffline && countedAfter(productId, branchId, toAreaId, at)) {
                absorbIntoLaterCount(product, branchId, toAreaId, got.negate(), at, actingUserId);
            }
        } else if (got.signum() > 0) {
            StockMutationResponse out = stockOut(productId,
                    new StockOutRequest(got, null, usedNote, null, null, at, recordedOffline, OutReason.USED, null, null,
                            branchId, fromAreaId),
                    actingUserId, AreaUse.TAKE, toAreaId, true);
            used = out.movement().id();
        }
        if (rest.signum() > 0 && restOut != null) {
            // Written off where it was moved from, for the reason the area gave (Part 6), the note on it.
            stockOut(productId,
                    new StockOutRequest(rest, null, restNote, null, null, at, recordedOffline, restOut, null,
                            null, branchId, fromAreaId),
                    actingUserId, AreaUse.TAKE, null, true);
        } else if (rest.signum() > 0 && recordedOffline && countedAfter(productId, branchId, fromAreaId, at)) {
            // Back in the sending area before a later count there, which already saw it.
            absorbIntoLaterCount(product, branchId, fromAreaId, rest.negate(), at, actingUserId);
        }
        return new SettledLine(used);
    }

    /** Undo of a move's line between two areas that keep stock: back where it came from. The caller checked it may. */
    @Transactional
    public void moveAreaLineBack(UUID productId, UUID branchId, UUID fromAreaId, UUID toAreaId, BigDecimal quantity) {
        Product product = keptInStock(lockProductOrThrow(productId));
        branchStockService.moveBetweenAreas(product, branchId, toAreaId, fromAreaId, quantity);
    }

    /**
     * A late move's side that a later count already saw (above): the move is applied in full, and this
     * puts that area back to what the count found - a recorded adjustment, so the ledger and the branch's
     * figure agree with the areas.
     */
    private void absorbIntoLaterCount(
            Product product, UUID branchId, UUID areaId, BigDecimal effect, OffsetDateTime occurredAt, UUID actingUserId) {
        branchStockService.apply(product, branchId, areaId, effect);
        recordAbsorbedByLaterCount(product, branchId, areaId, effect, occurredAt, actingUserId);
    }

    /**
     * Oldest-lot-first, across every vendor (design doc section 5.2a: "oldest IN movement
     * first, regardless of vendor, naturally producing oldest-vendor-first as a side effect").
     *
     * <h2>V20: "oldest" means oldest DELIVERY, not oldest data entry</h2>
     * The ordering lives in {@link StockMovementRepository#findInMovementsForUpdate}, which this
     * method consumes in the order it is handed - so the fix is one {@code ORDER BY} rather than
     * anything here - but the consequence belongs in this javadoc because this is where FIFO is
     * actually decided. Lots now arrive ordered by {@code (occurredAt, createdAt)} instead of
     * {@code createdAt} alone. Before V20 those were interchangeable only because nothing could
     * record a past event; bulk stock-in exists precisely to record past events
     * (BULK_IMPORT_DESIGN.md section 8.4), so under the old ordering every backdated delivery
     * sorted after stock that genuinely arrived later, and this loop consumed them in exactly the
     * wrong order - drawing from a February lot before a January one and then recording that
     * false answer permanently in {@link StockMovementAllocation}, which is the table the recall
     * and dispute traces read.
     *
     * <p>{@code createdAt} remains as the tiebreak, and remains the immutable audit fact of when
     * the row was written. See {@code StockMovement.occurredAt} for why a tiebreak is the common
     * case here rather than a rare one.
     *
     * <h2>Why this can return draws that sum to LESS than quantityNeeded</h2>
     * The overall oversell check already happened in {@link #stockOut} against {@code
     * Product.quantityOnHand}, not against the sum of lot balances here - deliberately. Every
     * product that already had stock before V19 (the migration that introduced {@code
     * StockMovement} lots carrying vendor/packaging context) has that quantity with ZERO
     * backing {@code IN} movements, because the V19 backfill populated {@code product_vendors}
     * but wrote no historical ledger rows - there is nothing honest it could have backdated
     * them to. It was also true, until V20, of any product whose {@code quantityOnHand} was set
     * directly by a bulk upload rather than through {@code stockIn} - that hole is now closed
     * (see {@code ProductManagementService.bulkUpload}, which routes an imported opening balance
     * through this service so it becomes a real lot), but every row imported BEFORE V20 still
     * carries the shortfall and the reconciliation tool that fixes them is design doc section
     * 12, Phase 3. Requiring full lot coverage would make
     * every such unit of pre-existing stock permanently unsellable the moment this shipped.
     * Instead: draw whatever lots genuinely exist, oldest first, and if that falls short of
     * {@code quantityNeeded}, the remainder is still sold (the OUT movement and the {@code
     * quantityOnHand} decrement cover the full amount) but simply has no lot to record an
     * allocation against - its origin was never known to the ledger in the first place, and
     * this method cannot invent a delivery that was never recorded. Going forward, any product
     * that only ever receives stock through {@code stockIn} accumulates full lot coverage and
     * this shortfall never occurs for it.
     */
    private List<LotDraw> resolveFifoAllocations(List<StockMovement> lockedLotsOldestFirst, BigDecimal quantityNeeded) {
        List<LotDraw> draws = new ArrayList<>();
        BigDecimal remainingNeeded = quantityNeeded;
        for (StockMovement lot : lockedLotsOldestFirst) {
            if (remainingNeeded.signum() <= 0) {
                break;
            }
            BigDecimal remaining = lot.getQuantity().subtract(stockMovementAllocationRepository.sumQuantityByInMovementId(lot.getId()));
            if (remaining.signum() <= 0) {
                continue;
            }
            BigDecimal drawn = Quantities.min(remaining, remainingNeeded);
            draws.add(new LotDraw(lot, drawn));
            remainingNeeded = remainingNeeded.subtract(drawn);
        }
        return draws;
    }

    /**
     * The "Choose vendor / unit manually" path (design doc section 6): draws exactly the
     * caller-specified lots/quantities instead of computing FIFO. Every referenced movement
     * must be one of THIS product's locked IN movements (i.e. exist and belong to this product -
     * {@code lockedLotsOldestFirst} already came from a client_id + product_id-scoped, locked
     * query) and must have enough remaining balance; the allocations must sum to exactly the
     * requested quantity, since a manual list that under- or over-specifies the total has no
     * defined meaning.
     *
     * <h2>Units, and the ids that used to leak</h2>
     * Every quantity in this method - each {@code allocation.quantity()}, each lot's remaining
     * balance, {@code quantityNeeded} - is in the product's STOCK unit. {@code quantityNeeded}
     * arrives already converted from whatever the caller typed, which is why
     * {@code unitSymbol} is threaded in: a refusal has to state what its numbers are counted in,
     * or it recreates P1-4, where a client validated the same comparison in bags and the server
     * answered in kg.
     *
     * <p>The three refusals no longer name a lot by its {@code inMovementId}. That was P1-6 - a
     * UUID in a sentence a user reads, forbidden by contract non-negotiable 6, and useless
     * besides, since the id is not on the screen they are looking at. A lot is named by the date
     * and supplier its own picker row shows, composed by {@code ProductLotResponse.label}. See
     * {@link InvalidStockAllocationException}.
     *
     * @param unitSymbol the product's stock unit, short form ("kg"), for the refusal messages
     *     only - it has no effect on any arithmetic here.
     */
    private List<LotDraw> resolveManualAllocations(
            List<StockMovement> lockedLotsOldestFirst,
            List<StockOutRequest.Allocation> allocations,
            BigDecimal quantityNeeded,
            String unitSymbol) {
        Map<UUID, StockMovement> lockedById = new LinkedHashMap<>();
        for (StockMovement lot : lockedLotsOldestFirst) {
            lockedById.put(lot.getId(), lot);
        }

        List<LotDraw> draws = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (StockOutRequest.Allocation allocation : allocations) {
            StockMovement lot = lockedById.get(allocation.inMovementId());
            if (lot == null) {
                throw InvalidStockAllocationException.notThisProductsDelivery();
            }
            BigDecimal remaining = lot.getQuantity().subtract(stockMovementAllocationRepository.sumQuantityByInMovementId(lot.getId()));
            if (allocation.quantity().compareTo(remaining) > 0) {
                CompanyVendor lotVendor = lot.getCompanyVendor();
                throw InvalidStockAllocationException.notEnoughInLot(
                        Quantities.max(BigDecimal.ZERO, remaining),
                        allocation.quantity(),
                        unitSymbol,
                        lot.getOccurredAt(),
                        lotVendor == null ? null : lotVendor.getName());
            }
            draws.add(new LotDraw(lot, allocation.quantity()));
            total = total.add(allocation.quantity());
        }
        if (total.compareTo(quantityNeeded) != 0) {
            throw InvalidStockAllocationException.totalMismatch(total, quantityNeeded, unitSymbol);
        }
        return draws;
    }

    /** One lot a stock-out drew from and how much - the pre-persistence form of an allocation row. */
    private record LotDraw(StockMovement lot, BigDecimal quantity) {
    }

    /**
     * <b>The one place a request's {@code unit} is interpreted.</b> Resolves it against this
     * product's closed unit set ({@code UnitOptions}, UNIT_UX_CONTRACT.md section 2.1) and
     * returns the entry converted once, by one factor, into everything the ledger needs:
     * a quantity in the product's stock unit, a price per ONE stock unit, and the three
     * display-only facts about what was actually typed.
     *
     * <h2>Why quantity and price are resolved together and not in two methods</h2>
     * Because they were, and that is P0-1. The old {@code resolveBaseQuantity} converted the
     * quantity and there was no counterpart for the price, so {@code unitPrice} travelled the
     * whole stack unconverted while the quantity underneath it did not - and every price surface
     * downstream had to guess what the number was "per", and they guessed differently
     * (UNIT_UX_REMEDIATION_PLAN.md section 1). Returning both from one call makes the two halves
     * structurally inseparable: there is no longer a way to convert one and forget the other,
     * because there is no longer a method that converts only one.
     *
     * <h2>Resolution, per contract section 3.1</h2>
     * <ul>
     *   <li>{@code unit} null or blank ⇒ the stock unit, factor 1. Byte-for-byte today's
     *       behaviour, which is contract non-negotiable 8 and the reason the existing callers,
     *       the marketplace receipt path and the whole existing test suite are untouched by
     *       this change.</li>
     *   <li>{@code unit} present ⇒ it must match a {@code code} in the set, case-insensitively.
     *       {@code baseQuantity = round(quantity × factorToStockUnit)}, HALF_UP, scale 0;
     *       {@code basePrice = enteredPrice / factorToStockUnit}, scale 6, HALF_UP.</li>
     *   <li>no match ⇒ 400 naming every valid option, because a rejection that does not say what
     *       WOULD have worked is the defect that was reported, not a fix for it.</li>
     *   <li>a conversion that rounds to zero ⇒ 400, never a silent 0 - recording "this delivery
     *       contained nothing" for a delivery somebody just typed is the same class of error as
     *       recording the wrong amount.</li>
     * </ul>
     *
     * <h2>The per-request pack EXTENDS the set rather than bypassing it</h2>
     * {@code requestPackagingUnit}/{@code requestPackagingSize} are this one delivery's pack
     * (only {@code stockIn} ever supplies them; {@code stockOut} passes null for both - design
     * doc section 5.3). They add one option to the set for this request and matching then
     * happens against the set exactly as it does for every other request - contract section 3.1.
     * The pre-V21 fallbacks are preserved deliberately, so a request that supplies only a size,
     * or only a unit, still resolves against the product's own other half exactly as it did
     * before: a request-level value wins over the product's standing default, because a
     * per-delivery snapshot is the more specific fact.
     *
     * @param quantity the number typed, counted in {@code unit}.
     * @param enteredPrice the price typed, per ONE {@code unit} - per bag when {@code unit} is
     *     BAG. Null is ordinary (a free sample, a correction) and stays null throughout.
     * @param unit which of this product's units the two numbers above are in; null/blank is the
     *     stock unit.
     */
    private ResolvedEntry resolveEntry(
            Product product,
            BigDecimal quantity,
            BigDecimal enteredPrice,
            String unit,
            String requestPackagingUnit,
            BigDecimal requestPackagingSize) {

        // Pre-V21 fallback semantics, preserved exactly: a request-level packaging value wins,
        // and either half may be omitted so long as the product supplies the other.
        String overridePackagingUnit =
                requestPackagingUnit != null ? requestPackagingUnit : product.getPackagingUnit();
        BigDecimal overridePackagingSize =
                requestPackagingSize != null ? requestPackagingSize : product.getPackagingSize();
        // Hidden measures too (UNITS_PLAN.md Part 3): an entry saved offline before one was hidden still records.
        List<UnitOption> options = requestPackagingUnit == null && requestPackagingSize == null
                ? UnitOptions.forRecording(product)
                : UnitOptions.extendedWith(
                        UnitOptions.forRecording(product),
                        overridePackagingUnit,
                        overridePackagingSize,
                        product.getUnitOfMeasure());

        // A request naming this delivery's pack means THAT pack - a product can have a 50 kg bag
        // and a supplier's 25 kg bag at once, and matching on the container alone would pick
        // whichever came first.
        Optional<UnitOption> requestedPack = requestPackagingUnit != null
                        && requestPackagingSize != null
                        && unit != null
                        && requestPackagingUnit.equalsIgnoreCase(unit.trim())
                ? UnitOfMeasure.fromCodeOrLabel(requestPackagingUnit)
                        .flatMap(container -> UnitOptions.findPack(options, container.code(), requestPackagingSize))
                : Optional.empty();
        UnitOption option = requestedPack
                .or(() -> UnitOptions.resolve(options, unit))
                .orElseThrow(() -> InvalidStockUnitException.unknownUnit(product.getName(), unit, options));

        // PACK_ENTRY_REDESIGN.md section 7.1. A measured stock unit rounds (12.4 kg is 12 kg, as
        // section 3.1 always said); a counted one must come out whole, because rounding a quarter
        // of a pack of ten pieces would record half a piece nobody has.
        BigDecimal exactBaseQuantity = option.exactStockUnits(quantity);
        if (UnitOptions.isCountedInWholeUnits(product.getUnitOfMeasure()) && !Quantities.isWhole(exactBaseQuantity)) {
            throw InvalidStockUnitException.notAWholeCount(
                    quantity, option, exactBaseQuantity, UnitOptions.spokenPhraseOfStockUnit(product.getUnitOfMeasure()));
        }
        BigDecimal baseQuantity = option.toStockUnitQuantity(quantity);
        if (baseQuantity.signum() == 0 && quantity.signum() != 0) {
            throw InvalidStockUnitException.roundsToZero(quantity, option, unitSymbol(product));
        }

        // Section 3.3: what was typed is kept ONLY when it differs from what is stored. An entry
        // made in the stock unit has nothing extra to say, and writing the stock unit's own code
        // into entered_unit would turn "the user chose a unit" into a fact we invented for them.
        boolean typedInAnotherUnit = !option.isStockUnit();
        return new ResolvedEntry(
                option,
                baseQuantity,
                option.toStockUnitPrice(enteredPrice),
                typedInAnotherUnit ? option.code() : null,
                typedInAnotherUnit ? quantity : null,
                typedInAnotherUnit ? enteredPrice : null);
    }

    /**
     * One request's quantity and price, resolved against the product's unit set - the return of
     * {@link #resolveEntry}, and the only shape in which a converted entry travels through this
     * class.
     *
     * @param option which member of the set {@code unit} named. Its {@code factorToStockUnit} is
     *     the single number both conversions below were derived from.
     * @param baseQuantity the quantity in the product's STOCK unit - what
     *     {@code StockMovement.quantity} and {@code Product.quantityOnHand} are counted in.
     * @param basePrice money per ONE stock unit - what {@code StockMovement.unitPriceAtTime},
     *     {@code Product.costPrice}, {@code ProductVendor.lastCostPrice} and the cheaper-vendor
     *     comparison all consume, and the ONLY price figure any of them may see. Null when the
     *     entry carried no price.
     * @param enteredUnit the unit code as submitted, or null when the stock unit was used.
     * @param enteredQuantity the number typed, in {@code enteredUnit}; null with it.
     * @param enteredUnitPrice the price typed, per {@code enteredUnit}; null with it. Display
     *     only - contract section 3.3 forbids computing a balance or a cost from any of the last
     *     three.
     */
    private record ResolvedEntry(
            UnitOption option,
            BigDecimal baseQuantity,
            BigDecimal basePrice,
            String enteredUnit,
            BigDecimal enteredQuantity,
            BigDecimal enteredUnitPrice) {
    }

    /** How long after a write its author can still void it (D8). The toast offers it for less. */
    static final Duration VOID_WINDOW = Duration.ofMinutes(2);

    /**
     * Voids a stock write: removes it as if it had never been made (decision D8, B2's Undo).
     *
     * <p>Only the person who recorded it, within {@link #VOID_WINDOW}, and only while it is still
     * the latest thing recorded for the product - the conditions under which "as if never made"
     * can be exact. Everything it changed comes back: the product's figure and (for a stock-in) its
     * cost price, the supplier's balances and pack, and for a stock-out the lots it drew from.
     * Anything else is refused with a sentence saying why and what to do instead - a count.
     *
     * <p>The ledger is otherwise append-only (V1); this is its one deliberate exception, so every
     * void is logged with who, what and how much.
     */
    @Transactional
    public StockMutationResponse voidWrite(UUID productId, UUID movementId, UUID actingUserId) {
        Product product = lockProductOrThrow(productId);
        UUID tenantId = requireTenantId();
        StockMovement movement = stockMovementRepository
                .findById(movementId)
                .filter(found -> found.getProduct().getId().equals(productId))
                .orElseThrow(() -> new StockWriteNotUndoableException("That stock change was not found."));

        // Undoing a write takes the authority the write itself took - a stock-out's void is a
        // STOCK_OUT action - checked against the user's role as it is now, not as the access token
        // remembers it, so a permission removed in the meantime is respected.
        String authority = switch (movement.getMovementType()) {
            case IN -> "STOCK_IN";
            // A kitchen count's shortfall is an OUT (Part 3.5), but undoing it undoes a count.
            case OUT -> movement.isCount() ? "MANAGE_INVENTORY" : "STOCK_OUT";
            case ADJUSTMENT -> "MANAGE_INVENTORY";
            // Half a waybill is never undone on its own: the whole transfer is cancelled, before it
            // is received (TransferService.cancel), so both branches' figures move together.
            case TRANSFER_OUT, TRANSFER_IN -> throw new StockWriteNotUndoableException(
                    "This is part of a transfer. Cancel the transfer instead, before it is received.");
            case MOVE -> throw new IllegalStateException("a move is not a stock movement");
        };
        stockWritePermissionGuard.require(actingUserId, authority);

        StockWriteUndoStore.Snapshot snapshot = stockWriteUndoStore
                .find(tenantId, movementId)
                .orElseThrow(() -> new StockWriteNotUndoableException(
                        "This can't be undone. Record a count to correct the figure."));
        if (!snapshot.createdBy().equals(actingUserId)) {
            throw new StockWriteNotUndoableException("Only the person who recorded this can undo it.");
        }
        if (snapshot.createdAt().isBefore(OffsetDateTime.now().minus(VOID_WINDOW))) {
            throw new StockWriteNotUndoableException(
                    "It's too late to undo this. Record a count to correct the figure.");
        }
        if (snapshot.notUndoableReason() != null) {
            throw new StockWriteNotUndoableException(snapshot.notUndoableReason());
        }
        boolean latest = stockMovementRepository
                .findFirstByProductIdOrderByCreatedAtDescIdDesc(productId)
                .map(found -> found.getId().equals(movementId))
                .orElse(false);
        if (!latest) {
            throw new StockWriteNotUndoableException(
                    "Something else has been recorded for this product since, so this can't be undone. Record a count"
                            + " to correct the figure.");
        }

        switch (movement.getMovementType()) {
            case IN -> voidStockIn(product, movement, snapshot, tenantId);
            case OUT -> voidStockOut(product, movement, tenantId);
            case ADJUSTMENT -> branchStockService.apply(
                    product, movement.getBranchId(), branchStockService.areaOf(movement), movement.getQuantity().negate());
            case TRANSFER_OUT, TRANSFER_IN, MOVE -> throw new IllegalStateException("refused above");
        }
        stockMovementRepository.delete(movement);
        stockMovementRepository.flush();

        log.info(
                "Stock write voided: movement={} type={} quantity={} product={} client={} by={}",
                movementId, movement.getMovementType(), movement.getQuantity(), productId, tenantId, actingUserId);
        return StockMutationResponse.of(product, null);
    }

    private void voidStockIn(Product product, StockMovement movement, StockWriteUndoStore.Snapshot snapshot, UUID tenantId) {
        if (stockMovementAllocationRepository.existsByInMovementId(movement.getId())) {
            throw new StockWriteNotUndoableException(
                    "Some of this delivery has already gone out, so it can't be undone. Record a count to correct the"
                            + " figure.");
        }
        branchStockService.apply(
                product, movement.getBranchId(), branchStockService.areaOf(movement), movement.getQuantity().negate());
        product.setCostPrice(snapshot.priorCostPrice());
        CompanyVendor vendor = movement.getCompanyVendor();
        if (vendor != null) {
            productVendorRepository
                    .findByClientIdAndProductIdAndCompanyVendorId(tenantId, product.getId(), vendor.getId())
                    .ifPresent(line -> {
                        line.setQuantityOnHandFromVendor(line.getQuantityOnHandFromVendor().subtract(movement.getQuantity()));
                        line.setTotalQuantityReceived(line.getTotalQuantityReceived().subtract(movement.getQuantity()));
                    });
        }
        if (snapshot.packId() != null) {
            productVendorPackRepository.findById(snapshot.packId()).ifPresent(pack -> {
                pack.setLastCostPrice(snapshot.priorPackLastCostPrice());
                pack.setVendorSku(snapshot.priorPackVendorSku());
            });
        }
    }

    private void voidStockOut(Product product, StockMovement movement, UUID tenantId) {
        List<StockMovementAllocation> draws =
                stockMovementAllocationRepository.findAllByOutMovementIdOrderByCreatedAtAsc(movement.getId());
        for (StockMovementAllocation draw : draws) {
            CompanyVendor lotVendor = draw.getInMovement().getCompanyVendor();
            if (lotVendor != null) {
                productVendorRepository
                        .findByClientIdAndProductIdAndCompanyVendorId(tenantId, product.getId(), lotVendor.getId())
                        .ifPresent(line -> line.setQuantityOnHandFromVendor(
                                line.getQuantityOnHandFromVendor().add(draw.getQuantity())));
            }
        }
        stockMovementAllocationRepository.deleteAll(draws);
        stockMovementAllocationRepository.flush();
        branchStockService.apply(
                product, movement.getBranchId(), branchStockService.areaOf(movement), movement.getQuantity());
    }

    /**
     * Cancels one sale line (V46, SELLING_PRICE_PLAN.md section 4.3a) by writing its opposite - the
     * original row is never touched. The caller has already decided the line is a sale line, not yet
     * cancelled, and that this person may cancel it ({@code SaleService}).
     *
     * <p>What comes back, exactly as {@link #voidStockOut} gives it back, but by adding rows rather
     * than deleting them:
     * <ul>
     *   <li>the shelf figure, by an ADJUSTMENT of +quantity that {@code reverses} the line;</li>
     *   <li>each delivery it drew on, by an allocation of MINUS what it drew - so a lot's remaining
     *       balance (its quantity minus the sum of its allocations) is exactly what it was, and FIFO
     *       draws on it again in its proper place;</li>
     *   <li>each supplier's on-hand tally.</li>
     * </ul>
     * The cancellation carries the line's sale id and its sale and cost amounts negated, so every
     * report that sums them nets the line out with no special case.
     *
     * <p>Dated now, not at the sale: the stock comes back when it is cancelled, and a count taken in
     * between must not be second-guessed. Reports put the netted line on the day of the SALE; that is
     * a report's decision, not the ledger's.
     */
    @Transactional
    public StockMovement cancelSaleLine(StockMovement line, UUID actingUserId) {
        StockMovement cancellation = reverseStockOut(line, actingUserId, line.getSaleId(), null);
        // A made-here plate's ingredients go back to the area they came from (V95).
        if (line.getProduct().isMadeHere()) {
            for (StockMovement used : stockMovementRepository.findAllByUsedForMovementIdOrderByCreatedAtAsc(line.getId())) {
                if (used.getMovementType() == MovementType.OUT) {
                    reverseStockOut(used, actingUserId, null, line.getId());
                }
            }
        }
        log.info("Sale line cancelled: line={} sale={} product={} client={} by={}",
                line.getId(), line.getSaleId(), line.getProduct().getId(), requireTenantId(), actingUserId);
        return cancellation;
    }

    /** An ADJUSTMENT putting a stock-out back where it left, its delivery lots restored. */
    private StockMovement reverseStockOut(StockMovement line, UUID actingUserId, UUID saleId, UUID usedFor) {
        Product product = lockProductOrThrow(line.getProduct().getId());
        UUID tenantId = requireTenantId();
        List<StockMovementAllocation> draws =
                stockMovementAllocationRepository.findAllByOutMovementIdOrderByCreatedAtAsc(line.getId());

        // Back to the branch, and the area of it, it was sold from.
        UUID areaId = branchStockService.areaOf(line);
        branchStockService.apply(product, line.getBranchId(), areaId, line.getQuantity());
        StockMovement cancellation = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(line.getBranchId())
                .areaId(areaId)
                .movementType(MovementType.ADJUSTMENT)
                .quantity(line.getQuantity())
                .note("Sale cancelled")
                .createdBy(reference(actingUserId))
                .saleId(saleId)
                .usedForMovementId(usedFor)
                .saleAmount(line.getSaleAmount() == null ? null : line.getSaleAmount().negate())
                .costAmount(line.getCostAmount() == null ? null : line.getCostAmount().negate())
                .costBasis(line.getCostBasis())
                .reversesMovementId(line.getId())
                .build());

        for (StockMovementAllocation draw : draws) {
            stockMovementAllocationRepository.save(StockMovementAllocation.builder()
                    .outMovement(cancellation)
                    .inMovement(draw.getInMovement())
                    .quantity(draw.getQuantity().negate())
                    .build());
            CompanyVendor lotVendor = draw.getInMovement().getCompanyVendor();
            if (lotVendor != null) {
                productVendorRepository
                        .findByClientIdAndProductIdAndCompanyVendorId(tenantId, product.getId(), lotVendor.getId())
                        .ifPresent(vendorLine -> vendorLine.setQuantityOnHandFromVendor(
                                vendorLine.getQuantityOnHandFromVendor().add(draw.getQuantity())));
            }
        }
        return cancellation;
    }

    /**
     * Part of a Used stock-out given back by the area it was given to (STOCK_AREAS_PART_6.md, D-A6): Housekeeping
     * got 3 bags and gives 1 back. Written as {@link #cancelSaleLine} writes a cancelled sale, for part of it: an
     * ADJUSTMENT of +quantity at the area the stock left (the Store) that {@code reverses} the Used row and carries
     * its area, its cost netted pro rata, and the delivery lots it drew on restored - latest drawn first, after
     * any earlier give back - so FIFO draws on them again in their place. The caller has checked it may, and that
     * no more comes back than was used. Sent late behind a later count of that area: absorbed, like a late move.
     */
    @Transactional
    public StockMovement giveBack(
            UUID usedMovementId, BigDecimal quantity, String note, OffsetDateTime occurredAt, boolean recordedOffline,
            UUID actingUserId) {
        StockMovement used = stockMovementRepository.findById(usedMovementId)
                .orElseThrow(() -> new IllegalStateException("No such stock-out: " + usedMovementId));
        Product product = keptInStock(lockProductOrThrow(used.getProduct().getId()));
        UUID tenantId = requireTenantId();
        OffsetDateTime at = resolveOccurredAt(occurredAt);
        UUID areaId = branchStockService.areaOf(used);

        // What each lot still has drawn by this stock-out, after earlier give backs.
        Map<UUID, BigDecimal> drawn = new LinkedHashMap<>();
        Map<UUID, StockMovement> lots = new HashMap<>();
        for (StockMovementAllocation draw : stockMovementAllocationRepository.findAllByOutMovementIdOrderByCreatedAtAsc(used.getId())) {
            drawn.merge(draw.getInMovement().getId(), draw.getQuantity(), BigDecimal::add);
            lots.put(draw.getInMovement().getId(), draw.getInMovement());
        }
        for (StockMovement earlier : stockMovementRepository.findAllByReversesMovementIdOrderByCreatedAtAsc(used.getId())) {
            for (StockMovementAllocation draw : stockMovementAllocationRepository.findAllByOutMovementIdOrderByCreatedAtAsc(earlier.getId())) {
                drawn.merge(draw.getInMovement().getId(), draw.getQuantity(), BigDecimal::add);
            }
        }

        branchStockService.apply(product, used.getBranchId(), areaId, quantity);
        BigDecimal cost = used.getCostAmount() == null ? null
                : used.getCostAmount().multiply(quantity)
                        .divide(used.getQuantity(), 2, java.math.RoundingMode.HALF_UP).negate();
        StockMovement back = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(used.getBranchId())
                .areaId(areaId)
                .movementType(MovementType.ADJUSTMENT)
                .occurredAt(at)
                .quantity(quantity)
                .note(note)
                .createdBy(reference(actingUserId))
                .usedAreaId(used.getUsedAreaId())
                .costAmount(cost)
                .costBasis(used.getCostBasis())
                .reversesMovementId(used.getId())
                .build());

        List<UUID> latestFirst = new ArrayList<>(drawn.keySet());
        java.util.Collections.reverse(latestFirst);
        BigDecimal left = quantity;
        for (UUID lotId : latestFirst) {
            BigDecimal take = Quantities.min(left, drawn.get(lotId));
            if (take.signum() <= 0) {
                continue;
            }
            StockMovement lot = lots.get(lotId);
            stockMovementAllocationRepository.save(StockMovementAllocation.builder()
                    .outMovement(back)
                    .inMovement(lot)
                    .quantity(take.negate())
                    .build());
            CompanyVendor lotVendor = lot.getCompanyVendor();
            if (lotVendor != null) {
                productVendorRepository
                        .findByClientIdAndProductIdAndCompanyVendorId(tenantId, product.getId(), lotVendor.getId())
                        .ifPresent(vendorLine -> vendorLine.setQuantityOnHandFromVendor(
                                vendorLine.getQuantityOnHandFromVendor().add(take)));
            }
            left = left.subtract(take);
            if (left.signum() == 0) {
                break;
            }
        }
        if (recordedOffline && countedAfter(product.getId(), used.getBranchId(), areaId, at)) {
            absorbIntoLaterCount(product, used.getBranchId(), areaId, quantity.negate(), at, actingUserId);
        }
        // Written now: the caller records the give back against this row with plain SQL, in the same transaction.
        stockMovementRepository.flush();
        log.info("Given back: {} of stock-out {} product={} client={} by={}", quantity, used.getId(), product.getId(),
                tenantId, actingUserId);
        return back;
    }

    // ------------------------------------------------------------------------------ transfers (V53)

    /**
     * One piece of the stock a TRANSFER_OUT took: the lot it came from - null for stock that predates
     * lots - and how much. A transfer's line is received, or found missing, in the order it was drawn.
     */
    public record TransferPiece(StockMovement lot, BigDecimal quantity) {
    }

    /**
     * Takes {@code quantity} off {@code branchId}'s shelf onto a waybill (MULTI_BRANCH_BUILD_PLAN.md
     * section 5.3): judged against that branch's figure, drawn oldest-lot-first from that branch's lots
     * like a stock-out, the company total down by the same amount until it arrives. The supplier's
     * on-hand tally is NOT drawn down (D-B7): the stock is still the company's. The caller holds the
     * product's lock.
     */
    @Transactional
    public StockMovement transferOut(
            Product product,
            UUID branchId,
            BigDecimal quantity,
            UUID transferId,
            OffsetDateTime occurredAt,
            String note,
            String enteredUnit,
            BigDecimal enteredQuantity,
            UUID actingUserId) {
        keptInStock(product);
        UUID tenantId = requireTenantId();
        // From the delivery area (D-E10) until a waybill can name its own (areas, Part 7).
        UUID areaId = branchStockService.resolveAreaForWrite(branchId, null, AreaUse.DISPATCH);
        BigDecimal available = branchStockService.quantityAt(product, branchId, areaId);
        if (quantity.compareTo(available) > 0) {
            throw new InsufficientStockException(available, quantity, unitSymbol(product)).forProduct(product.getId());
        }
        List<LotDraw> draws = resolveFifoAllocations(
                stockMovementRepository.findInMovementsForUpdate(product.getId(), tenantId, branchId), quantity);
        branchStockService.apply(product, branchId, areaId, quantity.negate());
        StockMovement out = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(branchId)
                .areaId(areaId)
                .transferId(transferId)
                .movementType(MovementType.TRANSFER_OUT)
                .quantity(quantity)
                .occurredAt(occurredAt)
                .note(note)
                .createdBy(reference(actingUserId))
                .enteredUnit(enteredUnit)
                .enteredQuantity(enteredQuantity)
                .build());
        for (LotDraw draw : draws) {
            stockMovementAllocationRepository.save(StockMovementAllocation.builder()
                    .outMovement(out)
                    .inMovement(draw.lot())
                    .quantity(draw.quantity())
                    .build());
        }
        return out;
    }

    /**
     * The pieces of a TRANSFER_OUT from {@code offset} for {@code quantity}, in the order it drew them:
     * its lots, then whatever it took that had no lot. A line is consumed in that order by every receipt
     * and loss, so the first lot sent is the first received (section 5.4).
     */
    @Transactional(readOnly = true)
    public List<TransferPiece> transferPieces(StockMovement out, BigDecimal offset, BigDecimal quantity) {
        List<TransferPiece> sequence = new ArrayList<>();
        BigDecimal drawn = BigDecimal.ZERO;
        for (StockMovementAllocation draw : stockMovementAllocationRepository.findAllByOutMovementIdOrderByCreatedAtAsc(out.getId())) {
            if (draw.getQuantity().signum() > 0) {
                sequence.add(new TransferPiece(draw.getInMovement(), draw.getQuantity()));
                drawn = drawn.add(draw.getQuantity());
            }
        }
        if (out.getQuantity().compareTo(drawn) > 0) {
            sequence.add(new TransferPiece(null, out.getQuantity().subtract(drawn)));
        }
        List<TransferPiece> pieces = new ArrayList<>();
        BigDecimal skip = offset;
        BigDecimal want = quantity;
        for (TransferPiece piece : sequence) {
            if (want.signum() <= 0) break;
            BigDecimal available = piece.quantity();
            BigDecimal skipped = Quantities.min(skip, available);
            skip = skip.subtract(skipped);
            available = available.subtract(skipped);
            if (available.signum() <= 0) continue;
            BigDecimal take = Quantities.min(available, want);
            pieces.add(new TransferPiece(piece.lot(), take));
            want = want.subtract(take);
        }
        return pieces;
    }

    /**
     * Puts received stock on {@code branchId}'s shelf (D-B5): each piece a lot of its own, with the cost,
     * supplier and packaging of the delivery it came from and {@code sourceLotId} naming it, so profit at
     * this branch uses the real cost and the recall trace walks through. Stock that had no lot arrives at
     * the product's average cost. The supplier's tally is not touched (D-B7). The caller holds the lock.
     */
    @Transactional
    public void transferIn(
            Product product,
            UUID branchId,
            List<TransferPiece> pieces,
            UUID transferId,
            OffsetDateTime occurredAt,
            String note,
            UUID actingUserId) {
        // A waybill delivering it makes the product for the receiving branch (V92, owner 2026-11-17).
        productBranchService.add(product, branchId);
        // Into the delivery area (D-E10) until a receipt can say where to put it (areas, Part 7).
        UUID areaId = branchStockService.resolveAreaForWrite(branchId, null, AreaUse.RECEIVE);
        BigDecimal total = BigDecimal.ZERO;
        for (TransferPiece piece : pieces) {
            StockMovement lot = piece.lot();
            stockMovementRepository.save(StockMovement.builder()
                    .product(product)
                    .branchId(branchId)
                    .areaId(areaId)
                    .transferId(transferId)
                    .movementType(MovementType.TRANSFER_IN)
                    .quantity(piece.quantity())
                    .unitPriceAtTime(lot != null ? lot.getUnitPriceAtTime() : product.getCostPrice())
                    .companyVendor(lot != null ? lot.getCompanyVendor() : null)
                    .packagingUnit(lot != null ? lot.getPackagingUnit() : null)
                    .packagingSize(lot != null ? lot.getPackagingSize() : null)
                    .sourceLotId(lot != null ? lot.getId() : null)
                    .occurredAt(occurredAt)
                    .note(note)
                    .createdBy(reference(actingUserId))
                    .build());
            total = total.add(piece.quantity());
        }
        if (total.signum() > 0) {
            branchStockService.apply(product, branchId, areaId, total);
        }
    }

    /**
     * Stock lost on the way - missing or damaged (UX section 5.7). It already left the sending shelf, so
     * no figure moves; it is gone from the company now, so the supplier tallies it came from go down.
     */
    @Transactional
    public void transferLoss(Product product, List<TransferPiece> pieces) {
        UUID tenantId = requireTenantId();
        for (TransferPiece piece : pieces) {
            CompanyVendor vendor = piece.lot() == null ? null : piece.lot().getCompanyVendor();
            if (vendor != null) {
                productVendorRepository
                        .findByClientIdAndProductIdAndCompanyVendorId(tenantId, product.getId(), vendor.getId())
                        .ifPresent(line -> productVendorService.recordAllocationDrawdown(line, piece.quantity()));
            }
        }
    }

    /**
     * Missing stock that turned up (V54, UX section 5.7): back on {@code branchId}'s shelf as lots with
     * their delivery's cost and supplier, and - since {@link #transferLoss} took it off the supplier
     * tallies - back on those too. The caller holds the lock.
     */
    @Transactional
    public void transferFound(
            Product product,
            UUID branchId,
            List<TransferPiece> pieces,
            UUID transferId,
            OffsetDateTime occurredAt,
            String note,
            UUID actingUserId) {
        transferIn(product, branchId, pieces, transferId, occurredAt, note, actingUserId);
        UUID tenantId = requireTenantId();
        for (TransferPiece piece : pieces) {
            CompanyVendor vendor = piece.lot() == null ? null : piece.lot().getCompanyVendor();
            if (vendor != null) {
                productVendorRepository
                        .findByClientIdAndProductIdAndCompanyVendorId(tenantId, product.getId(), vendor.getId())
                        .ifPresent(line -> productVendorService.recordAllocationDrawdown(line, piece.quantity().negate()));
            }
        }
    }

    /**
     * Takes back a TRANSFER_OUT whose waybill was cancelled before anything arrived: an ADJUSTMENT of
     * +quantity that reverses it, and negative allocations giving each lot back what it gave - exactly
     * how a sale line is cancelled ({@link #cancelSaleLine}), the ledger untouched.
     */
    @Transactional
    public void cancelTransferOut(Product product, StockMovement out, UUID actingUserId) {
        List<StockMovementAllocation> draws = stockMovementAllocationRepository.findAllByOutMovementIdOrderByCreatedAtAsc(out.getId());
        UUID areaId = branchStockService.areaOf(out);
        branchStockService.apply(product, out.getBranchId(), areaId, out.getQuantity());
        StockMovement cancellation = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(out.getBranchId())
                .areaId(areaId)
                .transferId(out.getTransferId())
                .movementType(MovementType.ADJUSTMENT)
                .quantity(out.getQuantity())
                .note("Transfer cancelled")
                .createdBy(reference(actingUserId))
                .reversesMovementId(out.getId())
                .build());
        for (StockMovementAllocation draw : draws) {
            stockMovementAllocationRepository.save(StockMovementAllocation.builder()
                    .outMovement(cancellation)
                    .inMovement(draw.getInMovement())
                    .quantity(draw.getQuantity().negate())
                    .build());
        }
    }

    /**
     * More arrived than the waybill says (UX section 5.5, "Sent too many"): the sending branch had it
     * without the books knowing, so its figure comes down by an ADJUSTMENT and the receiving branch gets
     * it as a lot at the product's average cost. The company total doesn't move.
     */
    @Transactional
    public void transferSurplus(
            Product product,
            UUID fromBranchId,
            UUID toBranchId,
            BigDecimal extra,
            UUID transferId,
            String waybill,
            OffsetDateTime occurredAt,
            UUID actingUserId) {
        // The sending area is the delivery area, the one the waybill left from (transferOut).
        UUID fromAreaId = branchStockService.resolveAreaForWrite(fromBranchId, null, AreaUse.DISPATCH);
        branchStockService.apply(product, fromBranchId, fromAreaId, extra.negate());
        stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(fromBranchId)
                .areaId(fromAreaId)
                .transferId(transferId)
                .movementType(MovementType.ADJUSTMENT)
                .quantity(extra.negate())
                .occurredAt(occurredAt)
                .note("Sent more than recorded on " + waybill)
                .createdBy(reference(actingUserId))
                .build());
        transferIn(product, toBranchId, List.of(new TransferPiece(null, extra)), transferId, occurredAt,
                "More than " + waybill + " said", actingUserId);
    }

    /**
     * Adds the price to a sale line saved without one (V46, plan decision 7): a zero-quantity
     * ADJUSTMENT carrying only the sale amount, pointing at the line it prices. No stock moves and
     * the original is never touched; the line's cost is already on the line itself.
     */
    @Transactional
    public StockMovement addSalePrice(StockMovement line, BigDecimal saleAmount, UUID actingUserId) {
        Product product = productRepository
                .findByIdAndClientId(line.getProduct().getId(), requireTenantId())
                .orElseThrow(ProductNotFoundException::new);
        return stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(line.getBranchId())
                .areaId(line.getAreaId())
                .movementType(MovementType.ADJUSTMENT)
                .quantity(BigDecimal.ZERO)
                .note("Price added")
                .createdBy(reference(actingUserId))
                .saleId(line.getSaleId())
                .saleAmount(saleAmount)
                .correctsMovementId(line.getId())
                .build());
    }

    /**
     * A newQuantity equal to the current quantity_on_hand is a valid request
     * (the user re-submitted the count they already saw) but represents no
     * actual change, so it's a no-op: no ledger row is written (there'd be
     * nothing to audit, and quantity=0 isn't a valid ADJUSTMENT row - see
     * V4__relax_stock_movements_quantity_constraint.sql) and the response
     * simply echoes the unchanged product back.
     */
    @Transactional
    public StockMutationResponse adjust(UUID productId, StockAdjustmentRequest request, UUID actingUserId) {
        Product product = keptInStock(lockProductOrThrow(productId));
        UUID branchId = branchStockService.resolveForWrite(request.branchId(), actingUserId);
        // A product not for this branch is not sold, counted or adjusted here (V92).
        productBranchService.requireFor(product, branchId);
        UUID areaId = branchStockService.resolveAreaForWrite(branchId, request.areaId(), AreaUse.TAKE, actingUserId);
        BigDecimal delta = request.newQuantity().subtract(branchStockService.quantityAt(product, branchId, areaId));
        if (delta.signum() == 0) {
            return StockMutationResponse.of(product, null);
        }
        branchStockService.apply(product, branchId, areaId, delta);

        StockMovement movement = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(branchId)
                .areaId(areaId)
                .movementType(MovementType.ADJUSTMENT)
                .quantity(delta)
                .note(request.note())
                .createdBy(reference(actingUserId))
                .build());

        return StockMutationResponse.of(product, movement);
    }

    @Transactional(readOnly = true)
    public Page<StockMovementResponse> history(UUID productId, Pageable pageable) {
        return history(productId, pageable, null);
    }

    /** @param branchIds only these branches' movements (V51); null for every branch. */
    @Transactional(readOnly = true)
    public Page<StockMovementResponse> history(UUID productId, Pageable pageable, java.util.Collection<UUID> branchIds) {
        UUID tenantId = requireTenantId();
        if (productRepository.findByIdAndClientId(productId, tenantId).isEmpty()) {
            throw new ProductNotFoundException();
        }
        org.springframework.data.jpa.domain.Specification<StockMovement> spec =
                StockMovementSpecifications.forTenant(tenantId, productId, null, null, null, null);
        if (branchIds != null) {
            spec = spec.and(StockMovementSpecifications.atBranches(branchIds));
        }
        return withMoves(spec, pageable, tenantId, branchIds, null, productId, null, null);
    }

    /**
     * The stock in/out report - every movement in the tenant, filtered and paged. "What did we
     * actually take in that cost that much", which is the question the dashboard's Stock In/Out
     * Value cards raise and could not answer.
     *
     * <p>Reads the same ledger the cards aggregate, over the same {@code occurredAt} range, so
     * the two reconcile by construction - see {@code StockMovementSpecifications.forTenant} for
     * the date-column choice and for the fetch joins that keep this one query per page rather
     * than one per row.
     */
    @Transactional(readOnly = true)
    public Page<StockMovementResponse> allMovements(
            OffsetDateTime from,
            OffsetDateTime to,
            MovementType movementType,
            UUID productId,
            UUID companyVendorId,
            Pageable pageable) {
        return allMovements(from, to, movementType, productId, companyVendorId, null, false, pageable);
    }

    /** {@code outReason}/{@code noReason}: see {@code StockMovementSpecifications.forTenant}. */
    @Transactional(readOnly = true)
    public Page<StockMovementResponse> allMovements(
            OffsetDateTime from,
            OffsetDateTime to,
            MovementType movementType,
            UUID productId,
            UUID companyVendorId,
            OutReason outReason,
            boolean noReason,
            Pageable pageable) {
        return allMovements(from, to, movementType, productId, companyVendorId, outReason, noReason, false, null, pageable);
    }

    /**
     * @param adjustments only stock adjustments - see {@code StockMovementSpecifications.forTenant}.
     * @param branchIds only these branches' movements (V51); null for every branch.
     */
    @Transactional(readOnly = true)
    public Page<StockMovementResponse> allMovements(
            OffsetDateTime from,
            OffsetDateTime to,
            MovementType movementType,
            UUID productId,
            UUID companyVendorId,
            OutReason outReason,
            boolean noReason,
            boolean adjustments,
            java.util.Collection<UUID> branchIds,
            Pageable pageable) {
        return allMovements(from, to, movementType, productId, companyVendorId, outReason, noReason, adjustments, branchIds,
                false, pageable);
    }

    /**
     * @param includeMoves moves between areas among the rows (V63), when nothing filters them out: no type,
     *     supplier or reason chosen. The list asks for them; the spreadsheet, a ledger, does not.
     */
    @Transactional(readOnly = true)
    public Page<StockMovementResponse> allMovements(
            OffsetDateTime from,
            OffsetDateTime to,
            MovementType movementType,
            UUID productId,
            UUID companyVendorId,
            OutReason outReason,
            boolean noReason,
            boolean adjustments,
            java.util.Collection<UUID> branchIds,
            boolean includeMoves,
            Pageable pageable) {
        return allMovements(from, to, movementType, productId, companyVendorId, outReason, noReason, adjustments, branchIds,
                null, includeMoves, pageable);
    }

    /** @param areas only these areas' rows and moves (Part 3.6); null is every area. */
    @Transactional(readOnly = true)
    public Page<StockMovementResponse> allMovements(
            OffsetDateTime from,
            OffsetDateTime to,
            MovementType movementType,
            UUID productId,
            UUID companyVendorId,
            OutReason outReason,
            boolean noReason,
            boolean adjustments,
            java.util.Collection<UUID> branchIds,
            com.procurepal_services.stock_bridge_api.branch.AreaScope areas,
            boolean includeMoves,
            Pageable pageable) {
        UUID tenantId = requireTenantId();
        org.springframework.data.jpa.domain.Specification<StockMovement> spec = StockMovementSpecifications.forTenant(
                tenantId, productId, companyVendorId, from, to, movementType, outReason, noReason, adjustments);
        if (branchIds != null) {
            spec = spec.and(StockMovementSpecifications.atBranches(branchIds));
        }
        if (areas != null) {
            spec = spec.and(StockMovementSpecifications.inAreas(areas));
        }
        boolean movesFit = includeMoves && movementType == null && companyVendorId == null && outReason == null
                && !noReason && !adjustments;
        if (!movesFit) {
            return stockMovementRepository.findAll(spec, pageable).map(StockMovementResponse::from);
        }
        return withMoves(spec, pageable, tenantId, branchIds, areas, productId, from, to);
    }

    /** Past this many rows from the top, a page is the ledger alone - nobody pages that far back. */
    private static final int MOVES_MERGE_DEPTH = 5_000;

    /**
     * The ledger's page with the moves between areas (V63) in among it, newest first - two lists, each
     * sorted the same way, merged. Both are read from the top down to the end of the page asked for, so a
     * deep page costs more; past {@link #MOVES_MERGE_DEPTH}, or sorted any other way, it is the ledger alone.
     */
    private Page<StockMovementResponse> withMoves(
            org.springframework.data.jpa.domain.Specification<StockMovement> spec,
            Pageable pageable,
            UUID tenantId,
            java.util.Collection<UUID> branchIds,
            com.procurepal_services.stock_bridge_api.branch.AreaScope areas,
            UUID productId,
            OffsetDateTime from,
            OffsetDateTime to) {
        List<Sort.Order> orders = pageable.getSort().toList();
        String sortedBy = orders.size() == 1 && orders.getFirst().isDescending() ? orders.getFirst().getProperty() : "";
        boolean byCreatedAt = "createdAt".equals(sortedBy);
        long depth = pageable.isPaged() ? pageable.getOffset() + pageable.getPageSize() : Long.MAX_VALUE;
        if (!(byCreatedAt || "occurredAt".equals(sortedBy)) || depth > MOVES_MERGE_DEPTH) {
            return stockMovementRepository.findAll(spec, pageable).map(StockMovementResponse::from);
        }
        MoveRows.Window moves = moveRows.newest(tenantId, branchIds, areas, productId, from, to, byCreatedAt, (int) depth);
        if (moves.total() == 0) {
            return stockMovementRepository.findAll(spec, pageable).map(StockMovementResponse::from);
        }
        Page<StockMovementResponse> ledger = stockMovementRepository
                .findAll(spec, org.springframework.data.domain.PageRequest.of(0, (int) depth, pageable.getSort()))
                .map(StockMovementResponse::from);
        java.util.function.Function<StockMovementResponse, OffsetDateTime> key =
                byCreatedAt ? StockMovementResponse::createdAt : StockMovementResponse::occurredAt;
        List<StockMovementResponse> merged = new ArrayList<>(ledger.getNumberOfElements() + moves.rows().size());
        int a = 0;
        int b = 0;
        List<StockMovementResponse> left = ledger.getContent();
        List<StockMovementResponse> right = moves.rows();
        while (a < left.size() || b < right.size()) {
            // Newest first; on the same moment the ledger's row comes first.
            boolean takeLeft = b >= right.size()
                    || (a < left.size() && !key.apply(left.get(a)).isBefore(key.apply(right.get(b))));
            merged.add(takeLeft ? left.get(a++) : right.get(b++));
        }
        int start = (int) Math.min(pageable.getOffset(), merged.size());
        int end = (int) Math.min(depth, merged.size());
        return new org.springframework.data.domain.PageImpl<>(
                merged.subList(start, end), pageable, ledger.getTotalElements() + moves.total());
    }

    /**
     * What {@link #allMovements}' whole filtered set adds up to, summed in the database rather
     * than over the page the caller happens to be looking at - see
     * {@code StockMovementSummaryResponse}.
     *
     * <p>Takes the same six arguments as {@link #allMovements} minus the paging, deliberately:
     * the moment the two accept different filters, the footer starts contradicting the table.
     */
    @Transactional(readOnly = true)
    public StockMovementSummaryResponse movementSummary(
            OffsetDateTime from,
            OffsetDateTime to,
            MovementType movementType,
            UUID productId,
            UUID companyVendorId) {
        return movementSummary(from, to, movementType, productId, companyVendorId, null, false);
    }

    /** The same filters as {@link #allMovements}, reason included - or the footer contradicts the rows. */
    @Transactional(readOnly = true)
    public StockMovementSummaryResponse movementSummary(
            OffsetDateTime from,
            OffsetDateTime to,
            MovementType movementType,
            UUID productId,
            UUID companyVendorId,
            OutReason outReason,
            boolean noReason) {
        return movementSummary(from, to, movementType, productId, companyVendorId, outReason, noReason, false, null);
    }

    /**
     * @param adjustments only stock adjustments - see {@code StockMovementSpecifications.forTenant}.
     * @param branchIds only these branches' movements (V51); null for every branch.
     */
    @Transactional(readOnly = true)
    public StockMovementSummaryResponse movementSummary(
            OffsetDateTime from,
            OffsetDateTime to,
            MovementType movementType,
            UUID productId,
            UUID companyVendorId,
            OutReason outReason,
            boolean noReason,
            boolean adjustments,
            java.util.Collection<UUID> branchIds) {
        return movementSummary(from, to, movementType, productId, companyVendorId, outReason, noReason, adjustments, branchIds,
                null);
    }

    /** @param areas only these areas' rows (Part 3.6); null is every area. */
    @Transactional(readOnly = true)
    public StockMovementSummaryResponse movementSummary(
            OffsetDateTime from,
            OffsetDateTime to,
            MovementType movementType,
            UUID productId,
            UUID companyVendorId,
            OutReason outReason,
            boolean noReason,
            boolean adjustments,
            java.util.Collection<UUID> branchIds,
            com.procurepal_services.stock_bridge_api.branch.AreaScope areas) {
        UUID tenantId = requireTenantId();
        java.util.Collection<UUID> scope = branchIds != null ? branchIds : branchStockService.allBranchIds(tenantId);
        if (scope.isEmpty()) {
            return new StockMovementSummaryResponse(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, 0, 0, 0, 0,
                    null, null, BigDecimal.ZERO, 0, BigDecimal.ZERO, BigDecimal.ZERO, 0, 0, BigDecimal.ZERO.setScale(2), BigDecimal.ZERO, 0);
        }
        List<Object[]> rows = stockMovementRepository.summarise(
                tenantId,
                productId,
                companyVendorId,
                movementType == null ? null : movementType.name(),
                from,
                to,
                outReason == null ? null : outReason.name(),
                noReason,
                adjustments,
                scope,
                areas);
        // A conditional aggregate with no GROUP BY always returns exactly one row, zeroes
        // included, so an empty list here would mean the query stopped being an aggregate.
        // Answered as an all-zero summary rather than an exception: a report footer is not
        // worth a 500, and every branch below would read zero anyway.
        if (rows.isEmpty()) {
            return new StockMovementSummaryResponse(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, 0, 0, 0, 0,
                    null, null, BigDecimal.ZERO, 0, BigDecimal.ZERO, BigDecimal.ZERO, 0, 0, BigDecimal.ZERO.setScale(2), BigDecimal.ZERO, 0);
        }
        Object[] row = rows.getFirst();
        // Sales, from the Sales report's own query so the two pages cannot disagree - only where
        // the rows here include sales at all and the report can answer for the same lines.
        boolean salesApply = from != null && to != null && companyVendorId == null && !noReason && !adjustments
                && (movementType == null || movementType == MovementType.OUT)
                && (outReason == null || outReason == OutReason.SALE)
                && sellingPolicy.showsSellingPrice(requireTenantId());
        com.procurepal_services.stock_bridge_api.selling.dto.SalesTotals sales = salesApply
                ? salesReportService.totals(requireTenantId(), from, to,
                        new com.procurepal_services.stock_bridge_api.selling.SalesReportService.Filters(productId, null, false, false, false)
                                .atBranches(branchIds))
                : null;
        return new StockMovementSummaryResponse(
                (BigDecimal) row[0],
                (BigDecimal) row[1],
                Quantities.plain(Quantities.of(row[2])),
                Quantities.plain(Quantities.of(row[3])),
                ((Number) row[4]).longValue(),
                ((Number) row[5]).longValue(),
                ((Number) row[6]).longValue(),
                ((Number) row[7]).longValue(),
                ((Number) row[8]).longValue(),
                sales == null ? null : sales.salesAmount(),
                sales == null ? null : sales.unpricedLineCount(),
                outReason == OutReason.SALE ? BigDecimal.ZERO : ((BigDecimal) row[9]).setScale(2, java.math.RoundingMode.HALF_UP),
                outReason == OutReason.SALE ? 0 : ((Number) row[10]).longValue(),
                Quantities.plain(Quantities.of(row[11])),
                Quantities.plain(Quantities.of(row[12])),
                ((Number) row[13]).longValue(),
                ((Number) row[14]).longValue(),
                ((BigDecimal) row[15]).setScale(2, java.math.RoundingMode.HALF_UP),
                Quantities.plain(Quantities.of(row[16])),
                ((Number) row[17]).longValue());
    }

    /**
     * {@code GET /api/stock-movements/{inMovementId}/allocations} - "what did this delivery go
     * on to fund", the recall/dispute trace MULTI_VENDOR_INVENTORY_DESIGN.md section 8/10 exists
     * to answer. Tenant-scoped the same way {@link #history} is: a movement that does not exist,
     * belongs to another tenant, or is not an {@code IN} movement (nothing was ever allocated
     * FROM an OUT/ADJUSTMENT row - there is nothing to trace forward) all answer 404 alike,
     * never leaking whether the id exists at all.
     */
    @Transactional(readOnly = true)
    public List<AllocationResponse> allocationsForInMovement(UUID inMovementId) {
        StockMovement inMovement = stockMovementRepository
                .findByIdAndClientId(inMovementId, requireTenantId())
                // V53: stock that arrived on a waybill is a lot too, traced forward the same way; a lot drawn
                // on by a TRANSFER_OUT shows that draw, and its stock continues as the TRANSFER_IN lot that
                // names it as source_lot_id.
                .filter(movement -> movement.getMovementType() == MovementType.IN
                        || movement.getMovementType() == MovementType.TRANSFER_IN)
                .orElseThrow(StockMovementNotFoundException::new);
        List<AllocationResponse> trace = new ArrayList<>();
        traceLot(inMovement, null, trace, 0);
        return trace;
    }

    /**
     * One lot's draws, and - for each draw that sent stock to another branch - the lot it became there,
     * recursively (MULTI_BRANCH_BUILD_PLAN.md section 4.3). A lot is only ever sourced from an earlier
     * one, so this ends; the depth cap is a guard, not a limit anyone meets.
     */
    private void traceLot(StockMovement lot, UUID throughLotId, List<AllocationResponse> trace, int depth) {
        for (StockMovementAllocation draw : stockMovementAllocationRepository.findAllByInMovementIdOrderByCreatedAtAsc(lot.getId())) {
            trace.add(AllocationResponse.from(draw, throughLotId));
            StockMovement out = draw.getOutMovement();
            if (out.getMovementType() != MovementType.TRANSFER_OUT || out.getTransferId() == null || depth >= 20) {
                continue;
            }
            for (StockMovement arrived : stockMovementRepository.findAllByClientIdAndTransferIdAndSourceLotIdAndMovementType(
                    lot.getClientId(), out.getTransferId(), lot.getId(), MovementType.TRANSFER_IN)) {
                traceLot(arrived, arrived.getId(), trace, depth + 1);
            }
        }
    }

    /**
     * The product's stock unit written the way a person writes it after a number - {@code "kg"},
     * not {@code "Kilogram (kg)"} and not {@code "KG"} - for the error messages of
     * {@link InsufficientStockException}, {@link InvalidStockAllocationException} and
     * {@link InvalidStockUnitException}. Empty string when the product has no unit configured;
     * each exception falls back to "units" from there.
     *
     * <h2>Why the message copy changed with it</h2>
     * These messages used to splice in the full catalog label, producing "Only 34 Kilogram (kg)
     * available" - which is a picker label dropped into a sentence, the same category of tell as
     * a capitalised unit mid-clause. Contract non-negotiable 2 requires every quantity shown to
     * state its unit; it does not require it to be stated in our vocabulary rather than the
     * reader's (BULK_IMPORT_DESIGN.md 9.6: "KG is our vocabulary, not the reader's").
     */
    private String unitSymbol(Product product) {
        return UnitOptions.symbolOf(product.getUnitOfMeasure());
    }

    /**
     * {@code GET /api/products/{productId}/lots} - the open deliveries a stock-out can draw
     * from, UNIT_UX_CONTRACT.md section 4. Ordered {@code (occurredAt, createdAt)}: the exact
     * FIFO order {@link #resolveFifoAllocations} consumes in, so the list a user is shown is the
     * list the system would have picked from itself, in the same order.
     *
     * <h2>Why an endpoint rather than another read of history</h2>
     * UNIT_UX_REMEDIATION_PLAN.md section 3, P1-5: the lot picker was built on the first 50 rows
     * of movement history filtered to {@code IN}. That shows fully-consumed lots as though they
     * were available, shows no remaining quantity on any row, and silently omits every lot past
     * page 50 - so the user picked blind and was answered with a 409 from a screen that had just
     * told them the lot was there. A remaining balance is derived (lot quantity minus the
     * allocations against it - MULTI_VENDOR_INVENTORY_DESIGN.md section 5.2a) and no page of
     * history carries it. Deriving it client-side would mean shipping the allocation ledger to
     * the browser; deriving it here is one grouped query.
     *
     * <h2>Units</h2>
     * {@code quantity} and {@code remaining} are base units; {@code unitPriceAtTime} is money per
     * ONE stock unit (contract section 3.2). Nothing is converted for display - a caller that
     * wants to show bags has the product's unit set and its factor.
     *
     * <h2>remaining is clamped at zero, and the clamp is not defensive noise</h2>
     * A lot's balance is {@code quantity - SUM(allocations)}, and that arithmetic can legitimately
     * be read while the true figure is in flux; more importantly, stock that predates V19 exists
     * with NO backing {@code IN} movements at all (see {@link #resolveFifoAllocations}), so lot
     * balances and {@code quantityOnHand} are not guaranteed to reconcile for older tenants. A
     * negative number in a picker is not a fact a user can do anything with, and section 4 pins
     * "never negative" for exactly that reason.
     *
     * <p>No pagination. The row set is one product's deliveries, which is small, and a picker
     * that paginated would reintroduce the "missed every lot past page 50" half of P1-5.
     *
     * @param openOnly filter to lots with something left in them. The default and the only
     *     setting a picker should use; {@code false} is for showing a full lot history.
     */
    @Transactional(readOnly = true)
    public List<ProductLotResponse> lots(UUID productId, boolean openOnly) {
        return lots(productId, openOnly, null);
    }

    /** @param branchId one branch's shelf (V51) - the stock-out sheet's own branch; null for every branch. */
    @Transactional(readOnly = true)
    public List<ProductLotResponse> lots(UUID productId, boolean openOnly, UUID branchId) {
        UUID tenantId = requireTenantId();
        if (productRepository.findByIdAndClientId(productId, tenantId).isEmpty()) {
            throw new ProductNotFoundException();
        }

        List<StockMovement> lotsOldestFirst = stockMovementRepository.findAll(
                StockMovementSpecifications.lotsForProduct(tenantId, productId, branchId),
                Sort.by(Sort.Direction.ASC, "occurredAt", "createdAt"));
        if (lotsOldestFirst.isEmpty()) {
            return List.of();
        }

        // One grouped query for every lot's consumed total, not one per row: a picker opening on
        // a product with two hundred deliveries would otherwise cost two hundred round trips.
        Map<UUID, BigDecimal> allocatedByLot = new HashMap<>();
        for (Object[] row : stockMovementAllocationRepository.sumQuantityByInMovementIds(
                lotsOldestFirst.stream().map(StockMovement::getId).toList())) {
            allocatedByLot.put((UUID) row[0], Quantities.of(row[1]));
        }

        List<ProductLotResponse> response = new ArrayList<>();
        for (StockMovement lot : lotsOldestFirst) {
            BigDecimal remaining = Quantities.max(BigDecimal.ZERO,
                    lot.getQuantity().subtract(allocatedByLot.getOrDefault(lot.getId(), BigDecimal.ZERO)));
            if (openOnly && remaining.signum() <= 0) {
                continue;
            }
            CompanyVendor vendor = lot.getCompanyVendor();
            String vendorName = vendor == null ? null : vendor.getName();
            response.add(new ProductLotResponse(
                    lot.getId(),
                    lot.getOccurredAt(),
                    vendor == null ? null : vendor.getId(),
                    vendorName,
                    lot.getQuantity(),
                    remaining,
                    lot.getUnitPriceAtTime(),
                    ProductLotResponse.label(lot.getOccurredAt(), vendorName)));
        }
        return List.copyOf(response);
    }

    /**
     * A made-here item sold (V90, selling till Step 4): a sale line like any other - its money, its sale, how it was
     * paid - but no stock figure moves, nothing is refused for "not enough", and no delivery is drawn from. Its cost
     * is the rough cost to make one, until a recipe works it out (Step 5). Anything but a sale is refused.
     */
    private StockMutationResponse madeHereSale(Product product, StockOutRequest request, UUID actingUserId) {
        UUID tenantId = requireTenantId();
        if (SaleFacts.reasonOf(request) != OutReason.SALE) {
            throw com.procurepal_services.stock_bridge_api.product.MadeHereException.noStock(product.getName());
        }
        UUID branchId = branchStockService.resolveForWrite(request.branchId(), actingUserId);
        // A product not for this branch is not sold, counted or adjusted here (V92).
        productBranchService.requireFor(product, branchId);
        ResolvedEntry entry = resolveEntry(
                product, request.quantity(), SaleFacts.enteredPrice(request), request.unit(), null, null);
        BigDecimal quantity = entry.baseQuantity();
        BigDecimal cost = product.getEstimatedCost() == null
                ? null
                : product.getEstimatedCost().multiply(quantity).setScale(2, java.math.RoundingMode.HALF_UP);
        StockMovement line = stockMovementRepository.save(StockMovement.builder()
                .product(product)
                .branchId(branchId)
                .areaId(request.areaId())
                .movementType(MovementType.OUT)
                .occurredAt(resolveOccurredAt(request.occurredAt()))
                .quantity(quantity)
                .unitPriceAtTime(entry.basePrice())
                .note(request.note())
                .createdBy(reference(actingUserId))
                .enteredUnit(entry.enteredUnit())
                .enteredQuantity(entry.enteredQuantity())
                .enteredUnitPrice(entry.enteredUnitPrice())
                .outReason(OutReason.SALE)
                .saleId(request.saleId() != null ? request.saleId() : UUID.randomUUID())
                .saleAmount(SaleFacts.saleAmount(request))
                .usualPriceAtTime(branchPriceService.usualAt(product, branchId, entry.option()))
                .costAmount(cost)
                .costBasis(cost == null ? CostBasis.UNKNOWN : CostBasis.ESTIMATE)
                .build());
        // Step 5 (V95): its ingredients come out of the area it is made in at this branch, costed from the stock
        // actually used. Never stopped by that area's figure.
        List<com.procurepal_services.stock_bridge_api.product.MadeWithService.Use> uses = madeWithService.usesAt(product, branchId);
        if (!uses.isEmpty()) {
            SaleFacts.Cost used = useIngredients(line, uses, branchId, quantity, line.getOccurredAt(),
                    request.isRecordedOffline(), actingUserId);
            // Cost isn't updatable through the entity (a stock-out's cost is fixed once written); this is the same
            // write, finished: the line was saved first only so its ingredients could name it.
            stockMovementRepository.flush();
            costJdbc.update("UPDATE stock_movements SET cost_amount = :amount, cost_basis = :basis WHERE id = :id",
                    new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                            .addValue("amount", used.amount()).addValue("basis", used.basis().name()).addValue("id", line.getId()));
            line.setCostAmount(used.amount());
            line.setCostBasis(used.basis());
        }
        if (request.paymentMethod() == com.procurepal_services.stock_bridge_api.selling.SalePaymentMethod.SPLIT) {
            throw new com.procurepal_services.stock_bridge_api.product.MadeWithException("Choose cash, transfer or card.");
        }
        if (request.billLine() != null) {
            stockMovementRepository.flush();
            billLineRecorder.record(tenantId, request, line.getId(), line.getSaleId(), branchId, actingUserId);
        } else if (request.counterLine() != null) {
            // A counter sale (V109): made in another area than the till's, it goes on that area's ticket.
            stockMovementRepository.flush();
            billLineRecorder.recordCounter(tenantId, request, line.getId(), line.getSaleId(), branchId,
                    madeWithService.madeInAreaAt(product, branchId), actingUserId);
        }
        salePaymentService.recordIfAbsent(tenantId, line.getSaleId(), branchId, request.paymentMethod(), saleAccount(request, branchId), actingUserId);
        stockMovementRepository.flush();
        chargeService.afterSaleLine(tenantId, line.getSaleId(), branchId, line.getId());
        reopenDrawer(request, branchId, request.areaId(), actingUserId);
        return StockMutationResponse.ofStockOut(product, line, List.of());
    }

    /**
     * Takes each ingredient of {@code sold} plates out of its area: a Used stock-out per ingredient naming the sale
     * line, drawing the oldest deliveries first and costed at what they cost. The area's figure may go below 0 - a
     * sale is never stopped by it (owner, 2026-11-17). Sent late behind a later count of that area: absorbed, as a
     * late sale is. The whole plate's cost, UNKNOWN if any ingredient's is.
     */
    private SaleFacts.Cost useIngredients(
            StockMovement line, List<com.procurepal_services.stock_bridge_api.product.MadeWithService.Use> uses,
            UUID branchId, BigDecimal sold, OffsetDateTime occurredAt, boolean offline, UUID actingUserId) {
        UUID tenantId = requireTenantId();
        BigDecimal total = BigDecimal.ZERO;
        boolean unknown = false;
        boolean average = false;
        // One lock order for every ingredient, so two sales sharing them can't wait on each other.
        // What the Stock movements list says on each: "Used for 3 × Jollof rice & chicken · sold at Front desk".
        String soldAt = line.getAreaId() == null ? null : costJdbc.queryForList(
                "SELECT name FROM areas WHERE id = :id",
                new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("id", line.getAreaId()), String.class)
                .stream().findFirst().orElse(null);
        String usedFor = "Used for " + sold.stripTrailingZeros().toPlainString() + " × " + line.getProduct().getName()
                + (soldAt == null ? "" : " · sold at " + soldAt);
        List<com.procurepal_services.stock_bridge_api.product.MadeWithService.Use> ordered = uses.stream()
                .sorted(java.util.Comparator.comparing(com.procurepal_services.stock_bridge_api.product.MadeWithService.Use::ingredientId))
                .toList();
        for (var use : ordered) {
            Product ingredient = lockProductOrThrow(use.ingredientId());
            BigDecimal quantity = use.perOne().multiply(sold).setScale(3, java.math.RoundingMode.HALF_UP);
            if (quantity.signum() <= 0) {
                continue;
            }
            boolean absorbed = offline && countedAfter(ingredient.getId(), branchId, use.areaId(), occurredAt);
            List<StockMovement> lots = stockMovementRepository.findInMovementsForUpdate(ingredient.getId(), tenantId, branchId);
            List<LotDraw> draws = resolveFifoAllocations(lots, quantity);
            SaleFacts.Cost cost = SaleFacts.costOf(
                    draws.stream().map(draw -> new SaleFacts.Draw(draw.lot(), draw.quantity())).toList(),
                    quantity, ingredient.getCostPrice());
            if (!absorbed) {
                branchStockService.apply(ingredient, branchId, use.areaId(), quantity.negate());
            }
            StockMovement out = stockMovementRepository.save(StockMovement.builder()
                    .product(ingredient)
                    .branchId(branchId)
                    .areaId(use.areaId())
                    .movementType(MovementType.OUT)
                    .occurredAt(occurredAt)
                    .quantity(quantity)
                    .createdBy(reference(actingUserId))
                    .outReason(OutReason.USED)
                    .note(usedFor)
                    .usedForMovementId(line.getId())
                    .costAmount(cost.amount())
                    .costBasis(cost.basis())
                    .build());
            for (LotDraw draw : draws) {
                stockMovementAllocationRepository.save(StockMovementAllocation.builder()
                        .outMovement(out).inMovement(draw.lot()).quantity(draw.quantity()).build());
                CompanyVendor lotVendor = draw.lot().getCompanyVendor();
                if (lotVendor != null) {
                    productVendorRepository
                            .findByClientIdAndProductIdAndCompanyVendorId(tenantId, ingredient.getId(), lotVendor.getId())
                            .ifPresent(vendor -> productVendorService.recordAllocationDrawdown(vendor, draw.quantity()));
                }
            }
            if (absorbed) {
                recordAbsorbedByLaterCount(ingredient, branchId, use.areaId(), quantity, occurredAt, actingUserId);
            }
            if (cost.amount() == null) {
                unknown = true;
            } else {
                total = total.add(cost.amount());
                average |= cost.basis() == CostBasis.AVERAGE;
            }
        }
        if (unknown) {
            return SaleFacts.Cost.UNKNOWN;
        }
        return new SaleFacts.Cost(total.setScale(2, java.math.RoundingMode.HALF_UP), average ? CostBasis.AVERAGE : CostBasis.FIFO);
    }

    /**
     * Step 13 (V97): any sale at a drawer closed earlier today reopens it from what was counted (owner, 2026-11-18:
     * a transfer or card sale belongs to that drawer's day too, so Close the day shows again).
     */
    private void reopenDrawer(StockOutRequest request, UUID branchId, UUID areaId, UUID actingUserId) {
        if (request.paymentMethod() != null) {
            cashDayService.onCashSale(requireTenantId(), branchId, areaId, actingUserId);
        }
    }

    /** A transfer's account (V96): one of this branch's switched-on accounts, else refused; none for cash or card. */
    private UUID saleAccount(StockOutRequest request, UUID branchId) {
        if (request.paymentAccountId() == null || request.paymentMethod() != com.procurepal_services.stock_bridge_api.selling.SalePaymentMethod.TRANSFER) {
            return null;
        }
        paymentAccountService.requireUsable(requireTenantId(), branchId, request.paymentAccountId());
        return request.paymentAccountId();
    }

    /** Counting, receiving, moving or adjusting: none of it means anything for a made-here item (V90). */
    private static Product keptInStock(Product product) {
        if (product.isMadeHere()) {
            throw com.procurepal_services.stock_bridge_api.product.MadeHereException.noStock(product.getName());
        }
        return product;
    }

    private Product lockProductOrThrow(UUID productId) {
        return productRepository
                .findByIdAndClientIdForUpdate(productId, requireTenantId())
                .orElseThrow(ProductNotFoundException::new);
    }

    private User reference(UUID userId) {
        return userId == null ? null : userRepository.getReferenceById(userId);
    }

    private UUID requireTenantId() {
        UUID tenantId = TenantContext.get();
        if (tenantId == null) {
            throw new IllegalStateException("No tenant context set");
        }
        return tenantId;
    }
}
