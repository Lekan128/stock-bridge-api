package com.procurepal_services.stock_bridge_api.selling;

import com.procurepal_services.stock_bridge_api.entity.Product;
import com.procurepal_services.stock_bridge_api.product.unit.InvalidMeasureException;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOption;
import com.procurepal_services.stock_bridge_api.product.unit.UnitOptions;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Sell in other units, a price per unit (V123, SELL_IN_UNITS_PLAN.md; owner 2026-12-20): stew kept in litres, sold
 * as portions of 0.2 L at 1,500 and buckets of 10 L at 70,000.
 *
 * <h2>The price of one of a unit</h2>
 * <ol>
 *   <li>the main price as typed, when the unit is the one the main price was typed per;</li>
 *   <li>else its own price, typed for it ({@code unit_prices});</li>
 *   <li>else the main price per stock unit times what one holds - as before V123.</li>
 * </ol>
 * The main price stays in {@code unit_price} (per stock unit) with {@code unit_price_entered} and its unit, so
 * whatever reads one price - reports, below cost, the marketplace, imports - keeps reading it.
 *
 * <h2>Sell in</h2>
 * The units it is sold in, as unit keys ({@link UnitOptions#key}), in order; the first is what a sale opens in.
 * Empty: every unit, as before. A unit that stops being one of the product's (a pack resized, a measure taken off)
 * drops out of both lists the next time the product is saved, as {@code count_in} does.
 */
public final class UnitPrices {

    private UnitPrices() {
    }

    /** The price of one of {@code option}, from a price as a product or a set of branch prices holds it. Null: none. */
    public static BigDecimal ofOne(UnitOption option, BigDecimal unitPrice, BigDecimal entered, String enteredUnit,
            Map<String, BigDecimal> unitPrices) {
        if (option == null) {
            return null;
        }
        if (entered != null && enteredUnit != null && option.code().equalsIgnoreCase(enteredUnit)) {
            return entered;
        }
        Optional<BigDecimal> own = find(unitPrices, UnitOptions.key(option));
        if (own.isPresent()) {
            return own.get();
        }
        if (unitPrice == null) {
            return null;
        }
        return unitPrice.multiply(option.factorToStockUnit()).setScale(2, RoundingMode.HALF_UP);
    }

    /** The product's own price of one of {@code option} (its one price, not a branch's). */
    public static BigDecimal ofOne(Product product, UnitOption option) {
        return ofOne(option, product.getUnitPrice(), product.getUnitPriceEntered(), product.getUnitPriceEnteredUnit(),
                product.getUnitPrices());
    }

    /**
     * What a sale line in {@code option} is judged against for "below the usual price", per stock unit - the line's own
     * price is kept per stock unit too. A bucket at its own 70,000 is 7,000 a litre, and that is its usual, not the
     * 7,500 a litre portions go for. Null: no usual price.
     */
    public static BigDecimal usualPerStockUnit(UnitOption option, BigDecimal unitPrice, BigDecimal entered, String enteredUnit,
            Map<String, BigDecimal> unitPrices) {
        if (option == null) {
            return unitPrice;
        }
        BigDecimal one = ofOne(option, unitPrice, entered, enteredUnit, unitPrices);
        return one == null ? null : option.toStockUnitPrice(one).setScale(2, RoundingMode.HALF_UP);
    }

    /** The units it is sold in as sent: each one of its units, once, in the order given. Empty: every unit. */
    public static List<String> sellIn(Product product, List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        List<UnitOption> options = UnitOptions.forProduct(product);
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (String raw : requested) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            keys.add(UnitOptions.resolveKey(options, raw.trim())
                    .map(UnitOptions::key)
                    .orElseThrow(() -> new InvalidMeasureException("“" + raw.trim() + "” isn't one of this product's units.")));
        }
        return List.copyOf(keys);
    }

    /**
     * The prices typed per unit as sent, checked: each key one of its units, each price zero or more. The main price's
     * own unit is left out (that price is the main one), and so is a unit it isn't sold in.
     */
    public static Map<String, BigDecimal> prices(Product product, Map<String, BigDecimal> requested, List<String> sellIn) {
        Map<String, BigDecimal> result = new LinkedHashMap<>();
        if (requested == null || requested.isEmpty()) {
            return result;
        }
        List<UnitOption> options = UnitOptions.forProduct(product);
        for (Map.Entry<String, BigDecimal> entry : requested.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
                continue;
            }
            UnitOption option = UnitOptions.resolveKey(options, entry.getKey().trim())
                    .orElseThrow(() -> new InvalidMeasureException("“" + entry.getKey().trim() + "” isn't one of this product's units."));
            if (entry.getValue().signum() < 0) {
                throw new InvalidMeasureException("A price can't be less than nothing.");
            }
            String key = UnitOptions.key(option);
            if (isMain(product, option) || (sellIn != null && !sellIn.isEmpty() && !contains(sellIn, key))) {
                continue;
            }
            result.put(key, entry.getValue().setScale(2, RoundingMode.HALF_UP));
        }
        return result;
    }

    /** After its units changed: what it is sold in, less units it no longer has. */
    public static List<String> keepSellIn(Product product) {
        List<String> current = product.getSellIn();
        if (current == null || current.isEmpty()) {
            return List.of();
        }
        List<UnitOption> options = UnitOptions.forProduct(product);
        return current.stream().filter(key -> UnitOptions.resolveKey(options, key).isPresent()).toList();
    }

    /** After its units or main price changed: its own prices, less units it no longer has or no longer sells in. */
    public static Map<String, BigDecimal> keepPrices(Product product, Map<String, BigDecimal> current) {
        Map<String, BigDecimal> result = new LinkedHashMap<>();
        if (current == null || current.isEmpty()) {
            return result;
        }
        List<UnitOption> options = UnitOptions.forProduct(product);
        List<String> sellIn = product.getSellIn();
        current.forEach((key, price) -> UnitOptions.resolveKey(options, key)
                .filter(option -> !isMain(product, option))
                .filter(option -> sellIn == null || sellIn.isEmpty() || contains(sellIn, UnitOptions.key(option)))
                .ifPresent(option -> result.put(UnitOptions.key(option), price)));
        return result;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** A unit_prices column as read with {@code ::text}; empty for none or anything unreadable. */
    public static Map<String, BigDecimal> parse(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, BigDecimal> read = JSON.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, BigDecimal>>() {});
            return read == null ? Map.of() : read;
        } catch (com.fasterxml.jackson.core.JsonProcessingException unreadable) {
            return Map.of();
        }
    }

    /** Prices per unit as a unit_prices column takes them. */
    public static String json(Map<String, BigDecimal> prices) {
        try {
            return JSON.writeValueAsString(prices == null ? Map.of() : prices);
        } catch (com.fasterxml.jackson.core.JsonProcessingException cannot) {
            throw new IllegalStateException(cannot);
        }
    }

    /** Two sets of prices per unit hold the same prices. */
    public static boolean same(Map<String, BigDecimal> a, Map<String, BigDecimal> b) {
        if (a.size() != b.size()) {
            return false;
        }
        return a.entrySet().stream().allMatch(entry -> {
            BigDecimal other = b.get(entry.getKey());
            return other != null && other.compareTo(entry.getValue()) == 0;
        });
    }

    /** Whether the main price was typed per this unit (per the stock unit when typed per none). */
    private static boolean isMain(Product product, UnitOption option) {
        String enteredUnit = product.getUnitPriceEnteredUnit();
        if (enteredUnit == null || product.getUnitPriceEntered() == null) {
            return option.isStockUnit() && product.getUnitPrice() != null;
        }
        return option.code().equalsIgnoreCase(enteredUnit);
    }

    private static boolean contains(List<String> keys, String key) {
        return keys.stream().anyMatch(other -> other.equalsIgnoreCase(key));
    }

    private static Optional<BigDecimal> find(Map<String, BigDecimal> prices, String key) {
        if (prices == null || prices.isEmpty() || key == null) {
            return Optional.empty();
        }
        BigDecimal exact = prices.get(key);
        if (exact != null) {
            return Optional.of(exact);
        }
        return prices.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(key)).map(Map.Entry::getValue).findFirst();
    }
}
