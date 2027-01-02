package com.procurepal_services.stock_bridge_api.demo;

import static org.assertj.core.api.Assertions.assertThat;

import com.procurepal_services.stock_bridge_api.auth.ApiError;
import com.procurepal_services.stock_bridge_api.auth.dto.LoginRequest;
import com.procurepal_services.stock_bridge_api.auth.dto.SuperAdminLoginRequest;
import com.procurepal_services.stock_bridge_api.auth.dto.SuperAdminLoginResponse;
import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import com.procurepal_services.stock_bridge_api.entity.SuperAdmin;
import com.procurepal_services.stock_bridge_api.repository.SuperAdminRepository;
import com.procurepal_services.stock_bridge_api.superadmin.dto.SuperAdminClientDetail;
import com.procurepal_services.stock_bridge_api.user.dto.CreateUserRequest;
import com.procurepal_services.stock_bridge_api.user.dto.ResetPasswordRequest;
import com.procurepal_services.stock_bridge_api.user.dto.UserSummaryResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/** SuperAdmin's demo company (V86): marking it, resetting it, and what a demo refuses to do. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
// Prod runs selling and branches in pilot; the local profile opens both, which hid a reset that
// failed on every real server (2026-11-12). The demo must work in pilot.
@TestPropertySource(properties = {"app.selling.rollout=pilot", "app.branches.rollout=pilot"})
class DemoResetIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private SuperAdminRepository superAdminRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void everyCompanyTableIsEitherWipedOrDeliberatelyKept() {
        Set<String> tables = new HashSet<>(jdbc.queryForList("""
                SELECT table_name FROM information_schema.columns
                WHERE table_schema = current_schema() AND column_name = 'client_id'
                """, String.class));
        Set<String> known = new HashSet<>(DemoResetService.KEPT);
        known.addAll(DemoResetService.WIPED);
        tables.removeAll(known);
        assertThat(tables).as("tables with a client_id the demo reset doesn't know about").isEmpty();
    }

    /** The guard that keeps a reset away from real customers: a company that has been used can't become a demo. */
    @Test
    void aCompanyWithDataCannotBeMadeADemo() {
        String token = superAdminToken();
        TenantLoginResponse owner = signup("Real Customer");
        UUID clientId = clientIdOf(owner);
        String slug = owner.user().clientIdentifier();
        UUID ownerRole = jdbc.queryForObject("SELECT id FROM roles WHERE name = 'OWNER' AND client_id IS NULL", UUID.class);
        addUser(owner, "staff-" + UUID.randomUUID() + "@example.com", ownerRole);

        assertThat(restTemplate.exchange("/api/superadmin/clients/" + clientId, HttpMethod.GET,
                new HttpEntity<>(null, bearer(token)), SuperAdminClientDetail.class).getBody().canBecomeDemo()).isFalse();
        ResponseEntity<ApiError> refused = setDemoError(token, clientId, true, slug);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(refused.getBody().message()).contains("Only a brand-new, empty company");
        assertThat(jdbc.queryForObject("SELECT is_demo FROM clients WHERE id = ?", Boolean.class, clientId)).isFalse();
    }

    @Test
    void anOrdinaryCompanyCannotBeReset() {
        String token = superAdminToken();
        TenantLoginResponse owner = signup("Not A Demo");
        UUID clientId = clientIdOf(owner);

        ResponseEntity<ApiError> refused = restTemplate.exchange(
                "/api/superadmin/clients/" + clientId + "/demo-reset", HttpMethod.POST,
                new HttpEntity<>(Map.of("confirm", owner.user().clientIdentifier()), bearer(token)),
                ApiError.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(refused.getBody().message()).contains("Only a demo company");
    }

    @Test
    void theDemoIsFilledWithNinetyDaysAndAResetKeepsEveryonesLogin() {
        String token = superAdminToken();
        TenantLoginResponse owner = signup("Paddy's Kitchen");
        UUID clientId = clientIdOf(owner);
        String slug = owner.user().clientIdentifier();

        // Not without the company's code typed back.
        assertThat(setDemo(token, clientId, true, "wrong").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(restTemplate.exchange("/api/superadmin/clients/" + clientId, HttpMethod.GET,
                new HttpEntity<>(null, bearer(token)), SuperAdminClientDetail.class).getBody().canBecomeDemo()).isTrue();
        assertThat(setDemo(token, clientId, true, slug).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("""
                SELECT count(*) FROM client_setting_changes WHERE client_id = ? AND setting = 'DEMO' AND new_value = 'true'
                """, clientId)).isEqualTo(1);

        // A wrong code is refused before anything happens.
        ResponseEntity<ApiError> unconfirmed = restTemplate.exchange(
                "/api/superadmin/clients/" + clientId + "/demo-reset", HttpMethod.POST,
                new HttpEntity<>(Map.of("confirm", "nope"), bearer(token)), ApiError.class);
        assertThat(unconfirmed.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // Never filled: counts as an older version (V114), so SuperAdmin asks for a reset.
        assertThat(detail(token, clientId).demoFilledByOlderVersion()).isTrue();
        assertThat(detail(token, clientId).demoFilledAt()).isNull();

        Map<String, Object> first = resetAndWait(token, clientId, slug);
        assertThat(first.get("state")).as(String.valueOf(first)).isEqualTo("DONE");
        assertThat(detail(token, clientId).demoFilledByOlderVersion()).isFalse();
        assertThat(detail(token, clientId).demoFilledAt()).isNotNull();

        // The stock catalogue, and the menu made here (selling till).
        assertThat(count("SELECT count(*) FROM products WHERE client_id = ?", clientId))
                .isEqualTo(DemoCatalog.ITEMS.size() + DemoSelling.MENU.size());
        assertThat(count("SELECT count(*) FROM branches WHERE client_id = ?", clientId)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM company_vendors WHERE client_id = ?", clientId)).isEqualTo(DemoCatalog.SUPPLIERS.size());
        assertThat(count("SELECT count(*) FROM stock_movements WHERE client_id = ?", clientId)).isGreaterThan(1000);
        // History really spans the ninety days, ending today.
        assertThat(count("""
                SELECT count(*) FROM stock_movements WHERE client_id = ? AND occurred_at < now() - interval '85 days'
                """, clientId)).isPositive();
        assertThat(count("""
                SELECT count(*) FROM stock_movements WHERE client_id = ? AND occurred_at > now() - interval '2 days'
                """, clientId)).isPositive();
        // Sales, spoilt stock, counts, transfers and open orders to suppliers all show up.
        assertThat(count("SELECT count(*) FROM stock_movements WHERE client_id = ? AND sale_id IS NOT NULL", clientId)).isPositive();
        assertThat(count("""
                SELECT count(*) FROM stock_movements WHERE client_id = ? AND out_reason IN ('DAMAGED', 'EXPIRED')
                """, clientId)).isPositive();
        assertThat(count("SELECT count(*) FROM stock_transfers WHERE client_id = ?", clientId)).isGreaterThan(3);
        assertThat(count("SELECT count(*) FROM expected_deliveries WHERE client_id = ? AND status = 'OPEN'", clientId)).isEqualTo(4);
        // One of each thing a fresh company has none of: an order waiting for approval, a price request two
        // suppliers have answered, and the kitchen asking the store for stock.
        assertThat(count("SELECT count(*) FROM expected_deliveries WHERE client_id = ? AND approval = 'WAITING'", clientId)).isEqualTo(1);
        assertThat(count("""
                SELECT count(*) FROM price_request_suppliers s JOIN price_requests r ON r.id = s.request_id
                WHERE r.client_id = ? AND s.replied_at IS NOT NULL
                """, clientId)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM stock_requests WHERE client_id = ?", clientId)).isEqualTo(1);
        // The history is recorded by the kitchen staff, not all by the owner.
        assertThat(count("""
                SELECT count(DISTINCT m.created_by) FROM stock_movements m WHERE m.client_id = ?
                """, clientId)).isGreaterThanOrEqualTo(3);
        // Selling (owner, 2026-11-19): every feature has something to try.
        assertThat(count("SELECT count(*) FROM product_ingredients WHERE client_id = ?", clientId)).isPositive();
        assertThat(count("SELECT count(*) FROM company_categories WHERE client_id = ? AND goes_with_meal", clientId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM areas WHERE client_id = ? AND NOT sells", clientId)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM branch_tables WHERE client_id = ?", clientId)).isEqualTo(11);
        assertThat(count("SELECT count(*) FROM branches WHERE client_id = ? AND tickets_on", clientId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM branch_charges WHERE client_id = ? AND is_active", clientId)).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM payment_accounts WHERE client_id = ?", clientId)).isEqualTo(4);
        assertThat(count("SELECT count(*) FROM bills WHERE client_id = ? AND status = 'PAID'", clientId)).isGreaterThan(30);
        assertThat(count("SELECT count(*) FROM sales WHERE client_id = ? AND payment_method = 'SPLIT'", clientId)).isPositive();
        assertThat(count("SELECT count(*) FROM bill_lines WHERE client_id = ? AND with_key IS NOT NULL", clientId)).isPositive();
        assertThat(count("SELECT count(*) FROM sale_charges WHERE client_id = ? AND amount > 0", clientId)).isPositive();
        // Today: five open bills, one each of being made, ready, all served, part paid, and for a name.
        assertThat(count("SELECT count(*) FROM bills WHERE client_id = ? AND status = 'OPEN'", clientId)).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM bills WHERE client_id = ? AND status = 'OPEN' AND name IS NOT NULL", clientId)).isEqualTo(1);
        assertThat(count("""
                SELECT count(*) FROM tickets t JOIN bills b ON b.id = t.bill_id
                WHERE t.client_id = ? AND b.status = 'OPEN' AND t.ready_at IS NOT NULL AND t.served_at IS NULL
                """, clientId)).isPositive();
        assertThat(count("""
                SELECT count(*) FROM bill_payments p JOIN bills b ON b.id = p.bill_id WHERE p.client_id = ? AND b.status = 'OPEN'
                """, clientId)).isEqualTo(1);
        // A "Don't send" waiting on a ticket.
        assertThat(count("""
                SELECT count(*) FROM ticket_lines l JOIN tickets t ON t.id = l.ticket_id JOIN bill_lines bl ON bl.movement_id = l.movement_id
                WHERE t.client_id = ? AND bl.taken_off = 'NOT_MADE' AND l.cleared_at IS NULL
                """, clientId)).isEqualTo(1);
        // Two weeks of closed drawers and today's open one, the switch on; one day short; no email sent from a reset.
        assertThat(count("SELECT count(*) FROM cash_days WHERE client_id = ? AND closed_at IS NOT NULL", clientId)).isEqualTo(14);
        assertThat(count("SELECT count(*) FROM cash_days WHERE client_id = ? AND closed_at IS NULL", clientId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM cash_days WHERE client_id = ? AND counted < expected", clientId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM cash_money_out WHERE client_id = ?", clientId)).isEqualTo(1);
        // What it costs to run, in every month the demo covers.
        assertThat(count("SELECT count(DISTINCT date_trunc('month', paid_on)) FROM expenses WHERE client_id = ?", clientId)).isGreaterThan(3);
        assertThat(count("SELECT count(*) FROM clients WHERE id = ? AND counts_cash", clientId)).isEqualTo(1);
        // A sale cancelled, and one waiting for a manager.
        assertThat(count("SELECT count(*) FROM sales WHERE client_id = ? AND cancel_state = 'CANCELLED'", clientId)).isPositive();
        assertThat(count("SELECT count(*) FROM sales WHERE client_id = ? AND cancel_state = 'REQUESTED'", clientId)).isEqualTo(1);
        // The waiter starts in quick mode.
        assertThat(count("SELECT count(*) FROM users WHERE client_id = ? AND username = 'tunde.bello' AND starts_in_quick", clientId))
                .isEqualTo(1);

        // Some things are low, so the reorder screens have something to say.
        assertThat(count("""
                SELECT count(*) FROM branch_stock bs JOIN products p ON p.id = bs.product_id
                WHERE bs.client_id = ? AND bs.quantity_on_hand < p.low_stock_threshold
                """, clientId)).isPositive();

        // A prospect, added by the owner, signs in with their own email.
        UUID ownerRole = jdbc.queryForObject("SELECT id FROM roles WHERE name = 'OWNER' AND client_id IS NULL", UUID.class);
        UserSummaryResponse prospect = addUser(owner, "chef-" + UUID.randomUUID() + "@example.com", ownerRole);
        TenantLoginResponse prospectLogin = login(slug, prospect.username());
        UserSummaryResponse second = addUser(owner, "manager-" + UUID.randomUUID() + "@example.com", ownerRole);

        // One prospect can't change another's password, nor the owner's.
        ResponseEntity<ApiError> blocked = restTemplate.exchange(
                "/api/users/" + second.id() + "/reset-password", HttpMethod.POST,
                new HttpEntity<>(new ResetPasswordRequest("another-password-1", "another-password-1"), bearer(prospectLogin.tokens().accessToken())),
                ApiError.class);
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(blocked.getBody().message()).contains("people you added yourself");
        // But they can manage someone they added themselves.
        UserSummaryResponse theirs = addUser(prospectLogin, "sous-" + UUID.randomUUID() + "@example.com", ownerRole);
        ResponseEntity<Void> allowed = restTemplate.exchange(
                "/api/users/" + theirs.id() + "/reset-password", HttpMethod.POST,
                new HttpEntity<>(new ResetPasswordRequest("another-password-1", "another-password-1"), bearer(prospectLogin.tokens().accessToken())),
                Void.class);
        assertThat(allowed.getStatusCode().is2xxSuccessful()).isTrue();

        // A purchase order "sent" by email from the demo is marked sent, and nothing is handed to the provider.
        UUID orderId = jdbc.queryForObject(
                "SELECT id FROM expected_deliveries WHERE client_id = ? AND sent_at IS NULL AND approval IS DISTINCT FROM 'WAITING' LIMIT 1", UUID.class, clientId);
        restTemplate.exchange("/api/expected-deliveries/" + orderId + "/email", HttpMethod.POST,
                new HttpEntity<>(null, bearer(owner.tokens().accessToken())), String.class);
        assertThat(jdbc.queryForObject(
                "SELECT provider_message_id FROM purchase_order_emails WHERE expected_delivery_id = ? ORDER BY created_at DESC LIMIT 1",
                String.class, orderId)).isEqualTo("demo");

        // A fill takes minutes, longer than a SuperAdmin sign-in lasts.
        String freshToken = superAdminToken();
        // Switched back to an ordinary company and on again: allowed, though it now has data, because
        // that data is the demo's own.
        assertThat(setDemo(freshToken, clientId, false, slug).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(setDemo(freshToken, clientId, true, slug).getStatusCode()).isEqualTo(HttpStatus.OK);

        // As if an older version had filled it, when the head chef couldn't see suppliers.
        UUID chefRole = jdbc.queryForObject("SELECT id FROM roles WHERE client_id = ? AND name = 'Head chef'", UUID.class, clientId);
        jdbc.update("""
                DELETE FROM role_permissions WHERE role_id = ?
                  AND permission_id = (SELECT id FROM permissions WHERE code = 'VIEW_VENDORS')
                """, chefRole);
        jdbc.update("UPDATE clients SET demo_filled_by = 'an older build' WHERE id = ?", clientId);
        assertThat(detail(freshToken, clientId).demoFilledByOlderVersion()).isTrue();

        // Reset again: same company, same people, a fresh demo - and the demo's own roles have this version's rights.
        Map<String, Object> again = resetAndWait(freshToken, clientId, slug);
        assertThat(again.get("state")).as(String.valueOf(again)).isEqualTo("DONE");
        assertThat(detail(freshToken, clientId).demoFilledByOlderVersion()).isFalse();
        assertThat(count("""
                SELECT count(*) FROM role_permissions rp JOIN permissions p ON p.id = rp.permission_id
                WHERE rp.role_id = ? AND p.code = 'VIEW_VENDORS'
                """, chefRole)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM roles WHERE client_id = ? AND name = 'Head chef'", clientId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM products WHERE client_id = ?", clientId))
                .isEqualTo(DemoCatalog.ITEMS.size() + DemoSelling.MENU.size());
        assertThat(count("SELECT count(*) FROM bills WHERE client_id = ? AND status = 'OPEN'", clientId)).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM purchase_order_emails WHERE client_id = ?", clientId)).isZero();
        // The last fill's expenses went with it: one rent, not two.
        assertThat(count("SELECT count(*) FROM expenses WHERE client_id = ? AND kind = 'RENT'", clientId)).isEqualTo(1);
        // The owner, the four sample staff (made once, not again) and the three people added here.
        assertThat(count("SELECT count(*) FROM users WHERE client_id = ?", clientId)).isEqualTo(8);
        assertThat(count("SELECT count(*) FROM user_branches WHERE client_id = ?", clientId))
                .isEqualTo(count("SELECT count(DISTINCT (user_id, branch_id)) FROM user_branches WHERE client_id = ?", clientId));
        assertThat(login(slug, prospect.username()).tokens().accessToken()).isNotBlank();
    }

    // ------------------------------------------------------------------------------------------- helpers

    private SuperAdminClientDetail detail(String token, UUID clientId) {
        return restTemplate.exchange("/api/superadmin/clients/" + clientId, HttpMethod.GET,
                new HttpEntity<>(null, bearer(token)), SuperAdminClientDetail.class).getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resetAndWait(String token, UUID clientId, String slug) {
        ResponseEntity<Map> started = restTemplate.exchange(
                "/api/superadmin/clients/" + clientId + "/demo-reset", HttpMethod.POST,
                new HttpEntity<>(Map.of("confirm", slug), bearer(token)), Map.class);
        assertThat(started.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        Instant deadline = Instant.now().plus(Duration.ofMinutes(12));
        while (Instant.now().isBefore(deadline)) {
            Map<String, Object> status = restTemplate.exchange(
                    "/api/superadmin/clients/" + clientId + "/demo-reset", HttpMethod.GET,
                    new HttpEntity<>(null, bearer(token)), Map.class).getBody();
            if (status != null && !"RUNNING".equals(status.get("state"))) {
                return status;
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("The demo reset didn't finish in time");
    }

    private ResponseEntity<String> setDemo(String token, UUID clientId, boolean demo, String confirm) {
        return restTemplate.exchange("/api/superadmin/clients/" + clientId + "/demo", HttpMethod.PUT,
                new HttpEntity<>(Map.of("demo", demo, "confirm", confirm), bearer(token)), String.class);
    }

    private ResponseEntity<ApiError> setDemoError(String token, UUID clientId, boolean demo, String confirm) {
        return restTemplate.exchange("/api/superadmin/clients/" + clientId + "/demo", HttpMethod.PUT,
                new HttpEntity<>(Map.of("demo", demo, "confirm", confirm), bearer(token)), ApiError.class);
    }

    private UserSummaryResponse addUser(TenantLoginResponse as, String email, UUID roleId) {
        ResponseEntity<UserSummaryResponse> created = restTemplate.exchange("/api/users", HttpMethod.POST,
                new HttpEntity<>(new CreateUserRequest(email, PASSWORD, roleId, "Demo", "Person", email, null, null,
                        null, null), bearer(as.tokens().accessToken())),
                UserSummaryResponse.class);
        assertThat(created.getStatusCode()).as(String.valueOf(created.getBody())).isEqualTo(HttpStatus.CREATED);
        return created.getBody();
    }

    private TenantLoginResponse login(String slug, String username) {
        ResponseEntity<TenantLoginResponse> response = restTemplate.postForEntity(
                "/api/auth/login", new LoginRequest(slug, username, PASSWORD), TenantLoginResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    private UUID clientIdOf(TenantLoginResponse login) {
        return jdbc.queryForObject("SELECT id FROM clients WHERE slug = ?", UUID.class, login.user().clientIdentifier());
    }

    private TenantLoginResponse signup(String name) {
        String unique = UUID.randomUUID().toString();
        return restTemplate.postForObject("/api/clients/signup",
                new ClientSignupRequest(name + " " + unique.substring(0, 8), null,
                        "owner-" + unique + "@example.com", PASSWORD, PASSWORD),
                TenantLoginResponse.class);
    }

    private String superAdminToken() {
        String username = "superadmin-" + UUID.randomUUID();
        superAdminRepository.save(SuperAdmin.builder().username(username).passwordHash(passwordEncoder.encode(PASSWORD)).build());
        SuperAdminLoginResponse response = restTemplate.postForObject("/api/superadmin/auth/login",
                new SuperAdminLoginRequest(username, PASSWORD), SuperAdminLoginResponse.class);
        return response.tokens().accessToken();
    }

    private static HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

}
