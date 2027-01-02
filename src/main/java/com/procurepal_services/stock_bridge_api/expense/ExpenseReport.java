package com.procurepal_services.stock_bridge_api.expense;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The Expenses page (V126): what was spent over some days, and the profit after it.
 *
 * @param profit absent for someone who doesn't see profit, and at a company that doesn't record sales.
 * @param total what these days' expenses come to.
 * @param due monthly expenses not yet added this month, to add with one tap.
 * @param wholeCompanyLeftOut at one branch, what the whole company's own expenses came to: not counted here.
 * @param months what each of the last six months came to, oldest first, ending with the month the days end in.
 * @param truncated more expenses than are listed; the totals cover them all.
 */
public record ExpenseReport(Profit profit, BigDecimal total, List<KindTotal> byKind, List<Item> items, List<Item> due,
        BigDecimal wholeCompanyLeftOut, List<MonthTotal> months, boolean truncated) {

    /**
     * {@code profit = sales - cost - stockUsed - expenses}, over sales with both a price and a cost.
     *
     * @param stockUsed stock used, spoilt, lost or found short in a count, at cost - not what a sold plate took, which is
     *     in that plate's cost already.
     * @param margin profit as a share of sales; absent with no sales.
     * @param unpricedSales sale lines left out for having no price, and {@code noCostSales} for having no cost.
     * @param stockUsedNoCost stock used whose cost isn't known, so not taken off.
     * @param roughCost some items sold have a typed rough cost while stock was used too: the same food may count twice.
     */
    public record Profit(BigDecimal sales, BigDecimal cost, BigDecimal stockUsed, BigDecimal expenses, BigDecimal profit,
            BigDecimal margin, long unpricedSales, long noCostSales, long stockUsedNoCost, boolean roughCost) {
    }

    /** @param month "2026-12"; a month not over yet counts up to today. */
    public record MonthTotal(String month, BigDecimal amount) {
    }

    public record KindTotal(ExpenseKind kind, String label, BigDecimal amount) {
    }

    /**
     * One expense.
     *
     * @param fromTill taken out of a drawer as "A cost": only its kind can be changed here.
     * @param amount what was paid; {@code counted} is how much of it falls in these days.
     * @param branchId absent for the whole company's.
     */
    public record Item(UUID id, boolean fromTill, ExpenseKind kind, String label, String note, BigDecimal amount,
            BigDecimal counted, LocalDate paidOn, ExpenseCovers covers, UUID branchId, String branchName, String addedBy) {
    }
}
