package com.procurepal_services.stock_bridge_api.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import com.procurepal_services.stock_bridge_api.imports.dto.ImportSessionResponse;
import com.procurepal_services.stock_bridge_api.imports.dto.PasteRequest;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.util.LinkedMultiValueMap;

/**
 * Automatic SKUs (SETTINGS_WAYFINDING_PLAN.md §5b; owner, 2026-12-08), with app.skus.automatic-at-signup on as in
 * production. The local profile the other tests run under keeps it off, so their companies type their own SKUs.
 *
 * <p>They fill only the blanks: a SKU someone typed, or a code in an uploaded sheet, is kept; an empty one is made from
 * the pattern, like RICE-0001.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
@TestPropertySource(properties = "app.skus.automatic-at-signup=true")
class AutomaticSkusAtSignupIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";

    @Autowired
    private TestRestTemplate restTemplate;

    /** A new company starts with automatic SKUs on, the name and a number. */
    @Test
    void newCompanyStartsWithAutomaticSkusOn() {
        TenantLoginResponse tenant = signup("Sku Kitchen");
        ResponseEntity<Map<String, Object>> settings = restTemplate.exchange("/api/products/sku-settings", HttpMethod.GET,
                new HttpEntity<>(json(tenant)), new ParameterizedTypeReference<>() {});
        assertThat(settings.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(settings.getBody()).containsEntry("enabled", true).containsEntry("pattern", "{NAME:4}-{SEQ:4}");
    }

    /** A product added with no SKU gets one from the pattern: Rice is RICE-0001. */
    @Test
    void aProductAddedWithNoSkuGetsOneLikeRice0001() {
        TenantLoginResponse tenant = signup("Rice Kitchen");
        ResponseEntity<Map<String, Object>> made = addProduct(tenant, "Rice", null);
        assertThat(made.getStatusCode().is2xxSuccessful()).as(String.valueOf(made.getBody())).isTrue();
        assertThat(made.getBody()).containsEntry("sku", "RICE-0001");
    }

    /** A SKU someone typed is kept, even with automatic SKUs on; one already used is refused, as always. */
    @Test
    void aTypedSkuIsKeptAndATakenOneRefused() {
        TenantLoginResponse tenant = signup("Own Codes Kitchen");
        ResponseEntity<Map<String, Object>> typed = addProduct(tenant, "Rice", "MY-RICE-7");
        assertThat(typed.getStatusCode().is2xxSuccessful()).as(String.valueOf(typed.getBody())).isTrue();
        assertThat(typed.getBody()).containsEntry("sku", "MY-RICE-7");

        ResponseEntity<Map<String, Object>> taken = addProduct(tenant, "Brown rice", "MY-RICE-7");
        assertThat(taken.getStatusCode().is4xxClientError()).isTrue();

        // The blanks still come from the pattern, and skip a code someone typed that it would have made.
        addProduct(tenant, "Beans", "BEAN-0001");
        assertThat(addProduct(tenant, "Beans, honey", null).getBody()).containsEntry("sku", "BEAN-0002");
    }

    /**
     * An uploaded list keeps its own codes and fills the empty ones - including skipping a code typed further down the
     * same sheet, which isn't saved yet when the blanks are made.
     */
    @Test
    void anUploadKeepsItsCodesAndFillsTheBlanks() throws Exception {
        TenantLoginResponse tenant = signup("Upload Kitchen");
        ResponseEntity<ImportSessionResponse> pasted = restTemplate.exchange("/api/imports/paste", HttpMethod.POST,
                new HttpEntity<>(new PasteRequest(
                        "Product name\tYour code\tComes in\tSize of one\tPrice you pay for one\n"
                                + "Rice (Mama Gold)\tOWN-RICE\tBag\t50 kg\t42000\n"
                                + "Garri\t\tBag\t50 kg\t30000\n"
                                + "Onion\t\tBasket\t30 kg\t29000\n"
                                + "Onion, red\tONIO-0001\tBasket\t30 kg\t31000\n",
                        "PRODUCT_CATALOG", null, null, null, null), json(tenant)),
                ImportSessionResponse.class);
        assertThat(pasted.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ImportSessionResponse session = pasted.getBody();
        assertThat(session.errorCount()).as("an empty code is not an error with automatic SKUs on").isZero();

        ResponseEntity<String> commit = restTemplate.exchange("/api/imports/" + session.id() + "/commit",
                HttpMethod.POST, new HttpEntity<>(json(tenant)), String.class);
        assertThat(commit.getStatusCode().is2xxSuccessful()).as(commit.getBody()).isTrue();
        for (int attempt = 0; attempt < 120; attempt++) {
            ImportSessionResponse now = restTemplate.exchange("/api/imports/" + session.id(), HttpMethod.GET,
                    new HttpEntity<>(json(tenant)), ImportSessionResponse.class).getBody();
            if (!"COMMITTING".equals(now.status().name())) {
                assertThat(now.status().name()).isEqualTo("COMMITTED");
                break;
            }
            Thread.sleep(250);
        }

        Map<String, String> skuByName = new HashMap<>();
        Map<String, Object> page = restTemplate.exchange("/api/products?size=50", HttpMethod.GET, new HttpEntity<>(json(tenant)),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) page.get("content");
        content.forEach(product -> skuByName.put((String) product.get("name"), (String) product.get("sku")));
        assertThat(skuByName)
                .containsEntry("Rice (Mama Gold)", "OWN-RICE")
                .containsEntry("Garri", "GARR-0001")
                .containsEntry("Onion, red", "ONIO-0001")
                .containsEntry("Onion", "ONIO-0002");
    }

    // ------------------------------------------------------------------------------ helpers ----

    private ResponseEntity<Map<String, Object>> addProduct(TenantLoginResponse tenant, String name, String sku) {
        HttpHeaders headers = json(tenant);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        HttpHeaders partHeaders = new HttpHeaders();
        partHeaders.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> product = new HashMap<>();
        product.put("name", name);
        product.put("unitOfMeasure", "KG");
        if (sku != null) {
            product.put("sku", sku);
        }
        LinkedMultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("product", new HttpEntity<>(product, partHeaders));
        return restTemplate.exchange("/api/products", HttpMethod.POST, new HttpEntity<>(form, headers),
                new ParameterizedTypeReference<>() {});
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
        TenantLoginResponse body = restTemplate.postForObject("/api/clients/signup", request, TenantLoginResponse.class);
        assertThat(body).isNotNull();
        return body;
    }
}
