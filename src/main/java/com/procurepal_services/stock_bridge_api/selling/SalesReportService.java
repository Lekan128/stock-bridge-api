package com.procurepal_services.stock_bridge_api.selling;

import com.procurepal_services.stock_bridge_api.settlement.PayoutCadence;
import com.procurepal_services.stock_bridge_api.selling.dto.SalesReportResponse;
import com.procurepal_services.stock_bridge_api.selling.dto.SalesReportRow;
import com.procurepal_services.stock_bridge_api.selling.dto.SalesTotals;
import com.procurepal_services.stock_bridge_api.selling.dto.StockWorthResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sales and profit, read off the stock ledger (SELLING_PRICE_PLAN.md sections 4.7, 6.10, 6.11).
 * There is no sales table: a sale is its stock-out lines, so these figures cannot drift from stock.
 *
 * <h2>One line, as it stands</h2>
 * Every figure is built from sale LINES - the OUT rows of a sale - each joined to its fixes: a
 * cancellation leaves the line counted as cancelled and out of every sum; a price added later is
 * the line's price. A line belongs to the day it was SOLD, whenever it was fixed - so cancelling
 * yesterday's sale takes it out of yesterday, not today. Served by idx_stock_movements_sales_by_date
 * and the unique indexes on the two fix columns.
 *
 * <h2>Footer equals rows, by construction</h2>
 * The rows and the totals are two GROUP BYs over the same {@code lines} set with the same filters -
 * never a total added up in Java from rows that might have been cut short.
 *
 * <h2>Honest gaps</h2>
 * Profit is only worked out over lines with both a price and a cost. The lines it leaves out are
 * counted - no price, no cost - so the page can say "Profit leaves out 11 sales" instead of guessing.
 */
@Service
@RequiredArgsConstructor
public class SalesReportService {

    /** "branch": one row per branch (V51, MULTI_BRANCH_UX_PLAN.md section 4.3's "Branch breakdown"). */
    public static final List<String> GROUPINGS = List.of("sale", "product", "hour", "day", "user", "category", "branch");
    static final int MAX_ROWS = 1000;

    private final NamedParameterJdbcTemplate jdbc;
    /** Whether rows may name a branch: never at a one-branch company (MULTI_BRANCH_UX_PLAN.md rule 1). */
    private final com.procurepal_services.stock_bridge_api.branch.BranchStockService branchStockService;

    /** Optional narrowing of the lines a report covers. Nulls and falses mean "no filter". */
    /**
     * @param unpricedOnly lines with no price - "8 have no price" and its Fix these.
     * @param noCostOnly priced lines whose cost is unknown - "3 have no cost".
     */
    /** @param branchIds only sales recorded at these branches (V51); null for every branch. */
    public record Filters(UUID productId, UUID userId, boolean belowUsualPrice, boolean belowCost, boolean cancelledOnly,
            boolean unpricedOnly, boolean noCostOnly, java.util.Collection<UUID> branchIds,
            com.procurepal_services.stock_bridge_api.branch.AreaScope areas) {
        public static final Filters NONE = new Filters(null, null, false, false, false);

        public Filters(UUID productId, UUID userId, boolean belowUsualPrice, boolean belowCost, boolean cancelledOnly) {
            this(productId, userId, belowUsualPrice, belowCost, cancelledOnly, false, false);
        }

        public Filters(UUID productId, UUID userId, boolean belowUsualPrice, boolean belowCost, boolean cancelledOnly,
                boolean unpricedOnly, boolean noCostOnly) {
            this(productId, userId, belowUsualPrice, belowCost, cancelledOnly, unpricedOnly, noCostOnly, null, null);
        }

        /** The same narrowing, at these branches only. */
        public Filters atBranches(java.util.Collection<UUID> branches) {
            return new Filters(productId, userId, belowUsualPrice, belowCost, cancelledOnly, unpricedOnly, noCostOnly, branches,
                    areas);
        }

        /** The same narrowing, in these areas only (Part 3.6); null is every area. */
        public Filters atAreas(com.procurepal_services.stock_bridge_api.branch.AreaScope scope) {
            return new Filters(productId, userId, belowUsualPrice, belowCost, cancelledOnly, unpricedOnly, noCostOnly, branchIds,
                    scope);
        }
    }

    @Transactional(readOnly = true)
    public SalesReportResponse report(
            UUID clientId, OffsetDateTime from, OffsetDateTime to, String groupBy, Filters filters, Integer limit) {
        OffsetDateTime[] range = rangeOrToday(from, to);
        String grouping = groupBy == null ? "sale" : groupBy.toLowerCase(Locale.ROOT);
        if (!GROUPINGS.contains(grouping)) {
            throw new IllegalArgumentException("groupBy must be one of " + GROUPINGS);
        }
        int rowLimit = limit == null ? 500 : Math.max(1, Math.min(limit, MAX_ROWS));
        MapSqlParameterSource params = params(clientId, range, filters);

        boolean namesBranches = branchStockService.isMultiBranch(clientId);
        List<SalesReportRow> rows = jdbc.query(groupQuery(grouping, filters) + " LIMIT " + (rowLimit + 1), params,
                (rs, n) -> row(grouping, rs, namesBranches, wholeSales(filters)));
        boolean truncated = rows.size() > rowLimit;
        if (truncated) {
            rows = new ArrayList<>(rows.subList(0, rowLimit));
        }
        return new SalesReportResponse(range[0], range[1], grouping, rows, truncated, totals(clientId, range[0], range[1], filters));
    }

