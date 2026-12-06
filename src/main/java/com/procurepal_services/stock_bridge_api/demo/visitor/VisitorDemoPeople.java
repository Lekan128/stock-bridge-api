package com.procurepal_services.stock_bridge_api.demo.visitor;

import com.procurepal_services.stock_bridge_api.auth.AuthService;
import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.User;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.repository.UserRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * "Try it as" (TRY_THE_DEMO_PLAN.md, version 2): inside their own demo a visitor can use the app as any of the demo
 * restaurant's people, to see what each role sees. Demo only: in a real company nobody signs in as someone else.
 * Every call is checked here, on the server: the caller's company must be a visitor demo in use, and the person one
 * of that demo's own sample people.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VisitorDemoPeople {

    /** What each sample person does, by role first (owner, 2026-12-04: the role matters more than the name). */
    private record Sample(String role, String can) {
    }

    /**
     * The sample people (DemoSeeder, DemoShopSeeder), in the order they're offered; the owner is the company's root
     * user. A demo has only its own kind's people, so the two sets share one list.
     */
    private static final Map<String, Sample> SAMPLES = new LinkedHashMap<>();

    static {
        SAMPLES.put("bisi.adeyemi", new Sample("Head chef",
                "Runs the kitchen: takes stock from the store, counts, makes purchase orders that wait for approval."));
        SAMPLES.put("emeka.okafor", new Sample("Storekeeper",
                "Receives deliveries, moves stock to the kitchen and bar, counts, sends purchase orders."));
        SAMPLES.put("halima.musa", new Sample("Storekeeper",
                "The same, at the second branch: sees nothing of the first."));
        SAMPLES.put("tunde.bello", new Sample("Waiter",
                "Takes tables’ orders at the till and sends them to the kitchen and bar. Can’t change prices or see reports."));
        // The demo shop (version 4).
        SAMPLES.put("chidi.eze", new Sample("Storekeeper",
                "Receives deliveries at the warehouse, fills the shop floor, sends stock to Yaba, counts."));
        SAMPLES.put("funmi.adebayo", new Sample("Branch manager",
                "Runs Yaba: receives stock from Surulere, sells, counts. Purchase orders wait for the owner’s approval."));
        SAMPLES.put("ngozi.obi", new Sample("Cashier",
                "Sells at the till. Can’t change prices or see reports."));
    }

    private static final String OWNER_CAN = "Sees and changes everything: prices, staff, reports and settings.";

    /**
     * One of the demo's people.
     *
     * @param where   "All branches" for the owner, else the branches they work at
     * @param current the person the visitor is using the app as now
     */
    public record Person(UUID userId, String role, String where, String can, String name, boolean current) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AuthService authService;
    private final ClientRepository clientRepository;
    private final UserRepository userRepository;

    /** The demo's people, owner first. Refused outside a visitor demo in use. */
    public List<Person> people(UUID clientId, UUID currentUserId) {
        requireOwnDemo(clientId);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT u.id, u.username, u.is_root, u.first_name, u.last_name,
                       (SELECT string_agg(b.name, ', ' ORDER BY b.name)
                        FROM user_branches ub JOIN branches b ON b.id = ub.branch_id
                        WHERE ub.user_id = u.id) AS branches
                FROM users u
                WHERE u.client_id = :clientId AND u.is_active
                  AND (u.is_root OR u.username IN (:samples))
                """, new MapSqlParameterSource("clientId", clientId).addValue("samples", SAMPLES.keySet()));
        List<Person> people = new ArrayList<>();
        rows.stream().filter(row -> Boolean.TRUE.equals(row.get("is_root"))).findFirst().ifPresent(owner ->
                people.add(person(owner, "Owner", "All branches", OWNER_CAN, currentUserId)));
        for (Map.Entry<String, Sample> sample : SAMPLES.entrySet()) {
            rows.stream()
                    .filter(row -> !Boolean.TRUE.equals(row.get("is_root")) && sample.getKey().equals(row.get("username")))
                    .findFirst()
                    .ifPresent(row -> people.add(person(row, sample.getValue().role(), (String) row.get("branches"),
                            sample.getValue().can(), currentUserId)));
        }
        return people;
    }

    /** Signs the visitor in as one of their demo's people, with no password. */
    public TenantLoginResponse switchTo(UUID clientId, UUID currentUserId, UUID userId) {
        boolean known = people(clientId, currentUserId).stream().anyMatch(person -> person.userId().equals(userId));
        if (!known) {
            throw new VisitorDemoService.DemoRefusedException(HttpStatus.FORBIDDEN, "That person isn't in your demo.");
        }
        TenantLoginResponse session = transactions.execute(tx -> {
            Client client = clientRepository.findById(clientId).orElseThrow();
            User user = userRepository.findById(userId).orElseThrow();
            return authService.issueLoginResponse(user, client);
        });
        jdbc.update("UPDATE visitor_demos SET last_seen_at = now() WHERE client_id = :clientId AND state = 'IN_USE'",
                new MapSqlParameterSource("clientId", clientId));
        log.info("Visitor demo {}: now used as {}", clientId, userId);
        return session;
    }

    private void requireOwnDemo(UUID clientId) {
        Long inUse = jdbc.queryForObject("""
                SELECT count(*) FROM visitor_demos d JOIN clients c ON c.id = d.client_id
                WHERE d.client_id = :clientId AND d.state = 'IN_USE' AND c.is_visitor_demo
                """, new MapSqlParameterSource("clientId", clientId), Long.class);
        if (inUse == null || inUse == 0) {
            throw new VisitorDemoService.DemoRefusedException(HttpStatus.FORBIDDEN, "This is only for a demo.");
        }
    }

    private static Person person(Map<String, Object> row, String role, String where, String can, UUID currentUserId) {
        UUID id = (UUID) row.get("id");
        String first = (String) row.get("first_name");
        String last = (String) row.get("last_name");
        String name = ((first == null ? "" : first) + " " + (last == null ? "" : last)).trim();
        return new Person(id, role, where, can, name.isEmpty() ? (String) row.get("username") : name, id.equals(currentUserId));
    }
}
