package com.procurepal_services.stock_bridge_api.currency;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Currency;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Money as the server writes it into messages, emails and spreadsheets, in the company's currency (V116,
 * SIGNUP_SETUP_PLAN.md). Each currency keeps its own standard (owner, 2026-12-07): Naira with kobo ("₦1,500.50"),
 * Rwandan francs whole ("RF 1,500"). A sign of one or two characters goes straight before the number, as the browser
 * writes it; a longer one ("RF", "Ksh") gets a space.
 */
public final class Currencies {

    public static final String NAIRA = "NGN";

    private static final Map<String, String> SIGNS = new ConcurrentHashMap<>(Map.of(NAIRA, "₦"));

    private Currencies() {
    }

    /** Whether this is a currency code the server knows (ISO 4217: "NGN", "RWF"). */
    public static boolean isKnown(String code) {
        if (code == null || !code.matches("[A-Z]{3}")) {
            return false;
        }
        try {
            Currency.getInstance(code);
            return true;
        } catch (IllegalArgumentException unknown) {
            return false;
        }
    }

    /** How many decimals the currency is written with: 2 for Naira, 0 for Rwandan francs. */
    public static int decimals(String code) {
        int digits = Currency.getInstance(orNaira(code)).getDefaultFractionDigits();
        return Math.max(digits, 0);
    }

    /** "₦", "RF", "Ksh": the sign people there write, from a country that uses it; the code when there is none. */
    public static String sign(String code) {
        return SIGNS.computeIfAbsent(orNaira(code), Currencies::localSign);
    }

    /** "₦1,500" or "₦1,500.50"; "RF 1,500". Whole amounts without decimals, like a price on a menu. */
    public static String format(BigDecimal amount, String code) {
        String currency = orNaira(code);
        BigDecimal value = amount == null ? BigDecimal.ZERO : amount;
        int decimals = decimals(currency);
        BigDecimal rounded = value.setScale(decimals, RoundingMode.HALF_UP);
        boolean whole = rounded.stripTrailingZeros().scale() <= 0;
        DecimalFormat format = new DecimalFormat(whole ? "#,##0" : "#,##0." + "0".repeat(decimals),
                DecimalFormatSymbols.getInstance(Locale.ENGLISH));
        String number = format.format(rounded.abs());
        return (rounded.signum() < 0 ? "-" : "") + withSign(number, currency);
    }

    /** "Sales (₦)", "Sales (RF)": a spreadsheet column's heading. */
    public static String heading(String label, String code) {
        return label + " (" + sign(code) + ")";
    }

    /** The sign before an already-written number: "₦3,700", "RF 3,700". */
    public static String withSign(String number, String code) {
        String sign = sign(code);
        return sign.length() <= 1 ? sign + number : sign + " " + number;
    }

    private static String orNaira(String code) {
        return code == null || code.isBlank() ? NAIRA : code;
    }

    private static String localSign(String code) {
        Currency currency = Currency.getInstance(code);
        return Arrays.stream(Locale.getAvailableLocales())
                .filter(locale -> !locale.getCountry().isEmpty())
                .filter(locale -> {
                    try {
                        return currency.equals(Currency.getInstance(locale));
                    } catch (IllegalArgumentException noCurrency) {
                        return false;
                    }
                })
                // English first, so the sign is the one an English page there would show.
                .sorted(Comparator.comparing((Locale locale) -> !"en".equals(locale.getLanguage()))
                        .thenComparing(Locale::toLanguageTag))
                .map(currency::getSymbol)
                .filter(sign -> !sign.equals(code))
                .findFirst()
                .orElse(code);
    }
}
