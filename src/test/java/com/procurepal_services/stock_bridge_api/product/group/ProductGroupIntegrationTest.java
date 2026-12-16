package com.procurepal_services.stock_bridge_api.product.group;

import static org.assertj.core.api.Assertions.assertThat;

import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import com.procurepal_services.stock_bridge_api.product.dto.ProductResponse;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductGroupRequest;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductGroupResponse;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductGroupSettings;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductPlacement;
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

/** Groups (V119, GADGET_SELLERS_PLAN.md §4) against the real HTTP stack and local Postgres. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
class ProductGroupIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void theNameKeyIgnoresCaseAccentsSpacesAndDashes() {
        assertThat(ProductGroupService.key("IPhone-13")).isEqualTo(ProductGroupService.key("iphone 13"));
        assertThat(ProductGroupService.key("Café Latte")).isEqualTo("cafelatte");
        assertThat(ProductGroupService.key("Coke 35cl")).isNotEqualTo(ProductGroupService.key("Coke 50cl"));
    }

    @Test
    void theSwitchStartsOffAndTurnsOn() {
        TenantLoginResponse tenant = signup("Groups Switch Co");
        assertThat(settings(tenant).on()).as("off for every new company").isFalse();
        restTemplate.exchange("/api/product-groups/settings", HttpMethod.PUT,
                new HttpEntity<>(new ProductGroupSettings(true), json(tenant)), ProductGroupSettings.class);
        assertThat(settings(tenant).on()).isTrue();
    }

    @Test
    void aGroupIsMadeOnceHoweverItsSpeltAssignedRenamedMovedAndRemoved() {
        TenantLoginResponse tenant = signup("Groups Co");
        ProductGroupResponse iphone = create(tenant, " iPhone  13 ").getBody();
        assertThat(iphone.name()).isEqualTo("iPhone 13");

        ResponseEntity<String> again = restTemplate.exchange("/api/product-groups", HttpMethod.POST,
                new HttpEntity<>(new ProductGroupRequest("IPhone-13"), json(tenant)), String.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody()).contains("“iPhone 13” is already a group.");

        ProductResponse black = createProduct(tenant, Map.of("name", "iPhone 13 128GB Black", "sku", "GR-1",
                "unitOfMeasure", "PIECE", "groupId", iphone.id()));
        ProductResponse blue = createProduct(tenant, Map.of("name", "iPhone 13 256GB Blue", "sku", "GR-2",
                "unitOfMeasure", "PIECE"));
        assertThat(black.groupId()).isEqualTo(iphone.id());
        assertThat(black.groupName()).isEqualTo("iPhone 13");
        assertThat(blue.groupId()).isNull();

        ProductResponse joined = updateProduct(tenant, blue.id(), Map.of("groupId", iphone.id()));
        assertThat(joined.groupName()).isEqualTo("iPhone 13");
        assertThat(list(tenant)).singleElement().satisfies(group -> assertThat(group.productCount()).isEqualTo(2));

        ResponseEntity<ProductGroupResponse> renamed = restTemplate.exchange("/api/product-groups/" + iphone.id(),
                HttpMethod.PUT, new HttpEntity<>(new ProductGroupRequest("Apple iPhone 13"), json(tenant)),
                ProductGroupResponse.class);
        assertThat(renamed.getBody().name()).isEqualTo("Apple iPhone 13");
        assertThat(get(tenant, black.id()).groupName()).isEqualTo("Apple iPhone 13");

        ProductResponse cleared = updateProduct(tenant, blue.id(), Map.of("clearGroup", true));
        assertThat(cleared.groupId()).isNull();

        // Move to another group: the products go across and the old group is removed.
        ProductGroupResponse apple = create(tenant, "Apple phones").getBody();
        ResponseEntity<ProductGroupResponse> moved = restTemplate.exchange(
                "/api/product-groups/" + iphone.id() + "/move-to/" + apple.id(), HttpMethod.POST,
                new HttpEntity<>(json(tenant)), ProductGroupResponse.class);
        assertThat(moved.getBody().productCount()).isEqualTo(1);
        assertThat(get(tenant, black.id()).groupId()).isEqualTo(apple.id());
        assertThat(list(tenant)).extracting(ProductGroupResponse::name).containsExactly("Apple phones");

        // Removing a group keeps its products, each on its own.
        restTemplate.exchange("/api/product-groups/" + apple.id(), HttpMethod.DELETE, new HttpEntity<>(json(tenant)), Void.class);
        assertThat(list(tenant)).isEmpty();
        assertThat(get(tenant, black.id()).groupId()).isNull();
    }

    @Test
    void tickedProductsArePutInAGroupAndTheOnesInAnotherAreNamedFirst() {
        TenantLoginResponse tenant = signup("Groups Place Co");
        ProductGroupResponse twelve = create(tenant, "iPhone 12").getBody();
        ProductGroupResponse thirteen = create(tenant, "iPhone 13").getBody();
        ProductResponse black = createProduct(tenant, Map.of("name", "iPhone 13 128GB Black", "sku", "GP-1", "unitOfMeasure", "PIECE"));
        ProductResponse blue = createProduct(tenant, Map.of("name", "iPhone 13 256GB Blue", "sku", "GP-2",
                "unitOfMeasure", "PIECE", "groupId", twelve.id()));
        List<UUID> ticked = List.of(black.id(), blue.id());

        // Off: refused.
        ResponseEntity<String> whileOff = restTemplate.exchange("/api/product-groups/" + thirteen.id() + "/products",
                HttpMethod.POST, new HttpEntity<>(new ProductPlacement(ticked), json(tenant)), String.class);
        assertThat(whileOff.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        restTemplate.exchange("/api/product-groups/settings", HttpMethod.PUT,
                new HttpEntity<>(new ProductGroupSettings(true), json(tenant)), ProductGroupSettings.class);

        // Before: only Blue is in a group, and which one is said.
        List<ProductPlacement.InGroup> before = restTemplate.exchange("/api/product-groups/of-products", HttpMethod.POST,
                new HttpEntity<>(new ProductPlacement(ticked), json(tenant)),
                new ParameterizedTypeReference<List<ProductPlacement.InGroup>>() {}).getBody();
        assertThat(before).singleElement().satisfies(row -> {
            assertThat(row.productName()).isEqualTo("iPhone 13 256GB Blue");
            assertThat(row.groupName()).isEqualTo("iPhone 12");
        });

        ProductPlacement.Placed placed = restTemplate.exchange("/api/product-groups/" + thirteen.id() + "/products",
                HttpMethod.POST, new HttpEntity<>(new ProductPlacement(ticked), json(tenant)), ProductPlacement.Placed.class).getBody();
        assertThat(placed.placed()).isEqualTo(2);
        assertThat(placed.group().productCount()).isEqualTo(2);
        assertThat(get(tenant, blue.id()).groupId()).as("moved out of iPhone 12").isEqualTo(thirteen.id());

        // Tapping the group lists what's in it.
        List<ProductPlacement.Member> members = restTemplate.exchange("/api/product-groups/" + thirteen.id() + "/products",
                HttpMethod.GET, new HttpEntity<>(json(tenant)), new ParameterizedTypeReference<List<ProductPlacement.Member>>() {}).getBody();
        assertThat(members).extracting(ProductPlacement.Member::name).containsExactly("iPhone 13 128GB Black", "iPhone 13 256GB Blue");
        assertThat(list(tenant)).filteredOn(group -> group.name().equals("iPhone 12"))
                .singleElement().satisfies(group -> assertThat(group.productCount()).isZero());

        // Another company's products are left alone.
        TenantLoginResponse other = signup("Groups Place Other Co");
        ProductResponse theirs = createProduct(other, Map.of("name", "Their phone", "sku", "GP-X", "unitOfMeasure", "PIECE"));
        ProductPlacement.Placed none = restTemplate.exchange("/api/product-groups/" + thirteen.id() + "/products",
                HttpMethod.POST, new HttpEntity<>(new ProductPlacement(List.of(theirs.id())), json(tenant)),
                ProductPlacement.Placed.class).getBody();
        assertThat(none.placed()).isZero();
    }

    @Test
    void anotherCompanysGroupCannotBeUsedOrSeen() {
        TenantLoginResponse owner = signup("Groups Owner Co");
        TenantLoginResponse other = signup("Groups Other Co");
        ProductGroupResponse theirs = create(owner, "Coke").getBody();
        assertThat(list(other)).isEmpty();
        ResponseEntity<String> refused = restTemplate.exchange("/api/products", HttpMethod.POST,
                multipart(other, Map.of("name", "Coke 35cl", "sku", "GR-X", "unitOfMeasure", "PIECE", "groupId", theirs.id())),
                String.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(restTemplate.exchange("/api/product-groups/" + theirs.id(), HttpMethod.DELETE,
                new HttpEntity<>(json(other)), Void.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private ProductGroupSettings settings(TenantLoginResponse tenant) {
        return restTemplate.exchange("/api/product-groups/settings", HttpMethod.GET, new HttpEntity<>(json(tenant)),
                ProductGroupSettings.class).getBody();
    }

    private ResponseEntity<ProductGroupResponse> create(TenantLoginResponse tenant, String name) {
        return restTemplate.exchange("/api/product-groups", HttpMethod.POST,
                new HttpEntity<>(new ProductGroupRequest(name), json(tenant)), ProductGroupResponse.class);
    }

    private List<ProductGroupResponse> list(TenantLoginResponse tenant) {
        return restTemplate.exchange("/api/product-groups", HttpMethod.GET, new HttpEntity<>(json(tenant)),
                new ParameterizedTypeReference<List<ProductGroupResponse>>() {}).getBody();
    }

    private ProductResponse createProduct(TenantLoginResponse tenant, Map<String, Object> product) {
        ResponseEntity<ProductResponse> response = restTemplate.exchange("/api/products", HttpMethod.POST,
                multipart(tenant, product), ProductResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return response.getBody();
    }

    private ProductResponse updateProduct(TenantLoginResponse tenant, UUID id, Map<String, Object> patch) {
        ResponseEntity<ProductResponse> response = restTemplate.exchange("/api/products/" + id, HttpMethod.PUT,
                multipart(tenant, patch), ProductResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private ProductResponse get(TenantLoginResponse tenant, UUID id) {
        return restTemplate.exchange("/api/products/" + id, HttpMethod.GET, new HttpEntity<>(json(tenant)),
                ProductResponse.class).getBody();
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
            throw new AssertionError("signup " + raw.getStatusCode() + " " + raw.getHeaders() + " " + raw.getBody());
        }
        return new tools.jackson.databind.json.JsonMapper().readValue(raw.getBody(), TenantLoginResponse.class);
    }
}
