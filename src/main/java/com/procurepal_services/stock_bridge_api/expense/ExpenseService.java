package com.procurepal_services.stock_bridge_api.expense;

import com.procurepal_services.stock_bridge_api.branch.BranchAccessService;
import com.procurepal_services.stock_bridge_api.branch.BranchStockService;
import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.product.MadeWithException;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.selling.SalesReportService;
import com.procurepal_services.stock_bridge_api.selling.dto.SalesTotals;
import com.procurepal_services.stock_bridge_api.settlement.PayoutCadence;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Expenses and the profit after them (V126; owner, 2026-12-31).
 *
 * <ul>
 *   <li>Goods bought to sell are never an expense: their cost comes off as they sell, from the Sales report.</li>
 *   <li>A cost taken out of a drawer is one already, read from {@code cash_money_out}, so nobody types it twice.</li>
 *   <li>A year's rent counts a twelfth a month (see {@link ExpenseCovers}).</li>
 *   <li>At one branch, only that branch's: the whole company's own are said apart, never shared out by a guess.</li>
 *   <li>Someone who adds expenses but doesn't see profit sees only the ones they added.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class ExpenseService {

    static final int MAX_ITEMS = 500;
    private static final int MONTHS_SHOWN = 6;

    private static final String ADDED = """
            SELECT e.*, b.name AS branch_name, COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), u.username) AS added_by
            FROM expenses e LEFT JOIN branches b ON b.id = e.branch_id LEFT JOIN users u ON u.id = e.created_by
            WHERE e.client_id = :clientId AND e.removed_at IS NULL
              AND (CAST(:onlyBy AS uuid) IS NULL OR e.created_by = :onlyBy)
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final BranchAccessService branchAccessService;
    private final BranchStockService branchStockService;
    private final SalesReportService salesReportService;
    private final ClientRepository clientRepository;

    /** The days asked for: the moments sales are read over, and the same days for expenses, which have no time. */
    public record Days(OffsetDateTime from, OffsetDateTime to, LocalDate firstDay, LocalDate lastDay) {}

    /** @param id made on the device, so a save sent twice is one expense. Null: made here. */
    public record Entry(UUID id, BigDecimal amount, ExpenseKind kind, LocalDate paidOn, ExpenseCovers covers, UUID branchId,
            Boolean wholeCompany, String note) {}

    @Transactional(readOnly = true)
    public ExpenseReport report(UUID clientId, UUID userId, boolean seesProfit, Days days, UUID branchId) {
        List<UUID> branches = branchAccessService.reportScope(userId, branchId);
        boolean whole = branchId == null && seesEveryBranch(clientId, branches);
        LocalDate until = days.lastDay().plusDays(1);
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("clientId", clientId)
                .addValue("onlyBy", seesProfit ? null : userId)
                .addValue("branchIds", branches.isEmpty() ? List.of(new UUID(0, 0)) : branches)
                .addValue("firstDay", days.firstDay()).addValue("until", until)
                .addValue("from", days.from()).addValue("to", days.to());

        List<ExpenseReport.Item> all = new ArrayList<>();
        BigDecimal leftOut = BigDecimal.ZERO;
        for (ExpenseReport.Item item : jdbc.query(ADDED + """
                  AND (e.branch_id IS NULL OR e.branch_id IN (:branchIds))
                  AND e.paid_on < :until
                  AND (e.paid_on >= :firstDay
                       OR (e.covers = 'YEAR' AND date_trunc('month', e.paid_on) + INTERVAL '12 months' > CAST(:firstDay AS date)))
                """, params, (rs, n) -> added(rs, days.firstDay(), until))) {
            if (item.branchId() != null || whole || !seesProfit) {
                all.add(item);
            } else {
                leftOut = leftOut.add(item.counted());
            }
        }
        if (seesProfit) {
            all.addAll(jdbc.query("""
                    SELECT m.id, m.amount, m.note, m.expense_kind, m.created_at, d.branch_id, b.name AS branch_name,
                           COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), u.username) AS added_by
                    FROM cash_money_out m JOIN cash_days d ON d.id = m.cash_day_id
                    LEFT JOIN branches b ON b.id = d.branch_id LEFT JOIN users u ON u.id = m.created_by
                    WHERE m.client_id = :clientId AND m.kind = 'COST' AND d.branch_id IN (:branchIds)
                      AND m.created_at >= :from AND m.created_at < :to
                    """, params, (rs, n) -> fromTill(rs)));
        }
        all.sort(Comparator.comparing(ExpenseReport.Item::paidOn).reversed());

        BigDecimal total = all.stream().map(ExpenseReport.Item::counted).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<ExpenseKind, BigDecimal> kinds = new EnumMap<>(ExpenseKind.class);
        all.forEach(item -> kinds.merge(item.kind(), item.counted(), BigDecimal::add));
        List<ExpenseReport.KindTotal> byKind = kinds.entrySet().stream()
                .map(e -> new ExpenseReport.KindTotal(e.getKey(), e.getKey().label(), e.getValue()))
                .sorted(Comparator.comparing(ExpenseReport.KindTotal::amount).reversed()).toList();

        boolean sells = clientRepository.findById(clientId).map(Client::isSellsStock).orElse(false);
        return new ExpenseReport(
                seesProfit && sells ? profit(clientId, days, branches, params, total) : null,
                total, byKind,
                all.size() > MAX_ITEMS ? List.copyOf(all.subList(0, MAX_ITEMS)) : all,
                due(params, whole || !seesProfit),
                leftOut.signum() > 0 ? leftOut : null,
                months(days.lastDay(), params, whole || !seesProfit, seesProfit),
                all.size() > MAX_ITEMS);
    }

    /** The last six months' totals, by the same rules as the days asked for, so this month's bar is this month's total. */
    private List<ExpenseReport.MonthTotal> months(LocalDate lastDay, MapSqlParameterSource params, boolean wholeCompany, boolean seesProfit) {
        YearMonth last = YearMonth.from(lastDay);
        YearMonth first = last.minusMonths(MONTHS_SHOWN - 1L);
        LocalDate soFar = today().isBefore(lastDay) ? lastDay.plusDays(1) : today().plusDays(1);
        params.addValue("monthsFrom", first.atDay(1)).addValue("monthsUntil", last.plusMonths(1).atDay(1))
                .addValue("monthsFromTime", first.atDay(1).atStartOfDay(PayoutCadence.ZONE).toOffsetDateTime())
                .addValue("monthsUntilTime", last.plusMonths(1).atDay(1).atStartOfDay(PayoutCadence.ZONE).toOffsetDateTime())
                .addValue("wholeCompany", wholeCompany);
        Map<YearMonth, BigDecimal> totals = new TreeMap<>();
        for (YearMonth month = first; !month.isAfter(last); month = month.plusMonths(1)) {
            totals.put(month, BigDecimal.ZERO);
        }
        jdbc.query("""
                SELECT e.amount, e.paid_on, e.covers FROM expenses e
                WHERE e.client_id = :clientId AND e.removed_at IS NULL
                  AND (CAST(:onlyBy AS uuid) IS NULL OR e.created_by = :onlyBy)
                  AND (e.branch_id IN (:branchIds) OR (e.branch_id IS NULL AND :wholeCompany))
                  AND e.paid_on < :monthsUntil
                  AND (e.paid_on >= :monthsFrom
                       OR (e.covers = 'YEAR' AND date_trunc('month', e.paid_on) + INTERVAL '12 months' > CAST(:monthsFrom AS date)))
                """, params, rs -> {
            BigDecimal amount = rs.getBigDecimal("amount");
            LocalDate paidOn = rs.getObject("paid_on", LocalDate.class);
            ExpenseCovers covers = ExpenseCovers.valueOf(rs.getString("covers"));
            totals.replaceAll((month, total) -> {
                LocalDate end = month.plusMonths(1).atDay(1);
                return total.add(covers.counted(amount, paidOn, month.atDay(1), soFar.isBefore(end) ? soFar : end));
            });
        });
        if (seesProfit) {
            jdbc.query("""
                    SELECT to_char(m.created_at AT TIME ZONE 'Africa/Lagos', 'YYYY-MM') AS month, SUM(m.amount) AS amount
                    FROM cash_money_out m JOIN cash_days d ON d.id = m.cash_day_id
                    WHERE m.client_id = :clientId AND m.kind = 'COST' AND d.branch_id IN (:branchIds)
                      AND m.created_at >= :monthsFromTime AND m.created_at < :monthsUntilTime
                    GROUP BY 1
                    """, params, rs -> {
                totals.merge(YearMonth.parse(rs.getString("month")), rs.getBigDecimal("amount"), BigDecimal::add);
            });
        }
        return totals.entrySet().stream().map(e -> new ExpenseReport.MonthTotal(e.getKey().toString(), e.getValue())).toList();
    }

    private ExpenseReport.Profit profit(
            UUID clientId, Days days, List<UUID> branches, MapSqlParameterSource params, BigDecimal expenses) {
        SalesTotals sales = salesReportService.totals(clientId, days.from(), days.to(),
                SalesReportService.Filters.NONE.atBranches(branches));
        BigDecimal sold = zero(sales.profitKnownSalesAmount());
        BigDecimal cost = zero(sales.costAmount());
        // What left the shelf and wasn't sold. Left out: what a sold plate took (in the plate's cost), stock sent back to
        // its supplier, and anything undone. A count that found more only makes up for the same product found short:
        // the first count of a new shelf is not profit.
        Object[] used = jdbc.queryForObject("""
                WITH gone AS (
                    SELECT COALESCE(SUM(o.cost_amount), 0) AS cost, COUNT(*) FILTER (WHERE o.cost_amount IS NULL) AS no_cost
                    FROM stock_movements o
                    WHERE o.client_id = :clientId AND o.branch_id IN (:branchIds) AND o.movement_type = 'OUT'
                      AND o.sale_id IS NULL AND o.used_for_movement_id IS NULL
                      AND o.out_reason IS DISTINCT FROM 'RETURNED_TO_SUPPLIER'
                      AND o.occurred_at >= :from AND o.occurred_at < :to
                      AND NOT EXISTS (SELECT 1 FROM stock_movements r WHERE r.reverses_movement_id = o.id)
                ),
                counted AS (
                    SELECT GREATEST(-SUM(m.quantity), 0) AS short, MAX(p.cost_price) AS cost_price
                    FROM stock_movements m JOIN products p ON p.id = m.product_id
                    WHERE m.client_id = :clientId AND m.branch_id IN (:branchIds) AND m.movement_type = 'ADJUSTMENT'
                      AND m.is_count AND m.quantity <> 0
                      AND m.occurred_at >= :from AND m.occurred_at < :to
                      AND NOT EXISTS (SELECT 1 FROM stock_movements r WHERE r.reverses_movement_id = m.id)
                    GROUP BY m.product_id, m.branch_id
                )
                SELECT gone.cost + (SELECT COALESCE(SUM(short * cost_price), 0) FROM counted) AS cost,
                       gone.no_cost + (SELECT COUNT(*) FROM counted WHERE short > 0 AND cost_price IS NULL) AS no_cost,
                       EXISTS (SELECT 1 FROM stock_movements s
                               WHERE s.client_id = :clientId AND s.branch_id IN (:branchIds) AND s.movement_type = 'OUT'
                                 AND s.sale_id IS NOT NULL AND s.cost_basis = 'ESTIMATE'
                                 AND s.occurred_at >= :from AND s.occurred_at < :to
                                 AND NOT EXISTS (SELECT 1 FROM stock_movements i WHERE i.used_for_movement_id = s.id)) AS rough
                FROM gone
                """, params, (rs, n) -> new Object[] {rs.getBigDecimal("cost"), rs.getLong("no_cost"), rs.getBoolean("rough")});
        BigDecimal stockUsed = ((BigDecimal) used[0]).setScale(2, RoundingMode.HALF_UP);
        BigDecimal profit = sold.subtract(cost).subtract(stockUsed).subtract(expenses);
        return new ExpenseReport.Profit(sold, cost, stockUsed, expenses, profit,
                sold.signum() > 0 ? profit.divide(sold, 4, RoundingMode.HALF_UP) : null,
                sales.unpricedLineCount(), sales.unknownCostLineCount(), (Long) used[1],
                (Boolean) used[2] && stockUsed.signum() > 0);
    }

    /** The latest of each monthly expense, where this month's hasn't been added. */
    private List<ExpenseReport.Item> due(MapSqlParameterSource params, boolean wholeCompany) {
        LocalDate month = today().withDayOfMonth(1);
        return jdbc.query("SELECT * FROM (SELECT DISTINCT ON (e.series_id) e.* FROM (" + ADDED + """
                ) e ORDER BY e.series_id, e.paid_on DESC, e.created_at DESC) latest
                WHERE covers = 'MONTHLY' AND paid_on < :month
                  AND (branch_id IN (:branchIds) OR (branch_id IS NULL AND :wholeCompany))
                ORDER BY paid_on, note
                """, params.addValue("month", month).addValue("wholeCompany", wholeCompany),
                (rs, n) -> added(rs, month, month));
    }

    @Transactional
    public void add(UUID clientId, UUID userId, Entry entry) {
        check(entry);
        UUID id = entry.id() == null ? UUID.randomUUID() : entry.id();
        jdbc.update("""
                INSERT INTO expenses (id, client_id, branch_id, kind, amount, paid_on, covers, series_id, note, created_by)
                VALUES (:id, :clientId, :branchId, :kind, :amount, :paidOn, :covers, :id, :note, :userId)
                ON CONFLICT (id) DO NOTHING
                """, values(entry, clientId, userId).addValue("id", id).addValue("branchId", branchFor(clientId, userId, entry)));
    }

    @Transactional
    public void change(UUID clientId, UUID userId, boolean seesProfit, UUID id, Entry entry) {
        requireMine(clientId, userId, seesProfit, id);
        check(entry);
        jdbc.update("""
                UPDATE expenses SET branch_id = :branchId, kind = :kind, amount = :amount, paid_on = :paidOn, covers = :covers,
                    note = :note, updated_by = :userId, updated_at = now()
                WHERE id = :id AND client_id = :clientId
                """, values(entry, clientId, userId).addValue("id", id).addValue("branchId", branchFor(clientId, userId, entry)));
    }

    /** Taken off: kept with who and when, counted nowhere. */
    @Transactional
    public void remove(UUID clientId, UUID userId, boolean seesProfit, UUID id) {
        requireMine(clientId, userId, seesProfit, id);
        jdbc.update("UPDATE expenses SET removed_by = :userId, removed_at = now() WHERE id = :id AND client_id = :clientId",
                ids(clientId, userId, id));
    }

    /** A monthly expense paid again: this month's, dated today. Tapped twice, or on two phones, it is added once. */
    @Transactional
    public void addAgain(UUID clientId, UUID userId, boolean seesProfit, UUID id) {
        Map<String, Object> last = requireMine(clientId, userId, seesProfit, id);
        LocalDate today = today();
        MapSqlParameterSource params = ids(clientId, userId, id).addValue("series", last.get("series_id"))
                .addValue("today", today).addValue("month", today.withDayOfMonth(1)).addValue("next", UUID.randomUUID());
        jdbc.queryForList("SELECT id FROM expenses WHERE id = :series FOR UPDATE", params);
        jdbc.update("""
                INSERT INTO expenses (id, client_id, branch_id, kind, amount, paid_on, covers, series_id, note, created_by)
                SELECT :next, e.client_id, e.branch_id, e.kind, e.amount, :today, e.covers, e.series_id, e.note, :userId
                FROM expenses e
                WHERE e.id = :id AND e.client_id = :clientId AND e.covers = 'MONTHLY'
                  AND NOT EXISTS (SELECT 1 FROM expenses x WHERE x.series_id = :series AND x.removed_at IS NULL AND x.paid_on >= :month)
                """, params);
    }

    /** No longer paid every month: what was added stays, and it isn't asked for again. */
    @Transactional
    public void stopRepeating(UUID clientId, UUID userId, boolean seesProfit, UUID id) {
        requireMine(clientId, userId, seesProfit, id);
        jdbc.update("""
                UPDATE expenses SET covers = 'ONCE', updated_by = :userId, updated_at = now()
                WHERE id = :id AND client_id = :clientId AND covers = 'MONTHLY'
                """, ids(clientId, userId, id));
    }

    /** What a cost out of the drawer was for. Its amount and day are the drawer's, and stay. */
    @Transactional
    public void sayWhatFor(UUID clientId, UUID userId, UUID moneyOutId, ExpenseKind kind) {
        if (kind == null) {
            throw new MadeWithException("Say what it was for.");
        }
        List<UUID> branches = branchAccessService.reportScope(userId, null);
        int changed = branches.isEmpty() ? 0 : jdbc.update("""
                UPDATE cash_money_out m SET expense_kind = :kind FROM cash_days d
                WHERE d.id = m.cash_day_id AND m.id = :id AND m.client_id = :clientId AND m.kind = 'COST' AND d.branch_id IN (:branchIds)
                """, ids(clientId, userId, moneyOutId).addValue("kind", kind.name()).addValue("branchIds", branches));
        if (changed == 0) {
            throw new MadeWithException("That expense isn't there any more.");
        }
    }

    // ---------------------------------------------------------------- the rules

    private static void check(Entry entry) {
        if (entry.amount() == null || entry.amount().signum() <= 0) {
            throw new MadeWithException("Say how much it was.");
        }
        if (entry.amount().precision() - entry.amount().scale() > 12) {
            throw new MadeWithException("That amount is too big.");
        }
        if (entry.kind() == null) {
            throw new MadeWithException("Say what it was for.");
        }
        if (entry.kind() == ExpenseKind.OTHER && (entry.note() == null || entry.note().isBlank())) {
            throw new MadeWithException("Say what it was for in the note.");
        }
        if (entry.note() != null && entry.note().trim().length() > 300) {
            throw new MadeWithException("Keep the note under 300 letters.");
        }
        // A day's room: "today" on a phone east of Lagos is already tomorrow here.
        if (entry.paidOn() == null || entry.paidOn().isAfter(today().plusDays(1))) {
            throw new MadeWithException("Choose the day it was paid, today or earlier.");
        }
    }

    /** One branch, checked; or null for the whole company, which only someone who sees every branch can add to. */
    private UUID branchFor(UUID clientId, UUID userId, Entry entry) {
        if (Boolean.TRUE.equals(entry.wholeCompany()) && branchStockService.isMultiBranch(clientId)) {
            if (!seesEveryBranch(clientId, branchAccessService.viewBranchIds(userId))) {
                throw new MadeWithException("Choose the branch this was for.");
            }
            return null;
        }
        return branchStockService.resolveForWrite(entry.branchId(), userId);
    }

    private boolean seesEveryBranch(UUID clientId, List<UUID> visible) {
        return new HashSet<>(visible).containsAll(branchStockService.allBranchIds(clientId));
    }

    /** The expense, if this person may change it: anyone's at the branches they see, or only their own without profit. */
    private Map<String, Object> requireMine(UUID clientId, UUID userId, boolean seesProfit, UUID id) {
        List<UUID> visible = branchAccessService.viewBranchIds(userId);
        boolean everywhere = seesEveryBranch(clientId, visible);
        return jdbc.queryForList("SELECT * FROM expenses WHERE id = :id AND client_id = :clientId AND removed_at IS NULL",
                        ids(clientId, userId, id)).stream()
                .filter(row -> seesProfit || userId.equals(row.get("created_by")))
                .filter(row -> row.get("branch_id") == null ? everywhere : visible.contains((UUID) row.get("branch_id")))
                .findFirst().orElseThrow(() -> new MadeWithException("That expense isn't there any more."));
    }

    // ---------------------------------------------------------------- rows

    private static ExpenseReport.Item added(ResultSet rs, LocalDate first, LocalDate until) throws SQLException {
        ExpenseKind kind = ExpenseKind.of(rs.getString("kind"));
        ExpenseCovers covers = ExpenseCovers.valueOf(rs.getString("covers"));
        BigDecimal amount = rs.getBigDecimal("amount");
        LocalDate paidOn = rs.getObject("paid_on", LocalDate.class);
        return new ExpenseReport.Item(rs.getObject("id", UUID.class), false, kind, kind.label(), rs.getString("note"), amount,
                covers.counted(amount, paidOn, first, until), paidOn, covers, rs.getObject("branch_id", UUID.class),
                rs.getString("branch_name"), rs.getString("added_by"));
    }

    private static ExpenseReport.Item fromTill(ResultSet rs) throws SQLException {
        ExpenseKind kind = ExpenseKind.of(rs.getString("expense_kind"));
        BigDecimal amount = rs.getBigDecimal("amount");
        LocalDate day = rs.getObject("created_at", OffsetDateTime.class).atZoneSameInstant(PayoutCadence.ZONE).toLocalDate();
        return new ExpenseReport.Item(rs.getObject("id", UUID.class), true, kind, kind.label(), rs.getString("note"), amount,
                amount, day, ExpenseCovers.ONCE, rs.getObject("branch_id", UUID.class), rs.getString("branch_name"),
                rs.getString("added_by"));
    }

    private static MapSqlParameterSource values(Entry entry, UUID clientId, UUID userId) {
        return new MapSqlParameterSource().addValue("clientId", clientId).addValue("userId", userId)
                .addValue("kind", entry.kind().name()).addValue("amount", entry.amount().setScale(2, RoundingMode.HALF_UP))
                .addValue("paidOn", entry.paidOn())
                .addValue("covers", (entry.covers() == null ? ExpenseCovers.ONCE : entry.covers()).name())
                .addValue("note", entry.note() == null || entry.note().isBlank() ? null : entry.note().trim());
    }

    private static MapSqlParameterSource ids(UUID clientId, UUID userId, UUID id) {
        return new MapSqlParameterSource().addValue("clientId", clientId).addValue("userId", userId).addValue("id", id);
    }

    private static LocalDate today() {
        return LocalDate.now(PayoutCadence.ZONE);
    }

    private static BigDecimal zero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
