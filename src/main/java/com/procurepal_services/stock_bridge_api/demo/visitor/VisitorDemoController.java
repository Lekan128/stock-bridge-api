package com.procurepal_services.stock_bridge_api.demo.visitor;

import com.procurepal_services.stock_bridge_api.auth.ApiError;
import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.security.AuthenticatedUserPrincipal;
import com.procurepal_services.stock_bridge_api.security.SuperAdminPrincipal;
import com.procurepal_services.stock_bridge_api.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Try the demo" (TRY_THE_DEMO_PLAN.md). The public part has no sign-in by design - a visitor has no account; the
 * browser's random key finds its own demo, a Cloudflare Turnstile check stands in front of a new one, and the limits
 * per address and in all are in {@link VisitorDemoService}. Same HAZARD as every permitAll path: no tenant filter, so
 * every query here names what it reads.
 */
@RestController
@RequiredArgsConstructor
public class VisitorDemoController {

    private final VisitorDemoService visitorDemoService;
    private final VisitorDemoPeople visitorDemoPeople;
    private final VisitorDemoTour visitorDemoTour;

    /** {@code kind}: RESTAURANT or SHOP, the visitor's choice (version 4); absent is the restaurant. */
    public record StartRequest(String browserKey, String turnstileToken, String kind) {
        public StartRequest(String browserKey, String turnstileToken) {
            this(browserKey, turnstileToken, null);
        }
    }

    public record StatusRequest(String browserKey) {
    }

    /** Whether visitors can start demos here, and how long unused before one ends (for the page's words). */
    @GetMapping("/api/public/demo")
    public Map<String, Object> info() {
        return Map.of("available", visitorDemoService.available(), "idleMinutes", visitorDemoService.idleMinutes());
    }

    @PostMapping("/api/public/demo/start")
    public VisitorDemoService.DemoState start(@RequestBody StartRequest request, HttpServletRequest http) {
        return visitorDemoService.start(request.browserKey(), request.turnstileToken(), http.getRemoteAddr(),
                VisitorDemoKind.from(request.kind()));
    }

    @PostMapping("/api/public/demo/status")
    public VisitorDemoService.DemoState status(@RequestBody StatusRequest request) {
        return visitorDemoService.status(request.browserKey());
    }

    /** The visitor did something in their demo (sent at most once a minute). */
    @PostMapping("/api/demo/seen")
    public ResponseEntity<Void> seen() {
        visitorDemoService.seen(TenantContext.get());
        return ResponseEntity.noContent().build();
    }

    /** "End demo": the sign-in stops now; the demo is deleted at the keeper's next run (5 minutes at most). */
    @PostMapping("/api/demo/end")
    public Map<String, Object> end() {
        return Map.of("ended", visitorDemoService.end(TenantContext.get()));
    }

    /** "Try it as" (version 2): the demo's people, by role. Only inside the caller's own visitor demo. */
    @GetMapping("/api/demo/people")
    public List<VisitorDemoPeople.Person> people(@AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return visitorDemoPeople.people(principal.getClientId(), principal.getUserId());
    }

    /** "Things to try" (version 5): which of this person's tasks are done. Only inside the caller's own visitor demo. */
    @GetMapping("/api/demo/tour")
    public VisitorDemoTour.Tour tour(@AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return visitorDemoTour.tour(principal.getClientId(), principal.getUserId());
    }

    public record SwitchRequest(UUID userId) {
    }

    /** "Try it as": signed in as that person of the same demo, no password. Checked in VisitorDemoPeople. */
    @PostMapping("/api/demo/switch")
    public TenantLoginResponse switchPerson(@RequestBody SwitchRequest request,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return visitorDemoPeople.switchTo(principal.getClientId(), principal.getUserId(), request.userId());
    }

    @GetMapping("/api/superadmin/visitor-demos")
    public VisitorDemoService.Summary summary() {
        return visitorDemoService.summary();
    }

    public record SettingsRequest(int idleMinutes) {
    }

    @PutMapping("/api/superadmin/visitor-demos/settings")
    public VisitorDemoService.Summary updateSettings(@RequestBody SettingsRequest request,
            @AuthenticationPrincipal SuperAdminPrincipal principal) {
        UUID by = principal.getSuperAdminId();
        visitorDemoService.setIdleMinutes(request.idleMinutes(), by);
        return visitorDemoService.summary();
    }

    @ExceptionHandler(VisitorDemoService.DemoRefusedException.class)
    public ResponseEntity<ApiError> refused(VisitorDemoService.DemoRefusedException e) {
        return ResponseEntity.status(e.status()).body(new ApiError(e.getMessage()));
    }
}
