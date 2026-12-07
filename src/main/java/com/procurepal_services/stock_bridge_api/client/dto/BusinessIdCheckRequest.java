package com.procurepal_services.stock_bridge_api.client.dto;

import jakarta.validation.constraints.Size;

/**
 * "Is this Business ID free?" from the sign-up form, as the owner types. A POST so the business name
 * stays out of URLs and access logs. {@code id} is the one they typed, if any; {@code country} is the
 * form's two-letter guess from the phone's time zone, for one suggestion.
 */
public record BusinessIdCheckRequest(
        @Size(max = 200) String name,
        @Size(max = 100) String id,
        @Size(max = 2) String country) {
}
