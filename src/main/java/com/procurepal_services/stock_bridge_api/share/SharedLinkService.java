package com.procurepal_services.stock_bridge_api.share;

import com.procurepal_services.stock_bridge_api.branch.BranchAccessService;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Links to picked products (GADGET_SELLERS_PLAN.md §9.2, §9.5): ticked products for one customer at
 * /s/&lt;catalogue name&gt;/&lt;code&gt;, at prices set for this link, working 24 hours unless 3 or 7 days are picked. Edited
 * in place ("Updated 2:40pm" on the customer's page), ended early on request. The seller-only name is deleted when it
 * ends; an ended link says so for 30 days, then goes. Plain SQL naming the company in every query (the customer's page
 * is public, tenant filter off).
 */
@Service
@RequiredArgsConstructor
public class SharedLinkService {

    static final Set<Integer> DAYS = Set.of(1, 3, 7);
    static final int MAX_ITEMS = 100;
    /** An ended link still says "This link has ended" this long, then it's gone. */
    static final Duration ENDED_KEPT = Duration.ofDays(30);
    private static final String CODE_LETTERS = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final NamedParameterJdbcTemplate jdbc;
    private final BranchAccessService branchAccessService;
    private final ShareService shareService;

    public record ItemInput(UUID productId, BigDecimal price) {}

    /** A new link, or a change to one: absent fields are left on a change. {@code days}: 1, 3 or 7 from now. */
    public record LinkInput(UUID branchId, String name, Boolean showsPrices, Integer days, List<ItemInput> items) {}

    /** One product on a link: its price here, and today's (to show when it was changed). */
    public record Item(UUID productId, String name, BigDecimal price, BigDecimal todayPrice, String priceUnit) {}

    public record LinkSummary(UUID id, UUID branchId, String code, String catalogueName, String name, String label,
            int productCount, boolean showsPrices, OffsetDateTime endsAt, OffsetDateTime createdAt, OffsetDateTime changedAt,
            String createdBy) {}

    public record LinkDetail(LinkSummary link, List<Item> items) {}

    /** What a customer sees; {@code ended} with no products once it has ended. */
    public record PublicLink(boolean ended, ShareService.PublicCatalogue catalogue, OffsetDateTime endsAt,
            OffsetDateTime changedAt, String catalogueName) {}

    // ------------------------------------------------------------------------------------------------ seller

    /** Today's prices for the ticked products at a branch, for the share sheet to start from. */
    @Transactional(readOnly = true)
    public List<Item> preview(UUID clientId, UUID branchId, List<UUID> productIds, UUID userId) {
        requireBranch(branchId, userId);
        return todayItems(clientId, branchId, distinct(productIds));
    }

    @Transactional
    public LinkDetail create(UUID clientId, LinkInput input, UUID userId, boolean mayPrice) {
        shareService.requireOn(clientId);
        requireBranch(input.branchId(), userId);
        List<UUID> productIds = distinct(input.items() == null ? List.of() : input.items().stream().map(ItemInput::productId).toList());
        if (productIds.isEmpty()) {
            throw new ShareException(HttpStatus.BAD_REQUEST, "Pick at least one product to share.");
        }
        // The address starts with the branch's catalogue name, so the branch needs one.
        shareService.ensureLinkFor(clientId, input.branchId());
        int days = days(input.days(), 1);
        UUID id = UUID.randomUUID();
        String code = newCode();
        jdbc.update("""
                INSERT INTO shared_links (id, client_id, branch_id, code, name, shows_prices, ends_at, created_by)
                VALUES (:id, :client, :branch, :code, :name, :prices, now() + make_interval(days => :days), :user)
                """, new MapSqlParameterSource()
                        .addValue("id", id).addValue("client", clientId).addValue("branch", input.branchId())
                        .addValue("code", code).addValue("name", tidyName(input.name()))
                        .addValue("prices", !Boolean.FALSE.equals(input.showsPrices())).addValue("days", days)
                        .addValue("user", userId));
        writeItems(clientId, id, input.branchId(), input.items(), Map.of(), mayPrice);
        return detail(clientId, id, userId);
    }

    /** The links still working at a branch (everyone's, with who made them), newest first; {@code q} finds by name. */
    @Transactional(readOnly = true)
    public List<LinkSummary> working(UUID clientId, UUID branchId, String q, UUID userId) {
        List<UUID> seen = branchAccessService.viewBranchIds(userId);
        if (branchId != null && !seen.contains(branchId)) {
            return List.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource("client", clientId)
                .addValue("branches", branchId != null ? List.of(branchId) : seen.isEmpty() ? List.of(new UUID(0, 0)) : seen)
                .addValue("q", q == null || q.isBlank() ? null : "%" + q.trim().toLowerCase()
                        .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%", java.sql.Types.VARCHAR);
        return jdbc.query(summarySql("""
                s.client_id = :client AND s.branch_id IN (:branches) AND s.ends_at > now()
                  AND (CAST(:q AS VARCHAR) IS NULL OR lower(COALESCE(s.name, '')) LIKE :q)
                """) + " ORDER BY s.created_at DESC LIMIT 200", params, (rs, i) -> summary(rs));
    }

    @Transactional(readOnly = true)
    public LinkDetail detail(UUID clientId, UUID id, UUID userId) {
        LinkSummary link = summaryOf(clientId, id, userId);
        Map<UUID, Item> today = new HashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT i.product_id, i.price, i.price_unit FROM shared_link_items i
                WHERE i.shared_link_id = :id AND i.client_id = :client ORDER BY i.position
                """, Map.of("id", id, "client", clientId));
        List<UUID> productIds = rows.stream().map(row -> (UUID) row.get("product_id")).toList();
        for (Item item : todayItems(clientId, link.branchId(), productIds)) {
            today.put(item.productId(), item);
        }
        List<Item> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Item now = today.get((UUID) row.get("product_id"));
            if (now == null) {
                continue; // Deleted, or no longer for this branch: not shown.
            }
            BigDecimal price = (BigDecimal) row.get("price");
            items.add(new Item(now.productId(), now.name(), price != null ? price : now.todayPrice(), now.todayPrice(),
                    row.get("price_unit") != null ? (String) row.get("price_unit") : now.priceUnit()));
        }
        return new LinkDetail(link, items);
    }

    @Transactional
    public LinkDetail change(UUID clientId, UUID id, LinkInput input, UUID userId, boolean mayPrice) {
        LinkSummary link = summaryOf(clientId, id, userId);
        if (link.endsAt().isBefore(OffsetDateTime.now())) {
            throw new ShareException(HttpStatus.CONFLICT, "This link has ended. Share the products again for a new one.");
        }
        MapSqlParameterSource params = new MapSqlParameterSource("id", id).addValue("client", clientId);
        if (input.name() != null) {
            jdbc.update("UPDATE shared_links SET name = :name, updated_at = now() WHERE id = :id AND client_id = :client",
                    params.addValue("name", tidyName(input.name())));
        }
        boolean customerSeesChange = false;
        if (input.showsPrices() != null && input.showsPrices() != link.showsPrices()) {
            jdbc.update("UPDATE shared_links SET shows_prices = :prices WHERE id = :id AND client_id = :client",
                    params.addValue("prices", input.showsPrices()));
            customerSeesChange = true;
        }
        if (input.days() != null) {
            jdbc.update("UPDATE shared_links SET ends_at = now() + make_interval(days => :days) WHERE id = :id AND client_id = :client",
                    params.addValue("days", days(input.days(), 1)));
        }
        if (input.items() != null) {
            if (input.items().isEmpty()) {
                throw new ShareException(HttpStatus.BAD_REQUEST, "A link needs at least one product. To stop it, end it.");
            }
            Map<UUID, Map<String, Object>> before = new HashMap<>();
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT product_id, price, price_unit FROM shared_link_items WHERE shared_link_id = :id AND client_id = :client",
                    Map.of("id", id, "client", clientId))) {
                before.put((UUID) row.get("product_id"), row);
            }
            jdbc.update("DELETE FROM shared_link_items WHERE shared_link_id = :id AND client_id = :client", Map.of("id", id, "client", clientId));
            writeItems(clientId, id, link.branchId(), input.items(), before, mayPrice);
            customerSeesChange = customerSeesChange || itemsChanged(before, clientId, id);
        }
        jdbc.update("UPDATE shared_links SET updated_at = now()" + (customerSeesChange ? ", changed_at = now()" : "")
                + " WHERE id = :id AND client_id = :client", Map.of("id", id, "client", clientId));
        return detail(clientId, id, userId);
    }

    /** "End this link now": it stops at once, and its name goes. */
    @Transactional
    public void end(UUID clientId, UUID id, UUID userId) {
        summaryOf(clientId, id, userId);
        jdbc.update("""
                UPDATE shared_links SET ends_at = LEAST(ends_at, now()), name = NULL, updated_at = now()
                WHERE id = :id AND client_id = :client
                """, Map.of("id", id, "client", clientId));
    }

    /** Names of ended links are deleted (owner, D7: nothing about a customer kept once it's done); old ones go. */
    @Scheduled(cron = "${app.share.cleanup-cron:0 7 * * * *}", zone = "UTC")
    @Transactional
    public void tidyEnded() {
        jdbc.update("UPDATE shared_links SET name = NULL WHERE ends_at <= now() AND name IS NOT NULL", Map.of());
        jdbc.update("DELETE FROM shared_links WHERE ends_at < :before",
                Map.of("before", OffsetDateTime.now().minus(ENDED_KEPT)));
    }

    // ------------------------------------------------------------------------------------------------ customer

    @Transactional(readOnly = true)
    public PublicLink open(String code) {
        if (code == null || code.length() > 16) {
            throw ShareException.linkNotWorking();
        }
        List<Map<String, Object>> found = jdbc.queryForList("""
                SELECT s.id, s.client_id, s.branch_id, s.shows_prices, s.ends_at, s.changed_at, s.ends_at <= now() AS ended,
                       (SELECT n.name FROM link_names n JOIN catalogue_links l ON l.id = n.catalogue_link_id
                         WHERE l.branch_id = s.branch_id AND l.client_id = s.client_id AND l.is_on AND n.retired_at IS NULL) AS catalogue_name
                FROM shared_links s
                JOIN clients c ON c.id = s.client_id AND c.is_active
                JOIN branches b ON b.id = s.branch_id AND b.client_id = s.client_id AND b.is_active
                WHERE s.code = :code
                """, Map.of("code", code));
        if (found.isEmpty()) {
            throw ShareException.linkNotWorking();
        }
        Map<String, Object> link = found.get(0);
        UUID clientId = (UUID) link.get("client_id");
        UUID branchId = (UUID) link.get("branch_id");
        UUID id = (UUID) link.get("id");
        boolean ended = (Boolean) link.get("ended");
        OffsetDateTime endsAt = toOffset(link.get("ends_at"));
        OffsetDateTime changedAt = toOffset(link.get("changed_at"));
        String catalogueName = (String) link.get("catalogue_name");

        List<Map<String, Object>> rows = ended ? List.of() : jdbc.queryForList("""
                SELECT product_id, price, price_unit FROM shared_link_items
                WHERE shared_link_id = :id AND client_id = :client ORDER BY position
                """, Map.of("id", id, "client", clientId));
        Map<UUID, BigDecimal> prices = new HashMap<>();
        Map<UUID, String> units = new HashMap<>();
        List<UUID> order = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            UUID productId = (UUID) row.get("product_id");
            order.add(productId);
            if (row.get("price") != null) {
                prices.put(productId, (BigDecimal) row.get("price"));
                units.put(productId, (String) row.get("price_unit"));
            }
        }
        ShareService.PublicCatalogue catalogue = shareService.picked(clientId, branchId, (Boolean) link.get("shows_prices"),
                catalogueName, order, prices, units);
        return new PublicLink(ended, catalogue, endsAt, changedAt, catalogueName);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private void requireBranch(UUID branchId, UUID userId) {
        if (branchId == null || !branchAccessService.viewBranchIds(userId).contains(branchId)) {
            throw new ShareException(HttpStatus.FORBIDDEN, "You can share only from the branches you work at.");
        }
    }

    private List<Item> todayItems(UUID clientId, UUID branchId, List<UUID> productIds) {
        if (productIds.isEmpty()) {
            return List.of();
        }
        Map<UUID, Item> byId = new HashMap<>();
        for (ShareService.PublicProduct product : shareService.picked(clientId, branchId, true, null, productIds, Map.of(), Map.of()).products()) {
            byId.put(product.id(), new Item(product.id(), product.name(), product.price(), product.price(),
                    product.priceUnit() != null ? product.priceUnit() : product.unit()));
        }
        return productIds.stream().map(byId::get).filter(java.util.Objects::nonNull).toList();
    }

    private void writeItems(UUID clientId, UUID id, UUID branchId, List<ItemInput> items, Map<UUID, Map<String, Object>> before,
            boolean mayPrice) {
        List<UUID> productIds = distinct(items.stream().map(ItemInput::productId).toList());
        if (productIds.size() > MAX_ITEMS) {
            throw new ShareException(HttpStatus.BAD_REQUEST, "Share up to " + MAX_ITEMS + " products in one link.");
        }
        Map<UUID, Item> today = new HashMap<>();
        for (Item item : todayItems(clientId, branchId, productIds)) {
            today.put(item.productId(), item);
        }
        if (today.size() != productIds.size()) {
            throw new ShareException(HttpStatus.BAD_REQUEST, "Some of these products aren't for this branch. Take them off and try again.");
        }
        Map<UUID, BigDecimal> typed = new HashMap<>();
        for (ItemInput item : items) {
            if (item.price() != null) {
                if (item.price().signum() < 0) {
                    throw new ShareException(HttpStatus.BAD_REQUEST, "A price can't be below zero.");
                }
                typed.put(item.productId(), item.price());
            }
        }
        int position = 0;
        for (UUID productId : productIds) {
            Item now = today.get(productId);
            Map<String, Object> was = before.get(productId);
            // A link's prices are what was shared: today's price, or one typed for this link by someone who may set
            // prices. Without that, what the link already had stays, and a new product takes today's.
            BigDecimal price;
            String unit;
            if (mayPrice && typed.containsKey(productId)) {
                price = typed.get(productId);
                unit = was != null && was.get("price_unit") != null ? (String) was.get("price_unit") : now.priceUnit();
            } else if (was != null) {
                price = (BigDecimal) was.get("price");
                unit = (String) was.get("price_unit");
            } else {
                price = now.todayPrice();
                unit = now.priceUnit();
            }
            jdbc.update("""
                    INSERT INTO shared_link_items (shared_link_id, product_id, client_id, position, price, price_unit)
                    VALUES (:id, :product, :client, :position, :price, :unit)
                    """, new MapSqlParameterSource().addValue("id", id).addValue("product", productId).addValue("client", clientId)
                            .addValue("position", position++).addValue("price", price).addValue("unit", unit));
        }
    }

    private boolean itemsChanged(Map<UUID, Map<String, Object>> before, UUID clientId, UUID id) {
        List<Map<String, Object>> after = jdbc.queryForList(
                "SELECT product_id, price FROM shared_link_items WHERE shared_link_id = :id AND client_id = :client",
                Map.of("id", id, "client", clientId));
        if (after.size() != before.size()) {
            return true;
        }
        for (Map<String, Object> row : after) {
            Map<String, Object> was = before.get((UUID) row.get("product_id"));
            if (was == null) {
                return true;
            }
            BigDecimal a = (BigDecimal) row.get("price");
            BigDecimal b = (BigDecimal) was.get("price");
            if (a == null ? b != null : b == null || a.compareTo(b) != 0) {
                return true;
            }
        }
        return false;
    }

    private LinkSummary summaryOf(UUID clientId, UUID id, UUID userId) {
        List<LinkSummary> found = jdbc.query(summarySql("s.client_id = :client AND s.id = :id"),
                Map.of("client", clientId, "id", id), (rs, i) -> summary(rs));
        if (found.isEmpty() || !branchAccessService.viewBranchIds(userId).contains(found.get(0).branchId())) {
            throw new ShareException(HttpStatus.NOT_FOUND, "We couldn't find that link.");
        }
        return found.get(0);
    }

    private static String summarySql(String where) {
        return """
                SELECT s.id, s.branch_id, s.code, s.name, s.shows_prices, s.ends_at, s.created_at, s.changed_at,
                       (SELECT n.name FROM link_names n JOIN catalogue_links l ON l.id = n.catalogue_link_id
                         WHERE l.branch_id = s.branch_id AND l.client_id = s.client_id AND n.retired_at IS NULL) AS catalogue_name,
                       (SELECT count(*) FROM shared_link_items i JOIN products p ON p.id = i.product_id AND p.is_active
                         WHERE i.shared_link_id = s.id) AS product_count,
                       (SELECT p.name FROM shared_link_items i JOIN products p ON p.id = i.product_id AND p.is_active
                         WHERE i.shared_link_id = s.id ORDER BY i.position LIMIT 1) AS first_product,
                       NULLIF(btrim(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')), '') AS full_name,
                       u.username
                FROM shared_links s
                LEFT JOIN users u ON u.id = s.created_by
                """ + " WHERE " + where;
    }

    private static LinkSummary summary(java.sql.ResultSet rs) throws java.sql.SQLException {
        int count = rs.getInt("product_count");
        String first = rs.getString("first_product");
        String label = first == null ? "No products" : count > 1 ? first + " + " + (count - 1) + " more" : first;
        String fullName = rs.getString("full_name");
        return new LinkSummary(rs.getObject("id", UUID.class), rs.getObject("branch_id", UUID.class), rs.getString("code"),
                rs.getString("catalogue_name"), rs.getString("name"), label, count, rs.getBoolean("shows_prices"),
                rs.getObject("ends_at", OffsetDateTime.class), rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("changed_at", OffsetDateTime.class), fullName != null ? fullName : rs.getString("username"));
    }

    private static int days(Integer days, int otherwise) {
        if (days == null) {
            return otherwise;
        }
        if (!DAYS.contains(days)) {
            throw new ShareException(HttpStatus.BAD_REQUEST, "A link works for 1, 3 or 7 days.");
        }
        return days;
    }

    private static String tidyName(String name) {
        if (name == null) {
            return null;
        }
        String tidy = name.trim().replaceAll("\\s+", " ");
        if (tidy.length() > 80) {
            throw new ShareException(HttpStatus.BAD_REQUEST, "Keep the name under 80 letters.");
        }
        return tidy.isEmpty() ? null : tidy;
    }

    private static List<UUID> distinct(List<UUID> ids) {
        return new ArrayList<>(new LinkedHashSet<>(ids.stream().filter(java.util.Objects::nonNull).toList()));
    }

    private String newCode() {
        for (int attempt = 0; attempt < 10; attempt++) {
            StringBuilder code = new StringBuilder(10);
            for (int i = 0; i < 10; i++) {
                code.append(CODE_LETTERS.charAt(RANDOM.nextInt(CODE_LETTERS.length())));
            }
            Integer taken = jdbc.queryForObject("SELECT count(*) FROM shared_links WHERE code = :code",
                    Map.of("code", code.toString()), Integer.class);
            if (taken != null && taken == 0) {
                return code.toString();
            }
        }
        throw new IllegalStateException("No free link code after 10 tries");
    }

    private static OffsetDateTime toOffset(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof OffsetDateTime offset) {
            return offset;
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant().atOffset(java.time.ZoneOffset.UTC);
        }
        return OffsetDateTime.parse(value.toString());
    }
}
