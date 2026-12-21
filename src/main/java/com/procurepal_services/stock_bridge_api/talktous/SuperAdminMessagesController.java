package com.procurepal_services.stock_bridge_api.talktous;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The team's Messages inbox (Super Admin › Messages); SecurityConfig keeps /api/superadmin/** to super admins. */
@RestController
@RequestMapping("/api/superadmin/messages")
@RequiredArgsConstructor
public class SuperAdminMessagesController {

    private final TeamMessagesService messages;

    /** @param tab WAITING, REPLIED, DONE or IDEA; absent for every message. */
    @GetMapping
    public Page<TeamMessagesService.MessageView> list(
            @RequestParam(required = false) String tab, @PageableDefault(size = 20) Pageable pageable) {
        return messages.list(tab, pageable);
    }

    @GetMapping("/counts")
    public TeamMessagesService.Counts counts() {
        return messages.counts();
    }

    @PatchMapping("/{id}")
    public TeamMessagesService.MessageView update(@PathVariable UUID id, @RequestBody TeamMessagesService.Update request) {
        return messages.update(id, request);
    }

    /** The photo sent with a message, shown in the inbox. Never sniffed as anything but what it says it is. */
    @GetMapping("/{id}/photo")
    public ResponseEntity<byte[]> photo(@PathVariable UUID id) {
        TeamMessagesService.StoredPhoto photo = messages.photo(id);
        MediaType type;
        try {
            type = MediaType.parseMediaType(photo.type());
        } catch (IllegalArgumentException e) {
            type = MediaType.APPLICATION_OCTET_STREAM;
        }
        if (!"image".equals(type.getType()) || type.getSubtype().contains("svg")) {
            type = MediaType.APPLICATION_OCTET_STREAM;
        }
        return ResponseEntity.ok()
                .contentType(type)
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline()
                        .filename(photo.name() == null ? "photo" : photo.name(), StandardCharsets.UTF_8).build().toString())
                .body(photo.data());
    }
}
