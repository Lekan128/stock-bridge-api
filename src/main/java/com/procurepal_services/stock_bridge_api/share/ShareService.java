package com.procurepal_services.stock_bridge_api.share;

import com.procurepal_services.stock_bridge_api.branch.BranchAccessService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Share products (GADGET_SELLERS_PLAN.md §9): the company switch, each branch's catalogue link and its name, and what a
 * customer sees when they open one. Plain SQL naming the company in every query: the public page runs with no signed-in
 * person, so the tenant filter is off there (SecurityConfig's HAZARD note).
 *
 * <p>Switching sharing off stops new links, never ones already sent (owner, D8): a catalogue link works until it is
 * turned off itself. No customer details are kept anywhere.
 */
@Service
@RequiredArgsConstructor
public class ShareService {

    /** A name given up keeps opening its link this long, so links already sent keep working (§9.3). */
    static final Duration OLD_NAME_WORKS = Duration.ofDays(30);
    /** And nobody else can take it for this long, so nobody can pose as the company that had it. */
    static final Duration OLD_NAME_HELD = Duration.ofDays(90);
    static final int PAGE = 48;
    private static final int RENAMES_PER_HOUR = 20;

    private final NamedParameterJdbcTemplate jdbc;
    private final BranchAccessService branchAccessService;
    private final Map<UUID, Deque<Instant>> renameTries = new ConcurrentHashMap<>();

    public record Settings(boolean on, List<BranchLink> links) {}

    /** A branch's catalogue link; {@code name} absent until first shared. {@code whatsapp} is the number used. */
    public record BranchLink(UUID branchId, String branchName, boolean mainBranch, String name, boolean showsPrices,
            boolean linkOn, String whatsapp, boolean whatsappOwn) {}

    /** A change to a link; absent fields are left. {@code whatsapp} blank goes back to the branch's or company's phone. */
    public record LinkChange(Boolean showsPrices, Boolean linkOn, String whatsapp) {}

    /** What a customer sees. {@code branchName} only when the company has several branches. */
    public record PublicCatalogue(String name, String companyName, String logoUrl, String branchName, String currency,
            boolean showsPrices, boolean showsStock, String whatsapp, List<PublicProduct> products, int page, boolean hasMore) {}

    /** One product: {@code price} only with prices shown; {@code stock} (IN_STOCK, FEW_LEFT, SOLD_OUT) only for a selling company. */
    public record PublicProduct(UUID id, String name, String groupName, String imageUrl, String category, String unit,
            BigDecimal price, String priceUnit, String stock) {}

    // ------------------------------------------------------------------------------------------------ company switch

    @Transactional(readOnly = true)
    public Settings settings(UUID clientId) {
        boolean on = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT shares_products FROM clients WHERE id = :client", Map.of("client", clientId), Boolean.class));
        List<BranchLink> links = jdbc.query("""
                SELECT b.id, b.name, b.is_default, n.name AS link_name, l.id AS link_id,
                       COALESCE(l.shows_prices, TRUE) AS shows_prices, COALESCE(l.is_on, FALSE) AS link_on,
                       COALESCE(l.whatsapp, b.phone, c.phone) AS whatsapp, l.whatsapp IS NOT NULL AS whatsapp_own
                FROM branches b
                JOIN clients c ON c.id = b.client_id
                LEFT JOIN catalogue_links l ON l.branch_id = b.id AND l.client_id = b.client_id
                LEFT JOIN link_names n ON n.catalogue_link_id = l.id AND n.retired_at IS NULL
                WHERE b.client_id = :client AND (b.is_active OR l.is_on)
                ORDER BY b.is_default DESC, b.name
                """, Map.of("client", clientId), (rs, i) -> new BranchLink(
                        rs.getObject("id", UUID.class), rs.getString("name"), rs.getBoolean("is_default"),
                        rs.getString("link_name"), rs.getBoolean("shows_prices"),
                        rs.getObject("link_id") != null && rs.getBoolean("link_on"),
                        rs.getString("whatsapp"), rs.getBoolean("whatsapp_own")));
        return new Settings(on, links);
    }

    @Transactional
    public Settings setOn(UUID clientId, boolean on) {
        jdbc.update("UPDATE clients SET shares_products = :on, updated_at = now() WHERE id = :client",
                Map.of("on", on, "client", clientId));
        return settings(clientId);
    }

    // ------------------------------------------------------------------------------------------------ a branch's link

    /** Sharing a branch's catalogue: made the first time, with a random name. Needs the switch on and the branch seen. */
    @Transactional
    public BranchLink share(UUID clientId, UUID branchId, UUID userId) {
        requireOn(clientId);
        if (!branchAccessService.viewBranchIds(userId).contains(branchId)) {
            throw new ShareException(HttpStatus.FORBIDDEN, "You can share only the branches you work at.");
        }
        UUID linkId = ensureLink(clientId, branchId);
        jdbc.update("UPDATE catalogue_links SET is_on = TRUE, updated_at = now() WHERE id = :link AND NOT is_on",
                Map.of("link", linkId));
        return link(clientId, branchId);
    }

    @Transactional
    public BranchLink change(UUID clientId, UUID branchId, LinkChange change) {
        UUID linkId = existingLink(clientId, branchId);
        if (linkId == null) {
            requireOn(clientId);
            linkId = ensureLink(clientId, branchId);
        }
        MapSqlParameterSource params = new MapSqlParameterSource("link", linkId);
        if (change.showsPrices() != null) {
            jdbc.update("UPDATE catalogue_links SET shows_prices = :v, updated_at = now() WHERE id = :link",
                    params.addValue("v", change.showsPrices()));
        }
        if (change.linkOn() != null) {
            if (change.linkOn()) {
                requireOn(clientId);
            }
            jdbc.update("UPDATE catalogue_links SET is_on = :on, updated_at = now() WHERE id = :link",
                    params.addValue("on", change.linkOn()));
        }
        if (change.whatsapp() != null) {
            String number = change.whatsapp().trim();
            if (!number.isEmpty() && WhatsappNumbers.digits(number, null) == null) {
                throw new ShareException(HttpStatus.BAD_REQUEST, "Type the number with its country code, like +234 803 123 4567.");
            }
            if (number.length() > 32) {
                throw new ShareException(HttpStatus.BAD_REQUEST, "That number is too long.");
            }
            jdbc.update("UPDATE catalogue_links SET whatsapp = :w, updated_at = now() WHERE id = :link",
                    params.addValue("w", number.isEmpty() ? null : number));
        }
        return link(clientId, branchId);
    }

    /**
     * A new name for a branch's link (§9.3). Every name that can't be had gets the same "Not available": a word we keep,
     * a lookalike of our names, the company's own Business ID, or a name someone has or gave up less than 90 days ago.
     */
    @Transactional
    public BranchLink rename(UUID clientId, UUID branchId, String requested, UUID userId) {
        limitRenames(userId);
        String problem = LinkNames.shapeProblem(requested);
        if (problem != null) {
            throw new ShareException(HttpStatus.BAD_REQUEST, problem);
        }
        String name = LinkNames.tidy(requested);
        String key = LinkNames.key(name);
        String businessId = jdbc.queryForObject("SELECT slug FROM clients WHERE id = :client", Map.of("client", clientId), String.class);
        if (LinkNames.refused(name, businessId)) {
            throw ShareException.notAvailable();
        }
        UUID linkId = existingLink(clientId, branchId);
        if (linkId == null) {
            requireOn(clientId);
            linkId = ensureLink(clientId, branchId);
        }
        List<Map<String, Object>> holders = jdbc.queryForList(
                "SELECT catalogue_link_id, retired_at FROM link_names WHERE name_key = :key FOR UPDATE", Map.of("key", key));
        if (!holders.isEmpty()) {
            Map<String, Object> holder = holders.get(0);
            UUID holderLink = (UUID) holder.get("catalogue_link_id");
            OffsetDateTime retiredAt = toOffset(holder.get("retired_at"));
            if (holderLink.equals(linkId) && retiredAt == null) {
                // The same name, written differently: only how it's shown changes.
                jdbc.update("UPDATE link_names SET name = :name WHERE name_key = :key", Map.of("name", name, "key", key));
                return link(clientId, branchId);
            }
            boolean stillHeld = retiredAt == null || retiredAt.isAfter(OffsetDateTime.now().minus(OLD_NAME_HELD));
            if (!holderLink.equals(linkId) && stillHeld) {
                throw ShareException.notAvailable();
            }
            // Its own old name, or one given up more than 90 days ago: free to take.
            jdbc.update("DELETE FROM link_names WHERE name_key = :key", Map.of("key", key));
        }
        jdbc.update("UPDATE link_names SET retired_at = now() WHERE catalogue_link_id = :link AND retired_at IS NULL",
                Map.of("link", linkId));
        try {
            jdbc.update("""
                    INSERT INTO link_names (name_key, name, catalogue_link_id, client_id)
                    VALUES (:key, :name, :link, :client)
                    """, Map.of("key", key, "name", name, "link", linkId, "client", clientId));
        } catch (DuplicateKeyException taken) {
            throw ShareException.notAvailable();
        }
        return link(clientId, branchId);
    }

    // ------------------------------------------------------------------------------------------------ the public page

    /** What a customer sees at /s/&lt;name&gt;: the link's branch, one page of its products. */
    @Transactional(readOnly = true)
    public PublicCatalogue open(String requestedName, int page, String query) {
        String key = LinkNames.key(requestedName);
        if (key.isEmpty() || key.length() > 40) {
            throw ShareException.linkNotWorking();
        }
        List<Map<String, Object>> found = jdbc.queryForList("""
                SELECT l.client_id, l.branch_id, l.shows_prices
                FROM link_names n
                JOIN catalogue_links l ON l.id = n.catalogue_link_id
                JOIN clients c ON c.id = l.client_id
                JOIN branches b ON b.id = l.branch_id AND b.client_id = l.client_id
                WHERE n.name_key = :key
                  AND (n.retired_at IS NULL OR n.retired_at > :worksSince)
                  AND l.is_on AND c.is_active AND b.is_active
                """, new MapSqlParameterSource("key", key)
                        .addValue("worksSince", OffsetDateTime.now().minus(OLD_NAME_WORKS)));
        if (found.isEmpty()) {
            throw ShareException.linkNotWorking();
        }
        Map<String, Object> link = found.get(0);
        Shop shop = shop((UUID) link.get("client_id"), (UUID) link.get("branch_id"));
        boolean showsPrices = shop.sells() && (Boolean) link.get("shows_prices");
        int safePage = Math.max(0, Math.min(page, 10_000));
        String like = query == null || query.isBlank() ? null : "%" + query.trim().toLowerCase()
                .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("like", like, java.sql.Types.VARCHAR)
                .addValue("limit", PAGE + 1)
                .addValue("offset", safePage * PAGE);
        List<PublicProduct> rows = products(shop, showsPrices, params, """
                  AND p.on_catalogue
                  AND (NOT :sells OR p.made_here OR COALESCE(bs.quantity_on_hand, 0) > 0)
                  AND (CAST(:like AS VARCHAR) IS NULL OR lower(p.name) LIKE :like
                        OR (:usesGroups AND lower(COALESCE(g.name, '')) LIKE :like)
                        OR lower(COALESCE(cc.name, '')) LIKE :like)
                ORDER BY lower(COALESCE(cc.name, '~')), lower(COALESCE(CASE WHEN :usesGroups THEN g.name END, p.name)), lower(p.name), p.id
                LIMIT :limit OFFSET :offset
                """);
        boolean hasMore = rows.size() > PAGE;
        List<PublicProduct> products = hasMore ? new ArrayList<>(rows.subList(0, PAGE)) : rows;
        return shop.catalogue(shop.catalogueName(), showsPrices, products, safePage, hasMore);
    }

    /**
     * Picked products at a branch, in the order given, whether or not they are on the catalogue or in stock (a link to
     * picked products, §9.2): each at the price given for it, else today's. Sold out reads SOLD_OUT.
     */
    @Transactional(readOnly = true)
    public PublicCatalogue picked(UUID clientId, UUID branchId, boolean linkShowsPrices, String catalogueName, List<UUID> productIds,
            Map<UUID, BigDecimal> prices, Map<UUID, String> priceUnits) {
        Shop shop = shop(clientId, branchId);
        boolean showsPrices = shop.sells() && linkShowsPrices;
        List<PublicProduct> rows = productIds.isEmpty() ? List.of() : products(shop, showsPrices,
                new MapSqlParameterSource("ids", productIds), " AND p.id IN (:ids)");
        Map<UUID, PublicProduct> byId = new java.util.HashMap<>();
        for (PublicProduct row : rows) {
            BigDecimal price = prices.get(row.id());
            byId.put(row.id(), price == null || !showsPrices ? row : new PublicProduct(row.id(), row.name(), row.groupName(),
                    row.imageUrl(), row.category(), row.unit(), price,
                    priceUnits.get(row.id()) != null ? priceUnits.get(row.id()) : row.priceUnit() != null ? row.priceUnit() : row.unit(),
                    row.stock()));
        }
        List<PublicProduct> ordered = productIds.stream().map(byId::get).filter(java.util.Objects::nonNull).toList();
        return shop.catalogue(catalogueName, showsPrices, ordered, 0, false);
    }

    /** The company and branch a link shows, as the customer's page needs them. */
    private record Shop(UUID clientId, UUID branchId, String company, String logoUrl, String branchName, boolean manyBranches,
            String currency, boolean sells, boolean usesGroups, boolean branchPrices, UUID priceList, String whatsapp,
            String catalogueName) {

        PublicCatalogue catalogue(String name, boolean showsPrices, List<PublicProduct> products, int page, boolean hasMore) {
            return new PublicCatalogue(name, company, logoUrl, manyBranches ? branchName : null, currency, showsPrices, sells,
                    sells ? WhatsappNumbers.digits(whatsapp, currency) : null, products, page, hasMore);
        }
    }

    private Shop shop(UUID clientId, UUID branchId) {
        List<Shop> found = jdbc.query("""
                SELECT c.name AS company, c.logo_url, c.currency, c.sells_stock, c.uses_groups, c.branch_prices,
                       b.name AS branch, b.price_list_id, COALESCE(l.whatsapp, b.phone, c.phone) AS whatsapp,
                       (SELECT count(*) FROM branches o WHERE o.client_id = c.id AND o.is_active) AS branches,
                       (SELECT n.name FROM link_names n WHERE n.catalogue_link_id = l.id AND n.retired_at IS NULL) AS catalogue_name
                FROM clients c
                JOIN branches b ON b.client_id = c.id AND b.id = :branch
                LEFT JOIN catalogue_links l ON l.branch_id = b.id AND l.client_id = c.id
                WHERE c.id = :client
                """, Map.of("client", clientId, "branch", branchId), (rs, i) -> new Shop(clientId, branchId,
                        rs.getString("company"), rs.getString("logo_url"), rs.getString("branch"), rs.getLong("branches") > 1,
                        rs.getString("currency"), rs.getBoolean("sells_stock"), rs.getBoolean("uses_groups"),
                        rs.getBoolean("branch_prices"), rs.getObject("price_list_id", UUID.class), rs.getString("whatsapp"),
                        rs.getString("catalogue_name")));
        if (found.isEmpty()) {
            throw ShareException.linkNotWorking();
        }
        return found.get(0);
    }

    /**
     * A branch's products as a customer sees them: price at the branch (its own list with prices per branch on), In stock
     * or Few left (the product's stock alert level at the branch) for a selling company. Never a product that isn't for
     * the branch. {@code tail} adds conditions, order and paging.
     */
    private List<PublicProduct> products(Shop shop, boolean showsPrices, MapSqlParameterSource params, String tail) {
        params.addValue("client", shop.clientId())
                .addValue("branch", shop.branchId())
                .addValue("list", shop.priceList(), java.sql.Types.OTHER)
                .addValue("branchPrices", shop.branchPrices())
                .addValue("usesGroups", shop.usesGroups())
                .addValue("sells", shop.sells());
        boolean sells = shop.sells();
        return jdbc.query("""
                SELECT p.id, p.name, p.image_url, p.unit_of_measure, p.made_here,
                       CASE WHEN :usesGroups THEN g.name END AS group_name,
                       cc.name AS category,
                       CASE WHEN :branchPrices THEN plp.unit_price ELSE p.unit_price END AS unit_price,
                       CASE WHEN :branchPrices THEN plp.unit_price_entered ELSE p.unit_price_entered END AS entered,
                       CASE WHEN :branchPrices THEN plp.unit_price_entered_unit ELSE p.unit_price_entered_unit END AS entered_unit,
                       COALESCE(bs.quantity_on_hand, 0) AS on_hand,
                       COALESCE(bs.low_stock_threshold, p.low_stock_threshold) AS low_level
                FROM products p
                LEFT JOIN product_groups g ON g.id = p.product_group_id AND g.client_id = p.client_id
                LEFT JOIN company_categories cc ON cc.id = p.company_category_id AND cc.client_id = p.client_id
                LEFT JOIN branch_stock bs ON bs.product_id = p.id AND bs.branch_id = :branch AND bs.client_id = p.client_id
                LEFT JOIN price_list_prices plp ON plp.product_id = p.id AND plp.price_list_id = :list AND plp.client_id = p.client_id
                WHERE p.client_id = :client AND p.is_active
                  AND (p.for_all_branches OR EXISTS (SELECT 1 FROM product_branches pb
                        WHERE pb.product_id = p.id AND pb.branch_id = :branch AND pb.client_id = p.client_id))
                """ + tail, params, (rs, i) -> {
                    BigDecimal entered = rs.getBigDecimal("entered");
                    BigDecimal price = entered != null ? entered : rs.getBigDecimal("unit_price");
                    String priceUnit = entered != null ? rs.getString("entered_unit") : rs.getString("unit_of_measure");
                    String stock = null;
                    if (sells && !rs.getBoolean("made_here")) {
                        BigDecimal onHand = rs.getBigDecimal("on_hand");
                        Integer low = (Integer) rs.getObject("low_level");
                        stock = onHand.signum() <= 0 ? "SOLD_OUT"
                                : low != null && low > 0 && onHand.compareTo(BigDecimal.valueOf(low)) <= 0 ? "FEW_LEFT" : "IN_STOCK";
                    }
                    return new PublicProduct(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("group_name"),
                            rs.getString("image_url"), rs.getString("category"), rs.getString("unit_of_measure"),
                            showsPrices ? price : null, showsPrices && price != null ? priceUnit : null, stock);
                });
    }

    // ------------------------------------------------------------------------------------------------ helpers

    void requireOn(UUID clientId) {
        boolean on = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT shares_products FROM clients WHERE id = :client", Map.of("client", clientId), Boolean.class));
        if (!on) {
            throw new ShareException(HttpStatus.CONFLICT, "Share products is off. Turn it on in Settings › Stock.");
        }
    }

    private UUID existingLink(UUID clientId, UUID branchId) {
        List<UUID> ids = jdbc.queryForList("SELECT id FROM catalogue_links WHERE client_id = :client AND branch_id = :branch",
                Map.of("client", clientId, "branch", branchId), UUID.class);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** The branch's catalogue link, made (with a random name) when it has none, for a link to picked products. */
    @Transactional
    public void ensureLinkFor(UUID clientId, UUID branchId) {
        ensureLink(clientId, branchId);
    }

    /** The branch's link, made with a random name if it has none. */
    private UUID ensureLink(UUID clientId, UUID branchId) {
        Integer branch = jdbc.queryForObject(
                "SELECT count(*) FROM branches WHERE id = :branch AND client_id = :client AND is_active",
                Map.of("branch", branchId, "client", clientId), Integer.class);
        if (branch == null || branch == 0) {
            throw new ShareException(HttpStatus.NOT_FOUND, "We couldn't find that branch.");
        }
        jdbc.update("""
                INSERT INTO catalogue_links (client_id, branch_id) VALUES (:client, :branch)
                ON CONFLICT (branch_id) DO NOTHING
                """, Map.of("client", clientId, "branch", branchId));
        UUID linkId = existingLink(clientId, branchId);
        Integer named = jdbc.queryForObject(
                "SELECT count(*) FROM link_names WHERE catalogue_link_id = :link AND retired_at IS NULL", Map.of("link", linkId), Integer.class);
        if (named != null && named > 0) {
            return linkId;
        }
        for (int attempt = 0; attempt < 30; attempt++) {
            String name = LinkNames.random();
            int made = jdbc.update("""
                    INSERT INTO link_names (name_key, name, catalogue_link_id, client_id)
                    VALUES (:key, :name, :link, :client)
                    ON CONFLICT (name_key) DO NOTHING
                    """, Map.of("key", LinkNames.key(name), "name", name, "link", linkId, "client", clientId));
            if (made == 1) {
                return linkId;
            }
        }
        throw new IllegalStateException("No free link name after 30 tries");
    }

    private BranchLink link(UUID clientId, UUID branchId) {
        return settings(clientId).links().stream()
                .filter(each -> each.branchId().equals(branchId))
                .findFirst()
                .orElseThrow(() -> new ShareException(HttpStatus.NOT_FOUND, "We couldn't find that branch."));
    }

    private void limitRenames(UUID userId) {
        Instant now = Instant.now();
        if (renameTries.size() > 10_000) {
            renameTries.clear();
        }
        Deque<Instant> tries = renameTries.computeIfAbsent(userId, ignored -> new ArrayDeque<>());
        synchronized (tries) {
            while (!tries.isEmpty() && tries.peekFirst().isBefore(now.minus(Duration.ofHours(1)))) {
                tries.pollFirst();
            }
            if (tries.size() >= RENAMES_PER_HOUR) {
                throw new ShareException(HttpStatus.TOO_MANY_REQUESTS, "That's a lot of tries. Wait a while, then try again.");
            }
            tries.addLast(now);
        }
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
