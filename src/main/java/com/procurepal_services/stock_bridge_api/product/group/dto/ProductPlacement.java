package com.procurepal_services.stock_bridge_api.product.group.dto;

import java.util.List;
import java.util.UUID;

/** Products to put in a group, or to ask about (GADGET_SELLERS_PLAN.md §9.10). */
public record ProductPlacement(List<UUID> productIds) {

    /** A product already in a group: named in the sheet before it moves. */
    public record InGroup(UUID productId, String productName, UUID groupId, String groupName) {}

    /** What putting them in did. */
    public record Placed(ProductGroupResponse group, int placed) {}
}
