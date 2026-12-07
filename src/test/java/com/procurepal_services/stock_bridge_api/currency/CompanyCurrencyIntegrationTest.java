package com.procurepal_services.stock_bridge_api.currency;

import static org.assertj.core.api.Assertions.assertThat;

import com.procurepal_services.stock_bridge_api.auth.dto.SuperAdminLoginRequest;
import com.procurepal_services.stock_bridge_api.auth.dto.SuperAdminLoginResponse;
import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import com.procurepal_services.stock_bridge_api.entity.SuperAdmin;
import com.procurepal_services.stock_bridge_api.repository.SuperAdminRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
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

/**
 * A company's currency (V116, SIGNUP_SETUP_PLAN.md step 2): picked once at signup from the list SuperAdmin keeps,
 * carried with the sign-in, fixable by SuperAdmin only before any money is recorded, and kept off the marketplace.
 * Runs against the local docker-compose Postgres; it turns Rwandan francs back off for new signups when done.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.founding.total=1000000", "app.founding.submit-limit=1000"})
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
class CompanyCurrencyIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private SuperAdminRepository superAdminRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private final String unique = UUID.randomUUID().toString().substring(0, 8);

    @AfterEach
    void francsOffAgain() {
        jdbc.update("UPDATE signup_currencies SET on_at_signup = FALSE WHERE code <> 'NGN'");
    }

    @Test
    void withOnlyNairaOnSignupOffersNairaAndRefusesAnythingElse() {
        jdbc.update("UPDATE signup_currencies SET on_at_signup = FALSE WHERE code <> 'NGN'");
        assertThat(offered()).containsExactly("NGN");

        ResponseEntity<Map> refused = restTemplate.postForEntity("/api/clients/signup", request("Kigali Corner", "RWF"), Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().get("message")).isEqualTo(SignupCurrencies.NOT_OFFERED);

        TenantLoginResponse naira = signup(request("Mama Tee Stores", null));
        assertThat(naira.user().currency()).isEqualTo("NGN");
    }

    @Test
    void aCurrencyAddedByASuperAdminStartsOffAndOnceOnASignupKeepsIt() {
        String token = superAdminToken();
        List<Map<String, Object>> list = superAdmin(token, HttpMethod.POST, "/api/superadmin/currencies", Map.of("code", "rwf"));
        Map<String, Object> francs = row(list, "RWF");
        assertThat(francs).containsEntry("onAtSignup", false).containsEntry("sign", "RF").containsEntry("decimals", 0);
        assertThat(row(list, "NGN")).containsEntry("onAtSignup", true).containsEntry("sign", "₦").containsEntry("decimals", 2);
        assertThat(offered()).doesNotContain("RWF");

        ResponseEntity<Map> unknown = restTemplate.exchange("/api/superadmin/currencies", HttpMethod.POST,
                new HttpEntity<>(Map.of("code", "XYZ"), bearer(token)), Map.class);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> nairaOff = restTemplate.exchange("/api/superadmin/currencies/NGN", HttpMethod.PUT,
                new HttpEntity<>(Map.of("onAtSignup", false), bearer(token)), Map.class);
        assertThat(nairaOff.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        superAdmin(token, HttpMethod.PUT, "/api/superadmin/currencies/RWF", Map.of("onAtSignup", true));
        assertThat(offered()).containsExactly("NGN", "RWF");

        TenantLoginResponse owner = signup(request("Kigali Corner", "rwf"));
        assertThat(owner.user().currency()).isEqualTo("RWF");
        assertThat(jdbc.queryForObject("SELECT currency FROM clients WHERE slug = ?", String.class,
                owner.user().clientIdentifier())).isEqualTo("RWF");
        ResponseEntity<Map> profile = restTemplate.exchange("/api/me", HttpMethod.GET,
                new HttpEntity<>(bearer(owner.tokens().accessToken())), Map.class);
        assertThat(profile.getBody()).containsEntry("currency", "RWF");

        // Off for new signups again: the company keeps it, and the list still counts it.
        List<Map<String, Object>> after = superAdmin(token, HttpMethod.PUT, "/api/superadmin/currencies/RWF",
                Map.of("onAtSignup", false));
        assertThat(((Number) row(after, "RWF").get("companies")).longValue()).isPositive();
        assertThat(jdbc.queryForObject("SELECT currency FROM clients WHERE slug = ?", String.class,
                owner.user().clientIdentifier())).isEqualTo("RWF");
    }

    @Test
    void superAdminFixesAWrongPickOnlyBeforeAnyMoneyIsRecorded() {
        String token = superAdminToken();
        superAdmin(token, HttpMethod.POST, "/api/superadmin/currencies", Map.of("code", "RWF"));
        TenantLoginResponse owner = signup(request("Wrong Pick", null));
        UUID clientId = jdbc.queryForObject("SELECT id FROM clients WHERE slug = ?", UUID.class,
                owner.user().clientIdentifier());

        Map<String, Object> detail = superAdminOne(token, HttpMethod.GET, "/api/superadmin/clients/" + clientId, null);
        assertThat(detail).containsEntry("currency", "NGN").doesNotContainKey("currencyFixedBecause");

        Map<String, Object> changed = superAdminOne(token, HttpMethod.PUT, "/api/superadmin/clients/" + clientId + "/currency",
                Map.of("currency", "RWF", "reason", "They are in Kigali"));
        assertThat(changed).containsEntry("currency", "RWF");
        assertThat(jdbc.queryForObject("SELECT reason FROM client_setting_changes WHERE client_id = ? AND setting = 'CURRENCY'",
                String.class, clientId)).isEqualTo("They are in Kigali");

        // Once a sale is recorded, it is fixed.
        jdbc.update("INSERT INTO sales (id, client_id) VALUES (gen_random_uuid(), ?)", clientId);
        Map<String, Object> fixed = superAdminOne(token, HttpMethod.GET, "/api/superadmin/clients/" + clientId, null);
        assertThat((String) fixed.get("currencyFixedBecause")).startsWith("Fixed: ").contains("RF (RWF)");
        ResponseEntity<Map> refused = restTemplate.exchange("/api/superadmin/clients/" + clientId + "/currency", HttpMethod.PUT,
                new HttpEntity<>(Map.of("currency", "NGN"), bearer(token)), Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT currency FROM clients WHERE id = ?", String.class, clientId)).isEqualTo("RWF");
    }

    @Test
    void aCompanyOutsideNairaIsToldTheMarketplaceIsInNaira() {
        TenantLoginResponse owner = signup(request("Kigali Buyer", null));
        jdbc.update("UPDATE clients SET currency = 'RWF' WHERE slug = ?", owner.user().clientIdentifier());

        ResponseEntity<Map> quote = restTemplate.exchange("/api/checkout/quote", HttpMethod.POST,
                new HttpEntity<>(Map.of(), bearer(owner.tokens().accessToken())), Map.class);
        @SuppressWarnings("unchecked")
        List<String> blockers = (List<String>) quote.getBody().get("blockers");
        assertThat(blockers.getFirst()).startsWith("The marketplace is in Naira");
    }

    @Test
    void moneyIsWrittenTheWayEachCurrencyIs() {
        assertThat(Currencies.format(new java.math.BigDecimal("1500"), "NGN")).isEqualTo("₦1,500");
        assertThat(Currencies.format(new java.math.BigDecimal("1500.5"), "NGN")).isEqualTo("₦1,500.50");
        assertThat(Currencies.format(new java.math.BigDecimal("1500.5"), "RWF")).isEqualTo("RF 1,501");
        assertThat(Currencies.format(new java.math.BigDecimal("-3700"), "RWF")).isEqualTo("-RF 3,700");
        assertThat(Currencies.heading("Sales", "RWF")).isEqualTo("Sales (RF)");
        assertThat(Currencies.format(new java.math.BigDecimal("12"), null)).isEqualTo("₦12");
    }

    private ClientSignupRequest request(String name, String currency) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        return new ClientSignupRequest(name + " " + unique + id, null, "owner-" + id + "-" + unique + "@example.com",
                PASSWORD, null, null, null, null, null, currency);
    }

    private TenantLoginResponse signup(ClientSignupRequest request) {
        ResponseEntity<TenantLoginResponse> response = restTemplate.postForEntity("/api/clients/signup", request,
                TenantLoginResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    @SuppressWarnings("unchecked")
    private List<String> offered() {
        return (List<String>) restTemplate.getForObject("/api/clients/signup/currencies", Map.class).get("currencies");
    }

    private static Map<String, Object> row(List<Map<String, Object>> list, String code) {
        return list.stream().filter(r -> code.equals(r.get("code"))).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> superAdmin(String token, HttpMethod method, String path, Object body) {
        ResponseEntity<List> response = restTemplate.exchange(path, method, new HttpEntity<>(body, bearer(token)), List.class);
        assertThat(response.getStatusCode()).as("%s %s", method, path).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> superAdminOne(String token, HttpMethod method, String path, Object body) {
        ResponseEntity<Map> response = restTemplate.exchange(path, method, new HttpEntity<>(body, bearer(token)), Map.class);
        assertThat(response.getStatusCode()).as("%s %s", method, path).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private String superAdminToken() {
        String username = "superadmin-" + UUID.randomUUID();
        superAdminRepository.save(SuperAdmin.builder().username(username).passwordHash(passwordEncoder.encode(PASSWORD)).build());
        return restTemplate.postForObject("/api/superadmin/auth/login", new SuperAdminLoginRequest(username, PASSWORD),
                SuperAdminLoginResponse.class).tokens().accessToken();
    }

    private static HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }
}
