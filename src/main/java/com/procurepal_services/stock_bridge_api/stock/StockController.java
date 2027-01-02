package com.procurepal_services.stock_bridge_api.stock;

import com.procurepal_services.stock_bridge_api.branch.BranchAccessService;
import com.procurepal_services.stock_bridge_api.branch.BranchStockService;
import com.procurepal_services.stock_bridge_api.entity.MovementType;
import com.procurepal_services.stock_bridge_api.entity.OutReason;
import com.procurepal_services.stock_bridge_api.security.AuthenticatedUserPrincipal;
import com.procurepal_services.stock_bridge_api.stock.dto.AllocationResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.CostBasisAnomalyResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.ProductLotResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.StockAdjustmentRequest;
import com.procurepal_services.stock_bridge_api.stock.dto.StockCountRequest;
import com.procurepal_services.stock_bridge_api.stock.dto.StockInRequest;
import com.procurepal_services.stock_bridge_api.stock.dto.StockMovementResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.StockMovementSummaryResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.StockMutationResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.StockOutRequest;
import jakarta.validation.Valid;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-scoped stock ledger - see StockManagementService for isolation and concurrency handling.
 *
 * <p>No class-level {@code @PreAuthorize}: since STOCK_IN and STOCK_OUT (V27) split out of
 * MANAGE_INVENTORY, receiving and issuing stock are independently grantable - see the
 * separation-of-duties reasoning in the Roles & Privileges design - so each mutating endpoint
 * gates on its own privilege rather than sharing one.
 */
@RestController
@RequiredArgsConstructor
public class StockController {

    /** Request header naming one intended stock write - see {@link StockIdempotencyService}. */
    static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    /** Set on a response that is the stored answer to an earlier request with the same key. */
    static final String IDEMPOTENT_REPLAYED_HEADER = "Idempotent-Replayed";

    private final StockManagementService stockManagementService;
    private final AreaUseService areaUseService;
    private final StockIdempotencyService stockIdempotencyService;
    /** Re-checks the caller's current permissions before each write is recorded (D2). */
    private final StockWritePermissionGuard permissionGuard;
    /** Backs the one-off Phase 0 cost audit below - read-only, see that class. */
    private final CostBasisAuditService costBasisAuditService;
    /** Where each write lands (V51) and whether this person may record there now (V52). */
    private final BranchStockService branchStockService;
    private final BranchAccessService branchAccessService;
    private final MovementsExportService movementsExportService;
    private final com.procurepal_services.stock_bridge_api.branch.AreaAccessService areaAccessService;

    /**
     * The three writes below take an optional {@code Idempotency-Key}. Without one they behave
     * exactly as before; with one, sending the same request twice records it once.
     */
    @PostMapping("/api/products/{productId}/stock/stock-in")
    @PreAuthorize("hasAuthority('STOCK_IN')")
    public ResponseEntity<StockMutationResponse> stockIn(
            @PathVariable UUID productId,
            @Valid @RequestBody StockInRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return idempotent(idempotencyKey, "STOCK_IN", productId, request,
                () -> {
                    permissionGuard.require(principal.getUserId(), "STOCK_IN");
                    UUID branchId = branchFor(request.branchId(), principal);
                    return stockManagementService.stockIn(productId, request.withBranchId(branchId), principal.getUserId());
                });
    }

    @PostMapping("/api/products/{productId}/stock/stock-out")
    @PreAuthorize("hasAuthority('STOCK_OUT')")
    public ResponseEntity<StockMutationResponse> stockOut(
            @PathVariable UUID productId,
            @Valid @RequestBody StockOutRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return idempotent(idempotencyKey, "STOCK_OUT", productId, request,
                () -> {
                    permissionGuard.require(principal.getUserId(), "STOCK_OUT");
                    UUID branchId = branchFor(request.branchId(), principal);
                    return stockManagementService.stockOut(productId, request.withBranchId(branchId), principal.getUserId());
                });
    }

    @PostMapping("/api/products/{productId}/stock/adjustment")
    @PreAuthorize("hasAuthority('MANAGE_INVENTORY')")
    public ResponseEntity<StockMutationResponse> adjust(
            @PathVariable UUID productId,
            @Valid @RequestBody StockAdjustmentRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return idempotent(idempotencyKey, "ADJUSTMENT", productId, request,
                () -> {
                    permissionGuard.require(principal.getUserId(), "MANAGE_INVENTORY");
                    UUID branchId = branchFor(request.branchId(), principal);
                    return stockManagementService.adjust(productId, request.withBranchId(branchId), principal.getUserId());
                });
    }

