package com.procurepal_services.stock_bridge_api.setup;

import com.procurepal_services.stock_bridge_api.auth.ApiError;
import com.procurepal_services.stock_bridge_api.security.AuthenticatedUserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Set-up after signup (V117, SetupService): the owner's three steps. */
@RestController
@RequestMapping("/api/setup")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('MANAGE_COMPANY_PROFILE')")
public class SetupController {

    private final SetupService setupService;

    @GetMapping
    public SetupService.State state(@AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return setupService.state(principal.getClientId());
    }

    /** Next, Back and "Finish later": keeps the answers and where set-up stands. */
    @PutMapping
    public SetupService.State save(@AuthenticationPrincipal AuthenticatedUserPrincipal principal,
            @RequestBody SetupService.Progress progress) {
        return setupService.save(principal.getClientId(), progress);
    }

    /** "Start with these", or skipping the last step: applies every answer. */
    @PostMapping("/finish")
    public SetupService.State finish(@AuthenticationPrincipal AuthenticatedUserPrincipal principal,
            @RequestBody SetupService.Finish finish) {
        return setupService.finish(principal.getClientId(), principal.getUserId(), finish);
    }

    /** The checklist's "Choose what you use" was opened. */
    @PostMapping("/features-seen")
    public ResponseEntity<Void> featuresSeen(@AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        setupService.featuresSeen(principal.getClientId());
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(SetupRefusedException.class)
    public ResponseEntity<ApiError> refused(SetupRefusedException ex) {
        return ResponseEntity.status(ex.getStatus()).body(new ApiError(ex.getMessage()));
    }
}