    /**
     * A person's own sales today, newest first, with nothing about cost - "My sales today" (selling till Step 3).
     */
    @Transactional(readOnly = true)
    public SalesReportResponse mine(UUID clientId, UUID userId) {
        SalesReportResponse report = report(clientId, null, null, "sale", new Filters(null, userId, false, false, false), MAX_ROWS);
        return new SalesReportResponse(report.from(), report.to(), report.groupBy(),
                report.rows().stream().map(SalesReportRow::withoutCost).toList(),
                report.truncated(), report.totals().withoutCost());
    }

    /** The totals alone - the dashboard figure and a cashier's "your sales today". */
    @Transactional(readOnly = true)
    public SalesTotals totals(UUID clientId, OffsetDateTime from, OffsetDateTime to, Filters filters) {
        OffsetDateTime[] range = rangeOrToday(from, to);
        SalesTotals totals = jdbc.queryForObject(
                linesCte(filters) + "SELECT " + AGGREGATES + " FROM lines", params(clientId, range, filters),
                (rs, n) -> totals(rs));
        if (totals == null) {
            return null;
        }
        // Step 10 (V100): the charges and taxes on these sales, each on its own - when the whole of each sale is here; a
        // product's or an area's share of a sale's charges would be a guess.
        if (wholeSales(filters)) totals = totals.withCharges(jdbc.query(linesCte(filters) + """
                SELECT sc.name, sc.included, SUM(sc.amount) AS amount
                FROM sale_charges sc
                WHERE sc.client_id = :clientId AND sc.sale_id IN (SELECT sale_id FROM lines WHERE NOT cancelled)
                GROUP BY sc.name, sc.included
                HAVING SUM(sc.amount) > 0
                ORDER BY MIN(sc.position), sc.name
                """, params(clientId, range, filters),
                (rs, n) -> new SalesTotals.ChargeTotal(rs.getString("name"), rs.getBoolean("included"), money(rs.getBigDecimal("amount")))));
        // Step 10-11 (V100, V101; owner, 2026-11-19): the ways it was paid are the money that came in each way, so they
        // match the drawer and the bank - charges added on top included, and a bill paid in parts (SPLIT) counted part by
        // part. Narrowed to some of each sale (a product, an area, a check), they stay the food and drinks: a split bill's
        // shared across its parts in proportion. Whole naira either way.
        List<SplitShare> split = totals.byPayment() == null ? List.of() : jdbc.query(linesCte(filters)
                + (wholeSales(filters) ? RECEIVED_EXTRA : SPLIT_FOOD_SHARES), params(clientId, range, filters),
                (rs, n) -> new SplitShare(rs.getString("method"), rs.getObject("account_id", UUID.class), rs.getString("bank_name"),
                        rs.getString("account_number"), money(rs.getBigDecimal("amount")), rs.getLong("sales")));
        if (!split.isEmpty()) {
            SalesTotals.ByPayment by = totals.byPayment();
            BigDecimal cash = by.cashAmount(), transfer = by.transferAmount(), card = by.cardAmount();
            long cashSales = by.cashSales(), transferSales = by.transferSales(), cardSales = by.cardSales();
            for (SplitShare share : split) {
                switch (share.method()) {
                    case "CASH" -> { cash = cash.add(share.amount()); cashSales += share.sales(); }
                    case "TRANSFER" -> { transfer = transfer.add(share.amount()); transferSales += share.sales(); }
                    default -> { card = card.add(share.amount()); cardSales += share.sales(); }
                }
            }
            totals = totals.withByPayment(new SalesTotals.ByPayment(cash, cashSales, transfer, transferSales, card, cardSales,
                    by.notRecordedAmount(), by.notRecordedSales(), by.transferAccounts()));
        }
        if (totals.byPayment() == null || totals.byPayment().transferSales() == 0) {
            return totals;
        }
        // Step 12 (V96): the transfers split by the account they came into, for matching against each bank.
        List<SalesTotals.AccountTotal> accounts = jdbc.query(
                linesCte(filters) + """
                SELECT a.id, a.bank_name, a.account_number,
                       COALESCE(SUM(l.amount) FILTER (WHERE NOT l.cancelled), 0) AS amount,
                       COUNT(DISTINCT l.sale_id) FILTER (WHERE NOT l.cancelled) AS sales
                FROM lines l JOIN payment_accounts a ON a.id = l.account_id
                WHERE l.payment = 'TRANSFER'
                GROUP BY a.id, a.bank_name, a.account_number
                ORDER BY amount DESC
                """, params(clientId, range, filters),
                (rs, n) -> new SalesTotals.AccountTotal(rs.getObject("id", UUID.class), rs.getString("bank_name"),
                        rs.getString("account_number"), money(rs.getBigDecimal("amount")), rs.getLong("sales")));
        // ...a split bill's transfer parts, into the accounts they came into.
        List<SalesTotals.AccountTotal> merged = new java.util.ArrayList<>(accounts);
        for (SplitShare share : split) {
            if (!"TRANSFER".equals(share.method()) || share.accountId() == null) continue;
            int at = -1;
            for (int i = 0; i < merged.size(); i++) if (share.accountId().equals(merged.get(i).accountId())) at = i;
            if (at < 0) {
                merged.add(new SalesTotals.AccountTotal(share.accountId(), share.bankName(), share.accountNumber(), share.amount(), share.sales()));
            } else {
                SalesTotals.AccountTotal was = merged.get(at);
                merged.set(at, new SalesTotals.AccountTotal(was.accountId(), was.bankName(), was.accountNumber(),
                        was.amount().add(share.amount()), was.sales() + share.sales()));
            }
        }
        merged.sort(java.util.Comparator.comparing(SalesTotals.AccountTotal::amount).reversed());
        return totals.withByPayment(totals.byPayment().withTransferAccounts(merged));
    }