    /**
     * A stock count (A4): what was on the shelf, and when. Replaces Adjust's "set it to N" - see
     * StockManagementService.count. Same authority as Adjust.
     */
    @PostMapping("/api/products/{productId}/stock/count")
    @PreAuthorize("hasAuthority('MANAGE_INVENTORY')")
    public ResponseEntity<StockMutationResponse> count(
            @PathVariable UUID productId,
            @Valid @RequestBody StockCountRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return idempotent(idempotencyKey, "COUNT", productId, request,
                () -> {
                    permissionGuard.require(principal.getUserId(), "MANAGE_INVENTORY");
                    UUID branchId = branchFor(request.branchId(), principal);
                    return stockManagementService.count(productId, request.withBranchId(branchId), principal.getUserId());
                });
    }

    /**
     * Undo (B2, decision D8): void a stock write made moments ago, as if it had never been made.
     * Any of the three stock authorities may ask; the service then holds the caller to the
     * authority of the write itself, and to being the person who made it, within two minutes,
     * while it is still the product's latest write. 409 with the reason otherwise.
     */
    @PostMapping("/api/products/{productId}/stock/movements/{movementId}/void")
    @PreAuthorize("hasAnyAuthority('STOCK_IN', 'STOCK_OUT', 'MANAGE_INVENTORY')")
    public ResponseEntity<StockMutationResponse> voidWrite(
            @PathVariable UUID productId,
            @PathVariable UUID movementId,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return ResponseEntity.ok(stockManagementService.voidWrite(productId, movementId, principal.getUserId()));
    }

    /**
     * The branch a person's write lands at, and the check that they work there now (D-B9, D-B10).
     * Inside the write, after the permission re-check, so an idempotent replay of a write already
     * accepted keeps its stored answer even if their branches have changed since.
     */
    private UUID branchFor(UUID requested, AuthenticatedUserPrincipal principal) {
        UUID branchId = branchStockService.resolveForWrite(requested, principal.getUserId());
        branchAccessService.requireMayRecordAt(principal.getUserId(), branchId);
        return branchId;
    }

    private ResponseEntity<StockMutationResponse> idempotent(
            String idempotencyKey,
            String operation,
            UUID productId,
            Object request,
            Supplier<StockMutationResponse> action) {
        if (idempotencyKey == null) {
            return ResponseEntity.ok(action.get());
        }
        StockIdempotencyService.Result result =
                stockIdempotencyService.execute(idempotencyKey, operation, productId, request, action);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        if (result.replayed()) {
            builder.header(IDEMPOTENT_REPLAYED_HEADER, "true");
        }
        return builder.body(result.response());
    }

    @GetMapping("/api/products/{productId}/stock/history")
    @PreAuthorize("hasAuthority('MANAGE_INVENTORY')")
    public Page<StockMovementResponse> history(
            @PathVariable UUID productId,
            // V51: one branch's history, or (absent) every branch this person sees.
            @RequestParam(required = false) UUID branchId,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return stockManagementService.history(productId, pageable, branchScope(branchId, principal));
    }

    /**
     * Amounts on the stock in/out report - the rows, its totals, the download, an area's use - are for people who may
     * see the company's figures (owner, 2027-01-01). Everyone else with the ledger gets quantities.
     */
    private static boolean seesMoney(AuthenticatedUserPrincipal principal) {
        return principal.getAuthorities().stream().anyMatch(authority -> "VIEW_ANALYTICS".equals(authority.getAuthority()));
    }

    private List<UUID> branchScope(UUID requested, AuthenticatedUserPrincipal principal) {
        return branchAccessService.reportScope(principal.getUserId(), requested);
    }

    /**
     * The open deliveries a stock-out can draw from - UNIT_UX_CONTRACT.md section 4. Replaces the
     * stock-out modal's old habit of reading the first page of {@link #history} and filtering it
     * to {@code IN}, which showed consumed lots as available, showed no remaining quantity, and
     * missed everything past page 50 (UNIT_UX_REMEDIATION_PLAN.md section 3, P1-5).
     *
     * <p>Gated by {@code MANAGE_INVENTORY} or {@code STOCK_OUT} rather than matching {@link
     * #history} exactly (as it did before V27 split STOCK_OUT out of MANAGE_INVENTORY): this is
     * what the stock-out lot picker itself calls, so a user who holds only STOCK_OUT - and not
     * the broader MANAGE_INVENTORY - must still be able to load it, or their own stock-out flow
     * breaks. It is still the same data seen from a different angle, just with a wider audience
     * now that receiving and issuing are separately grantable.
     *
     * <p>Sits under {@code /api/products/{id}/...} alongside the stock routes rather than under
     * {@code /stock/**}, because a lot is only ever asked for in the context of one product.
     *
     * @param open filter to deliveries with stock left in them. Defaults to true - the picker's
     *     case, and the only one that answers "what can I take this from".
     */
    @GetMapping("/api/products/{productId}/lots")
    @PreAuthorize("hasAnyAuthority('MANAGE_INVENTORY', 'STOCK_OUT')")
    public List<ProductLotResponse> lots(
            @PathVariable UUID productId,
            @RequestParam(name = "open", defaultValue = "true") boolean open,
            // V51: the deliveries on one branch's shelf - the stock-out sheet's branch. A branch this
            // person can't see is refused, like every report (branchScope).
            @RequestParam(required = false) UUID branchId,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        if (branchId != null) {
            branchScope(branchId, principal);
        }
        return stockManagementService.lots(productId, open, branchId);
    }

