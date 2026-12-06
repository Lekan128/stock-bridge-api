package com.procurepal_services.stock_bridge_api.demo.visitor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * "Things to try" (TRY_THE_DEMO_PLAN.md, version 5): for the person the visitor is using the demo as, which of their
 * tasks are done. The visitor does every step in the app; this only looks at the demo's data, so a task done another
 * way, or before the guide was opened, counts too. Each task is built on something the fill left waiting (an order for
 * approval, a delivery due, a transfer on the way, a request); {@code ref} names it, for the guide's "Show me".
 *
 * <p>The words and the steps are the page's; the server says only what's done. Reads only, and only inside the
 * caller's own visitor demo in use.
 */
@Service
@RequiredArgsConstructor
public class VisitorDemoTour {

    /**
     * One task: its id (the page holds its words), whether it's done, and the thing it's about, if any. For sending
     * stock, {@code ref} is the branch it goes to and {@code from} the branch it comes from.
     */
    public record Task(String id, boolean done, UUID ref, UUID from) {

        Task(String id, boolean done, UUID ref) {
            this(id, done, ref, null);
        }
    }

    /** {@code person}: "owner" or the sample person's username; {@code kind}: RESTAURANT or SHOP. */
    public record Tour(String kind, String person, List<Task> tasks) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public Tour tour(UUID clientId, UUID userId) {
        MapSqlParameterSource params = new MapSqlParameterSource("clientId", clientId).addValue("userId", userId);
        List<Map<String, Object>> demo = jdbc.queryForList("""
                SELECT d.kind, d.claimed_at, u.username, u.is_root
                FROM visitor_demos d
                JOIN clients c ON c.id = d.client_id AND c.is_visitor_demo
                JOIN users u ON u.client_id = d.client_id AND u.id = :userId
                WHERE d.client_id = :clientId AND d.state = 'IN_USE'
                """, params);
        if (demo.isEmpty()) {
            throw new VisitorDemoService.DemoRefusedException(HttpStatus.FORBIDDEN, "This is only for a demo.");
        }
        Map<String, Object> row = demo.getFirst();
        String kind = (String) row.get("kind");
        String person = Boolean.TRUE.equals(row.get("is_root")) ? "owner" : (String) row.get("username");
        // When the demo was opened: what's done since then counts. Passed back as it came (a timestamp).
        params.addValue("since", row.get("claimed_at"));
        Checks checks = new Checks(params);

        List<Task> tasks = new ArrayList<>();
        if ("SHOP".equals(kind)) {
            switch (person) {
                case "owner" -> {
                    tasks.add(checks.approved("shop.owner.approve", "funmi.adebayo"));
                    tasks.add(checks.sold("shop.owner.sell", null, null));
                    tasks.add(checks.sentTransfer("shop.owner.send", "Surulere", "Yaba"));
                }
                case "chidi.eze" -> {
                    tasks.add(checks.received("shop.chidi.receive", "Surulere", true));
                    tasks.add(checks.requestDone("shop.chidi.request"));
                }
                case "funmi.adebayo" -> {
                    tasks.add(checks.transferReceived("shop.funmi.receive"));
                    tasks.add(checks.ordered("shop.funmi.order"));
                }
                case "ngozi.obi" -> {
                    tasks.add(checks.sold("shop.ngozi.sell", userId, null));
                    // Looking at the day's sales: the page ticks it when it opens.
                    tasks.add(new Task("shop.ngozi.today", false, null));
                }
                default -> {
                    // Someone the visitor added: no list.
                }
            }
        } else {
            switch (person) {
                case "owner" -> {
                    tasks.add(checks.approved("restaurant.owner.approve", "bisi.adeyemi"));
                    tasks.add(checks.sold("restaurant.owner.sell", null, "DM-MENU-JOLLOF"));
                    tasks.add(checks.received("restaurant.owner.receive", "Ikeja GRA", false));
                }
                case "bisi.adeyemi" -> {
                    tasks.add(checks.ticketReady("restaurant.bisi.ready"));
                    tasks.add(checks.ordered("restaurant.bisi.order"));
                }
                case "emeka.okafor" -> {
                    tasks.add(checks.requestDone("restaurant.emeka.request"));
                    tasks.add(checks.counted("restaurant.emeka.count"));
                }
                case "halima.musa" -> {
                    tasks.add(checks.transferReceived("restaurant.halima.receive"));
                    tasks.add(checks.received("restaurant.halima.receive-order", "Ikeja GRA", false));
                }
                case "tunde.bello" -> {
                    tasks.add(checks.sentToKitchen("restaurant.tunde.send"));
                    tasks.add(checks.paid("restaurant.tunde.pay"));
                }
                default -> {
                    // As above.
                }
            }
        }
        return new Tour(kind, person, tasks);
    }

    /** The checks, each scoped to the caller's demo ({@code :clientId}) and, where it matters, since it was opened. */
    private final class Checks {

        private final MapSqlParameterSource params;

        Checks(MapSqlParameterSource params) {
            this.params = params;
        }