    /**
     * The whole of each sale is in the list - no product, area or check narrowing it to some lines. A person is fine:
     * their share of a bill others added to is worked out below.
     */
    static boolean wholeSales(Filters filters) {
        return filters.productId() == null && filters.areas() == null && !filters.belowUsualPrice() && !filters.belowCost()
                && !filters.cancelledOnly() && !filters.unpricedOnly() && !filters.noCostOnly();
    }

    /**
     * What came in each way on top of the food and drinks paid one way: the charges added on top of a CASH, TRANSFER or
     * CARD sale, and every part of a SPLIT bill as it was paid. A sale only partly in the list (a person's lines on a
     * shared bill) counts in proportion to its food and drinks there.
     */
    private static final String RECEIVED_EXTRA = """
            , shown AS (
                SELECT sale_id, MAX(payment) AS payment, MAX(CAST(account_id AS text)) AS account_id,
                       COALESCE(SUM(amount) FILTER (WHERE NOT cancelled), 0) AS food
                FROM lines GROUP BY sale_id
                HAVING COUNT(*) FILTER (WHERE NOT cancelled) > 0
            ),
            whole AS (
                SELECT o.sale_id, COALESCE(SUM(COALESCE(o.sale_amount, c.sale_amount)), 0) AS food
                FROM stock_movements o
                LEFT JOIN stock_movements r ON r.reverses_movement_id = o.id
                LEFT JOIN stock_movements c ON c.corrects_movement_id = o.id
                LEFT JOIN bill_lines bl ON bl.movement_id = o.id
                WHERE o.client_id = :clientId AND o.movement_type = 'OUT' AND r.id IS NULL AND bl.taken_off IS NULL
                  AND o.sale_id IN (SELECT sale_id FROM shown)
                GROUP BY o.sale_id
            ),
            share AS (
                SELECT s.sale_id, s.payment, s.account_id,
                       CASE WHEN w.food > 0 AND s.food < w.food THEN s.food / w.food ELSE 1 END AS part
                FROM shown s LEFT JOIN whole w ON w.sale_id = s.sale_id
            ),
            extra AS (
                SELECT sh.payment AS method, CAST(sh.account_id AS uuid) AS account_id, SUM(sc.amount * sh.part) AS amount,
                       0 AS sales
                FROM share sh JOIN sale_charges sc ON sc.sale_id = sh.sale_id AND NOT sc.included
                WHERE sh.payment IN ('CASH', 'TRANSFER', 'CARD')
                GROUP BY sh.payment, sh.account_id
                UNION ALL
                SELECT bp.method, bp.payment_account_id, SUM(bp.amount * sh.part), COUNT(DISTINCT sh.sale_id)
                FROM share sh JOIN bill_payments bp ON bp.bill_id = sh.sale_id
                WHERE sh.payment = 'SPLIT'
                GROUP BY bp.method, bp.payment_account_id
            )
            SELECT e.method, a.id AS account_id, a.bank_name, a.account_number, ROUND(SUM(e.amount)) AS amount,
                   SUM(e.sales) AS sales
            FROM extra e LEFT JOIN payment_accounts a ON a.id = e.account_id
            GROUP BY e.method, a.id, a.bank_name, a.account_number
            HAVING SUM(e.amount) > 0 OR SUM(e.sales) > 0
            """;

