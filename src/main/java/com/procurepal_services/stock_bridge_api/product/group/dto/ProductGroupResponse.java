package com.procurepal_services.stock_bridge_api.product.group.dto;

import java.util.UUID;

/** One group, with how many active products are in it. */
public record ProductGroupResponse(UUID id, String name, long productCount) {}
