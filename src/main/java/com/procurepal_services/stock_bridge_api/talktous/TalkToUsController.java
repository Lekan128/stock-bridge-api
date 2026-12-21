package com.procurepal_services.stock_bridge_api.talktous;

import com.procurepal_services.stock_bridge_api.security.AuthenticatedUserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Talk to us from the app: everyone signed in to a company can write, whatever their role. Only their own details are
 * read, so nothing here takes an id.
 */
@RestController
@RequestMapping("/api/talk-to-us")
@RequiredArgsConstructor
public class TalkToUsController {

    private final TalkToUsService service;

    /** Where a reply can reach the person signed in, to fill "Reply to me on". */
    @GetMapping
    public TalkToUsService.ReplyDetails replyDetails(@AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return service.replyDetails(principal.getClientId(), principal.getUserId());
    }

    /** Multipart, for the optional photo; the device is the browser's own User-Agent. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TalkToUsService.MessageSent send(
            @RequestParam("message") String message,
            @RequestParam("replyOn") String replyOn,
            @RequestParam("replyTo") String replyTo,
            @RequestParam(value = "pageLabel", required = false) String pageLabel,
            @RequestParam(value = "pagePath", required = false) String pagePath,
            @RequestParam(value = "branchName", required = false) String branchName,
            @RequestPart(value = "photo", required = false) MultipartFile photo,
            @RequestHeader(value = HttpHeaders.USER_AGENT, required = false) String userAgent,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        return service.send(principal.getClientId(), principal.getUserId(),
                new TalkToUsService.NewMessage(message, replyOn, replyTo, pageLabel, pagePath, branchName, Devices.describe(userAgent)),
                photo);
    }
}