    /** A split bill's food and drinks in the list, shared across the ways it was paid in proportion to each part. */
    private static final String SPLIT_FOOD_SHARES = """
            , split AS (
                SELECT l.sale_id, SUM(l.amount) FILTER (WHERE NOT l.cancelled) AS food
                FROM lines l WHERE l.payment = 'SPLIT' GROUP BY l.sale_id
            )
            SELECT bp.method, a.id AS account_id, a.bank_name, a.account_number,
                   ROUND(SUM(bp.amount * COALESCE(sp.food, 0) / NULLIF(t.paid, 0))) AS amount, COUNT(DISTINCT bp.bill_id) AS sales
            FROM split sp
            JOIN bill_payments bp ON bp.bill_id = sp.sale_id
            JOIN (SELECT bill_id, SUM(amount) AS paid FROM bill_payments GROUP BY bill_id) t ON t.bill_id = sp.sale_id
            LEFT JOIN payment_accounts a ON a.id = bp.payment_account_id
            GROUP BY bp.method, a.id, a.bank_name, a.account_number
            """;

    /** One way money came in beyond the food and drinks paid one way: charges on top, or a part of a split bill. */
    private record SplitShare(String method, UUID accountId, String bankName, String accountNumber, BigDecimal amount, long sales) {}

    /**
     * What the stock at these branches is worth (V51): each product's figure there, at its cost and
     * price. Null branches: the company's, from the product figure.
     */
    @Transactional(readOnly = true)
    public StockWorthResponse stockWorth(UUID clientId, java.util.Collection<UUID> branchIds) {
        return stockWorth(clientId, branchIds, null);
    }

    /** {@link #stockWorth(UUID, java.util.Collection)} of what these areas hold (Part 3.6); null is every area. */
    @Transactional(readOnly = true)
    public StockWorthResponse stockWorth(
            UUID clientId, java.util.Collection<UUID> branchIds, com.procurepal_services.stock_bridge_api.branch.AreaScope areas) {
        if (areas != null) {
            return jdbc.queryForObject(
                    """
                    WITH held AS (
                        -- Prices per branch (V107): each area's stock at its branch's price; else the one price.
                        SELECT p.id, p.cost_price,
                               COALESCE(SUM(s.quantity_on_hand), 0) AS quantity,
                               CASE WHEN c.branch_prices THEN SUM(s.quantity_on_hand * lp.unit_price)
                                    ELSE COALESCE(SUM(s.quantity_on_hand), 0) * p.unit_price END AS worth,
                               CASE WHEN c.branch_prices THEN COUNT(lp.unit_price) > 0 OR COUNT(s.area_id) = 0 AND p.unit_price IS NOT NULL
                                    ELSE p.unit_price IS NOT NULL END AS priced
                        FROM products p
                        JOIN clients c ON c.id = p.client_id
                        LEFT JOIN area_stock s ON s.product_id = p.id AND s.area_id IN (:scopeAreaIds)
                        LEFT JOIN areas a ON a.id = s.area_id
                        LEFT JOIN branches b ON b.id = a.branch_id
                        LEFT JOIN price_list_prices lp ON lp.price_list_id = b.price_list_id AND lp.product_id = p.id
                        WHERE p.client_id = :clientId AND p.is_active AND NOT p.made_here
                        GROUP BY p.id, p.cost_price, p.unit_price, c.branch_prices)
                    SELECT COALESCE(SUM(quantity * cost_price) FILTER (WHERE cost_price IS NOT NULL), 0) AS at_cost,
                           COALESCE(SUM(worth) FILTER (WHERE worth IS NOT NULL), 0) AS at_price,
                           COUNT(*) AS active,
                           COUNT(*) FILTER (WHERE cost_price IS NULL) AS no_cost,
                           COUNT(*) FILTER (WHERE NOT priced) AS no_price
                    FROM held
                    """,
                    com.procurepal_services.stock_bridge_api.branch.AreaScope.bind(
                            areas, new MapSqlParameterSource().addValue("clientId", clientId)),
                    (rs, n) -> new StockWorthResponse(
                            rs.getBigDecimal("at_cost").setScale(2, RoundingMode.HALF_UP),
                            rs.getBigDecimal("at_price").setScale(2, RoundingMode.HALF_UP),
                            rs.getLong("active"),
                            rs.getLong("no_cost"),
                            rs.getLong("no_price")));
        }
        if (branchIds == null) {
            return stockWorth(clientId);
        }
        return jdbc.queryForObject(
                """
                WITH held AS (
                    -- Prices per branch (V107): each branch's stock at that branch's price; else the one price.
                    SELECT p.id, p.cost_price,
                           COALESCE(SUM(bs.quantity_on_hand), 0) AS quantity,
                           CASE WHEN c.branch_prices THEN SUM(bs.quantity_on_hand * lp.unit_price)
                                ELSE COALESCE(SUM(bs.quantity_on_hand), 0) * p.unit_price END AS worth,
                           CASE WHEN c.branch_prices
                                THEN EXISTS (SELECT 1 FROM branches sb JOIN price_list_prices sp ON sp.price_list_id = sb.price_list_id
                                             WHERE sb.id IN (:branchIds) AND sp.product_id = p.id)
                                ELSE p.unit_price IS NOT NULL END AS priced
                    FROM products p
                    JOIN clients c ON c.id = p.client_id
                    LEFT JOIN branch_stock bs ON bs.product_id = p.id AND bs.branch_id IN (:branchIds)
                    LEFT JOIN branches b ON b.id = bs.branch_id
                    LEFT JOIN price_list_prices lp ON lp.price_list_id = b.price_list_id AND lp.product_id = p.id
                    WHERE p.client_id = :clientId AND p.is_active AND NOT p.made_here
                      AND (p.for_all_branches OR EXISTS (SELECT 1 FROM product_branches pb WHERE pb.product_id = p.id AND pb.branch_id IN (:branchIds)))
                    GROUP BY p.id, p.cost_price, p.unit_price, c.branch_prices)
                SELECT COALESCE(SUM(quantity * cost_price) FILTER (WHERE cost_price IS NOT NULL), 0) AS at_cost,
                       COALESCE(SUM(worth) FILTER (WHERE worth IS NOT NULL), 0) AS at_price,
                       COUNT(*) AS active,
                       COUNT(*) FILTER (WHERE cost_price IS NULL) AS no_cost,
                       COUNT(*) FILTER (WHERE NOT priced) AS no_price
                FROM held
                """,
                new MapSqlParameterSource().addValue("clientId", clientId)
                        .addValue("branchIds", branchIds.isEmpty() ? List.of(new UUID(0, 0)) : branchIds),
                (rs, n) -> new StockWorthResponse(
                        rs.getBigDecimal("at_cost").setScale(2, RoundingMode.HALF_UP),
                        rs.getBigDecimal("at_price").setScale(2, RoundingMode.HALF_UP),
                        rs.getLong("active"),
                        rs.getLong("no_cost"),
                        rs.getLong("no_price")));
    }

