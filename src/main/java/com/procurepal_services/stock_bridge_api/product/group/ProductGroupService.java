package com.procurepal_services.stock_bridge_api.product.group;

import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.ProductGroup;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductGroupResponse;
import com.procurepal_services.stock_bridge_api.product.group.dto.ProductPlacement;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.repository.ProductGroupRepository;
import com.procurepal_services.stock_bridge_api.tenant.TenantContext;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A company's product groups (V119, GADGET_SELLERS_PLAN.md §4): the same product in different sizes or colours, kept
 * together. One group per name however it's spelt ("IPhone-13" is "iPhone 13"), so a second spelling is refused
 * rather than made. Moving a group's products to another removes it; removing one leaves its products on their own.
 */
@Service
@RequiredArgsConstructor
public class ProductGroupService {

    private final ProductGroupRepository productGroupRepository;
    private final ClientRepository clientRepository;

    /**
     * A name as it's compared: accents and case dropped, and everything but letters and digits taken out. The app's
     * picker makes the same comparison (src/utils/normaliseName.ts).
     */
    public static String key(String name) {
        String folded = Normalizer.normalize(name == null ? "" : name, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
        String plain = folded.replaceAll("[^\\p{L}\\p{N}]", "");
        return plain.isEmpty() ? folded.trim() : plain;
    }

    @Transactional(readOnly = true)
    public boolean isOn(UUID tenantId) {
        return clientRepository.findById(tenantId).map(Client::isUsesGroups).orElse(false);
    }

    @Transactional
    public boolean setOn(boolean on) {
        Client client = clientRepository.findById(requireTenantId()).orElseThrow();
        client.setUsesGroups(on);
        clientRepository.save(client);
        return on;
    }

    @Transactional(readOnly = true)
    public List<ProductGroupResponse> list() {
        UUID tenantId = requireTenantId();
        Map<UUID, Long> counts = new HashMap<>();
        for (Object[] row : productGroupRepository.countActiveProductsByGroup(tenantId)) {
            counts.put((UUID) row[0], (Long) row[1]);
        }
        return productGroupRepository.findAllByClientIdOrderByNameAsc(tenantId).stream()
                .map(group -> new ProductGroupResponse(group.getId(), group.getName(), counts.getOrDefault(group.getId(), 0L)))
                .toList();
    }

    @Transactional
    public ProductGroupResponse create(String name) {
        UUID tenantId = requireTenantId();
        String clean = clean(name);
        productGroupRepository.findByClientIdAndNameKey(tenantId, key(clean)).ifPresent(existing -> {
            throw ProductGroupException.duplicate(existing.getName());
        });
        ProductGroup saved = productGroupRepository.saveAndFlush(
                ProductGroup.builder().name(clean).nameKey(key(clean)).build());
        return new ProductGroupResponse(saved.getId(), saved.getName(), 0);
    }

    @Transactional
    public ProductGroupResponse rename(UUID id, String name) {
        UUID tenantId = requireTenantId();
        ProductGroup group = require(id);
        String clean = clean(name);
        Optional<ProductGroup> clash = productGroupRepository.findByClientIdAndNameKey(tenantId, key(clean));
        if (clash.isPresent() && !clash.get().getId().equals(id)) {
            throw ProductGroupException.duplicate(clash.get().getName());
        }
        group.setName(clean);
        group.setNameKey(key(clean));
        productGroupRepository.saveAndFlush(group);
        productGroupRepository.touchProducts(tenantId, group);
        return find(id);
    }

    /** "Move to another group": every product of this group goes to the other, and this one is removed. */
    @Transactional
    public ProductGroupResponse moveTo(UUID id, UUID targetId) {
        if (id.equals(targetId)) {
            throw new ProductGroupException(HttpStatus.BAD_REQUEST, "Choose a different group to move them to.");
        }
        UUID tenantId = requireTenantId();
        ProductGroup from = require(id);
        ProductGroup to = require(targetId);
        productGroupRepository.moveProducts(tenantId, from, to);
        productGroupRepository.delete(productGroupRepository.findById(id).orElseThrow());
        productGroupRepository.flush();
        return find(targetId);
    }

    /** The most products one "Put in a group" takes: the app ticks at most 200 at once. */
    static final int MOST_AT_ONCE = 500;

    /** Ticked products into one group (§9.10). Each leaves the group it was in; a product has one group. */
    @Transactional
    public ProductPlacement.Placed place(UUID id, List<UUID> productIds) {
        UUID tenantId = requireTenantId();
        // Off means off (owner, 2026-12-16): nothing is put in a group while Groups is switched off.
        if (!isOn(tenantId)) {
            throw new ProductGroupException(HttpStatus.CONFLICT, "Groups is off. Turn it on in Settings › Stock first.");
        }
        ProductGroup group = require(id);
        List<UUID> ids = checked(productIds);
        int placed = productGroupRepository.placeProducts(tenantId, ids, group);
        return new ProductPlacement.Placed(find(id), placed);
    }

    /** Which of these products are in a group now, so the sheet can say what moves before anything does. */
    @Transactional(readOnly = true)
    public List<ProductPlacement.InGroup> groupsOf(List<UUID> productIds) {
        return productGroupRepository.groupsOf(requireTenantId(), checked(productIds)).stream()
                .map(row -> new ProductPlacement.InGroup((UUID) row[0], (String) row[1], (UUID) row[2], (String) row[3]))
                .toList();
    }

    /** The products in a group (owner, 2026-12-16: tapping a group shows what's in it). Active first, by name. */
    @Transactional(readOnly = true)
    public List<ProductPlacement.Member> products(UUID id) {
        ProductGroup group = require(id);
        return productGroupRepository.productsIn(requireTenantId(), group).stream()
                .map(row -> new ProductPlacement.Member((UUID) row[0], (String) row[1], (String) row[2], (String) row[3],
                        (java.math.BigDecimal) row[4], (Boolean) row[5]))
                .toList();
    }

    private static List<UUID> checked(List<UUID> productIds) {
        List<UUID> ids = productIds == null ? List.of() : productIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            throw new ProductGroupException(HttpStatus.BAD_REQUEST, "Tick at least one product.");
        }
        if (ids.size() > MOST_AT_ONCE) {
            throw new ProductGroupException(HttpStatus.BAD_REQUEST, "At most " + MOST_AT_ONCE + " products at once.");
        }
        return ids;
    }

