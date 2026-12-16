package com.procurepal_services.stock_bridge_api.setup;

import static org.assertj.core.api.Assertions.assertThat;

import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.context.ActiveProfiles;

/**
 * Set-up after signup (V117, SIGNUP_SETUP_PLAN.md step 3): three steps you can skip, applied all at once on Finish.
 * Both pilots are set to "pilot" here, to show a company that signed up with set-up gets selling and branches anyway.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.founding.total=1000000", "app.founding.submit-limit=1000",
                "app.selling.rollout=pilot", "app.branches.rollout=pilot"})
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
class SetupIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @SuppressWarnings("unchecked")
    void aRestaurantWithTwoBranchesStartsWithWhatRestaurantsUse() {
        TenantLoginResponse owner = signup("Mama Put");
        Map<String, Object> start = call(owner, HttpMethod.GET, "/api/setup", null);
        assertThat(start).containsEntry("step", 1).containsEntry("branches", List.of("Head Office"));
        assertThat(((Map<String, Object>) start.get("suggested")).keySet()).contains("RESTAURANT", "SHOP", "NONE");

        // Next, Next, then Finish later on step 3: the answers are kept and nothing in the company changes yet.
        call(owner, HttpMethod.PUT, "/api/setup", Map.of("step", 2, "kind", "RESTAURANT"));
        Map<String, Object> saved = call(owner, HttpMethod.PUT, "/api/setup",
                Map.of("step", 3, "kind", "RESTAURANT", "branches", List.of("Head Office", " Yaba ", "yaba", "")));
        assertThat(saved).containsEntry("step", 3).containsEntry("kind", "RESTAURANT")
                .containsEntry("branches", List.of("Head Office", "Yaba"));
        UUID clientId = clientId(owner);
        assertThat(count("SELECT count(*) FROM branches WHERE client_id = ?", clientId)).isEqualTo(1);
        assertThat(onboarding(owner)).containsEntry("setupStep", 3);

        Map<String, Object> restaurant = suggested(start, "RESTAURANT");
        Map<String, Object> done = call(owner, HttpMethod.POST, "/api/setup/finish",
                Map.of("kind", "RESTAURANT", "branches", List.of("Head Office", "Yaba"), "features", restaurant));
        assertThat(done).containsEntry("step", 4);

        Map<String, Object> company = jdbc.queryForMap("SELECT * FROM clients WHERE id = ?", clientId);
        assertThat(company).containsEntry("business_kind", "RESTAURANT").containsEntry("sells_stock", true)
                .containsEntry("sells_made_here", true).containsEntry("counts_cash", false)
                .containsEntry("charges_wanted", true).containsEntry("features_unchosen", false)
                .containsEntry("branch_prices", false).containsEntry("keeps_bills", true)
                // Share products and Groups stay off for restaurants (owner, 2026-12-16).
                .containsEntry("shares_products", false).containsEntry("uses_groups", false);
        assertThat(jdbc.queryForList("SELECT name FROM branches WHERE client_id = ? ORDER BY is_default DESC", String.class, clientId))
                .containsExactly("Head Office", "Yaba");
        for (Map<String, Object> branch : jdbc.queryForList("SELECT id, tickets_on FROM branches WHERE client_id = ?", clientId)) {
            assertThat(branch).containsEntry("tickets_on", true);
            assertThat(jdbc.queryForList("SELECT name FROM areas WHERE branch_id = ? AND is_active ORDER BY sort_order",
                    String.class, branch.get("id"))).containsExactly("Store", "Kitchen", "Bar");
        }
        assertThat(jdbc.queryForList(
                "SELECT setting FROM client_setting_changes WHERE client_id = ? AND source = 'SETUP'", String.class, clientId))
                .contains("SELLS_STOCK", "KEEPS_BILLS");
        Map<String, Object> checklist = onboarding(owner);
        assertThat(checklist).containsEntry("setupStep", 4).containsEntry("chargesToSet", true)
                .containsEntry("featuresUnchosen", false);

        // Done is done: changes go through Settings from here.
        ResponseEntity<Map> again = restTemplate.exchange("/api/setup/finish", HttpMethod.POST,
                new HttpEntity<>(Map.of("kind", "SHOP"), auth(owner)), Map.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void aShopThatSkipsTheLastStepStartsWithStockOnlyAndIsAskedLater() {
        TenantLoginResponse owner = signup("Corner Shop");
        Map<String, Object> done = call(owner, HttpMethod.POST, "/api/setup/finish",
                Map.of("kind", "SHOP", "branches", List.of("Main Shop")));
        assertThat(done).containsEntry("step", 4).containsEntry("branches", List.of("Main Shop"));

        UUID clientId = clientId(owner);
        assertThat(jdbc.queryForMap("SELECT * FROM clients WHERE id = ?", clientId))
                .containsEntry("business_kind", "SHOP").containsEntry("sells_stock", false).containsEntry("keeps_bills", false)
                .containsEntry("features_unchosen", true).containsEntry("charges_wanted", false)
                .containsEntry("shares_products", false).containsEntry("uses_groups", false);
        assertThat(jdbc.queryForList("SELECT name || ':' || sells FROM areas WHERE client_id = ? AND is_active ORDER BY sort_order",
                String.class, clientId)).containsExactly("Store:false", "Shop floor:true");
        assertThat(onboarding(owner)).containsEntry("featuresUnchosen", true).containsEntry("chargesToSet", false);

        // Opening "Choose what you use" from the checklist takes the item away.
        assertThat(restTemplate.exchange("/api/setup/features-seen", HttpMethod.POST, new HttpEntity<>(null, auth(owner)),
                Void.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(onboarding(owner)).containsEntry("featuresUnchosen", false);
    }

    /** Step 3c (V118): Bills is a company switch, and one name has one open bill at a branch. */
    @Test
    void aShopThatKeepsBillsGetsOneOpenBillPerName() {
        TenantLoginResponse owner = signup("Bola Bar");
        Map<String, Object> shop = new java.util.HashMap<>(suggested(call(owner, HttpMethod.GET, "/api/setup", null), "SHOP"));
        assertThat(shop).containsEntry("bills", false).containsEntry("shareProducts", true).containsEntry("groups", false);
        call(owner, HttpMethod.POST, "/api/setup/finish", Map.of("kind", "SHOP", "branches", List.of("Main Shop"), "features", shop));
        UUID clientId = clientId(owner);
        // A shop that keeps the suggestions shares products from the start; Groups waits until it's needed.
        assertThat(jdbc.queryForMap("SELECT shares_products, uses_groups FROM clients WHERE id = ?", clientId))
                .containsEntry("shares_products", true).containsEntry("uses_groups", false);
        assertThat(call(owner, HttpMethod.GET, "/api/company/selling", null)).containsEntry("keepsBills", false);

        Map<String, Object> on = call(owner, HttpMethod.PUT, "/api/company/selling/bills", Map.of("on", true));
        assertThat(on).containsEntry("keepsBills", true).containsKey("keepsBillsChangedAt");
        assertThat(jdbc.queryForObject("SELECT source FROM client_setting_changes WHERE client_id = ? AND setting = 'KEEPS_BILLS'",
                String.class, clientId)).isEqualTo("OWNER");

        UUID branchId = jdbc.queryForObject("SELECT id FROM branches WHERE client_id = ?", UUID.class, clientId);
        Map<String, Object> tunde = call(owner, HttpMethod.POST, "/api/bills", Map.of("branchId", branchId, "name", "Mr Tunde"));
        assertThat(tunde).containsEntry("label", "Mr Tunde");

        // Capitals and spaces don't make another name.
        ResponseEntity<Map> again = restTemplate.exchange("/api/bills", HttpMethod.POST,
                new HttpEntity<>(Map.of("branchId", branchId, "name", " mr  TUNDE"), auth(owner)), Map.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(again.getBody().get("message")).isEqualTo("mr TUNDE already has an open tab. Open it, or use another name.");
        call(owner, HttpMethod.POST, "/api/bills", Map.of("branchId", branchId, "name", "Takeaway 3"));

        // Once the first is closed, the name is free again.
        call(owner, HttpMethod.POST, "/api/bills/" + tunde.get("id") + "/close", null);
        assertThat(call(owner, HttpMethod.POST, "/api/bills", Map.of("branchId", branchId, "name", "Mr Tunde")))
                .containsEntry("status", "OPEN");

        // Bills is part of selling: with selling off it can't be turned on.
        call(owner, HttpMethod.PUT, "/api/company/selling/bills", Map.of("on", false));
        call(owner, HttpMethod.PUT, "/api/company/selling", Map.of("sellsStock", false));
        ResponseEntity<Map> refused = restTemplate.exchange("/api/company/selling/bills", HttpMethod.PUT,
                new HttpEntity<>(Map.of("on", true), auth(owner)), Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void skippingEveryStepLeavesOneBranchWithItsAreasAndNoKind() {
        TenantLoginResponse owner = signup("Skipper");
        call(owner, HttpMethod.POST, "/api/setup/finish", Map.of());
        UUID clientId = clientId(owner);
        assertThat(jdbc.queryForMap("SELECT business_kind, setup_step, sells_stock FROM clients WHERE id = ?", clientId))
                .containsEntry("business_kind", null).containsEntry("sells_stock", false);
        assertThat(count("SELECT setup_step FROM clients WHERE id = ?", clientId)).isEqualTo(4);
        assertThat(count("SELECT count(*) FROM branches WHERE client_id = ?", clientId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM areas WHERE client_id = ? AND is_active", clientId)).isEqualTo(2);
    }

    @Test
    void aCompanyFromBeforeSetUpNeverSeesIt() {
        TenantLoginResponse owner = signup("Old Timer");
        jdbc.update("UPDATE clients SET setup_step = NULL WHERE id = ?", clientId(owner));
        // The API leaves out null fields: no step at all.
        assertThat(call(owner, HttpMethod.GET, "/api/setup", null)).doesNotContainKey("step");
        ResponseEntity<Map> refused = restTemplate.exchange("/api/setup", HttpMethod.PUT,
                new HttpEntity<>(Map.of("step", 2), auth(owner)), Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(onboarding(owner)).doesNotContainKey("setupStep");
    }

    @Test
    void aKindThatIsntOneOfTheTwoIsRefused() {
        TenantLoginResponse owner = signup("Odd One");
        ResponseEntity<Map> refused = restTemplate.exchange("/api/setup", HttpMethod.PUT,
                new HttpEntity<>(Map.of("step", 2, "kind", "FACTORY"), auth(owner)), Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().get("message")).isEqualTo("Pick one of the two kinds of business.");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> suggested(Map<String, Object> state, String kind) {
        return (Map<String, Object>) ((Map<String, Object>) state.get("suggested")).get(kind);
    }

    private TenantLoginResponse signup(String name) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<TenantLoginResponse> response = restTemplate.postForEntity("/api/clients/signup",
                new ClientSignupRequest(name + " " + unique, null, "owner-" + unique + "@example.com", PASSWORD, null),
                TenantLoginResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private UUID clientId(TenantLoginResponse owner) {
        return jdbc.queryForObject("SELECT id FROM clients WHERE slug = ?", UUID.class, owner.user().clientIdentifier());
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private Map<String, Object> onboarding(TenantLoginResponse owner) {
        return call(owner, HttpMethod.GET, "/api/onboarding", null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(TenantLoginResponse owner, HttpMethod method, String path, Object body) {
        ResponseEntity<Map> response = restTemplate.exchange(path, method, new HttpEntity<>(body, auth(owner)), Map.class);
        assertThat(response.getStatusCode()).as("%s %s: %s", method, path, response.getBody()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private static HttpHeaders auth(TenantLoginResponse owner) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(owner.tokens().accessToken());
        return headers;
    }
}
