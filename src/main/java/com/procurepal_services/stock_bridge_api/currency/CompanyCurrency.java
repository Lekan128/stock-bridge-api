package com.procurepal_services.stock_bridge_api.currency;

import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.superadmin.ClientNotFoundException;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A company's currency after signup (owner, 2026-12-07): the customer can never change it. SuperAdmin can fix a wrong
 * pick, but only while nothing in the company is in money yet - no product with a price, no stock, no sale, no order.
 * After that it is fixed for good, because changing the sign on amounts already recorded, without converting them,
 * would make every figure wrong (SIGNUP_SETUP_PLAN.md §2).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CompanyCurrency {

    private final ClientRepository clientRepository;
    private final NamedParameterJdbcTemplate jdbc;

    /** For static text helpers (ImportCopy) that run inside a company's request; unset in plain unit tests. */
    private static volatile CompanyCurrency running;

    @jakarta.annotation.PostConstruct
    void register() {
        running = this;
    }

    /** The current company's currency (TenantContext); Naira outside a company, or before the app has started. */
    public static String current() {
        CompanyCurrency service = running;
        java.util.UUID clientId = com.procurepal_services.stock_bridge_api.tenant.TenantContext.get();
        if (service == null || clientId == null) {
            return Currencies.NAIRA;
        }
        try {
            return service.of(clientId);
        } catch (RuntimeException unreadable) {
            return Currencies.NAIRA;
        }
    }

    /** Null while SuperAdmin may still change it; otherwise the sentence saying why it is fixed. */
    @Transactional(readOnly = true)
    public String whyFixed(Client client) {
        MapSqlParameterSource params = new MapSqlParameterSource("clientId", client.getId());
        boolean money = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM products WHERE client_id = :clientId
                                 AND (coalesce(unit_price, 0) <> 0 OR coalesce(cost_price, 0) <> 0))
                    OR EXISTS (SELECT 1 FROM stock_movements WHERE client_id = :clientId)
                    OR EXISTS (SELECT 1 FROM sales WHERE client_id = :clientId)
                    OR EXISTS (SELECT 1 FROM expected_deliveries WHERE client_id = :clientId)
                    OR EXISTS (SELECT 1 FROM orders WHERE client_id = :clientId OR seller_client_id = :clientId)
                """, params, Boolean.class));
        if (!money) {
            return null;
        }
        return "Fixed: it has prices, stock, sales or orders in " + Currencies.sign(client.getCurrency())
                + " (" + client.getCurrency() + ").";
    }

    /** SuperAdmin fixing a wrong pick at signup, before any money is recorded. The change is kept with a reason. */
    @Transactional
    public Client change(UUID clientId, String typed, String reason, UUID superAdminId) {
        Client client = clientRepository.findById(clientId).orElseThrow(ClientNotFoundException::new);
        String code = typed == null ? "" : typed.trim().toUpperCase(java.util.Locale.ROOT);
        Boolean listed = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM signup_currencies WHERE code = :code)",
                Map.of("code", code), Boolean.class);
        if (!Boolean.TRUE.equals(listed)) {
            throw new CurrencyRefusedException(HttpStatus.BAD_REQUEST,
                    "Add that currency to the signup list first, so how it shows can be checked.");
        }
        if (code.equals(client.getCurrency())) {
            return client;
        }
        if (client.isPlatformOwner() || client.isVendor()) {
            throw new CurrencyRefusedException(HttpStatus.CONFLICT,
                    client.getName() + " sells on the marketplace, which is in Naira.");
        }
        String fixed = whyFixed(client);
        if (fixed != null) {
            throw new CurrencyRefusedException(HttpStatus.CONFLICT, fixed);
        }
        String old = client.getCurrency();
        client.setCurrency(code);
        clientRepository.save(client);
        String username = jdbc.query("SELECT username FROM super_admins WHERE id = :id",
                new MapSqlParameterSource("id", superAdminId), (rs, n) -> rs.getString("username"))
                .stream().findFirst().orElse("support");
        jdbc.update("""
                INSERT INTO client_setting_changes (id, client_id, setting, old_value, new_value, source, changed_by,
                                                    changed_by_kind, changed_by_username, reason, changed_at)
                VALUES (gen_random_uuid(), :clientId, 'CURRENCY', :old, :new, 'SUPPORT', :by, 'SUPER_ADMIN', :username,
                        :reason, now())
                """, new MapSqlParameterSource("clientId", clientId).addValue("old", old).addValue("new", code)
                .addValue("by", superAdminId).addValue("username", username)
                .addValue("reason", reason == null || reason.isBlank() ? "Wrong currency picked at signup" : reason.trim()));
        log.warn("Company {} ({}) currency {} -> {} by super admin {}", client.getSlug(), clientId, old, code, username);
        return client;
    }

    /** The company's currency, for text the server writes: Naira when the company isn't known. */
    @Transactional(readOnly = true)
    public String of(UUID clientId) {
        if (clientId == null) {
            return Currencies.NAIRA;
        }
        return jdbc.query("SELECT currency FROM clients WHERE id = :id", Map.of("id", clientId),
                (rs, n) -> rs.getString(1)).stream().findFirst().orElse(Currencies.NAIRA);
    }
}
