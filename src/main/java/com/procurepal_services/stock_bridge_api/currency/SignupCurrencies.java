package com.procurepal_services.stock_bridge_api.currency;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The currencies people can pick at signup (V116, SIGNUP_SETUP_PLAN.md; owner, 2026-12-07). SuperAdmin keeps the list:
 * Naira is always on; any other starts off when added, so how it shows can be checked first; one a company uses is never
 * removed, only turned off for new signups. With only Naira on, signup shows no currency at all. A currency that isn't
 * on comes in as "Tell us on WhatsApp", not a dead end.
 */
@Service
@RequiredArgsConstructor
public class SignupCurrencies {

    static final String NOT_OFFERED = "We don't offer that currency at signup yet. Tell us on WhatsApp and we'll add it.";

    private final NamedParameterJdbcTemplate jdbc;

    /** One currency on SuperAdmin's list. */
    public record Row(String code, String sign, int decimals, boolean onAtSignup, long companies, OffsetDateTime addedAt) {
    }

    /** The codes signup offers, Naira first. */
    @Transactional(readOnly = true)
    public List<String> offered() {
        return jdbc.queryForList("""
                SELECT code FROM signup_currencies WHERE on_at_signup
                ORDER BY code <> 'NGN', code
                """, Map.of(), String.class);
    }

    /** The currency a signup gets: the one picked, which must be on, or Naira when none was. */
    @Transactional(readOnly = true)
    public String requireOffered(String picked) {
        if (picked == null || picked.isBlank()) {
            return Currencies.NAIRA;
        }
        String code = picked.trim().toUpperCase(java.util.Locale.ROOT);
        if (!offered().contains(code)) {
            throw new CurrencyRefusedException(HttpStatus.BAD_REQUEST, NOT_OFFERED);
        }
        return code;
    }

    @Transactional(readOnly = true)
    public List<Row> all() {
        return jdbc.query("""
                SELECT s.code, s.on_at_signup, s.added_at,
                       (SELECT count(*) FROM clients c WHERE c.currency = s.code) AS companies
                FROM signup_currencies s
                ORDER BY s.code <> 'NGN', s.code
                """, Map.of(), (rs, i) -> {
            String code = rs.getString("code");
            return new Row(code, Currencies.sign(code), Currencies.decimals(code), rs.getBoolean("on_at_signup"),
                    rs.getLong("companies"), rs.getObject("added_at", OffsetDateTime.class));
        });
    }

    /** Adds a currency to the list, off; it is turned on separately once checked. */
    @Transactional
    public List<Row> add(String typed) {
        String code = typed == null ? "" : typed.trim().toUpperCase(java.util.Locale.ROOT);
        if (!Currencies.isKnown(code)) {
            throw new CurrencyRefusedException(HttpStatus.BAD_REQUEST,
                    "That isn't a currency code we know. Use the three letters, like RWF or KES.");
        }
        jdbc.update("INSERT INTO signup_currencies (code) VALUES (:code) ON CONFLICT (code) DO NOTHING",
                new MapSqlParameterSource("code", code));
        return all();
    }

    /** Turns a currency on or off for new signups. Naira stays on; companies already in a currency keep it. */
    @Transactional
    public List<Row> setOnAtSignup(String code, boolean on) {
        if (Currencies.NAIRA.equals(code) && !on) {
            throw new CurrencyRefusedException(HttpStatus.CONFLICT, "Naira is always on at signup.");
        }
        int updated = jdbc.update("UPDATE signup_currencies SET on_at_signup = :on WHERE code = :code",
                new MapSqlParameterSource("code", code).addValue("on", on));
        if (updated == 0) {
            throw new CurrencyRefusedException(HttpStatus.NOT_FOUND, "That currency isn't on the list. Add it first.");
        }
        return all();
    }
}
