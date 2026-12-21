package com.procurepal_services.stock_bridge_api.talktous;

import com.procurepal_services.stock_bridge_api.email.EmailNotificationService;
import com.procurepal_services.stock_bridge_api.founding.WhatsAppNumbers;
import com.procurepal_services.stock_bridge_api.push.PushMessage;
import com.procurepal_services.stock_bridge_api.push.PushService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * Talk to us, written in the app (owner, 2026-12-21). WhatsApp is the main way in, because that is where the team
 * answers fastest; this is for people who can't use it. A message is kept for the team's Messages inbox, and the team
 * is told at once on their phones (the app's own notifications) and by email to the support inbox.
 *
 * <p>Who wrote, from which company, page, branch and device comes with the message, so nobody has to explain where
 * they were. The reply goes to the person who wrote, never to their company's number: staff are told it doesn't go to
 * their boss.
 */
@Service
@RequiredArgsConstructor
public class TalkToUsService {

    static final int MAX_BODY = 4000;
    static final int MAX_PHOTO_BYTES = 5 * 1024 * 1024;
    /** A person who writes this often in an hour is better on WhatsApp, and a script can't fill the inbox. */
    static final int PER_HOUR = 10;
    static final Set<String> PHOTO_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp", "gif", "heic", "heif");
    static final Set<String> PHOTO_TYPES = Set.of(
            "image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif", "application/octet-stream");

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private final NamedParameterJdbcTemplate jdbc;
    private final EmailNotificationService emails;
    private final PushService pushService;

    /** Where a reply can reach this person, as far as the app knows: they can change either before sending. */
    public record ReplyDetails(String firstName, String whatsapp, String email) {
    }

    /** What they wrote and where they were. */
    public record NewMessage(String message, String replyOn, String replyTo, String pageLabel, String pagePath,
            String branchName, String device) {
    }

    public record MessageSent(UUID id, String replyOn, String replyTo, OffsetDateTime createdAt) {
    }

    @Transactional(readOnly = true)
    public ReplyDetails replyDetails(UUID clientId, UUID userId) {
        Map<String, Object> row = person(clientId, userId);
        String username = (String) row.get("username");
        String whatsapp = firstNumber((String) row.get("phone"), username,
                // The owner's number is the company's: only the owner's reply goes there.
                Boolean.TRUE.equals(row.get("is_root")) ? (String) row.get("client_phone") : null);
        String email = row.get("email") != null && EMAIL.matcher((String) row.get("email")).matches()
                ? (String) row.get("email")
                : username != null && EMAIL.matcher(username).matches() ? username : null;
        return new ReplyDetails(name(row), whatsapp, email);
    }

    @Transactional
    public MessageSent send(UUID clientId, UUID userId, NewMessage message, MultipartFile photo) {
        String body = message.message() == null ? "" : message.message().strip();
        if (body.isEmpty()) {
            throw new TalkToUsException("Write what's happening first.");
        }
        if (body.length() > MAX_BODY) {
            throw new TalkToUsException("That's over " + MAX_BODY + " letters. Send the rest on WhatsApp, or in a second message.");
        }
        String replyOn = message.replyOn() == null ? "" : message.replyOn().trim().toUpperCase(Locale.ROOT);
        String replyTo = switch (replyOn) {
            case "WHATSAPP" -> WhatsAppNumbers.normalise(message.replyTo()).orElseThrow(() ->
                    new TalkToUsException("Type a WhatsApp number we can reply to, like 0803 123 4567."));
            case "EMAIL" -> {
                String email = message.replyTo() == null ? "" : message.replyTo().trim();
                if (!EMAIL.matcher(email).matches() || email.length() > 255) {
                    throw new TalkToUsException("Type an email address we can reply to.");
                }
                yield email;
            }
            default -> throw new TalkToUsException("Choose WhatsApp or email for our reply.");
        };
        Integer lastHour = jdbc.queryForObject(
                "SELECT count(*) FROM contact_messages WHERE user_id = :userId AND created_at > now() - interval '1 hour'",
                Map.of("userId", userId), Integer.class);
        if (lastHour != null && lastHour >= PER_HOUR) {
            throw new TalkToUsException("You've sent " + PER_HOUR + " messages in the last hour. WhatsApp us instead, it's quicker.",
                    HttpStatus.TOO_MANY_REQUESTS);
        }
        Photo picture = photo(photo);

        Map<String, Object> row = person(clientId, userId);
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        String sender = name(row);
        String companyName = (String) row.get("client_name");
        String businessId = (String) row.get("client_slug");
        String pageLabel = cut(message.pageLabel(), 120);
        String branchName = cut(message.branchName(), 255);
        jdbc.update("""
                INSERT INTO contact_messages (id, client_id, user_id, company_name, business_id, sender_name, body,
                    page_label, page_path, branch_name, device, reply_on, reply_to, photo_name, photo_type, photo_data, created_at, updated_at)
                VALUES (:id, :clientId, :userId, :companyName, :businessId, :sender, :body,
                    :pageLabel, :pagePath, :branchName, :device, :replyOn, :replyTo, :photoName, :photoType, :photoData, :now, :now)
                """, new MapSqlParameterSource()
                        .addValue("id", id)
                        .addValue("clientId", clientId)
                        .addValue("userId", userId)
                        .addValue("companyName", companyName)
                        .addValue("businessId", businessId)
                        .addValue("sender", sender)
                        .addValue("body", body)
                        .addValue("pageLabel", pageLabel)
                        .addValue("pagePath", cut(message.pagePath(), 300))
                        .addValue("branchName", branchName)
                        .addValue("device", cut(message.device(), 300))
                        .addValue("replyOn", replyOn)
                        .addValue("replyTo", replyTo)
                        .addValue("photoName", picture == null ? null : picture.name())
                        .addValue("photoType", picture == null ? null : picture.type())
                        .addValue("photoData", picture == null ? null : picture.data())
                        .addValue("now", now));

        String where = pageLabel == null ? "" : " on " + pageLabel;
        pushService.notifyTeam(new PushMessage(sender + " at " + companyName + where,
                body.length() > 140 ? body.substring(0, 139) + "…" : body,
                "message-" + id, "/admin/messages?open=" + id, false));
        emails.talkToUsMessage(new EmailNotificationService.TalkToUsAlert(sender, companyName, businessId, body,
                pageLabel, branchName, replyOn, replyTo, picture != null, now));
        return new MessageSent(id, replyOn, replyTo, now);
    }

    private Map<String, Object> person(UUID clientId, UUID userId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT u.username, u.first_name, u.last_name, u.email, u.phone, u.is_root,
                       c.name AS client_name, c.slug AS client_slug, c.phone AS client_phone
                FROM users u JOIN clients c ON c.id = u.client_id
                WHERE u.id = :userId AND u.client_id = :clientId
                """, Map.of("userId", userId, "clientId", clientId));
        if (rows.isEmpty()) {
            throw new TalkToUsException("We couldn't find your account. Sign in again, or WhatsApp us.", HttpStatus.NOT_FOUND);
        }
        return rows.getFirst();
    }

    /** "Ada Okafor", else the login (an email or a phone number is still someone the team can reach). */
    private static String name(Map<String, Object> row) {
        String first = (String) row.get("first_name");
        String last = (String) row.get("last_name");
        String full = ((first == null ? "" : first.trim()) + " " + (last == null ? "" : last.trim())).trim();
        return full.isEmpty() ? (String) row.get("username") : full;
    }

    private static String firstNumber(String... candidates) {
        for (String candidate : candidates) {
            var number = WhatsAppNumbers.normalise(candidate);
            if (number.isPresent()) {
                return number.get();
            }
        }
        return null;
    }

    private static String cut(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    private record Photo(String name, String type, byte[] data) {
    }

    /** What a photo is, by its name, when the phone didn't say. */
    private static String photoType(String extension) {
        return "jpg".equals(extension) ? "image/jpeg" : "image/" + extension;
    }

    private static Photo photo(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return null;
        }
        String name = file.getOriginalFilename() == null || file.getOriginalFilename().isBlank()
                ? "photo" : file.getOriginalFilename().replaceAll("[\\\\/\\r\\n]", "_");
        String extension = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
        // Pictures only, by name and by type: an SVG or a page passed off as a photo is never kept.
        if (!PHOTO_EXTENSIONS.contains(extension) || !(type.isBlank() || PHOTO_TYPES.contains(type))) {
            throw new TalkToUsException("Add a photo or a screenshot (JPEG, PNG or HEIC).");
        }
        if (file.getSize() > MAX_PHOTO_BYTES) {
            throw new TalkToUsException("That photo is over 5 MB. Send it on WhatsApp instead.");
        }
        try {
            String stored = type.isBlank() || type.equals("application/octet-stream") ? photoType(extension) : type;
            return new Photo(cut(name, 255), stored, file.getBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