    /**
     * The stock in/out report: every movement in the tenant over a date range, filterable by
     * direction, product and supplier. This is the drill-down behind the dashboard's Stock In
     * Value / Stock Out Value cards - "we took in that much, what was it" - and reads the same
     * ledger those cards aggregate over the same {@code occurredAt} range, so a total on the
     * dashboard and the rows here reconcile.
     *
     * <p>{@code from}/{@code to} bracket when the delivery or sale HAPPENED, not when it was
     * keyed in; see {@code StockMovementSpecifications.forTenant}. Sorted newest-occurring first
     * by default, which is how a person reads a ledger, with {@code createdAt} still available
     * as an explicit sort for anyone auditing data entry instead.
     *
     * <p>Gated by {@code MANAGE_INVENTORY} rather than {@code VIEW_ANALYTICS}: this is the raw
     * ledger, row by row with suppliers on it, not an aggregate; its amounts are
     * left out for anyone without VIEW_ANALYTICS ({@link #seesMoney}). It is exactly the
     * data {@link #history} already exposes one product at a time, so it takes the same
     * authority - a wider audience for the same rows would be a new disclosure wearing a report's
     * clothes.
     */
    @GetMapping("/api/stock/movements")
    @PreAuthorize("hasAuthority('MANAGE_INVENTORY')")
    public Page<StockMovementResponse> allMovements(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(required = false) MovementType movementType,
            @RequestParam(required = false) UUID productId,
            @RequestParam(required = false) UUID companyVendorId,
            // V46: narrow to stock-outs with this reason, or (noReason) to those with none given.
            @RequestParam(required = false) OutReason outReason,
            @RequestParam(defaultValue = "false") boolean noReason,
            // Only stock adjustments: counts that changed the figure, and damaged, expired or lost stock-outs.
            @RequestParam(defaultValue = "false") boolean adjustments,
            // V51: one branch, or (absent) every branch this person sees.
            @RequestParam(required = false) UUID branchId,
            // Part 3.6: the areas the top bar names; absent is the whole of the branches.
            @RequestParam(required = false) List<UUID> areaIds,
            @PageableDefault(size = 20, sort = "occurredAt", direction = Sort.Direction.DESC) Pageable pageable,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        List<UUID> branches = branchScope(branchId, principal);
        Page<StockMovementResponse> rows = stockManagementService.allMovements(
                from, to, movementType, productId, companyVendorId, outReason, noReason, adjustments,
                branches, areaAccessService.scope(principal.getUserId(), branches, areaIds), true, pageable);
        return seesMoney(principal) ? rows : rows.map(StockMovementResponse::withoutMoney);
    }

