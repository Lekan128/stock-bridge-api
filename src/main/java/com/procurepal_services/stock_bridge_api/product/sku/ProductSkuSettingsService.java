package com.procurepal_services.stock_bridge_api.product.sku;

import com.procurepal_services.stock_bridge_api.entity.ProductSkuSettings;
import com.procurepal_services.stock_bridge_api.entity.SkuResetCadence;
import com.procurepal_services.stock_bridge_api.product.sku.dto.ProductSkuSettingsResponse;
import com.procurepal_services.stock_bridge_api.product.sku.dto.UpdateProductSkuSettingsRequest;
import com.procurepal_services.stock_bridge_api.repository.ProductSkuSettingsRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * CRUD over a tenant's {@link ProductSkuSettings} row. Deliberately does not touch {@code
 * nextSequence}/{@code currentPeriodKey} anywhere in this class - see {@link #update} - so
 * reconfiguring the feature can never reset or rewind the counter {@code SkuGenerationService}
 * owns.
 */
@Service
@RequiredArgsConstructor
public class ProductSkuSettingsService {

    private final ProductSkuSettingsRepository repository;

    /** No row for this tenant means auto-generation has never been configured, i.e. off - see {@link ProductSkuSettings}'s javadoc. */
    @Transactional(readOnly = true)
    public boolean isEnabled(UUID tenantId) {
        return repository.findByClientId(tenantId).map(ProductSkuSettings::isEnabled).orElse(false);
    }

    @Transactional(readOnly = true)
    public ProductSkuSettingsResponse get(UUID tenantId) {
        return repository
                .findByClientId(tenantId)
                .map(ProductSkuSettingsResponse::from)
                .orElseGet(ProductSkuSettingsResponse::defaults);
    }

    /** The pattern a new company starts with: the name's first letters and a number, like RICE-0001. */
    public static final String STARTING_PATTERN = "{NAME:4}-{SEQ:4}";

    /**
     * A new company starts with automatic SKUs on (owner, 2026-12-08; SETTINGS_WAYFINDING_PLAN.md §5b), so nobody has
     * to make one up. Only at signup: a company that already chose keeps what it chose. The pattern can be changed at
     * any time, and a product's own SKU by whoever holds PRODUCT_SKU_OVERRIDE.
     */
    @Transactional
    public void startOn(UUID tenantId) {
        if (repository.findByClientId(tenantId).isPresent()) {
            return;
        }
        repository.save(ProductSkuSettings.builder()
                .clientId(tenantId)
                .enabled(true)
                .pattern(STARTING_PATTERN)
                .resetCadence(SkuResetCadence.NEVER)
                .nextSequence(1)
                .build());
    }

    /**
     * Upsert. {@link SkuPatternValidator} runs unconditionally, even when {@code enabled=false}
     * is being saved - a tenant should not be able to save a broken pattern and have it only
     * surface as an error once they flip the toggle on later.
     */
    @Transactional
    public ProductSkuSettingsResponse update(UUID tenantId, UpdateProductSkuSettingsRequest request) {
        SkuPatternValidator.validate(request.pattern());

        ProductSkuSettings settings = repository.findByClientId(tenantId).orElseGet(() -> ProductSkuSettings.builder()
                .clientId(tenantId)
                .nextSequence(1)
                .resetCadence(SkuResetCadence.NEVER)
                .build());
        settings.setEnabled(request.enabled());
        settings.setPattern(request.pattern());
        settings.setResetCadence(request.resetCadence());
        settings = repository.save(settings);

        return ProductSkuSettingsResponse.from(settings);
    }
}
