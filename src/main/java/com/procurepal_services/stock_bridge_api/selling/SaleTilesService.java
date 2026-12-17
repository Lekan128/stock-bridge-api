package com.procurepal_services.stock_bridge_api.selling;

import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.Product;
import com.procurepal_services.stock_bridge_api.product.dto.ProductResponse;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.repository.ProductRepository;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The picture tiles on Record a sale (selling till Step 1 fixes): what to tap, so nobody has to know to
 * search. The company's most-sold products over the last 30 days first, then its other priced products
 * by name, then any by name - active ones only, up to {@code limit}. While the company's till shows only products
 * with a price (V122, on to start), one without a price is left out here too, so "Top sellers" and "All" agree.
 * The same for the area being sold from: only what it holds or has held, and made-here items, which no area holds.
 */
@Service
@RequiredArgsConstructor
public class SaleTilesService {

    static final int MAX = 24;

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductRepository productRepository;
    private final ClientRepository clientRepository;

    @Transactional(readOnly = true)
    public List<ProductResponse> tiles(UUID clientId, int limit) {
        return tiles(clientId, limit, null, null);
    }

    /**
     * At {@code branchId}: only products for that branch (V92). Null: every product. At {@code areaId}: only that area's
     * (owner, 2026-12-17). Null: the whole branch, as a table's bill sells.
     */
    @Transactional(readOnly = true)
    public List<ProductResponse> tiles(UUID clientId, int limit, UUID branchId, UUID areaId) {
        int wanted = Math.max(1, Math.min(limit, MAX));
        boolean onlyPriced = clientRepository.findById(clientId).map(Client::isTillOnlyPriced).orElse(true);
        List<UUID> mostSold = jdbc.queryForList(
                """
                SELECT o.product_id FROM stock_movements o
                JOIN products p ON p.id = o.product_id AND p.is_active
                WHERE o.client_id = :clientId AND o.movement_type = 'OUT' AND o.sale_id IS NOT NULL
                  AND (CAST(:branchId AS uuid) IS NULL OR o.branch_id = :branchId)
                  AND (CAST(:branchId AS uuid) IS NULL OR p.for_all_branches
                       OR EXISTS (SELECT 1 FROM product_branches pb WHERE pb.product_id = p.id AND pb.branch_id = :branchId))
                  AND (CAST(:areaId AS uuid) IS NULL OR p.made_here
                       OR EXISTS (SELECT 1 FROM area_stock s WHERE s.product_id = p.id AND s.area_id = :areaId))
                  AND (NOT :onlyPriced OR p.unit_price IS NOT NULL)
                  AND o.occurred_at >= :since
                GROUP BY o.product_id
                ORDER BY COUNT(*) DESC, MAX(o.occurred_at) DESC
                LIMIT :limit
                """,
                new MapSqlParameterSource()
                        .addValue("clientId", clientId)
                        .addValue("since", OffsetDateTime.now().minusDays(30))
                        .addValue("branchId", branchId)
                        .addValue("areaId", areaId)
                        .addValue("onlyPriced", onlyPriced)
                        .addValue("limit", wanted),
                UUID.class);

        Set<UUID> order = new LinkedHashSet<>(mostSold);
        Set<UUID> forBranch = branchId == null ? null : new java.util.HashSet<>(jdbc.queryForList(
                "SELECT product_id FROM product_branches WHERE branch_id = :branchId",
                new MapSqlParameterSource("branchId", branchId), UUID.class));
        Set<UUID> inArea = areaId == null ? null : new java.util.HashSet<>(jdbc.queryForList(
                "SELECT product_id FROM area_stock WHERE area_id = :areaId AND client_id = :clientId",
                new MapSqlParameterSource("areaId", areaId).addValue("clientId", clientId), UUID.class));
        List<Product> active = order.size() < wanted
                ? productRepository.findAllByClientIdAndActiveTrueOrderByNameAsc(clientId).stream()
                        .filter(p -> forBranch == null || p.isForAllBranches() || forBranch.contains(p.getId()))
                        .filter(p -> inArea == null || p.isMadeHere() || inArea.contains(p.getId()))
                        .toList()
                : List.of();
        active.stream().filter(p -> p.getUnitPrice() != null).forEach(p -> addUpTo(order, p.getId(), wanted));
        if (!onlyPriced) {
            active.forEach(p -> addUpTo(order, p.getId(), wanted));
        }

        Map<UUID, Product> byId = (active.isEmpty() ? productRepository.findAllById(order) : active).stream()
                .filter(p -> clientId.equals(p.getClientId()))
                .collect(Collectors.toMap(Product::getId, Function.identity(), (a, b) -> a));
        List<ProductResponse> tiles = new ArrayList<>();
        for (UUID id : order) {
            Product product = byId.get(id);
            if (product == null) {
                product = productRepository.findById(id).filter(p -> clientId.equals(p.getClientId())).orElse(null);
            }
            if (product != null) {
                tiles.add(ProductResponse.from(product));
            }
        }
        return tiles;
    }

    private static void addUpTo(Set<UUID> order, UUID id, int wanted) {
        if (order.size() < wanted) {
            order.add(id);
        }
    }
}
