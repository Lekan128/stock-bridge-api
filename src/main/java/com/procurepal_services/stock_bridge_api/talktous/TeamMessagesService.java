package com.procurepal_services.stock_bridge_api.talktous;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The team's Messages inbox, for super admins. Waiting reads oldest first, as a queue: the person who has waited
 * longest is next, and the promise is a reply within 2 hours. The other tabs are history and read newest first.
 */
@Service
@RequiredArgsConstructor
public class TeamMessagesService {

    static final Set<String> STATUSES = Set.of("WAITING", "REPLIED", "DONE", "IDEA");
    /** The promise on the Talk to us sheet: Olalekan replies in under 2 hours. */
    static final int REPLY_PROMISE_MINUTES = 120;

    private static final String SELECT = """
            SELECT m.id, m.client_id, m.company_name, m.business_id, m.sender_name, m.body, m.page_label, m.page_path,
                   m.branch_name, m.device, m.reply_on, m.reply_to, m.photo_name, m.photo_data IS NOT NULL AS has_photo,
                   m.status, m.team_note, m.replied_at, m.created_at
            FROM contact_messages m
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public record MessageView(UUID id, UUID clientId, String companyName, String businessId, String senderName,
            String body, String pageLabel, String pagePath, String branchName, String device, String replyOn,
            String replyTo, boolean hasPhoto, String photoName, String status, String note, OffsetDateTime repliedAt,
            OffsetDateTime createdAt) {
    }

    /** Each tab's count, and how the 2-hour promise is going over the last 30 days. */
    public record Counts(int waiting, int replied, int done, int ideas, int all, Integer medianMinutesToReply,
            Integer percentWithinPromise) {
    }

    /** {@code status} moves it; {@code note} (blank clears it) is the team's own. */
    public record Update(String status, String note) {
    }

    public record StoredPhoto(String name, String type, byte[] data) {
    }

    /** @param tab WAITING, REPLIED, DONE or IDEA; null for every message. */
    @Transactional(readOnly = true)
    public Page<MessageView> list(String tab, Pageable pageable) {
        if (tab != null && !STATUSES.contains(tab)) {
            throw new IllegalArgumentException("Unknown tab: " + tab);
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("status", tab)
                .addValue("limit", pageable.getPageSize())
                .addValue("offset", pageable.getOffset());
        String where = tab == null ? "" : " WHERE m.status = :status";
        String order = "WAITING".equals(tab) ? " ORDER BY m.created_at ASC" : " ORDER BY m.created_at DESC";
        List<MessageView> rows = jdbc.query(SELECT + where + order + " LIMIT :limit OFFSET :offset", params, this::view);
        Long total = jdbc.queryForObject("SELECT count(*) FROM contact_messages m" + where, params, Long.class);
        return new PageImpl<>(rows, pageable, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public Counts counts() {
        return jdbc.queryForObject("""
                SELECT count(*) FILTER (WHERE status = 'WAITING') AS waiting,
                       count(*) FILTER (WHERE status = 'REPLIED') AS replied,
                       count(*) FILTER (WHERE status = 'DONE') AS done,
                       count(*) FILTER (WHERE status = 'IDEA') AS ideas,
                       count(*) AS all_messages,
                       (SELECT round(percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM replied_at - created_at) / 60))
                          FROM contact_messages WHERE replied_at IS NOT NULL AND created_at > now() - interval '30 days') AS median_minutes,
                       (SELECT round(100.0 * count(*) FILTER (WHERE replied_at - created_at <= make_interval(mins => :promise))
                                     / NULLIF(count(*), 0))
                          FROM contact_messages WHERE replied_at IS NOT NULL AND created_at > now() - interval '30 days') AS within
                FROM contact_messages
                """,
                Map.of("promise", REPLY_PROMISE_MINUTES),
                (rs, rowNum) -> new Counts(
                        rs.getInt("waiting"),
                        rs.getInt("replied"),
                        rs.getInt("done"),
                        rs.getInt("ideas"),
                        rs.getInt("all_messages"),
                        rs.getObject("median_minutes") == null ? null : rs.getInt("median_minutes"),
                        rs.getObject("within") == null ? null : rs.getInt("within")));
    }

    /**
     * Moves a message along. The first move out of WAITING stamps replied_at, and nothing later changes it: that is
     * the reply time, and a message moved back to WAITING was still answered.
     */
    @Transactional
    public MessageView update(UUID id, Update request) {
        String status = request.status() == null || request.status().isBlank() ? null : request.status().trim();
        if (status != null && !STATUSES.contains(status)) {
            throw new TalkToUsException("A message is Waiting, Replied, Done or an Idea.");
        }
        int updated = jdbc.update("""
                UPDATE contact_messages SET status = COALESCE(CAST(:status AS VARCHAR), status), updated_at = now(),
                    replied_at = CASE WHEN replied_at IS NULL AND COALESCE(CAST(:status AS VARCHAR), 'WAITING') <> 'WAITING'
                                      THEN now() ELSE replied_at END,
                    team_note = CASE WHEN :hasNote THEN CAST(:note AS TEXT) ELSE team_note END
                WHERE id = :id
                """,
                new MapSqlParameterSource()
                        .addValue("id", id)
                        .addValue("status", status)
                        .addValue("hasNote", request.note() != null)
                        .addValue("note", request.note() == null || request.note().isBlank() ? null : request.note().strip()));
        if (updated == 0) {
            throw new TalkToUsException("That message isn't there any more.", HttpStatus.NOT_FOUND);
        }
        return jdbc.query(SELECT + " WHERE m.id = :id", Map.of("id", id), this::view).getFirst();
    }

    @Transactional(readOnly = true)
    public StoredPhoto photo(UUID id) {
        List<StoredPhoto> found = jdbc.query(
                "SELECT photo_name, photo_type, photo_data FROM contact_messages WHERE id = :id AND photo_data IS NOT NULL",
                Map.of("id", id),
                (rs, rowNum) -> new StoredPhoto(rs.getString("photo_name"), rs.getString("photo_type"), rs.getBytes("photo_data")));
        if (found.isEmpty()) {
            throw new TalkToUsException("That message has no photo.", HttpStatus.NOT_FOUND);
        }
        return found.getFirst();
    }

    private MessageView view(ResultSet rs, int rowNum) throws SQLException {
        return new MessageView(
                rs.getObject("id", UUID.class),
                rs.getObject("client_id", UUID.class),
                rs.getString("company_name"),
                rs.getString("business_id"),
                rs.getString("sender_name"),
                rs.getString("body"),
                rs.getString("page_label"),
                rs.getString("page_path"),
                rs.getString("branch_name"),
                rs.getString("device"),
                rs.getString("reply_on"),
                rs.getString("reply_to"),
                rs.getBoolean("has_photo"),
                rs.getString("photo_name"),
                rs.getString("status"),
                rs.getString("team_note"),
                rs.getObject("replied_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
