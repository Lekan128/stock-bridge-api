package com.procurepal_services.stock_bridge_api.selling.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** The paper receipts print on (V125): the 58 mm roll, the 80 mm roll, or an A4 page. */
public record ReceiptSizeRequest(
        @NotNull @Pattern(regexp = "ROLL_58|ROLL_80|A4", message = "Choose a small roll, a wide roll or a full page.") String size) {
}
