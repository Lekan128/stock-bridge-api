package com.procurepal_services.stock_bridge_api.selling;

import static org.assertj.core.api.Assertions.assertThat;

import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import com.procurepal_services.stock_bridge_api.product.dto.ProductResponse;
import com.procurepal_services.stock_bridge_api.stock.dto.StockMutationResponse;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/**
 * Sell in other units, a price per unit (V123, SELL_IN_UNITS_PLAN.md): stew kept in litres, sold as portions of 0.2 L
 * at 1,500, big portions worked out, and kegs of 10 L at their own 70,000.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
class SellInUnitsIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void stewSoldByThePortionAndTheKegEachAtItsOwnPrice() {
        Shop shop = shop("Sell In Kitchen");
        sellingOn(shop);
        Map<String, Object> fields = stew();
        fields.put("unitPrice", 1500);
        fields.put("unitPriceUnit", "Portion");
        fields.put("sellIn", List.of("Portion", "Big portion", "keg:10"));
        // The main price's own unit is left out of the others: it IS the main price.
        fields.put("unitPrices", Map.of("KEG:10", 70000, "Portion", 999));
        ProductResponse stew = create(shop, fields);

        assertThat(stew.sellIn()).containsExactly("Portion", "Big portion", "KEG:10");
        assertThat(stew.unitPrices()).containsOnlyKeys("KEG:10");
        assertThat(stew.unitPrices().get("KEG:10")).isEqualByComparingTo("70000");
        assertThat(stew.unitPrice()).isEqualByComparingTo("7500");
        assertThat(stew.unitPriceEntered()).isEqualByComparingTo("1500");

        stockIn(shop, stew.id(), 50);
        // A keg at its own price is 7,000 a litre - its usual, so not "below the usual price".
        assertThat(usual(sale(shop, stew.id(), 1, "KEG", "70000"))).isEqualByComparingTo("7000");
        assertThat(belowUsual(stew.id())).isZero();
        // Portions at 1,500 and a big portion worked out from them (2,625): 7,500 a litre.
        assertThat(usual(sale(shop, stew.id(), 2, "Portion", "1500"))).isEqualByComparingTo("7500");
        assertThat(usual(sale(shop, stew.id(), 1, "Big portion", "2625"))).isEqualByComparingTo("7500");
        assertThat(belowUsual(stew.id())).isZero();
        // A portion let go for 1,200 is below its usual.
        sale(shop, stew.id(), 1, "Portion", "1200");
        assertThat(belowUsual(stew.id())).isEqualTo(1);

        // A keg's price changed: logged as that unit's change.
        int before = changes(stew.id());
        ProductResponse dearer = update(shop, stew.id(), Map.of("unitPrices", Map.of("KEG:10", 72000)));
        assertThat(dearer.unitPrices().get("KEG:10")).isEqualByComparingTo("72000");
        assertThat(changes(stew.id())).isEqualTo(before + 1);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT old_entered_price::text || ' ' || new_entered_price::text || ' ' || new_entered_unit FROM product_price_changes
                WHERE product_id = ? ORDER BY changed_at DESC LIMIT 1
                """, String.class, stew.id())).isEqualTo("70000.00 72000.00 KEG");
        // Sent back as it is: no change.
        update(shop, stew.id(), Map.of("unitPrices", Map.of("KEG:10", 72000), "sellIn", List.of("Portion", "Big portion", "KEG:10")));
        assertThat(changes(stew.id())).isEqualTo(before + 1);

        // A bigger keg: the 10 L one isn't a unit any more, so it drops out of both.
        ProductResponse resized = update(shop, stew.id(), Map.of("packagingUnit", "KEG", "packagingSize", 20));
        assertThat(resized.sellIn()).containsExactly("Portion", "Big portion");
        assertThat(resized.unitPrices()).isEmpty();

        // Not sold by the big portion any more; the main price moves to it if it is first... sell-in empty is every unit.
        ProductResponse everyUnit = update(shop, stew.id(), Map.of("sellIn", List.of()));
        assertThat(everyUnit.sellIn()).isEmpty();

        // The phone's copy carries both.
        update(shop, stew.id(), Map.of("sellIn", List.of("Portion", "KEG:20"), "unitPrices", Map.of("KEG:20", 140000)));
        String snapshot = get(shop, "/api/products/sync/snapshot", String.class).getBody();
        assertThat(snapshot).contains("\"sellIn\":[\"Portion\",\"KEG:20\"]").contains("\"unitPrices\":{\"KEG:20\":");

        // A unit it doesn't have is refused.
        assertThat(updateRaw(shop, stew.id(), Map.of("sellIn", List.of("Plate"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void eachBranchHasItsOwnPricePerUnit() {
        Shop shop = shop("Sell In Branches");
        sellingOn(shop);
        String main = branchIds(shop).get(0);
        jdbcTemplate.update("UPDATE clients SET branches_enabled = true WHERE id = (SELECT client_id FROM branches WHERE id = ?)",
                UUID.fromString(main));
        String lekki = (String) send(shop, HttpMethod.POST, "/api/branches", Map.of("name", "Lekki"), Map.class).getBody().get("id");
        Map<String, Object> fields = stew();
        fields.put("unitPrice", 1500);
        fields.put("unitPriceUnit", "Portion");
        fields.put("sellIn", List.of("Portion", "KEG:10"));
        fields.put("unitPrices", Map.of("KEG:10", 70000));
        fields.put("allBranches", true);
        ProductResponse stew = create(shop, fields);

        // On: every branch shares one copy, prices per unit included.
        send(shop, HttpMethod.PUT, "/api/company/selling/branch-prices", Map.of("on", true), Map.class);
        ProductResponse shared = get(shop, "/api/products/" + stew.id(), ProductResponse.class).getBody();
        assertThat(shared.branchPrices()).singleElement()
                .satisfies(price -> assertThat(price.unitPrices().get("KEG:10")).isEqualByComparingTo("70000"));

        // Lekki takes its own (a copy, per unit too), then its keg goes up there only.
        assertThat(send(shop, HttpMethod.PUT, "/api/branches/" + lekki + "/prices", Map.of("uses", "OWN"), Void.class)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        ProductResponse priced = update(shop, stew.id(), Map.of("unitPriceUnit", "Portion", "branchPrices", List.of(
                Map.of("branchId", lekki, "price", 1800, "unitPrices", Map.of("KEG:10", 85000)))));
        Object lekkiList = branch(shop, lekki).get("priceListId");
        Object mainList = branch(shop, main).get("priceListId");
        assertThat(at(priced, lekkiList).unitPrices().get("KEG:10")).isEqualByComparingTo("85000");
        assertThat(at(priced, lekkiList).unitPriceEntered()).isEqualByComparingTo("1800");
        assertThat(at(priced, mainList).unitPrices().get("KEG:10")).isEqualByComparingTo("70000");
        // The product's one copy follows the main branch.
        assertThat(priced.unitPrices().get("KEG:10")).isEqualByComparingTo("70000");

        // A keg sold at Lekki is judged against Lekki's keg price: 8,500 a litre.
        stockInAt(shop, stew.id(), 50, lekki);
        Map<String, Object> body = saleBody(1, "KEG", "85000");
        body.put("branchId", lekki);
        StockMutationResponse sold = post(shop, "/api/products/" + stew.id() + "/stock/stock-out", body, StockMutationResponse.class).getBody();
        assertThat(usual(sold)).isEqualByComparingTo("8500");

        // Off, choosing Lekki: the one price is Lekki's, per unit too.
        send(shop, HttpMethod.PUT, "/api/company/selling/branch-prices", Map.of("on", false, "useBranchId", lekki), Map.class);
        ProductResponse off = get(shop, "/api/products/" + stew.id(), ProductResponse.class).getBody();
        assertThat(off.unitPrices().get("KEG:10")).isEqualByComparingTo("85000");
    }

    // ---------------------------------------------------------------------------------------------------- helpers

    private static Map<String, Object> stew() {
        Map<String, Object> fields = new HashMap<>();
        fields.put("name", "Chicken stew");
        fields.put("sku", "ST-" + UUID.randomUUID().toString().substring(0, 6));
        fields.put("unitOfMeasure", "LITER");
        fields.put("packagingUnit", "KEG");
        fields.put("packagingSize", 10);
        fields.put("measures", List.of(Map.of("name", "Portion", "size", 0.2), Map.of("name", "Big portion", "size", 0.35)));
        return fields;
    }

    private BigDecimal usual(StockMutationResponse sold) {
        return jdbcTemplate.queryForObject("SELECT usual_price_at_time FROM stock_movements WHERE id = ?", BigDecimal.class,
                sold.movement().id());
    }

    private int belowUsual(UUID productId) {
        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM stock_movements WHERE product_id = ? AND out_reason = 'SALE'
                  AND unit_price_at_time < usual_price_at_time - 0.005
                """, Integer.class, productId);
    }

    private int changes(UUID productId) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM product_price_changes WHERE product_id = ?", Integer.class, productId);
    }

    private StockMutationResponse sale(Shop shop, UUID productId, int quantity, String unit, String price) {
        ResponseEntity<StockMutationResponse> response =
                post(shop, "/api/products/" + productId + "/stock/stock-out", saleBody(quantity, unit, price), StockMutationResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private static Map<String, Object> saleBody(int quantity, String unit, String price) {
        Map<String, Object> body = new HashMap<>();
        body.put("quantity", quantity);
        body.put("unit", unit);
        body.put("unitPrice", new BigDecimal(price));
        body.put("reason", "SALE");
        return body;
    }

    private void stockIn(Shop shop, UUID productId, int litres) {
        assertThat(post(shop, "/api/products/" + productId + "/stock/stock-in", Map.of("quantity", litres, "unit", "LITER"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private void stockInAt(Shop shop, UUID productId, int litres, String branchId) {
        assertThat(post(shop, "/api/products/" + productId + "/stock/stock-in",
                Map.of("quantity", litres, "unit", "LITER", "branchId", branchId), String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private static com.procurepal_services.stock_bridge_api.selling.BranchPriceService.ListPrice at(ProductResponse product, Object listId) {
        return product.branchPrices().stream().filter(price -> price.priceListId().toString().equals(listId)).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> branch(Shop shop, String id) {
        return ((List<Map<String, Object>>) get(shop, "/api/branches", Map.class).getBody().get("branches")).stream()
                .filter(row -> id.equals(row.get("id"))).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private List<String> branchIds(Shop shop) {
        List<String> ids = new ArrayList<>();
        ((List<Map<String, Object>>) get(shop, "/api/branches", Map.class).getBody().get("branches"))
                .forEach(row -> ids.add((String) row.get("id")));
        return ids;
    }

    private ProductResponse create(Shop shop, Map<String, Object> fields) {
        ResponseEntity<String> response = restTemplate.exchange("/api/products", HttpMethod.POST, multipart(shop, fields), String.class);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.CREATED);
        java.util.regex.Matcher id = java.util.regex.Pattern.compile("\"id\":\"([0-9a-f-]{36})\"").matcher(response.getBody());
        assertThat(id.find()).isTrue();
        return get(shop, "/api/products/" + id.group(1), ProductResponse.class).getBody();
    }

    private ProductResponse update(Shop shop, UUID id, Map<String, Object> fields) {
        ResponseEntity<String> response = updateRaw(shop, id, fields);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return get(shop, "/api/products/" + id, ProductResponse.class).getBody();
    }

    private ResponseEntity<String> updateRaw(Shop shop, UUID id, Map<String, Object> fields) {
        return restTemplate.exchange("/api/products/" + id, HttpMethod.PUT, multipart(shop, fields), String.class);
    }

    private HttpEntity<MultiValueMap<String, Object>> multipart(Shop shop, Map<String, Object> fields) {
        MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
        HttpHeaders part = new HttpHeaders();
        part.setContentType(MediaType.APPLICATION_JSON);
        parts.add("product", new HttpEntity<>(fields, part));
        HttpHeaders headers = auth(shop);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        return new HttpEntity<>(parts, headers);
    }

    private void sellingOn(Shop shop) {
        assertThat(send(shop, HttpMethod.PUT, "/api/company/selling", Map.of("sellsStock", true, "source", "OWNER"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private <T> ResponseEntity<T> post(Shop shop, String path, Object body, Class<T> type) {
        return send(shop, HttpMethod.POST, path, body, type);
    }

    private <T> ResponseEntity<T> send(Shop shop, HttpMethod method, String path, Object body, Class<T> type) {
        return restTemplate.exchange(path, method, new HttpEntity<>(body, json(shop)), type);
    }

    private <T> ResponseEntity<T> get(Shop shop, String path, Class<T> type) {
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(auth(shop)), type);
    }

    private Shop shop(String name) {
        String unique = UUID.randomUUID().toString();
        return new Shop(restTemplate.postForObject("/api/clients/signup",
                new ClientSignupRequest(name + " " + unique.substring(0, 8), null, "owner-" + unique + "@example.com", PASSWORD, PASSWORD),
                TenantLoginResponse.class));
    }

    private static HttpHeaders json(Shop shop) {
        HttpHeaders headers = auth(shop);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static HttpHeaders auth(Shop shop) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(shop.login().tokens().accessToken());
        return headers;
    }

    private record Shop(TenantLoginResponse login) {
    }
}