    /** The same rows as a spreadsheet, newest first, with a Branch column at a multi-branch company (Phase 3). */
    @GetMapping("/api/stock/movements/export")
    @PreAuthorize("hasAuthority('MANAGE_INVENTORY')")
    public ResponseEntity<byte[]> exportMovements(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(required = false) MovementType movementType,
            @RequestParam(required = false) UUID productId,
            @RequestParam(required = false) UUID companyVendorId,
            @RequestParam(required = false) OutReason outReason,
            @RequestParam(defaultValue = "false") boolean noReason,
            @RequestParam(defaultValue = "false") boolean adjustments,
            @RequestParam(required = false) UUID branchId,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        Page<StockMovementResponse> page = stockManagementService.allMovements(
                from, to, movementType, productId, companyVendorId, outReason, noReason, adjustments, branchScope(branchId, principal),
                org.springframework.data.domain.PageRequest.of(0, MovementsExportService.MAX_ROWS,
                        Sort.by(Sort.Direction.DESC, "occurredAt")));
        byte[] bytes = movementsExportService.export(principal.getClientId(), page.getContent(),
                page.getTotalElements() > page.getNumberOfElements(),
                branchStockService.isMultiBranch(principal.getClientId()), seesMoney(principal));
        return ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"stock-movements.xlsx\"")
                .body(bytes);
    }

    /**
     * What the whole of {@link #allMovements}' filtered set adds up to - the report's totals row.
     * Same five filters, no paging: the sum is over everything that matches, not over the page
     * being viewed. See {@code StockMovementSummaryResponse} for why the unpriced counts come
     * back alongside the money.
     */
    /**
     * "Kitchen this month" (selling till Step 6): one area's ingredients over the period - came in, what the plates
     * sold took, what counts found used on top, what's there now. Empty when the plates took nothing there.
     */
    @GetMapping("/api/stock/movements/area-use")
    @PreAuthorize("hasAuthority('MANAGE_INVENTORY')")
    public AreaUseService.AreaUse areaUse(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam UUID branchId,
            @RequestParam UUID areaId,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        List<UUID> branches = branchScope(branchId, principal);
        if (!branches.contains(branchId)) {
            throw new org.springframework.security.access.AccessDeniedException("You can't see that branch.");
        }
        areaAccessService.scope(principal.getUserId(), branches, List.of(areaId));
        AreaUseService.AreaUse use = areaUseService.of(principal.getClientId(), branchId, areaId, from, to);
        return seesMoney(principal) ? use : use.withoutMoney();
    }

    @GetMapping("/api/stock/movements/summary")
    @PreAuthorize("hasAuthority('MANAGE_INVENTORY')")
    public StockMovementSummaryResponse movementSummary(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(required = false) MovementType movementType,
            @RequestParam(required = false) UUID productId,
            @RequestParam(required = false) UUID companyVendorId,
            @RequestParam(required = false) OutReason outReason,
            @RequestParam(defaultValue = "false") boolean noReason,
            @RequestParam(defaultValue = "false") boolean adjustments,
            @RequestParam(required = false) UUID branchId,
            @RequestParam(required = false) List<UUID> areaIds,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        List<UUID> branches = branchScope(branchId, principal);
        StockMovementSummaryResponse summary = stockManagementService.movementSummary(
                from, to, movementType, productId, companyVendorId, outReason, noReason, adjustments,
                branches, areaAccessService.scope(principal.getUserId(), branches, areaIds));
        return seesMoney(principal) ? summary : summary.withoutMoney();
    }

    /**
     * The one-off cost-basis audit of UNIT_UX_REMEDIATION_PLAN.md Phase 0: which products look
     * like their stored cost was written through the P0-1 path, where a price entered per pack
     * was recorded as if it were per stock unit.
     *
     * <h2>Read-only, and there is no repair endpoint beside it</h2>
     * That absence is the design. Phase 0 is explicit that values written through the broken path
     * cannot be told apart from correct ones afterwards, so it asks for a report "and let a human
     * resolve them - do not attempt an automatic fix". A tenant corrects a figure this surfaces
     * through the ordinary product and supplier screens, where the change is attributable to a
     * person; a bulk rewrite of money on the strength of a heuristic would be neither.
     *
     * <p>Gated by this class's {@code MANAGE_INVENTORY}, i.e. exactly what the rest of the stock
     * ledger requires. Deliberately not a new authority: the report contains nothing a user with
     * inventory access cannot already read one product at a time, and inventing a permission
     * would mean a migration and a seed change for a report that is run occasionally.
     *
     * <p>Unpaginated and uncached - it is run rarely, by a person, and a stale or partial answer
     * to "which of my cost prices are wrong" is worse than a slow one.
     */
    @GetMapping("/api/stock/cost-basis-anomalies")
    @PreAuthorize("hasAuthority('MANAGE_INVENTORY')")
    public List<CostBasisAnomalyResponse> costBasisAnomalies() {
        return costBasisAuditService.costBasisAnomalies();
    }

    /**
     * Traces one delivery (an {@code IN} movement/lot) forward to every sale it contributed to -
     * MULTI_VENDOR_INVENTORY_DESIGN.md section 8/10, the recall/dispute query this feature exists
     * to answer. Sits alongside {@link #history}/{@link #allMovements} rather than under {@code
     * /api/products/{id}/stock/**} because, like {@link #allMovements}, it addresses a movement
     * directly by its own id rather than through a product.
     */
    @GetMapping("/api/stock-movements/{inMovementId}/allocations")
    @PreAuthorize("hasAuthority('MANAGE_INVENTORY')")
    public List<AllocationResponse> allocations(@PathVariable UUID inMovementId) {
        return stockManagementService.allocationsForInMovement(inMovementId);
    }
}
