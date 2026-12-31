package com.procurepal_services.stock_bridge_api.expense;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class ExpenseCoversTest {

    private static final LocalDate PAID = LocalDate.of(2026, 1, 20);

    private static BigDecimal rent(String amount, String from, String until) {
        return ExpenseCovers.YEAR.counted(new BigDecimal(amount), PAID, LocalDate.parse(from), LocalDate.parse(until));
    }

    @Test
    void aYearsRentCountsATwelfthEachMonthFromTheMonthItWasPaid() {
        assertThat(rent("1200000", "2026-01-01", "2026-02-01")).isEqualByComparingTo("100000");
        assertThat(rent("1200000", "2026-12-01", "2027-01-01")).isEqualByComparingTo("100000");
        assertThat(rent("1200000", "2027-01-01", "2027-02-01")).isEqualByComparingTo("0");
        assertThat(rent("1200000", "2025-12-01", "2026-01-01")).isEqualByComparingTo("0");
        // Fifteen days of April's thirty.
        assertThat(rent("1200000", "2026-04-01", "2026-04-16")).isEqualByComparingTo("50000");
    }

    @Test
    void theMonthsOfAnUnevenAmountAddUpToAllOfIt() {
        BigDecimal sum = BigDecimal.ZERO;
        for (LocalDate month = LocalDate.of(2026, 1, 1); month.isBefore(LocalDate.of(2027, 1, 1)); month = month.plusMonths(1)) {
            sum = sum.add(ExpenseCovers.YEAR.counted(new BigDecimal("1000000"), PAID, month, month.plusMonths(1)));
        }
        assertThat(sum).isEqualByComparingTo("1000000");
    }

    @Test
    void anythingElseCountsOnTheDayItWasPaidOnly() {
        BigDecimal amount = new BigDecimal("5000");
        assertThat(ExpenseCovers.ONCE.counted(amount, PAID, PAID, PAID.plusDays(1))).isEqualByComparingTo("5000");
        assertThat(ExpenseCovers.MONTHLY.counted(amount, PAID, PAID.plusDays(1), PAID.plusDays(9))).isEqualByComparingTo("0");
        assertThat(ExpenseCovers.ONCE.counted(amount, PAID, PAID.minusDays(9), PAID)).isEqualByComparingTo("0");
    }
}
