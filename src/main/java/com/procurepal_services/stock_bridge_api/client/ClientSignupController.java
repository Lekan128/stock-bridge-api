package com.procurepal_services.stock_bridge_api.client;

import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import com.procurepal_services.stock_bridge_api.demo.visitor.VisitorDemoService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Slf4j
@RestController
@RequestMapping("/api/clients")
@RequiredArgsConstructor
public class ClientSignupController {

    private final ClientSignupService clientSignupService;
    private final VisitorDemoService visitorDemoService;

    @PostMapping("/signup")
    public TenantLoginResponse signup(
            @Valid @RequestBody ClientSignupRequest request, HttpServletRequest httpRequest) {
        // getRemoteAddr is the real client once server.forward-headers-strategy is native - see
        // application.yml for why that is safe behind Render's proxy.
        TenantLoginResponse session = clientSignupService.signup(request, httpRequest.getRemoteAddr());
        // From the demo: only now the company is saved, its demo goes. Never in the way of the signup itself.
        if (request.demoBrowserKey() != null) {
            try {
                visitorDemoService.signedUp(request.demoBrowserKey(), session.user().id());
            } catch (RuntimeException e) {
                log.warn("Signup from the demo: couldn't end the demo", e);
            }
        }
        return session;
    }
}
