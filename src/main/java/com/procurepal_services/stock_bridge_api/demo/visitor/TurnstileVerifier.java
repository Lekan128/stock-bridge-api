package com.procurepal_services.stock_bridge_api.demo.visitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Asks Cloudflare whether the browser passed the Turnstile check before a new demo is made (TRY_THE_DEMO_PLAN.md
 * §2.9). A token works once and lives five minutes - Cloudflare's rules. When Cloudflare can't be reached the answer
 * is no: the demo cap is small, so failing safe costs one retry, failing open could hand bots every demo.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TurnstileVerifier {

    static final String ACTION = "demo_start";
    private static final URI SITEVERIFY = URI.create("https://challenges.cloudflare.com/turnstile/v0/siteverify");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final VisitorDemoProperties properties;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    public enum Outcome { PASSED, FAILED, UNREACHABLE }

    public Outcome verify(String token, String remoteIp) {
        if (token == null || token.isBlank() || token.length() > 2048 || properties.turnstileSecret() == null) {
            return Outcome.FAILED;
        }
        String form = "secret=" + encode(properties.turnstileSecret()) + "&response=" + encode(token)
                + (remoteIp == null ? "" : "&remoteip=" + encode(remoteIp));
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(SITEVERIFY)
                    .timeout(Duration.ofSeconds(6))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Turnstile siteverify answered {}", response.statusCode());
                return Outcome.UNREACHABLE;
            }
            JsonNode body = JSON.readTree(response.body());
            if (!body.path("success").asBoolean(false)) {
                log.info("Turnstile check refused: {}", body.path("error-codes"));
                return Outcome.FAILED;
            }
            // The widget names its action; a token minted for another of our forms isn't good here. Test keys
            // answer without one.
            String action = body.path("action").asText("");
            if (!properties.usesTestKey() && !action.isEmpty() && !ACTION.equals(action)) {
                log.info("Turnstile token was for action '{}', not {}", action, ACTION);
                return Outcome.FAILED;
            }
            return Outcome.PASSED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.UNREACHABLE;
        } catch (Exception e) {
            log.warn("Turnstile siteverify failed: {}", e.getMessage());
            return Outcome.UNREACHABLE;
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
