package com.procurepal_services.stock_bridge_api.share;

import static org.assertj.core.api.Assertions.assertThat;

import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import com.procurepal_services.stock_bridge_api.product.dto.ProductResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/** Share products (V120, GADGET_SELLERS_PLAN.md §9) against the real HTTP stack and local Postgres. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
class ShareIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void namesRefuseOurWordsLookalikesAndTheBusinessId() {
        assertThat(LinkNames.refused("admin", "gadget-hub")).isTrue();
        assertThat(LinkNames.refused("adm1n", "gadget-hub")).as("a lookalike").isTrue();
        assertThat(LinkNames.refused("procurepadd0", "gadget-hub")).isTrue();
        assertThat(LinkNames.refused("the-procurepal-shop", "gadget-hub")).as("our name inside").isTrue();
        assertThat(LinkNames.refused("gadgethub", "gadget-hub")).as("its own Business ID, without dashes").isTrue();
        assertThat(LinkNames.refused("Gadget-Hub", "gadget-hub")).isTrue();
        assertThat(LinkNames.refused("gadgethubikeja", "gadget-hub")).isFalse();
        assertThat(LinkNames.shapeProblem("ab")).isNotNull();
        assertThat(LinkNames.shapeProblem("amber--river")).isNotNull();
        assertThat(LinkNames.shapeProblem("amber river")).isNotNull();
        for (int i = 0; i < 200; i++) {
            String name = LinkNames.random();
            assertThat(LinkNames.shapeProblem(name)).as(name).isNull();
            assertThat(LinkNames.refused(name, null)).as(name).isFalse();
        }
        assertThat(WhatsappNumbers.digits("0803 123 4567", "NGN")).isEqualTo("2348031234567");
        assertThat(WhatsappNumbers.digits("+44 7700 900123", "NGN")).isEqualTo("447700900123");
        assertThat(WhatsappNumbers.digits("12", "NGN")).isNull();
    }

    @Test
    void offUntilTurnedOnThenTheCatalogueShowsWhatsInStockWithPricesAndFewLeft() {
        TenantLoginResponse owner = signup("Share Shop");
        put(owner, "/api/company/selling", Map.of("sellsStock", true));
        Map<String, Object> settings = get(owner, "/api/share/settings");
        assertThat(settings.get("on")).as("off for every new company").isEqualTo(false);
        UUID branch = mainBranch(settings);

        ResponseEntity<String> whileOff = restTemplate.exchange("/api/share/branches/" + branch + "/catalogue", HttpMethod.POST,
                new HttpEntity<>(json(owner)), String.class);
        assertThat(whileOff.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        put(owner, "/api/share/settings", Map.of("on", true));
        Map<String, Object> link = post(owner, "/api/share/branches/" + branch + "/catalogue");
        String name = (String) link.get("name");
        assertThat(name).matches("[a-z]+-[a-z]+-[0-9]{2}");
        put(owner, "/api/share/branches/" + branch + "/catalogue", Map.of("whatsapp", "0803 123 4567"));

        product(owner, "Phone 13 128GB", 650000, 5, 2, true);
        product(owner, "Phone 13 256GB", 720000, 1, 2, true);
        product(owner, "Charger", 9000, 0, 0, true);
        product(owner, "Spare screen", 40000, 3, 0, false);

        Map<String, Object> page = open(name);
        assertThat(page.get("showsPrices")).isEqualTo(true);
        assertThat(page.get("whatsapp")).isEqualTo("2348031234567");
        List<Map<String, Object>> products = products(page);
        assertThat(products).extracting(p -> p.get("name"))
                .as("sold out and kept-off products are not shown")
                .containsExactly("Phone 13 128GB", "Phone 13 256GB");
        assertThat(products.get(0).get("stock")).isEqualTo("IN_STOCK");
        assertThat(products.get(1).get("stock")).isEqualTo("FEW_LEFT");
        assertThat(((Number) products.get(0).get("price")).intValue()).isEqualTo(650000);

        put(owner, "/api/share/branches/" + branch + "/catalogue", Map.of("showsPrices", false));
        assertThat(products(open(name))).allSatisfy(p -> assertThat(p.get("price")).isNull());

        // Switching sharing off never stops a link already sent; turning the link itself off does.
        put(owner, "/api/share/settings", Map.of("on", false));
        assertThat(products(open(name))).hasSize(2);
        put(owner, "/api/share/branches/" + branch + "/catalogue", Map.of("linkOn", false));
        assertThat(restTemplate.getForEntity("/api/public/catalogue/" + name, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aCompanyThatDoesntSellSharesProductsOnly() {
        TenantLoginResponse owner = signup("Share Kitchen");
        put(owner, "/api/share/settings", Map.of("on", true));
        UUID branch = mainBranch(get(owner, "/api/share/settings"));
        String name = (String) post(owner, "/api/share/branches/" + branch + "/catalogue").get("name");
        product(owner, "Rice 50kg", 80000, 0, 0, true);

        Map<String, Object> page = open(name);
        assertThat(page.get("showsPrices")).isEqualTo(false);
        assertThat(page.get("showsStock")).isEqualTo(false);
        assertThat(page.get("whatsapp")).isNull();
        assertThat(products(page)).singleElement().satisfies(p -> {
            assertThat(p.get("name")).isEqualTo("Rice 50kg");
            assertThat(p.get("price")).isNull();
            assertThat(p.get("stock")).isNull();
        });
    }

    @Test
    void renamingRefusesWithOneAnswerAndTheOldNameKeepsWorking() {
        TenantLoginResponse owner = signup("Rename Hub");
        TenantLoginResponse other = signup("Rename Other");
        put(owner, "/api/share/settings", Map.of("on", true));
        put(other, "/api/share/settings", Map.of("on", true));
        UUID branch = mainBranch(get(owner, "/api/share/settings"));
        UUID otherBranch = mainBranch(get(other, "/api/share/settings"));
        String first = (String) post(owner, "/api/share/branches/" + branch + "/catalogue").get("name");
        String othersName = (String) post(other, "/api/share/branches/" + otherBranch + "/catalogue").get("name");
        String businessId = (String) get(owner, "/api/me").get("clientIdentifier");

        ResponseEntity<String> taken = rename(owner, branch, othersName.toUpperCase());
        assertThat(taken.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(taken.getBody()).contains("Not available");
        assertThat(rename(owner, branch, "procurepadd0").getBody()).contains("Not available");
        if (businessId != null) {
            assertThat(rename(owner, branch, businessId.replace("-", "")).getBody()).contains("Not available");
        }

        String wanted = "shop-" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<String> renamed = rename(owner, branch, wanted);
        assertThat(renamed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(open(wanted).get("name")).isEqualTo(wanted);
        assertThat(open(first).get("name")).as("the old name opens the same catalogue for 30 days").isEqualTo(wanted);
        assertThat(rename(other, otherBranch, first).getBody()).as("and nobody else can take it").contains("Not available");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aLinkToPickedProductsHasItsOwnPricesIsEditedInPlaceAndEnds() {
        TenantLoginResponse owner = signup("Picked Shop");
        put(owner, "/api/company/selling", Map.of("sellsStock", true));
        put(owner, "/api/share/settings", Map.of("on", true));
        UUID branch = mainBranch(get(owner, "/api/share/settings"));
        UUID phone = product(owner, "Phone 13 128GB", 650000, 5, 0, true);
        UUID screen = product(owner, "Spare screen", 40000, 0, 0, false);

        ResponseEntity<Map<String, Object>> made = restTemplate.exchange("/api/share/links", HttpMethod.POST, new HttpEntity<>(Map.of(
                "branchId", branch, "name", "Tunde", "items", List.of(
                        Map.of("productId", screen), Map.of("productId", phone, "price", 630000))), json(owner)), MAP);
        assertThat(made.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> link = (Map<String, Object>) made.getBody().get("link");
        String code = (String) link.get("code");
        String catalogue = (String) link.get("catalogueName");
        assertThat(catalogue).as("the branch's catalogue name was made for the address").isNotNull();
        assertThat(link.get("label")).isEqualTo("Spare screen + 1 more");

        Map<String, Object> page = restTemplate.exchange("/api/public/catalogue/" + catalogue + "/" + code, HttpMethod.GET,
                HttpEntity.EMPTY, MAP).getBody();
        assertThat(page.get("ended")).isEqualTo(false);
        List<Map<String, Object>> products = products((Map<String, Object>) page.get("catalogue"));
        assertThat(products).extracting(p -> p.get("name")).as("picked, in order, off-catalogue and sold out included")
                .containsExactly("Spare screen", "Phone 13 128GB");
        assertThat(products.get(0).get("stock")).isEqualTo("SOLD_OUT");
        assertThat(((Number) products.get(1).get("price")).intValue()).as("this link's own price").isEqualTo(630000);
        assertThat(page.get("changedAt")).isNull();

        List<Map<String, Object>> working = restTemplate.exchange("/api/share/links?q=tun", HttpMethod.GET,
                new HttpEntity<>(json(owner)), new ParameterizedTypeReference<List<Map<String, Object>>>() {}).getBody();
        assertThat(working).singleElement().satisfies(each -> assertThat(each.get("name")).isEqualTo("Tunde"));

        UUID id = UUID.fromString((String) link.get("id"));
        restTemplate.exchange("/api/share/links/" + id, HttpMethod.PUT,
                new HttpEntity<>(Map.of("items", List.of(Map.of("productId", phone))), json(owner)), MAP);
        Map<String, Object> changed = restTemplate.exchange("/api/public/catalogue/x/" + code, HttpMethod.GET, HttpEntity.EMPTY, MAP).getBody();
        assertThat(products((Map<String, Object>) changed.get("catalogue"))).singleElement()
                .satisfies(p -> assertThat(((Number) p.get("price")).intValue()).as("kept its price").isEqualTo(630000));
        assertThat(changed.get("changedAt")).as("the customer sees it was updated").isNotNull();

        restTemplate.exchange("/api/share/links/" + id + "/end", HttpMethod.POST, new HttpEntity<>(json(owner)), Void.class);
        Map<String, Object> ended = restTemplate.exchange("/api/public/catalogue/x/" + code, HttpMethod.GET, HttpEntity.EMPTY, MAP).getBody();
        assertThat(ended.get("ended")).isEqualTo(true);
        assertThat(products((Map<String, Object>) ended.get("catalogue"))).isEmpty();
        assertThat(restTemplate.exchange("/api/share/links", HttpMethod.GET, new HttpEntity<>(json(owner)),
                new ParameterizedTypeReference<List<Map<String, Object>>>() {}).getBody()).as("ended links leave the list").isEmpty();
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private UUID product(TenantLoginResponse tenant, String name, int price, int stock, int low, boolean onCatalogue) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "sku", "SH-" + UUID.randomUUID().toString().substring(0, 8),
                "unitOfMeasure", "PIECE", "unitPrice", price, "onCatalogue", onCatalogue));
        if (stock > 0) {
            body.put("openingStock", Map.of("quantity", stock));
        }
        if (low > 0) {
            body.put("lowStockThreshold", low);
        }
        ResponseEntity<ProductResponse> response = restTemplate.exchange("/api/products", HttpMethod.POST, multipart(tenant, body),
                ProductResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return response.getBody().id();
    }

    private ResponseEntity<String> rename(TenantLoginResponse tenant, UUID branch, String name) {
        return restTemplate.exchange("/api/share/branches/" + branch + "/catalogue/name", HttpMethod.PUT,
                new HttpEntity<>(Map.of("name", name), json(tenant)), String.class);
    }

    private Map<String, Object> open(String name) {
        ResponseEntity<Map<String, Object>> response = restTemplate.exchange("/api/public/catalogue/" + name, HttpMethod.GET,
                HttpEntity.EMPTY, MAP);
        assertThat(response.getStatusCode()).as(name).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> products(Map<String, Object> page) {
        return (List<Map<String, Object>>) page.get("products");
    }

    @SuppressWarnings("unchecked")
    private static UUID mainBranch(Map<String, Object> settings) {
        List<Map<String, Object>> links = (List<Map<String, Object>>) settings.get("links");
        return UUID.fromString((String) links.get(0).get("branchId"));
    }

    private Map<String, Object> get(TenantLoginResponse tenant, String path) {
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(json(tenant)), MAP).getBody();
    }

    private Map<String, Object> post(TenantLoginResponse tenant, String path) {
        ResponseEntity<Map<String, Object>> response = restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(json(tenant)), MAP);
        assertThat(response.getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private void put(TenantLoginResponse tenant, String path, Map<String, Object> body) {
        ResponseEntity<String> response = restTemplate.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, json(tenant)), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(path + " " + response.getBody()).isTrue();
    }

    private HttpEntity<MultiValueMap<String, Object>> multipart(TenantLoginResponse tenant, Object product) {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        HttpHeaders partHeaders = new HttpHeaders();
        partHeaders.setContentType(MediaType.APPLICATION_JSON);
        body.add("product", new HttpEntity<>(product, partHeaders));
        HttpHeaders headers = json(tenant);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        return new HttpEntity<>(body, headers);
    }

    private HttpHeaders json(TenantLoginResponse tenant) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(tenant.tokens().accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private TenantLoginResponse signup(String name) {
        String unique = UUID.randomUUID().toString();
        ClientSignupRequest request = new ClientSignupRequest(
                name + " " + unique.substring(0, 8), null, "owner-" + unique + "@example.com", PASSWORD, PASSWORD);
        ResponseEntity<String> raw = restTemplate.postForEntity("/api/clients/signup", request, String.class);
        if (!raw.getStatusCode().is2xxSuccessful()) {
            throw new AssertionError("signup " + raw.getStatusCode() + " " + raw.getBody());
        }
        return new tools.jackson.databind.json.JsonMapper().readValue(raw.getBody(), TenantLoginResponse.class);
    }
}
