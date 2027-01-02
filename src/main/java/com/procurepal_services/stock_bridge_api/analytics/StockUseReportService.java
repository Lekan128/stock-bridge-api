package com.procurepal_services.stock_bridge_api.analytics;

import com.procurepal_services.stock_bridge_api.branch.AreaScope;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What came in and what was used, both at cost (owner, 2027-01-01): the dashboard of a company that doesn't record
 * sales. {@code /summary} values a stock-out at the price typed on it, which something used never has.
 *
 * <p>Used is every stock-out that stands, except a sale and stock sent back to its supplier. Undone ones, moves between
 * branches and counts are in neither figure.
 */
@Service
@RequiredArgsConstructor
public class StockUseReportService {

    private static final int TOP = 5;

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param cameInNoCost deliveries with no price, and {@code usedNoCost} stock-outs with no cost: left out of the money.
     * @param days only days something came in or was used, by the Lagos calendar.
     * @param mostUsed by what it cost, the most first.
     */
    public record Report(BigDecimal cameIn, BigDecimal used, long cameInNoCost, long usedNoCost, List<Day> days, List<Used> mostUsed) {
    }

    public record Day(String day, BigDecimal cameIn, BigDecimal used) {
    }

    public record Used(UUID productId, String name, BigDecimal cost) {
    }

    @Transactional(readOnly = true)
    public Report report(UUID clientId, OffsetDateTime from, OffsetDateTime to, Collection<UUID> branchIds, AreaScope areas) {
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("from must be before to");
        }
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("clientId", clientId)
                .addValue("from", from).addValue("to", to)
                .addValue("branchIds", branchIds.isEmpty() ? List.of(new UUID(0, 0)) : branchIds);
        AreaScope.bind(areas, params);
        String moved = """
                WITH moved AS (
                    SELECT o.product_id, o.occurred_at, o.movement_type = 'IN' AS came_in,
                           CASE WHEN o.movement_type = 'IN' THEN o.quantity * o.unit_price_at_time ELSE o.cost_amount END AS cost
                    FROM stock_movements o
                    WHERE o.client_id = :clientId AND o.branch_id IN (:branchIds)
                      AND o.occurred_at >= :from AND o.occurred_at < :to
                      AND (o.movement_type = 'IN'
                           OR (o.movement_type = 'OUT' AND o.sale_id IS NULL AND o.out_reason IS DISTINCT FROM 'RETURNED_TO_SUPPLIER'))
                      AND NOT EXISTS (SELECT 1 FROM stock_movements r WHERE r.reverses_movement_id = o.id)
                """ + AreaScope.sql(areas, "o.") + ")\n";
        List<Day> days = jdbc.query(moved + """
                SELECT to_char(occurred_at AT TIME ZONE 'Africa/Lagos', 'YYYY-MM-DD') AS day,
                       COALESCE(SUM(cost) FILTER (WHERE came_in), 0) AS came_in,
                       COALESCE(SUM(cost) FILTER (WHERE NOT came_in), 0) AS used
                FROM moved GROUP BY 1 ORDER BY 1
                """, params, (rs, n) -> new Day(rs.getString("day"), money(rs.getBigDecimal("came_in")), money(rs.getBigDecimal("used"))));
        List<Used> mostUsed = jdbc.query(moved + """
                SELECT m.product_id, p.name, SUM(m.cost) AS cost FROM moved m JOIN products p ON p.id = m.product_id
                WHERE NOT m.came_in GROUP BY m.product_id, p.name HAVING SUM(m.cost) > 0 ORDER BY 3 DESC, p.name LIMIT
                """ + " " + TOP, params,
                (rs, n) -> new Used(rs.getObject("product_id", UUID.class), rs.getString("name"), money(rs.getBigDecimal("cost"))));
        long[] noCost = jdbc.queryForObject(moved + """
                SELECT COUNT(*) FILTER (WHERE came_in AND cost IS NULL) AS came_in, COUNT(*) FILTER (WHERE NOT came_in AND cost IS NULL) AS used
                FROM moved
                """, params, (rs, n) -> new long[] {rs.getLong("came_in"), rs.getLong("used")});
        return new Report(
                days.stream().map(Day::cameIn).reduce(BigDecimal.ZERO, BigDecimal::add),
                days.stream().map(Day::used).reduce(BigDecimal.ZERO, BigDecimal::add),
                noCost[0], noCost[1], days, mostUsed);
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }
}
