package com.procurepal_services.stock_bridge_api.push;

import com.procurepal_services.stock_bridge_api.security.SuperAdminPrincipal;
import jakarta.validation.Valid;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The team's phones, told when a customer writes from Talk to us (V124). The team has no Slack or Chat space to post
 * to and the paid WhatsApp API is out (owner, 2026-12-21), so the alert is the app's own notification. Same shape as
 * {@link PushController}, for a super admin; SecurityConfig keeps /api/superadmin/** to them.
 */
@RestController
@RequestMapping("/api/superadmin/push")
@RequiredArgsConstructor
public class TeamPushController {

    private final PushService pushService;

    @GetMapping("/key")
    public Map<String, String> key() {
        return Map.of("publicKey", pushService.publicKey());
    }

    /** Whether this device already gets the team's alerts. */
    @PostMapping("/subscriptions/check")
    public Map<String, Boolean> check(
            @RequestBody PushController.Unsubscribe request, @AuthenticationPrincipal SuperAdminPrincipal principal) {
        return Map.of("on", pushService.teamDeviceOn(principal.getSuperAdminId(), request.endpoint()));
    }

    @PostMapping("/subscriptions")
    public ResponseEntity<Void> subscribe(
            @Valid @RequestBody PushController.SubscriptionRequest request,
            @RequestHeader(value = HttpHeaders.USER_AGENT, required = false) String userAgent,
            @AuthenticationPrincipal SuperAdminPrincipal principal) {
        if (!request.endpoint().startsWith("https://")) {
            return ResponseEntity.badRequest().build();
        }
        pushService.subscribeTeam(principal.getSuperAdminId(), request.endpoint(), request.keys().p256dh(),
                request.keys().auth(), userAgent);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/subscriptions")
    public ResponseEntity<Void> unsubscribe(
            @Valid @RequestBody PushController.Unsubscribe request, @AuthenticationPrincipal SuperAdminPrincipal principal) {
        pushService.unsubscribeTeam(principal.getSuperAdminId(), request.endpoint());
        return ResponseEntity.noContent().build();
    }

    /** A test alert to this super admin's own phones, so they see it work before a customer writes. */
    @PostMapping("/test")
    public ResponseEntity<Void> test(@AuthenticationPrincipal SuperAdminPrincipal principal) {
        pushService.notifyTeam(principal.getSuperAdminId(), new PushMessage("Talk to us alerts are on",
                "You'll get one like this when a customer writes.", "team-test", "/admin/messages", false));
        return ResponseEntity.noContent().build();
    }
}
