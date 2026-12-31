package com.procurepal_services.stock_bridge_api.expense;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;

/** What an expense pays for (V126), and so how much of it counts in a stretch of days. */
public enum ExpenseCovers {
    /** Counts on the day it was paid. */
    ONCE,
    /** Counts on the day it was paid, and is asked for again each month. */
    MONTHLY,
    /** Shared over 12 months from the month it was paid, so one month doesn't carry a year's rent. */
    YEAR;

    private static final BigDecimal MONTHS = BigDecimal.valueOf(12);

    /** How much of it counts from {@code from} up to, not including, {@code until}. */
    BigDecimal counted(BigDecimal amount, LocalDate paidOn, LocalDate from, LocalDate until) {
        if (this != YEAR) {
            return paidOn.isBefore(from) || !paidOn.isBefore(until) ? BigDecimal.ZERO : amount;
        }
        // Each end's running total, taken from the other: side-by-side stretches always add up to the whole amount.
        return upTo(amount, paidOn, until).subtract(upTo(amount, paidOn, from));
    }

    /** What has counted before {@code day}: a twelfth for each whole month, and part of one by its days. */
    private static BigDecimal upTo(BigDecimal amount, LocalDate paidOn, LocalDate day) {
        LocalDate start = paidOn.withDayOfMonth(1);
        if (!day.isAfter(start)) {
            return BigDecimal.ZERO;
        }
        if (!day.isBefore(start.plusMonths(12))) {
            return amount;
        }
        YearMonth month = YearMonth.from(day);
        BigDecimal months = BigDecimal.valueOf(ChronoUnit.MONTHS.between(start, day.withDayOfMonth(1)))
                .add(BigDecimal.valueOf(day.getDayOfMonth() - 1L)
                        .divide(BigDecimal.valueOf(month.lengthOfMonth()), 10, RoundingMode.HALF_UP));
        return amount.multiply(months).divide(MONTHS, 2, RoundingMode.HALF_UP);
    }
}
