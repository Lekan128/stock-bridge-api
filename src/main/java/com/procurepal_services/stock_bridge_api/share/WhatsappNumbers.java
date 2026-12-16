package com.procurepal_services.stock_bridge_api.share;

import java.util.Map;

/**
 * A phone number as WhatsApp's wa.me link wants it: digits only, with the country code. People type numbers the local
 * way ("0803 123 4567"), so a number starting with one 0 takes the country code of the company's currency.
 */
final class WhatsappNumbers {

    private static final Map<String, String> COUNTRY_CODE_BY_CURRENCY = Map.ofEntries(
            Map.entry("NGN", "234"), Map.entry("GHS", "233"), Map.entry("KES", "254"), Map.entry("UGX", "256"),
            Map.entry("TZS", "255"), Map.entry("RWF", "250"), Map.entry("ZAR", "27"), Map.entry("ZMW", "260"),
            Map.entry("XOF", "225"), Map.entry("XAF", "237"), Map.entry("EGP", "20"), Map.entry("MAD", "212"),
            Map.entry("ETB", "251"), Map.entry("GBP", "44"), Map.entry("USD", "1"), Map.entry("CAD", "1"),
            Map.entry("INR", "91"));

    private WhatsappNumbers() {
    }

    /** Digits with the country code, or null when it can't be made into one (too short, or local with no country). */
    static String digits(String typed, String currency) {
        if (typed == null) {
            return null;
        }
        String trimmed = typed.trim();
        String digits = trimmed.replaceAll("[^0-9]", "");
        if (digits.length() < 7 || digits.length() > 15 + 2) {
            return null;
        }
        if (trimmed.startsWith("+")) {
            return digits.length() >= 8 ? digits : null;
        }
        if (digits.startsWith("00")) {
            String rest = digits.substring(2);
            return rest.length() >= 8 ? rest : null;
        }
        if (digits.startsWith("0")) {
            String code = currency == null ? null : COUNTRY_CODE_BY_CURRENCY.get(currency);
            // Without a currency (checking a typed number), a local number is fine: the page adds the code later.
            return code == null ? (currency == null ? digits : null) : code + digits.substring(1);
        }
        return digits.length() >= 10 ? digits : null;
    }
}
