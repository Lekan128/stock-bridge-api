package com.procurepal_services.stock_bridge_api.talktous;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.verify;

import com.procurepal_services.stock_bridge_api.auth.dto.SuperAdminLoginRequest;
import com.procurepal_services.stock_bridge_api.auth.dto.SuperAdminLoginResponse;
import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import com.procurepal_services.stock_bridge_api.email.EmailNotificationService;
import com.procurepal_services.stock_bridge_api.entity.SuperAdmin;
import com.procurepal_services.stock_bridge_api.push.CapturingPushTransport;
import com.procurepal_services.stock_bridge_api.push.PushTestDevice;
import com.procurepal_services.stock_bridge_api.repository.SuperAdminRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Talk to us, written in the app (V124): kept for the team's Messages inbox, the team's phones told at once, the
 * support inbox emailed, and the 2-hour reply clock stopped by the first reply. The tables are shared with everything
 * else on this database, so this asserts on its own rows.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
class TalkToUsIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";
    private static final String ANDROID_CHROME =
            "Mozilla/5.0 (Linux; Android 14; SM-A146B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36";
    /** The smallest PNG: one transparent pixel. */
    private static final byte[] PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==");

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private SuperAdminRepository superAdminRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private CapturingPushTransport pushes;

    @MockitoBean
    private EmailNotificationService emails;

    private final List<UUID> companies = new ArrayList<>();
    private final List<String> endpoints = new ArrayList<>();

    /** The push services, kept in memory: what would have reached each phone. */
    @TestConfiguration
    static class Pushes {
        @Bean
        @Primary
        CapturingPushTransport capturingPushTransport() {
            return new CapturingPushTransport();
        }
    }

    @AfterEach
    void removeWhatThisTestMade() {
        for (UUID company : companies) {
            jdbc.update("DELETE FROM contact_messages WHERE client_id = ?", company);
        }
        for (String endpoint : endpoints) {
            jdbc.update("DELETE FROM team_push_subscriptions WHERE endpoint = ?", endpoint);
        }
    }

    @Test
    void aMessageWaitsForTheTeamWhoAreToldOnTheirPhonesAndByEmail() throws Exception {
        String admin = superAdminToken();
        PushTestDevice teamPhone = new PushTestDevice();
        endpoints.add(teamPhone.endpoint());
        assertThat(exchange(admin, HttpMethod.POST, "/api/superadmin/push/subscriptions", teamPhone.subscription(), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(exchange(admin, HttpMethod.POST, "/api/superadmin/push/subscriptions/check",
                Map.of("endpoint", teamPhone.endpoint()), Map.class).getBody()).containsEntry("on", true);

        TenantLoginResponse owner = signup("Ivy Kitchen");
        Map<?, ?> details = exchange(owner.tokens().accessToken(), HttpMethod.GET, "/api/talk-to-us", null, Map.class).getBody();
        assertThat(details.get("email")).as("the owner signed up with their email").isEqualTo(owner.user().username());

        ResponseEntity<Map> sent = send(owner, Map.of(
                "message", "The till won't let me sell Coke 50cl at Lekki.",
                "replyOn", "WHATSAPP",
                "replyTo", "0803 123 4567",
                "pageLabel", "Record a sale",
                "pagePath", "/app/sell",
                "branchName", "Lekki"), PNG, "screen.png", "image/png");
        assertThat(sent.getStatusCode()).as(String.valueOf(sent.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(sent.getBody().get("replyTo")).as("typed any way, kept as +234").isEqualTo("+2348031234567");
        UUID id = UUID.fromString((String) sent.getBody().get("id"));

        CapturingPushTransport.Sent alert = pushes.to(teamPhone.endpoint(), 1).getFirst();
        JsonNode push = JsonMapper.builder().build().readTree(teamPhone.read(alert.body()));
        assertThat(push.get("title").asString()).startsWith(owner.user().username() + " at Ivy Kitchen").endsWith(" on Record a sale");
        assertThat(push.get("body").asString()).isEqualTo("The till won't let me sell Coke 50cl at Lekki.");
        assertThat(push.get("url").asString()).isEqualTo("/admin/messages?open=" + id);
        verify(emails).talkToUsMessage(argThat(email -> email.message().startsWith("The till won't")
                && email.companyName().startsWith("Ivy Kitchen") && email.photo() && "Lekki".equals(email.branchName())));

        Map<String, Object> waiting = find(admin, "WAITING", id);
        assertThat(waiting).isNotNull();
        assertThat(waiting.get("senderName")).isEqualTo(owner.user().username());
        assertThat(waiting.get("businessId")).isEqualTo(owner.user().clientIdentifier());
        assertThat(waiting.get("pageLabel")).isEqualTo("Record a sale");
        assertThat(waiting.get("device")).isEqualTo("Android phone, Chrome");
        assertThat(waiting.get("hasPhoto")).isEqualTo(true);
        assertThat(waiting.get("repliedAt")).isNull();

        ResponseEntity<byte[]> photo = exchange(admin, HttpMethod.GET, "/api/superadmin/messages/" + id + "/photo", null, byte[].class);
        assertThat(photo.getHeaders().getContentType()).isEqualTo(MediaType.IMAGE_PNG);
        assertThat(photo.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(photo.getBody()).isEqualTo(PNG);

        // The first reply stops the clock; moving it on, or back, never moves it; a note stays until changed.
        Map<?, ?> replied = exchange(admin, HttpMethod.PATCH, "/api/superadmin/messages/" + id,
                Map.of("status", "REPLIED", "note", "Lekki price missing"), Map.class).getBody();
        assertThat(replied.get("repliedAt")).isNotNull();
        assertThat(replied.get("note")).isEqualTo("Lekki price missing");
        Map<?, ?> idea = exchange(admin, HttpMethod.PATCH, "/api/superadmin/messages/" + id, Map.of("status", "IDEA"), Map.class).getBody();
        assertThat(idea.get("repliedAt")).isEqualTo(replied.get("repliedAt"));
        assertThat(idea.get("note")).isEqualTo("Lekki price missing");
        assertThat(find(admin, "IDEA", id)).isNotNull();
        assertThat(find(admin, "WAITING", id)).isNull();
        Map<?, ?> counts = exchange(admin, HttpMethod.GET, "/api/superadmin/messages/counts", null, Map.class).getBody();
        assertThat(counts.get("medianMinutesToReply")).isNotNull();
        assertThat(counts.get("percentWithinPromise")).isNotNull();
    }

    @Test
    void mistakesAreRefusedPlainlyAndOnlyTheTeamSeesTheInbox() {
        TenantLoginResponse owner = signup("Refusals Shop");
        assertThat(send(owner, Map.of("message", "  ", "replyOn", "EMAIL", "replyTo", "a@b.co"), null, null, null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> badNumber = send(owner, Map.of("message", "Hi", "replyOn", "WHATSAPP", "replyTo", "12345"), null, null, null);
        assertThat(badNumber.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((String) badNumber.getBody().get("message")).contains("WhatsApp number");
        assertThat(send(owner, Map.of("message", "Hi", "replyOn", "EMAIL", "replyTo", "not an email"), null, null, null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(send(owner, Map.of("message", "Hi", "replyOn", "EMAIL", "replyTo", "a@b.co"),
                "<svg onload=alert(1)>".getBytes(), "x.svg", "image/svg+xml").getStatusCode())
                .as("only real photos").isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(exchange(owner.tokens().accessToken(), HttpMethod.GET, "/api/superadmin/messages", null, String.class)
                .getStatusCode().is2xxSuccessful()).as("a company's token can't read the inbox").isFalse();
        assertThat(restTemplate.getForEntity("/api/superadmin/messages", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange(superAdminToken(), HttpMethod.GET, "/api/superadmin/messages?tab=SOMETHING", null, String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void someoneWritingTenTimesInAnHourIsAskedToUseWhatsApp() {
        TenantLoginResponse owner = signup("Busy Shop");
        UUID userId = owner.user().id();
        UUID clientId = companies.getLast();
        for (int i = 0; i < TalkToUsService.PER_HOUR; i++) {
            jdbc.update("""
                    INSERT INTO contact_messages (id, client_id, user_id, company_name, business_id, sender_name, body, reply_on, reply_to)
                    VALUES (?, ?, ?, 'Busy Shop', 'busy', 'Owner', 'Hello', 'EMAIL', 'a@b.co')
                    """, UUID.randomUUID(), clientId, userId);
        }
        ResponseEntity<Map> refused = send(owner, Map.of("message", "Hi again", "replyOn", "EMAIL", "replyTo", "a@b.co"), null, null, null);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat((String) refused.getBody().get("message")).contains("WhatsApp us");
    }

    @Test
    void aTestAlertReachesOnlyTheTeamMemberWhoAskedAndAPhoneCanBeTurnedOff() {
        String mine = superAdminToken();
        String theirs = superAdminToken();
        PushTestDevice myPhone = new PushTestDevice();
        PushTestDevice theirPhone = new PushTestDevice();
        endpoints.add(myPhone.endpoint());
        endpoints.add(theirPhone.endpoint());
        exchange(mine, HttpMethod.POST, "/api/superadmin/push/subscriptions", myPhone.subscription(), String.class);
        exchange(theirs, HttpMethod.POST, "/api/superadmin/push/subscriptions", theirPhone.subscription(), String.class);

        assertThat(exchange(mine, HttpMethod.POST, "/api/superadmin/push/test", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(pushes.to(myPhone.endpoint(), 1)).hasSize(1);
        assertThat(pushes.to(theirPhone.endpoint(), 0)).isEmpty();

        exchange(mine, HttpMethod.DELETE, "/api/superadmin/push/subscriptions", Map.of("endpoint", myPhone.endpoint()), String.class);
        assertThat(exchange(mine, HttpMethod.POST, "/api/superadmin/push/subscriptions/check",
                Map.of("endpoint", myPhone.endpoint()), Map.class).getBody()).containsEntry("on", false);
    }

    @Test
    void theDeviceIsSaidPlainly() {
        assertThat(Devices.describe(ANDROID_CHROME)).isEqualTo("Android phone, Chrome");
        assertThat(Devices.describe("Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) "
                + "Version/17.5 Mobile/15E148 Safari/604.1")).isEqualTo("iPhone, Safari");
        assertThat(Devices.describe("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                + "Chrome/131.0 Safari/537.36 Edg/131.0")).isEqualTo("Windows computer, Edge");
        assertThat(Devices.describe(null)).isNull();
    }

    private ResponseEntity<Map> send(TenantLoginResponse who, Map<String, String> fields, byte[] photo, String name, String type) {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        fields.forEach(body::add);
        if (photo != null) {
            HttpHeaders part = new HttpHeaders();
            part.setContentType(MediaType.parseMediaType(type));
            body.add("photo", new HttpEntity<>(new ByteArrayResource(photo) {
                @Override
                public String getFilename() {
                    return name;
                }
            }, part));
        }
        HttpHeaders headers = auth(who.tokens().accessToken());
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        headers.set(HttpHeaders.USER_AGENT, ANDROID_CHROME);
        return restTemplate.exchange("/api/talk-to-us", HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private Map<String, Object> find(String token, String tab, UUID id) {
        ResponseEntity<PageResponse> page = restTemplate.exchange("/api/superadmin/messages?tab=" + tab + "&size=1000",
                HttpMethod.GET, new HttpEntity<>(auth(token)), new ParameterizedTypeReference<>() {});
        assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
        return page.getBody().content().stream().filter(row -> id.toString().equals(row.get("id"))).findFirst().orElse(null);
    }

    private <T> ResponseEntity<T> exchange(String token, HttpMethod method, String path, Object body, Class<T> type) {
        return restTemplate.exchange(path, method, new HttpEntity<>(body, auth(token)), type);
    }

    private TenantLoginResponse signup(String name) {
        String unique = UUID.randomUUID().toString();
        TenantLoginResponse response = restTemplate.postForObject("/api/clients/signup",
                new ClientSignupRequest(name + " " + unique.substring(0, 8), null, "owner-" + unique + "@example.com", PASSWORD, PASSWORD),
                TenantLoginResponse.class);
        companies.add(jdbc.queryForObject("SELECT client_id FROM users WHERE id = ?", UUID.class, response.user().id()));
        return response;
    }

    private String superAdminToken() {
        String username = "superadmin-" + UUID.randomUUID();
        superAdminRepository.save(SuperAdmin.builder().username(username).passwordHash(passwordEncoder.encode(PASSWORD)).build());
        SuperAdminLoginResponse response = restTemplate.postForObject("/api/superadmin/auth/login",
                new SuperAdminLoginRequest(username, PASSWORD), SuperAdminLoginResponse.class);
        return response.tokens().accessToken();
    }

    private HttpHeaders auth(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    private record PageResponse(List<Map<String, Object>> content) {
    }
}
