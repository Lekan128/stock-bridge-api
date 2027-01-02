package com.procurepal_services.stock_bridge_api.repository;

import com.procurepal_services.stock_bridge_api.branch.AreaScope;

import com.procurepal_services.stock_bridge_api.entity.MovementType;
import com.procurepal_services.stock_bridge_api.entity.StockMovement;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface StockMovementRepository extends TenantScopedRepository<StockMovement, UUID>, JpaSpecificationExecutor<StockMovement> {

    /**
     * Not put back since: a cancelled meal returns its ingredients (the row that reverses this one), so they were never
     * used - the same rule as StockUseReportService and Expenses, or the three would disagree.
     */
    String NOT_UNDONE = "NOT EXISTS (SELECT 1 FROM stock_movements undo WHERE undo.reverses_movement_id = stock_movements.id)";

    /**
     * What these products cost when they last came in from this supplier, newest first: rows of
     * {productId, price per stock unit, price as typed, when it arrived}. For "last paid" on a
     * purchase order line (plan section 11.4). Only priced deliveries count: a null is not a zero,
     * and a zero (opening stock with no cost given, a free sample) is no price to start an order from.
     */
    @Query("SELECT m.product.id, m.unitPriceAtTime, m.enteredUnitPrice, m.occurredAt FROM StockMovement m "
            + "WHERE m.clientId = :clientId AND m.companyVendor.id = :vendorId "
            + "AND m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.IN "
            + "AND m.unitPriceAtTime > 0 AND m.product.id IN :productIds "
            + "ORDER BY m.occurredAt DESC, m.createdAt DESC")
    List<Object[]> pricesPaidTo(
            @Param("clientId") UUID clientId,
            @Param("vendorId") UUID vendorId,
            @Param("productIds") java.util.Collection<UUID> productIds,
            org.springframework.data.domain.Pageable page);

    /**
     * Whether this product's shelf at this branch was counted after {@code after} (A4) - see
     * {@code StockMovement.count}. A count is of one branch's shelf (V51), so another branch's count
     * says nothing about this one.
     */
    @Query("SELECT COUNT(m) > 0 FROM StockMovement m WHERE m.product.id = :productId AND m.branchId = :branchId "
            + "AND m.count = true AND m.occurredAt > :after")
    boolean existsCountAfter(
            @Param("productId") UUID productId, @Param("branchId") UUID branchId, @Param("after") OffsetDateTime after);

    /**
     * The net effect on this branch's shelf of everything recorded as happening there after
     * {@code after}: IN adds, OUT takes away, an ADJUSTMENT is already a signed difference. What a
     * count taken at {@code after} has to be carried forward by to be today's figure.
     *
     * <p>Every type is named, and anything else counts for nothing. This used to read "OUT takes away,
     * everything else adds", which was right while there were three types and would have ADDED the
     * transfers of Phase 2 (MULTI_BRANCH_BUILD_PLAN.md section 4.3): a new type must be given a sign
     * here on purpose, never inherit one.
     */
    @Query("SELECT COALESCE(SUM(CASE "
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.IN THEN m.quantity "
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.OUT THEN -m.quantity "
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.ADJUSTMENT THEN m.quantity "
            // V53: stock that arrived on a waybill is on the shelf; stock sent away is not.
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.TRANSFER_IN THEN m.quantity "
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.TRANSFER_OUT THEN -m.quantity "
            + "ELSE 0 END), 0) "
            + "FROM StockMovement m WHERE m.product.id = :productId AND m.branchId = :branchId AND m.occurredAt > :after")
    BigDecimal netChangeAfter(
            @Param("productId") UUID productId, @Param("branchId") UUID branchId, @Param("after") OffsetDateTime after);

    /**
     * {@link #existsCountAfter} for one area of a branch that has several (V60): a count of the Kitchen
     * says nothing about the Store. A row with no area is the branch's original area's (D-E3).
     */
    @Query("SELECT COUNT(m) > 0 FROM StockMovement m WHERE m.product.id = :productId AND m.branchId = :branchId "
            + "AND COALESCE(m.areaId, :originalAreaId) = :areaId AND m.count = true AND m.occurredAt > :after")
    boolean existsCountAfterInArea(
            @Param("productId") UUID productId,
            @Param("branchId") UUID branchId,
            @Param("areaId") UUID areaId,
            @Param("originalAreaId") UUID originalAreaId,
            @Param("after") OffsetDateTime after);

    /**
     * {@link #netChangeAfter} for one area of a branch that has several (V60), every type signed on
     * purpose exactly as there. Moves between areas (Part 2) live outside this table and are added by
     * the caller.
     */
    @Query("SELECT COALESCE(SUM(CASE "
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.IN THEN m.quantity "
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.OUT THEN -m.quantity "
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.ADJUSTMENT THEN m.quantity "
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.TRANSFER_IN THEN m.quantity "
            + "WHEN m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.TRANSFER_OUT THEN -m.quantity "
            + "ELSE 0 END), 0) "
            + "FROM StockMovement m WHERE m.product.id = :productId AND m.branchId = :branchId "
            + "AND COALESCE(m.areaId, :originalAreaId) = :areaId AND m.occurredAt > :after")
    BigDecimal netChangeAfterInArea(
            @Param("productId") UUID productId,
            @Param("branchId") UUID branchId,
            @Param("areaId") UUID areaId,
            @Param("originalAreaId") UUID originalAreaId,
            @Param("after") OffsetDateTime after);

    /**
     * Whether this product has ever had a movement recorded. Backs the V19 rule that {@code
     * Product.unitOfMeasure} becomes immutable once true - see {@code Product}'s javadoc on
     * that field and {@code ProductManagementService.update}'s guard.
     */
    @Query("SELECT COUNT(m) > 0 FROM StockMovement m WHERE m.product.id = :productId AND m.clientId = :clientId")
    boolean existsByProductIdAndClientId(@Param("productId") UUID productId, @Param("clientId") UUID clientId);

    /**
     * Every IN movement (lot) for a product, <b>oldest-OCCURRING first</b>, row-locked for the
     * duration of the caller's transaction - the concurrency guard MULTI_VENDOR_INVENTORY_DESIGN.md
     * section 5.2a's "Concurrency and oversell" paragraph requires: two stock-outs racing for the same
     * lot must not both read the same "remaining" balance and both spend it. A second concurrent
     * {@code stockOut} blocks here until the first transaction commits (or rolls back), then
     * sees the true post-allocation remaining balance rather than a stale one.
     *
     * <p>Locks every IN movement for the product, not just ones with balance remaining -
     * "remaining" is itself derived from {@code StockMovementAllocationRepository.
     * sumQuantityByInMovementId} and cannot be filtered in this query without a correlated
     * subquery per row; simplicity and correctness were chosen over trimming an already-small
     * per-product row set (inventory volumes here are not high enough for full-table lot counts
     * to be a real contention concern - see {@code StockManagementService}'s own class javadoc
     * for the same tradeoff made for the product-row lock).
     *
     * <h2>V20: ordered by (occurredAt, createdAt), not createdAt alone</h2>
     * "Oldest first" has to mean oldest DELIVERY, not oldest data entry, and before V20 those
     * were the same thing only because nothing could record a past event. Bulk stock-in's whole
     * purpose is recording purchases made outside the platform, so a typical file is last
     * month's deliveries entered today - and under a {@code createdAt}-only ordering every one
     * of those sorts after stock that genuinely arrived later, which is FIFO drawing in exactly
     * the wrong order, and the per-delivery trace {@link
     * com.procurepal_services.stock_bridge_api.entity.StockMovementAllocation} then confidently
     * naming the wrong delivery. See BULK_IMPORT_DESIGN.md section 8.4 and {@code
     * StockMovement.occurredAt}.
     *
     * <p>{@code createdAt} stays in the ORDER BY as the second key, and it is not decoration: a
     * spreadsheet gives a whole delivery one date (usually midnight, a date cell carrying no
     * time), so ties are the ordinary case here rather than the rare one. Without a tiebreak the
     * order among tied lots is whatever the plan happens to produce, which makes FIFO
     * non-deterministic between two reads of identical data - and "the order they were entered
     * in" is both stable and defensible to a user asking why one same-day lot went first.
     *
     * <h2>V51: one branch's lots</h2>
     * A sale at Oshodi draws on what is on Oshodi's shelf, so only that branch's lots are candidates.
     * {@code idx_stock_movements_lots} covers this query end to end.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM StockMovement m WHERE m.product.id = :productId AND m.clientId = :clientId "
            + "AND m.branchId = :branchId "
            // V53: stock that arrived on a waybill is a lot of its own at this branch.
            + "AND m.movementType IN (com.procurepal_services.stock_bridge_api.entity.MovementType.IN, "
            + "com.procurepal_services.stock_bridge_api.entity.MovementType.TRANSFER_IN) "
            + "ORDER BY m.occurredAt ASC, m.createdAt ASC")
    List<StockMovement> findInMovementsForUpdate(
            @Param("productId") UUID productId, @Param("clientId") UUID clientId, @Param("branchId") UUID branchId);

    /**
     * Everything one import's commit wrote to the ledger - BULK_IMPORT_DESIGN.md section 6.5's
     * {@code import_batch_id} stamp, read back. Two callers, from opposite ends: the result
     * screen's link to what a batch created, and the section 6.6 undo, which needs the lots so
     * it can check whether any has been drawn from before deciding between a compensating
     * {@code ADJUSTMENT} and a refusal that names the three deliveries that block it.
     *
     * <p>Ordered by {@code occurredAt} rather than {@code createdAt} so the undo's blocker list
     * reads in the same order as the file the user is looking at. Backed by the partial index
     * {@code idx_stock_movements_import_batch_id}.
     */
    List<StockMovement> findAllByClientIdAndImportBatchIdOrderByOccurredAtAsc(UUID clientId, UUID importBatchId);

    /**
     * Movements on this product that did NOT come from the given import - added by M4 for the
     * catalog undo in BULK_IMPORT_DESIGN.md section 6.6.
     *
     * <p>{@code existsByProductIdAndClientId} cannot answer the question undo actually asks. A
     * product created by an import with an opening balance ALWAYS has a movement - the one the
     * import itself wrote (section 3's fix) - so "has any movement" would block every undo of
     * the very case the feature was built for. What blocks an undo is a movement somebody else
     * made afterwards, which is this.
     */
    @Query("SELECT COUNT(m) FROM StockMovement m WHERE m.product.id = :productId AND m.clientId = :clientId "
            + "AND (m.importBatchId IS NULL OR m.importBatchId <> :importBatchId)")
    long countMovementsOutsideBatch(
            @Param("productId") UUID productId,
            @Param("clientId") UUID clientId,
            @Param("importBatchId") UUID importBatchId);


    /**
     * Every priced {@code IN} movement in a tenant, as {@code [productId (UUID),
     * companyVendorId (UUID or null), unitPriceAtTime (BigDecimal), packagingSize (BigDecimal or
     * null), enteredUnit (String or null)]}. Backs the one-off cost-basis audit of
     * UNIT_UX_REMEDIATION_PLAN.md Phase 0 - see {@code CostBasisAuditService}, which is the only
     * caller and reads nothing else from the ledger.
     *
     * <p>The last two columns are what make the audit work at all for a buying company. They are
     * not compared to anything - they are read as PROVENANCE: a row carrying a pack snapshot but
     * no {@code entered_unit} is, by construction, a delivery described in packs and recorded
     * before V21 existed to say so, which is precisely the path that stored a per-pack price in a
     * per-stock-unit column. See {@code CostBasisAuditService.SIGNAL_ENTERED_IN_PACKS_BEFORE_FIX}.
     *
     * <p>One query for the whole tenant rather than one per product, because the audit's whole
     * job is to compare every product's stored cost against its own movement history: doing that
     * per product would be a full catalogue scan expressed as N round trips. The medians are
     * computed in Java rather than in SQL deliberately - Postgres has {@code percentile_cont},
     * but this is an append-only ledger read whose row count is bounded by the tenant's own
     * purchase history, and a native window function here would be the only such expression in
     * this repository for no gain a human running a report once would notice.
     *
     * <p>{@code OUT}/{@code ADJUSTMENT} rows are excluded: a sale's price is a SELLING price and
     * blending it into a cost comparison would be comparing two different economic facts.
     * Unpriced rows are excluded because a null is not a zero - a free sample must not drag a
     * median toward the floor and manufacture an anomaly that is not there.
     */
    @Query("SELECT m.product.id, m.companyVendor.id, m.unitPriceAtTime, m.packagingSize, m.enteredUnit "
            + "FROM StockMovement m WHERE m.clientId = :clientId "
            + "AND m.movementType = com.procurepal_services.stock_bridge_api.entity.MovementType.IN "
            + "AND m.unitPriceAtTime IS NOT NULL")
    List<Object[]> findPricedInMovementPricesForTenant(@Param("clientId") UUID clientId);

    /**
     * The totals row of the stock in/out report, over exactly the filters the report's own rows
     * use - see {@code StockMovementSummaryResponse} for what each column means and why the
     * unpriced counts are published alongside the values.
     *
     * <p>Returns a one-element list holding {@code [inValue(numeric), outValue(numeric), inQuantity(bigint),
     * outQuantity(bigint), inCount(bigint), outCount(bigint), unpricedInCount(bigint),
     * unpricedOutCount(bigint), adjustmentCount(bigint), otherOutCost(numeric), otherOutCount(bigint),
     * the four moved-between-branches figures, writtenOffCost(numeric), writtenOffQuantity(bigint),
     * writtenOffUnpricedCount(bigint)]}. One pass over the filtered set with
     * nine conditional aggregates, rather than nine round trips or - worse - paging the whole
     * range into the application to add it up there.
     *
     * <h2>Native, and every optional parameter is cast explicitly</h2>
     * Native for the same reason {@link #movementsOverTime} is: this is a Postgres-only app and
     * the conditional-aggregate form above is far clearer in SQL than in JPQL. The {@code
     * ::uuid}/{@code ::text} casts on each optional filter are not decoration - a bare
     * {@code :param IS NULL} on a null bind leaves Postgres with no type to infer and the
     * statement fails to prepare. The casts also make each predicate a no-op when the filter is
     * absent, which is what keeps this one query instead of a specification per combination.
     *
     * <p>{@code occurred_at} brackets the range, not {@code created_at} - see {@code
     * StockMovementSpecifications.forTenant} for why, and {@code
     * idx_stock_movements_client_id_occurred_at} (V28) for what serves it. The report's rows and
     * this total must filter on the same column or the footer contradicts the table above it.
     */
    @Query(
            value = "SELECT "
                    + "COALESCE(SUM(CASE WHEN movement_type = 'IN' AND unit_price_at_time IS NOT NULL "
                    + "THEN quantity * unit_price_at_time ELSE 0 END), 0) AS in_value, "
                    + "COALESCE(SUM(CASE WHEN movement_type = 'OUT' AND unit_price_at_time IS NOT NULL "
                    + "THEN quantity * unit_price_at_time ELSE 0 END), 0) AS out_value, "
                    + "COALESCE(SUM(CASE WHEN movement_type = 'IN' THEN quantity ELSE 0 END), 0) AS in_quantity, "
                    + "COALESCE(SUM(CASE WHEN movement_type = 'OUT' THEN quantity ELSE 0 END), 0) AS out_quantity, "
                    + "COUNT(*) FILTER (WHERE movement_type = 'IN') AS in_count, "
                    + "COUNT(*) FILTER (WHERE movement_type = 'OUT') AS out_count, "
                    + "COUNT(*) FILTER (WHERE movement_type = 'IN' AND unit_price_at_time IS NULL) AS unpriced_in, "
                    + "COUNT(*) FILTER (WHERE movement_type = 'OUT' AND unit_price_at_time IS NULL) AS unpriced_out, "
                    + "COUNT(*) FILTER (WHERE movement_type = 'ADJUSTMENT') AS adjustment_count, "
                    // SELLING_PRICE_PLAN.md 6.9: every stock-out that is not a sale - used, spoilt, sent
                    // away - at what the stock cost (V45 snapshots cost on every stock-out).
                    + "COALESCE(SUM(cost_amount) FILTER (WHERE movement_type = 'OUT' AND sale_id IS NULL AND " + NOT_UNDONE + "), 0) AS other_out_cost, "
                    + "COUNT(*) FILTER (WHERE movement_type = 'OUT' AND sale_id IS NULL AND " + NOT_UNDONE + ") AS other_out_count, "
                    // V53: stock moved between branches, never folded into stock in / stock out (section 4.3).
                    + "COALESCE(SUM(quantity) FILTER (WHERE movement_type = 'TRANSFER_IN'), 0) AS moved_in_quantity, "
                    + "COALESCE(SUM(quantity) FILTER (WHERE movement_type = 'TRANSFER_OUT'), 0) AS moved_out_quantity, "
                    + "COUNT(*) FILTER (WHERE movement_type = 'TRANSFER_IN') AS moved_in_count, "
                    + "COUNT(*) FILTER (WHERE movement_type = 'TRANSFER_OUT') AS moved_out_count, "
                    // Stock adjustments (StockMovementSpecifications.WRITE_OFF_REASONS): what was written off,
                    // net. A stock-out at its snapshot cost; a count at the product's cost, short as a loss
                    // and over as a gain taken off it.
                    + "COALESCE(SUM(CASE WHEN movement_type = 'OUT' THEN cost_amount "
                    + "ELSE -quantity * (SELECT p.cost_price FROM products p WHERE p.id = product_id) END) "
                    + "FILTER (WHERE " + WRITE_OFF + "), 0) AS written_off_cost, "
                    + "COALESCE(SUM(CASE WHEN movement_type = 'OUT' THEN quantity ELSE -quantity END) "
                    + "FILTER (WHERE " + WRITE_OFF + "), 0) AS written_off_quantity, "
                    + "COUNT(*) FILTER (WHERE " + WRITE_OFF + " AND CASE WHEN movement_type = 'OUT' THEN cost_amount IS NULL "
                    + "ELSE (SELECT p.cost_price FROM products p WHERE p.id = product_id) IS NULL END) AS written_off_unpriced "
                    + "FROM stock_movements "
                    + "WHERE client_id = :clientId "
                    + "AND (CAST(:productId AS uuid) IS NULL OR product_id = CAST(:productId AS uuid)) "
                    + "AND (CAST(:companyVendorId AS uuid) IS NULL OR company_vendor_id = CAST(:companyVendorId AS uuid)) "
                    + "AND (CAST(:movementType AS text) IS NULL OR movement_type = CAST(:movementType AS text)) "
                    + "AND (CAST(:from AS timestamptz) IS NULL OR occurred_at >= CAST(:from AS timestamptz)) "
                    + "AND (CAST(:to AS timestamptz) IS NULL OR occurred_at <= CAST(:to AS timestamptz)) "
                    // V46: why it went out - the same two narrowings as StockMovementSpecifications.forTenant.
                    + "AND (CAST(:outReason AS text) IS NULL OR out_reason = CAST(:outReason AS text)) "
                    + "AND (:noReason = FALSE OR (movement_type = 'OUT' AND out_reason IS NULL)) "
                    + "AND (:adjustments = FALSE OR " + WRITE_OFF + ") "
                    // V51: the branches the person sees, as the rows above it are (atBranches).
                    + "AND branch_id IN (:branchIds)"
                    + " AND (CAST(:allAreas AS boolean) OR area_id IN (:areaIds) OR (area_id IS NULL AND branch_id IN (:origBranches)))",
            nativeQuery = true)
    List<Object[]> summariseInAreas(
            @Param("clientId") UUID clientId,
            @Param("productId") UUID productId,
            @Param("companyVendorId") UUID companyVendorId,
            @Param("movementType") String movementType,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            @Param("outReason") String outReason,
            @Param("noReason") boolean noReason,
            @Param("adjustments") boolean adjustments,
            @Param("branchIds") java.util.Collection<UUID> branchIds,
            @Param("allAreas") boolean allAreas,
            @Param("areaIds") java.util.Collection<UUID> areaIds,
            @Param("origBranches") java.util.Collection<UUID> origBranches);

    default List<Object[]> summarise(UUID clientId, UUID productId, UUID companyVendorId, String movementType, OffsetDateTime from, OffsetDateTime to, String outReason, boolean noReason, boolean adjustments, java.util.Collection<UUID> branchIds) {
        return summariseInAreas(clientId, productId, companyVendorId, movementType, from, to, outReason, noReason, adjustments, branchIds, true, AreaScope.areaIds(null), AreaScope.originalBranchIds(null));
    }

    /** {@link #summarise} over these areas only (Part 3.6); null is every area. */
    default List<Object[]> summarise(UUID clientId, UUID productId, UUID companyVendorId, String movementType, OffsetDateTime from, OffsetDateTime to, String outReason, boolean noReason, boolean adjustments, java.util.Collection<UUID> branchIds, AreaScope areas) {
        return summariseInAreas(clientId, productId, companyVendorId, movementType, from, to, outReason, noReason, adjustments, branchIds, AreaScope.everywhere(areas), AreaScope.areaIds(areas), AreaScope.originalBranchIds(areas));
    }

    /** A stock adjustment, as {@code StockMovementSpecifications.forTenant}'s {@code adjustments} filter keeps them. */
    String WRITE_OFF = "((movement_type = 'ADJUSTMENT' AND is_count AND quantity <> 0) "
            + "OR (movement_type = 'OUT' AND out_reason IN ('DAMAGED', 'EXPIRED', 'LOST')))";

    /**
     * <h2>V28: these five reporting queries bracket occurred_at, not created_at</h2>
     * They are what the dashboard's Stock In/Out Value cards, the movements chart and the
     * top-products chart are built from, and the stock in/out report at {@code GET
     * /api/stock/movements} is the drill-down a user reaches from those cards. Filtering the
     * card on one column and the drill-down on another would mean the total and the rows behind
     * it disagree for any tenant that has ever backdated a delivery - which bulk stock-in makes
     * ordinary (BULK_IMPORT_DESIGN.md section 8.4). {@code occurred_at} is also the right answer
     * on its own terms: "what did we spend in July" means deliveries that arrived in July, not
     * deliveries somebody typed in during July. Served by
     * {@code idx_stock_movements_client_id_occurred_at} (V28).
     *
     * <p>Rows with a null unit_price_at_time (adjustments, or IN/OUT recorded
     * without a price) are excluded from value sums by the "unitPriceAtTime IS
     * NOT NULL" predicate below - they still count toward sumQuantity, since
     * that's units moved regardless of whether a price was recorded. This is
     * why totalUnitsIn/Out in a summary can be nonzero while totalInValue/OutValue
     * is smaller than "quantity * a typical price" would suggest.
     */
    @Query("SELECT COALESCE(SUM(m.quantity * m.unitPriceAtTime), 0) FROM StockMovement m "
            + "WHERE m.clientId = :clientId AND m.movementType = :movementType AND m.unitPriceAtTime IS NOT NULL "
            + "AND m.occurredAt BETWEEN :from AND :to AND m.branchId IN :branchIds"
            + " AND (:allAreas = true OR m.areaId IN :areaIds OR (m.areaId IS NULL AND m.branchId IN :origBranches))")
    BigDecimal sumValueInAreas(
            @Param("clientId") UUID clientId,
            @Param("movementType") MovementType movementType,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            @Param("branchIds") java.util.Collection<UUID> branchIds,
            @Param("allAreas") boolean allAreas,
            @Param("areaIds") java.util.Collection<UUID> areaIds,
            @Param("origBranches") java.util.Collection<UUID> origBranches);

    default BigDecimal sumValue(UUID clientId, MovementType movementType, OffsetDateTime from, OffsetDateTime to, java.util.Collection<UUID> branchIds) {
        return sumValueInAreas(clientId, movementType, from, to, branchIds, true, AreaScope.areaIds(null), AreaScope.originalBranchIds(null));
    }

    /** {@link #sumValue} over these areas only (Part 3.6); null is every area. */
    default BigDecimal sumValue(UUID clientId, MovementType movementType, OffsetDateTime from, OffsetDateTime to, java.util.Collection<UUID> branchIds, AreaScope areas) {
        return sumValueInAreas(clientId, movementType, from, to, branchIds, AreaScope.everywhere(areas), AreaScope.areaIds(areas), AreaScope.originalBranchIds(areas));
    }

    @Query("SELECT COALESCE(SUM(m.quantity), 0) FROM StockMovement m "
            + "WHERE m.clientId = :clientId AND m.movementType = :movementType "
            + "AND m.occurredAt BETWEEN :from AND :to AND m.branchId IN :branchIds"
            + " AND (:allAreas = true OR m.areaId IN :areaIds OR (m.areaId IS NULL AND m.branchId IN :origBranches))")
    BigDecimal sumQuantityInAreas(
            @Param("clientId") UUID clientId,
            @Param("movementType") MovementType movementType,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            @Param("branchIds") java.util.Collection<UUID> branchIds,
            @Param("allAreas") boolean allAreas,
            @Param("areaIds") java.util.Collection<UUID> areaIds,
            @Param("origBranches") java.util.Collection<UUID> origBranches);

    default BigDecimal sumQuantity(UUID clientId, MovementType movementType, OffsetDateTime from, OffsetDateTime to, java.util.Collection<UUID> branchIds) {
        return sumQuantityInAreas(clientId, movementType, from, to, branchIds, true, AreaScope.areaIds(null), AreaScope.originalBranchIds(null));
    }

    /** {@link #sumQuantity} over these areas only (Part 3.6); null is every area. */
    default BigDecimal sumQuantity(UUID clientId, MovementType movementType, OffsetDateTime from, OffsetDateTime to, java.util.Collection<UUID> branchIds, AreaScope areas) {
        return sumQuantityInAreas(clientId, movementType, from, to, branchIds, AreaScope.everywhere(areas), AreaScope.areaIds(areas), AreaScope.originalBranchIds(areas));
    }

    /**
     * Native (Postgres-specific date_trunc/to_char) rather than JPQL - portable
     * date-bucketing isn't expressible in JPQL, and this is a Postgres-only app.
     * granularity is bound as a parameter but is validated against a fixed
     * allow-list (day/week/month) by AnalyticsService before this is called, so
     * it's never attacker-controlled free text reaching date_trunc.
     * GROUP BY/ORDER BY reference the "period" output-column alias rather than
     * repeating the date_trunc(...) expression - Postgres allows this, and it
     * sidesteps GROUP BY needing an expression syntactically identical to the
     * one in SELECT (to_char(date_trunc(...)) doesn't match a bare date_trunc(...)).
     * Each row: [period(text), inValue(numeric), outValue(numeric), inQuantity(bigint), outQuantity(bigint),
     * otherOutCost(numeric)].
     */
    @Query(
            value = "SELECT to_char(date_trunc(:granularity, occurred_at), 'YYYY-MM-DD') AS period, "
                    + "COALESCE(SUM(CASE WHEN movement_type = 'IN' AND unit_price_at_time IS NOT NULL "
                    + "THEN quantity * unit_price_at_time ELSE 0 END), 0) AS in_value, "
                    + "COALESCE(SUM(CASE WHEN movement_type = 'OUT' AND unit_price_at_time IS NOT NULL "
                    + "THEN quantity * unit_price_at_time ELSE 0 END), 0) AS out_value, "
                    + "COALESCE(SUM(CASE WHEN movement_type = 'IN' THEN quantity ELSE 0 END), 0) AS in_quantity, "
                    + "COALESCE(SUM(CASE WHEN movement_type = 'OUT' THEN quantity ELSE 0 END), 0) AS out_quantity, "
                    // What left other than by a sale, at cost: summariseInAreas' other_out_cost.
                    + "COALESCE(SUM(cost_amount) FILTER (WHERE movement_type = 'OUT' AND sale_id IS NULL AND " + NOT_UNDONE + "), 0) AS other_out_cost "
                    + "FROM stock_movements "
                    + "WHERE client_id = :clientId AND occurred_at BETWEEN :from AND :to AND branch_id IN (:branchIds) "
                    + " AND (CAST(:allAreas AS boolean) OR area_id IN (:areaIds) OR (area_id IS NULL AND branch_id IN (:origBranches))) "
                    + "GROUP BY period "
                    + "ORDER BY period",
            nativeQuery = true)
    List<Object[]> movementsOverTimeInAreas(
            @Param("clientId") UUID clientId,
            @Param("granularity") String granularity,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            @Param("branchIds") java.util.Collection<UUID> branchIds,
            @Param("allAreas") boolean allAreas,
            @Param("areaIds") java.util.Collection<UUID> areaIds,
            @Param("origBranches") java.util.Collection<UUID> origBranches);

    default List<Object[]> movementsOverTime(UUID clientId, String granularity, OffsetDateTime from, OffsetDateTime to, java.util.Collection<UUID> branchIds) {
        return movementsOverTimeInAreas(clientId, granularity, from, to, branchIds, true, AreaScope.areaIds(null), AreaScope.originalBranchIds(null));
    }

    /** {@link #movementsOverTime} over these areas only (Part 3.6); null is every area. */
    default List<Object[]> movementsOverTime(UUID clientId, String granularity, OffsetDateTime from, OffsetDateTime to, java.util.Collection<UUID> branchIds, AreaScope areas) {
        return movementsOverTimeInAreas(clientId, granularity, from, to, branchIds, AreaScope.everywhere(areas), AreaScope.areaIds(areas), AreaScope.originalBranchIds(areas));
    }

    /**
     * Each row: [productId(uuid), name(text), sku(text), totalValue(numeric), totalQuantity(bigint)]. Something used or
     * written off has no price on it, so it is valued at what it cost.
     */
    @Query(
            value = "SELECT p.id, p.name, p.sku, "
                    + "COALESCE(SUM(COALESCE(m.quantity * m.unit_price_at_time, CASE WHEN m.movement_type = 'OUT' AND m.sale_id IS NULL THEN m.cost_amount END)), 0) AS total_value, "
                    + "COALESCE(SUM(m.quantity), 0) AS total_quantity "
                    + "FROM stock_movements m JOIN products p ON p.id = m.product_id "
                    + "WHERE m.client_id = :clientId AND m.movement_type = :movementType AND m.occurred_at BETWEEN :from AND :to "
                    + "AND m.branch_id IN (:branchIds) "
                    + " AND (CAST(:allAreas AS boolean) OR m.area_id IN (:areaIds) OR (m.area_id IS NULL AND m.branch_id IN (:origBranches))) "
                    + "GROUP BY p.id, p.name, p.sku "
                    + "ORDER BY total_value DESC "
                    + "LIMIT :limit",
            nativeQuery = true)
    List<Object[]> topProductsByValueInAreas(
            @Param("clientId") UUID clientId,
            @Param("movementType") String movementType,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            @Param("limit") int limit,
            @Param("branchIds") java.util.Collection<UUID> branchIds,
            @Param("allAreas") boolean allAreas,
            @Param("areaIds") java.util.Collection<UUID> areaIds,
            @Param("origBranches") java.util.Collection<UUID> origBranches);

    default List<Object[]> topProductsByValue(UUID clientId, String movementType, OffsetDateTime from, OffsetDateTime to, int limit, java.util.Collection<UUID> branchIds) {
        return topProductsByValueInAreas(clientId, movementType, from, to, limit, branchIds, true, AreaScope.areaIds(null), AreaScope.originalBranchIds(null));
    }

    /** {@link #topProductsByValue} over these areas only (Part 3.6); null is every area. */
    default List<Object[]> topProductsByValue(UUID clientId, String movementType, OffsetDateTime from, OffsetDateTime to, int limit, java.util.Collection<UUID> branchIds, AreaScope areas) {
        return topProductsByValueInAreas(clientId, movementType, from, to, limit, branchIds, AreaScope.everywhere(areas), AreaScope.areaIds(areas), AreaScope.originalBranchIds(areas));
    }

    @Query(
            value = "SELECT p.id, p.name, p.sku, "
                    + "COALESCE(SUM(COALESCE(m.quantity * m.unit_price_at_time, CASE WHEN m.movement_type = 'OUT' AND m.sale_id IS NULL THEN m.cost_amount END)), 0) AS total_value, "
                    + "COALESCE(SUM(m.quantity), 0) AS total_quantity "
                    + "FROM stock_movements m JOIN products p ON p.id = m.product_id "
                    + "WHERE m.client_id = :clientId AND m.movement_type = :movementType AND m.occurred_at BETWEEN :from AND :to "
                    + "AND m.branch_id IN (:branchIds) "
                    + " AND (CAST(:allAreas AS boolean) OR m.area_id IN (:areaIds) OR (m.area_id IS NULL AND m.branch_id IN (:origBranches))) "
                    + "GROUP BY p.id, p.name, p.sku "
                    + "ORDER BY total_quantity DESC "
                    + "LIMIT :limit",
            nativeQuery = true)
    List<Object[]> topProductsByQuantityInAreas(
            @Param("clientId") UUID clientId,
            @Param("movementType") String movementType,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            @Param("limit") int limit,
            @Param("branchIds") java.util.Collection<UUID> branchIds,
            @Param("allAreas") boolean allAreas,
            @Param("areaIds") java.util.Collection<UUID> areaIds,
            @Param("origBranches") java.util.Collection<UUID> origBranches);

    default List<Object[]> topProductsByQuantity(UUID clientId, String movementType, OffsetDateTime from, OffsetDateTime to, int limit, java.util.Collection<UUID> branchIds) {
        return topProductsByQuantityInAreas(clientId, movementType, from, to, limit, branchIds, true, AreaScope.areaIds(null), AreaScope.originalBranchIds(null));
    }

    /** {@link #topProductsByQuantity} over these areas only (Part 3.6); null is every area. */
    default List<Object[]> topProductsByQuantity(UUID clientId, String movementType, OffsetDateTime from, OffsetDateTime to, int limit, java.util.Collection<UUID> branchIds, AreaScope areas) {
        return topProductsByQuantityInAreas(clientId, movementType, from, to, limit, branchIds, AreaScope.everywhere(areas), AreaScope.areaIds(areas), AreaScope.originalBranchIds(areas));
    }

    /** The most recent write on a product - a void (D8) is only exact while its write is still this. */
    Optional<StockMovement> findFirstByProductIdOrderByCreatedAtDescIdDesc(UUID productId);

    /**
     * Every row of one sale - its lines, and any cancellation or price fix of them (V46) - oldest
     * first. Tenant-scoped in the query itself, not by the session filter, so it is right from any
     * caller. Served by idx_stock_movements_sale_id.
     */
    @EntityGraph(attributePaths = {"product", "createdBy"})
    List<StockMovement> findAllByClientIdAndSaleIdOrderByCreatedAtAscIdAsc(UUID clientId, UUID saleId);

    /** The rows that reverse part or all of {@code movementId}: a cancelled sale, a give back (Part 6). */
    List<StockMovement> findAllByReversesMovementIdOrderByCreatedAtAsc(UUID movementId);

    /** A made-here sale line's ingredients (V95). */
    List<StockMovement> findAllByUsedForMovementIdOrderByCreatedAtAsc(UUID movementId);

    /** The lots a waybill put on the receiving shelf from this source lot (V53): the recall trace's next step. */
    List<StockMovement> findAllByClientIdAndTransferIdAndSourceLotIdAndMovementType(
            UUID clientId, UUID transferId, UUID sourceLotId, MovementType movementType);
}
