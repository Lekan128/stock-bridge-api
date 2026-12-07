package com.procurepal_services.stock_bridge_api.founding;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Phone numbers as people type them, into the one form WhatsApp links use (E.164, {@code +} and the
 * country code first).
 *
 * <p>Nigerian mobiles are read every way people write them: {@code 0803 123 4567},
 * {@code 2348031234567} and {@code +234 803 123 4567} are all {@code +2348031234567}, and anything
 * after 234 that isn't a Nigerian mobile is refused, as before.
 *
 * <p>Any other country's number is read only when it is written with its country code, after
 * {@code +} or {@code 00} ({@code +250 788 123 456}): without it there is no telling which country
 * a local number belongs to (SIGNUP_SETUP_PLAN.md, the first non-Nigerian prospect, 2026-12-07). The
 * sign-up form adds the code from its country list, so people still type the number as they know it.
 */
public final class WhatsAppNumbers {

    /** +234, then a mobile prefix (70x, 80x, 81x, 90x, 91x…), then 8 digits. */
    private static final Pattern NIGERIAN_MOBILE = Pattern.compile("^\\+234[789][01]\\d{8}$");

    /** E.164: a country code that doesn't start with 0, at most 15 digits in all. */
    private static final Pattern INTERNATIONAL = Pattern.compile("^\\+[1-9]\\d{7,14}$");

    private WhatsAppNumbers() {
    }

    public static Optional<String> normalise(String typed) {
        if (typed == null) {
            return Optional.empty();
        }
        String digits = typed.replaceAll("[\\s().-]", "");
        boolean international = false;
        if (digits.startsWith("+")) {
            digits = digits.substring(1);
            international = true;
        } else if (digits.startsWith("00")) {
            digits = digits.substring(2);
            international = true;
        }
        if (digits.isEmpty() || !digits.chars().allMatch(Character::isDigit)) {
            return Optional.empty();
        }
        if (!international && digits.length() == 11 && digits.startsWith("0")) {
            digits = "234" + digits.substring(1);
        }
        String e164 = "+" + digits;
        if (digits.startsWith("234")) {
            return NIGERIAN_MOBILE.matcher(e164).matches() ? Optional.of(e164) : Optional.empty();
        }
        return international && INTERNATIONAL.matcher(e164).matches() ? Optional.of(e164) : Optional.empty();
    }

    /**
     * Whether a number typed the local way ({@code 0788 123 456}) is this saved number from another
     * country ({@code +250788123456}): the digits after the leading 0 end the saved number, after a
     * country code of one to three digits. For logging in, where only one company's people are
     * compared, so two countries sharing local digits is not a real risk. Nigerian numbers never get
     * here: {@link #normalise} already reads them typed the local way.
     */
    public static boolean sameLocalNumber(String typed, String saved) {
        if (typed == null || saved == null) {
            return false;
        }
        String digits = typed.replaceAll("[\\s().-]", "");
        if (!digits.startsWith("0") || digits.startsWith("00") || digits.length() < 8 || digits.length() > 12
                || !digits.chars().allMatch(Character::isDigit)) {
            return false;
        }
        Optional<String> number = normalise(saved);
        if (number.isEmpty() || number.get().startsWith("+234")) {
            return false;
        }
        String national = digits.substring(1);
        int countryCode = number.get().length() - 1 - national.length();
        return number.get().endsWith(national) && countryCode >= 1 && countryCode <= 3;
    }
}
