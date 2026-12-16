package com.procurepal_services.stock_bridge_api.share;

import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules for a catalogue link's name, procurepaddy.com/s/&lt;name&gt; (GADGET_SELLERS_PLAN.md §9.3). A name is 3 to 30
 * letters, numbers or dashes, compared without capitals or dashes. It starts random and easy to say (amber-river-27)
 * and can be changed, but never to a word we keep, a lookalike of our names, or the company's own Business ID.
 */
final class LinkNames {

    static final int MIN = 3;
    static final int MAX = 30;

    private static final Pattern SHAPE = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");

    /** Words kept for us: pages, people's roles and our names. Compared as skeletons, so "adm1n" is "admin". */
    private static final Set<String> KEPT = Set.of(
            "admin", "administrator", "api", "app", "apps", "help", "login", "logout", "signin", "signup", "register",
            "support", "www", "s", "o", "r", "p", "marketplace", "market", "shop", "store", "seller", "sellers",
            "settings", "account", "accounts", "billing", "pay", "payment", "payments", "checkout", "official", "staff",
            "team", "root", "system", "security", "status", "about", "contact", "privacy", "terms", "legal", "blog",
            "news", "demo", "test", "null", "undefined", "founding", "pricing", "home", "index", "static", "assets",
            "superadmin", "owner", "mail", "email");

    /** Our names: refused anywhere in a name, so "procurepaddy-deals" and "the-procurepal" can't pose as us. */
    private static final List<String> OURS = List.of("procurepaddy", "procurepal", "procurepad", "stockbridge");

    private static final String[] FIRST = {
        "amber", "brave", "bright", "calm", "clear", "cool", "early", "fresh", "gentle", "golden", "grand", "green",
        "happy", "honest", "jolly", "kind", "lively", "lucky", "merry", "mild", "neat", "noble", "proud", "quick",
        "quiet", "rapid", "royal", "silver", "smart", "steady", "sunny", "swift", "tidy", "true", "warm", "wise"};
    private static final String[] SECOND = {
        "river", "lake", "hill", "palm", "cedar", "maple", "harbour", "valley", "meadow", "garden", "market", "bridge",
        "beacon", "breeze", "canyon", "coast", "comet", "field", "forest", "harvest", "island", "lantern", "moon",
        "orchard", "park", "pebble", "pine", "rain", "ridge", "shore", "spring", "star", "stone", "sun", "tide", "wave"};

    private static final SecureRandom RANDOM = new SecureRandom();

    private LinkNames() {
    }

    /** The name as compared: lower case, dashes out ("Amber-River-27" is "amberriver27"). */
    static String key(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT).replace("-", "");
    }

    /** The name as it's kept and shown: lower case, trimmed. */
    static String tidy(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    /** Null when the shape is fine; otherwise the sentence to show (shape says nothing about who has what). */
    static String shapeProblem(String name) {
        String tidy = tidy(name);
        if (tidy.length() < MIN || tidy.length() > MAX) {
            return "Use " + MIN + " to " + MAX + " letters, numbers or dashes.";
        }
        if (!SHAPE.matcher(tidy).matches()) {
            return "Use only letters, numbers and single dashes, like amber-river-27.";
        }
        return null;
    }

    /** True for a word we keep, a lookalike of one, anything with our names in it, or the company's Business ID. */
    static boolean refused(String name, String businessId) {
        String skeleton = skeleton(key(name));
        if (KEPT.stream().anyMatch(word -> skeleton(word).equals(skeleton))) {
            return true;
        }
        for (String ours : OURS) {
            if (skeleton.contains(skeleton(ours))) {
                return true;
            }
        }
        return businessId != null && !businessId.isBlank() && skeleton.equals(skeleton(key(businessId)));
    }

    /** Lookalike digits read as the letters they stand for: "procurepadd0" is "procurepaddo", "adm1n" is "admln". */
    static String skeleton(String key) {
        StringBuilder out = new StringBuilder(key.length());
        for (char c : key.toCharArray()) {
            out.append(switch (c) {
                case '0' -> 'o';
                case '1', 'i' -> 'l';
                case '3' -> 'e';
                case '4' -> 'a';
                case '5' -> 's';
                case '7' -> 't';
                case '8' -> 'b';
                case '9' -> 'g';
                default -> c;
            });
        }
        return out.toString();
    }

    /** Easy to say on the phone: two words and a number, like amber-river-27. */
    static String random() {
        return FIRST[RANDOM.nextInt(FIRST.length)] + "-" + SECOND[RANDOM.nextInt(SECOND.length)] + "-" + (10 + RANDOM.nextInt(90));
    }
}