    /** Removes the group; its products stay, each on its own. */
    @Transactional
    public void delete(UUID id) {
        UUID tenantId = requireTenantId();
        ProductGroup group = require(id);
        productGroupRepository.releaseProducts(tenantId, group);
        productGroupRepository.delete(productGroupRepository.findById(id).orElseThrow());
    }

    /** The company's group with this id: for product create and update. */
    @Transactional(readOnly = true)
    public ProductGroup require(UUID id) {
        return productGroupRepository.findByIdAndClientId(id, requireTenantId()).orElseThrow(ProductGroupException::notFound);
    }

    private ProductGroupResponse find(UUID id) {
        return list().stream().filter(row -> row.id().equals(id)).findFirst().orElseThrow(ProductGroupException::notFound);
    }

    /** Trimmed, inner runs of spaces collapsed, and within the length limit. */
    static String clean(String name) {
        String clean = name == null ? "" : name.trim().replaceAll("\\s+", " ");
        if (clean.isEmpty()) {
            throw new ProductGroupException(HttpStatus.BAD_REQUEST, "A group needs a name.");
        }
        if (clean.length() > ProductGroup.NAME_MAX_LENGTH) {
            throw new ProductGroupException(HttpStatus.BAD_REQUEST,
                    "Group names can be at most " + ProductGroup.NAME_MAX_LENGTH + " characters.");
        }
        return clean;
    }

    private static UUID requireTenantId() {
        UUID tenantId = TenantContext.get();
        if (tenantId == null) {
            throw new IllegalStateException("No tenant context set");
        }
        return tenantId;
    }
}
