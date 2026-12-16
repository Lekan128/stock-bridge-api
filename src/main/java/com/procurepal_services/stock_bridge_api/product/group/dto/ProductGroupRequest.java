package com.procurepal_services.stock_bridge_api.product.group.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ProductGroupRequest(@NotBlank @Size(max = 80) String name) {}