    @Transactional(readOnly = true)
    public StockWorthResponse stockWorth(UUID clientId) {
        return jdbc.queryForObject(
                """
                SELECT COALESCE(SUM(p.quantity_on_hand * p.cost_price) FILTER (WHERE p.cost_price IS NOT NULL), 0) AS at_cost,
                       COALESCE(SUM(p.quantity_on_hand * p.unit_price) FILTER (WHERE p.unit_price IS NOT NULL), 0) AS at_price,
                       COUNT(*) AS active,
                       COUNT(*) FILTER (WHERE p.cost_price IS NULL) AS no_cost,
                       COUNT(*) FILTER (WHERE p.unit_price IS NULL) AS no_price
                FROM products p
                WHERE p.client_id = :clientId AND p.is_active AND NOT p.made_here
                """,
                new MapSqlParameterSource("clientId", clientId),
                (rs, n) -> new StockWorthResponse(
                        rs.getBigDecimal("at_cost").setScale(2, RoundingMode.HALF_UP),
                        rs.getBigDecimal("at_price").setScale(2, RoundingMode.HALF_UP),
                        rs.getLong("active"),
                        rs.getLong("no_cost"),
                        rs.getLong("no_price")));
    }

    /**
     * Null bounds mean "today in Lagos" - the shopkeeper's question at closing time. A missing
     * {@code to} is "now", a missing {@code from} the start of {@code to}'s day.
     */
    static OffsetDateTime[] rangeOrToday(OffsetDateTime from, OffsetDateTime to) {
        if (from == null && to == null) {
            LocalDate today = LocalDate.now(PayoutCadence.ZONE);
            return new OffsetDateTime[] {
                today.atStartOfDay(PayoutCadence.ZONE).toOffsetDateTime(),
                today.plusDays(1).atStartOfDay(PayoutCadence.ZONE).toOffsetDateTime()
            };
        }
        OffsetDateTime end = to != null ? to : OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime start = from != null
                ? from
                : end.atZoneSameInstant(PayoutCadence.ZONE).toLocalDate().atStartOfDay(PayoutCadence.ZONE).toOffsetDateTime();
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("from must be before to");
        }
        return new OffsetDateTime[] {start, end};
    }

    // ------------------------------------------------------------------------------ SQL ----

    /**
     * Every sale line in range, as it stands. {@code below_usual} allows half a kobo: both prices are
     * stored per stock unit to the kobo, and a carton sold at exactly its usual price must not be
     * flagged by rounding.
     */
    private static String linesCte(Filters filters) {
        StringBuilder where = new StringBuilder();
        if (filters.productId() != null) {
            where.append(" AND o.product_id = :productId");
        }
        if (filters.userId() != null) {
            where.append(" AND o.created_by = :userId");
        }
        if (filters.branchIds() != null) {
            where.append(" AND o.branch_id IN (:branchIds)");
        }
        where.append(com.procurepal_services.stock_bridge_api.branch.AreaScope.sql(filters.areas(), "o."));
        StringBuilder narrowed = new StringBuilder(" WHERE TRUE");
        if (filters.belowUsualPrice()) {
            narrowed.append(" AND below_usual AND NOT cancelled");
        }
        if (filters.belowCost()) {
            narrowed.append(" AND amount IS NOT NULL AND cost IS NOT NULL AND amount < cost AND NOT cancelled");
        }
        if (filters.cancelledOnly()) {
            narrowed.append(" AND cancelled");
        }
        if (filters.unpricedOnly()) {
            narrowed.append(" AND amount IS NULL AND NOT cancelled");
        }
        if (filters.noCostOnly()) {
            narrowed.append(" AND amount IS NOT NULL AND cost IS NULL AND NOT cancelled");
        }
        return """
                WITH all_lines AS (
                    SELECT o.id, o.sale_id, o.product_id, o.created_by, o.occurred_at, o.quantity, o.branch_id,
                           COALESCE(o.sale_amount, c.sale_amount) AS amount,
                           -- Food and drinks without the charges and taxes already in the prices (owner, 2026-11-19):
                           -- each line gives up its share of its sale's, so every tab and the total agree. The money
                           -- that came in is still amount, and the charges are counted apart.
                           COALESCE(o.sale_amount, c.sale_amount)
                               - COALESCE(COALESCE(o.sale_amount, c.sale_amount) * inc.amount / NULLIF(inc.food, 0), 0) AS net,
                           o.cost_amount AS cost,
                           -- A bill line sent back (V99) stays used but isn't charged: as good as cancelled here.
                           (r.id IS NOT NULL OR bl.taken_off IS NOT NULL) AS cancelled,
                           sp.payment_method AS payment,
                           sp.payment_account_id AS account_id,
                           (o.usual_price_at_time IS NOT NULL AND o.unit_price_at_time IS NOT NULL
                                AND o.unit_price_at_time < o.usual_price_at_time - 0.005) AS below_usual
                    FROM stock_movements o
                    LEFT JOIN stock_movements r ON r.reverses_movement_id = o.id
                    LEFT JOIN stock_movements c ON c.corrects_movement_id = o.id
                    LEFT JOIN sales sp ON sp.id = o.sale_id AND sp.client_id = o.client_id
                    LEFT JOIN bill_lines bl ON bl.movement_id = o.id
                    LEFT JOIN LATERAL (
                        SELECT ic.amount,
                               (SELECT SUM(COALESCE(m.sale_amount, mc.sale_amount)) FROM stock_movements m
                                  LEFT JOIN stock_movements mr ON mr.reverses_movement_id = m.id
                                  LEFT JOIN stock_movements mc ON mc.corrects_movement_id = m.id
                                  LEFT JOIN bill_lines mb ON mb.movement_id = m.id
                                WHERE m.sale_id = o.sale_id AND m.client_id = o.client_id AND m.movement_type = 'OUT'
                                  AND mr.id IS NULL AND mb.taken_off IS NULL) AS food
                        FROM (SELECT SUM(sc.amount) AS amount FROM sale_charges sc
                              WHERE sc.sale_id = o.sale_id AND sc.included HAVING SUM(sc.amount) > 0) ic
                    ) inc ON TRUE
                    WHERE o.client_id = :clientId
                      AND o.sale_id IS NOT NULL
                      AND o.movement_type = 'OUT'
                      AND o.occurred_at >= :from AND o.occurred_at < :to
                      -- A table's bill (V99) is a sale once it's paid; until then it's on Tables, not here.
                      AND NOT EXISTS (SELECT 1 FROM bills ob WHERE ob.id = o.sale_id AND ob.status <> 'PAID')"""
                + where
                + """
                ),
                lines AS (SELECT * FROM all_lines"""
                + narrowed
                + ")\n";
    }

    private static final String AGGREGATES = """
            COUNT(DISTINCT sale_id) FILTER (WHERE NOT cancelled) AS sale_count,
            COUNT(*) FILTER (WHERE NOT cancelled) AS line_count,
            COALESCE(SUM(net) FILTER (WHERE NOT cancelled), 0) AS sales_amount,
            COALESCE(SUM(net) FILTER (WHERE NOT cancelled AND amount IS NOT NULL AND cost IS NOT NULL), 0) AS known_sales,
            COALESCE(SUM(cost) FILTER (WHERE NOT cancelled AND amount IS NOT NULL AND cost IS NOT NULL), 0) AS known_cost,
            COUNT(*) FILTER (WHERE NOT cancelled AND amount IS NULL) AS unpriced,
            COUNT(*) FILTER (WHERE NOT cancelled AND amount IS NOT NULL AND cost IS NULL) AS unknown_cost,
            COUNT(*) FILTER (WHERE cancelled) AS cancelled_count,
            COUNT(*) FILTER (WHERE NOT cancelled AND below_usual) AS below_usual_count,
            COUNT(*) FILTER (WHERE NOT cancelled AND amount IS NOT NULL AND cost IS NOT NULL AND amount < cost) AS below_cost_count,
            COALESCE(SUM(quantity) FILTER (WHERE NOT cancelled), 0) AS quantity,
            COALESCE(SUM(amount) FILTER (WHERE NOT cancelled AND payment = 'CASH'), 0) AS cash_amount,
            COUNT(DISTINCT sale_id) FILTER (WHERE NOT cancelled AND payment = 'CASH') AS cash_sales,
            COALESCE(SUM(amount) FILTER (WHERE NOT cancelled AND payment = 'TRANSFER'), 0) AS transfer_amount,
            COUNT(DISTINCT sale_id) FILTER (WHERE NOT cancelled AND payment = 'TRANSFER') AS transfer_sales,
            COALESCE(SUM(amount) FILTER (WHERE NOT cancelled AND payment = 'CARD'), 0) AS card_amount,
            COUNT(DISTINCT sale_id) FILTER (WHERE NOT cancelled AND payment = 'CARD') AS card_sales,
            COALESCE(SUM(amount) FILTER (WHERE NOT cancelled AND payment IS NULL), 0) AS unrecorded_amount,
            COUNT(DISTINCT sale_id) FILTER (WHERE NOT cancelled AND payment IS NULL) AS unrecorded_sales""";

    private static String groupQuery(String grouping, Filters filters) {
        String cte = linesCte(filters);
        return switch (grouping) {
            // Who recorded it and what was in it - the list a shopkeeper reads at closing time.
            case "sale" -> cte + """
                    SELECT l.sale_id::text AS key,
                           MAX(COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), u.username)) AS label,
                           NULL AS unit, MIN(l.occurred_at) AS occurred_at,
                           STRING_AGG(DISTINCT p.name, ', ') AS detail, MAX(b.name) AS branch,
                           MAX(l.payment) AS payment,
                           (SELECT pa.bank_name FROM payment_accounts pa WHERE pa.id = MAX(CAST(l.account_id AS text))::uuid) AS account_name,
                           sx.cancel_state, sx.cancel_reason,
                           COALESCE(NULLIF(TRIM(CONCAT(cd.first_name, ' ', cd.last_name)), ''), cd.username) AS cancel_decided_name,
                           COALESCE(NULLIF(TRIM(CONCAT(cr.first_name, ' ', cr.last_name)), ''), cr.username) AS cancel_requested_name,
                           (SELECT SUM(sc.amount) FROM sale_charges sc WHERE sc.sale_id = l.sale_id AND NOT sc.included) AS on_top,
                           (SELECT SUM(sc.amount) FROM sale_charges sc WHERE sc.sale_id = l.sale_id AND sc.included) AS in_prices,
                    """ + AGGREGATES + """

                    FROM lines l LEFT JOIN users u ON u.id = l.created_by JOIN products p ON p.id = l.product_id
                    LEFT JOIN branches b ON b.id = l.branch_id
                    LEFT JOIN sales sx ON sx.id = l.sale_id AND sx.client_id = :clientId
                    LEFT JOIN users cd ON cd.id = sx.cancel_decided_by
                    LEFT JOIN users cr ON cr.id = sx.cancel_requested_by
                    GROUP BY l.sale_id, sx.id, cd.id, cr.id ORDER BY MIN(l.occurred_at) DESC, l.sale_id""";
            case "branch" -> cte + """
                    SELECT l.branch_id::text AS key, b.name AS label, NULL AS unit, NULL::timestamptz AS occurred_at,
                    """ + AGGREGATES + """

                    FROM lines l JOIN branches b ON b.id = l.branch_id
                    GROUP BY l.branch_id, b.name
                    ORDER BY COALESCE(SUM(l.amount) FILTER (WHERE NOT l.cancelled), 0) DESC, b.name""";
            case "product" -> cte + """
                    SELECT l.product_id::text AS key, p.name AS label, p.unit_of_measure AS unit, NULL::timestamptz AS occurred_at,
                    """ + AGGREGATES + """

                    FROM lines l JOIN products p ON p.id = l.product_id
                    GROUP BY l.product_id, p.name, p.unit_of_measure
                    ORDER BY COALESCE(SUM(l.amount) FILTER (WHERE NOT l.cancelled), 0) DESC, p.name""";
            case "day" -> cte + """
                    SELECT (occurred_at AT TIME ZONE 'Africa/Lagos')::date::text AS key, NULL AS label, NULL AS unit,
                           NULL::timestamptz AS occurred_at,
                    """ + AGGREGATES + """

                    FROM lines GROUP BY (occurred_at AT TIME ZONE 'Africa/Lagos')::date ORDER BY 1""";
            // The dashboard's chart of a day: "2026-12-31T13" is 1pm to 2pm in Lagos.
            case "hour" -> cte + """
                    SELECT to_char(occurred_at AT TIME ZONE 'Africa/Lagos', 'YYYY-MM-DD"T"HH24') AS key, NULL AS label, NULL AS unit,
                           NULL::timestamptz AS occurred_at,
                    """ + AGGREGATES + """

                    FROM lines GROUP BY 1 ORDER BY 1""";
            case "user" -> cte + """
                    SELECT l.created_by::text AS key,
                           COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), u.username) AS label,
                           NULL AS unit, NULL::timestamptz AS occurred_at,
                    """ + AGGREGATES + """

                    FROM lines l LEFT JOIN users u ON u.id = l.created_by
                    GROUP BY l.created_by, u.first_name, u.last_name, u.username
                    ORDER BY COALESCE(SUM(l.amount) FILTER (WHERE NOT l.cancelled), 0) DESC""";
            case "category" -> cte + """
                    SELECT p.company_category_id::text AS key, COALESCE(cc.name, 'No category') AS label,
                           NULL AS unit, NULL::timestamptz AS occurred_at,
                    """ + AGGREGATES + """

                    FROM lines l JOIN products p ON p.id = l.product_id
                    LEFT JOIN company_categories cc ON cc.id = p.company_category_id
                    GROUP BY p.company_category_id, cc.name
                    ORDER BY COALESCE(SUM(l.amount) FILTER (WHERE NOT l.cancelled), 0) DESC""";
            default -> throw new IllegalArgumentException(grouping);
        };
    }

    private static MapSqlParameterSource params(UUID clientId, OffsetDateTime[] range, Filters filters) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("clientId", clientId)
                .addValue("from", range[0])
                .addValue("to", range[1]);
        if (filters.productId() != null) {
            params.addValue("productId", filters.productId());
        }
        if (filters.userId() != null) {
            params.addValue("userId", filters.userId());
        }
        if (filters.branchIds() != null) {
            params.addValue("branchIds", filters.branchIds().isEmpty() ? List.of(new UUID(0, 0)) : filters.branchIds());
        }
        com.procurepal_services.stock_bridge_api.branch.AreaScope.bind(filters.areas(), params);
        return params;
    }

    private static SalesReportRow row(String grouping, ResultSet rs, boolean namesBranches, boolean wholeSales) throws SQLException {
        String key = rs.getString("key");
        String label = rs.getString("label");
        if ("day".equals(grouping) || "hour".equals(grouping)) {
            label = key;
        }
        Timestamp occurred = rs.getTimestamp("occurred_at");
        return new SalesReportRow(
                key,
                label,
                "product".equals(grouping) ? rs.getBigDecimal("quantity") : null,
                rs.getString("unit"),
                occurred == null ? null : occurred.toInstant().atOffset(ZoneOffset.UTC),
                totals(rs),
                "sale".equals(grouping) ? rs.getString("detail") : null,
                "sale".equals(grouping) && namesBranches ? rs.getString("branch") : null,
                "sale".equals(grouping) ? rs.getString("payment") : null,
                "sale".equals(grouping) ? rs.getString("cancel_state") : null,
                "sale".equals(grouping) ? rs.getString("cancel_reason") : null,
                "sale".equals(grouping) ? rs.getString("cancel_decided_name") : null,
                "sale".equals(grouping) ? rs.getString("cancel_requested_name") : null,
                "sale".equals(grouping) ? rs.getString("account_name") : null,
                "sale".equals(grouping) && wholeSales ? onTop(rs.getBigDecimal("on_top")) : null,
                "sale".equals(grouping) && wholeSales ? onTop(rs.getBigDecimal("in_prices")) : null);
    }

    private static BigDecimal onTop(BigDecimal amount) {
        return amount == null || amount.signum() <= 0 ? null : money(amount);
    }

    private static SalesTotals totals(ResultSet rs) throws SQLException {
        BigDecimal knownSales = money(rs.getBigDecimal("known_sales"));
        BigDecimal knownCost = money(rs.getBigDecimal("known_cost"));
        BigDecimal profit = knownSales.subtract(knownCost);
        return new SalesTotals(
                rs.getLong("sale_count"),
                rs.getLong("line_count"),
                money(rs.getBigDecimal("sales_amount")),
                knownSales,
                knownCost,
                profit,
                knownSales.signum() == 0 ? null : profit.divide(knownSales, 4, RoundingMode.HALF_UP),
                rs.getLong("unpriced"),
                rs.getLong("unknown_cost"),
                rs.getLong("cancelled_count"),
                rs.getLong("below_usual_count"),
                rs.getLong("below_cost_count"),
                new SalesTotals.ByPayment(
                        money(rs.getBigDecimal("cash_amount")), rs.getLong("cash_sales"),
                        money(rs.getBigDecimal("transfer_amount")), rs.getLong("transfer_sales"),
                        money(rs.getBigDecimal("card_amount")), rs.getLong("card_sales"),
                        money(rs.getBigDecimal("unrecorded_amount")), rs.getLong("unrecorded_sales")));
    }

    private static BigDecimal money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }
}