        /** The order the fill left waiting for approval, asked by {@code asker}: done once it's approved. */
        Task approved(String id, String asker) {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT e.id, (e.approval = 'APPROVED' OR e.status <> 'OPEN') AS done
                    FROM expected_deliveries e JOIN users u ON u.id = e.created_by
                    WHERE e.client_id = :clientId AND u.username = :asker AND e.approval_asked_at IS NOT NULL
                      AND e.created_at < :since
                    ORDER BY e.approval_asked_at DESC LIMIT 1
                    """, new MapSqlParameterSource(params.getValues()).addValue("asker", asker));
            return task(id, rows);
        }

        /**
         * An order sent before the demo opened, to {@code branch}: the latest due ({@code latest}, "due today") or the
         * earliest (the late one). Done once anything of it is recorded as arrived.
         */
        Task received(String id, String branch, boolean latest) {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT e.id,
                           (e.status = 'RECEIVED' OR EXISTS (SELECT 1 FROM expected_delivery_lines l
                               WHERE l.expected_delivery_id = e.id AND l.received_quantity > 0)) AS done
                    FROM expected_deliveries e JOIN branches b ON b.id = e.branch_id
                    WHERE e.client_id = :clientId AND b.name = :branch AND e.sent_at IS NOT NULL
                      AND e.approval_asked_at IS NULL AND e.created_at < :since AND e.status <> 'CANCELLED'
                    ORDER BY e.expected_date %s, e.created_at DESC LIMIT 1
                    """.formatted(latest ? "DESC" : "ASC"),
                    new MapSqlParameterSource(params.getValues()).addValue("branch", branch));
            return task(id, rows);
        }

        /** The transfer the fill left on the way: done once it's received, all or part. */
        Task transferReceived(String id) {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT t.id, t.status NOT IN ('ON_THE_WAY', 'CANCELLED') AS done
                    FROM stock_transfers t
                    WHERE t.client_id = :clientId AND t.created_at < :since
                    ORDER BY t.sent_at DESC NULLS LAST LIMIT 1
                    """, params);
            return task(id, rows);
        }

        /** The request the fill left open (the kitchen's, or the shop floor's): done once it's moved. */
        Task requestDone(String id) {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT r.id, r.status = 'DONE' AS done
                    FROM stock_requests r
                    WHERE r.client_id = :clientId AND r.created_at < :since
                    ORDER BY r.asked_at DESC LIMIT 1
                    """, params);
            return task(id, rows);
        }

        /** A sale since the demo opened, not cancelled: by {@code by} if given, with {@code sku} in it if given. */
        Task sold(String id, UUID by, String sku) {
            String sql = """
                    SELECT EXISTS (SELECT 1 FROM sales s
                        WHERE s.client_id = :clientId AND s.created_at >= :since AND s.cancel_state IS NULL
                          %s %s)
                    """.formatted(
                    by == null ? "" : "AND s.recorded_by = :by",
                    sku == null ? "" : """
                            AND EXISTS (SELECT 1 FROM stock_movements m JOIN products p ON p.id = m.product_id
                                WHERE m.sale_id = s.id AND p.sku = :sku)""");
            return exists(id, sql, new MapSqlParameterSource(params.getValues()).addValue("by", by).addValue("sku", sku));
        }

        /** A transfer sent since the demo opened; "Show me" opens Send stock from one branch to the other. */
        Task sentTransfer(String id, String fromBranch, String toBranch) {
            boolean done = exists(id, """
                    SELECT EXISTS (SELECT 1 FROM stock_transfers t
                        WHERE t.client_id = :clientId AND t.created_at >= :since AND t.status <> 'CANCELLED')
                    """, params).done();
            return new Task(id, done, branch(toBranch), branch(fromBranch));
        }

        private UUID branch(String name) {
            return jdbc.queryForList("SELECT id FROM branches WHERE client_id = :clientId AND name = :name",
                    new MapSqlParameterSource(params.getValues()).addValue("name", name), UUID.class)
                    .stream().findFirst().orElse(null);
        }

        /** A purchase order this person made since the demo opened. */
        Task ordered(String id) {
            return exists(id, """
                    SELECT EXISTS (SELECT 1 FROM expected_deliveries e
                        WHERE e.client_id = :clientId AND e.created_at >= :since AND e.created_by = :userId)
                    """, params);
        }

        /** A kitchen or bar ticket marked ready since the demo opened. */
        Task ticketReady(String id) {
            return exists(id, """
                    SELECT EXISTS (SELECT 1 FROM tickets t
                        WHERE t.client_id = :clientId AND t.ready_at >= :since)
                    """, params);
        }

        /** A count recorded since the demo opened. */
        Task counted(String id) {
            return exists(id, """
                    SELECT EXISTS (SELECT 1 FROM stock_movements m
                        WHERE m.client_id = :clientId AND m.created_at >= :since AND m.is_count)
                    """, params);
        }

        /** Something this person sent to the kitchen or bar since the demo opened. */
        Task sentToKitchen(String id) {
            return exists(id, """
                    SELECT EXISTS (SELECT 1 FROM tickets t
                        WHERE t.client_id = :clientId AND t.created_at >= :since AND t.created_by = :userId)
                    """, params);
        }

        /** A table's bill (or part of it) this person took payment for since the demo opened. */
        Task paid(String id) {
            return exists(id, """
                    SELECT EXISTS (SELECT 1 FROM bill_payments p
                        WHERE p.client_id = :clientId AND p.paid_at >= :since AND p.paid_by = :userId)
                    """, params);
        }

        private Task exists(String id, String sql, MapSqlParameterSource source) {
            return new Task(id, Boolean.TRUE.equals(jdbc.queryForObject(sql, source, Boolean.class)), null);
        }

        /** No such thing left in this demo: the task can't be offered as it is, so it counts as done. */
        private Task task(String id, List<Map<String, Object>> rows) {
            if (rows.isEmpty()) {
                return new Task(id, true, null);
            }
            return new Task(id, Boolean.TRUE.equals(rows.getFirst().get("done")), (UUID) rows.getFirst().get("id"));
        }
    }
}
