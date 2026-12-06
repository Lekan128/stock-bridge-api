package com.procurepal_services.stock_bridge_api.demo;

import java.math.BigDecimal;
import java.util.List;

/**
 * What the demo shop stocks (TRY_THE_DEMO_PLAN.md, version 4; owner, 2026-12-05: "Shop, supermarket or other
 * business", two branches, kept simple). A neighbourhood supermarket's everyday goods, bought by the carton, bag or
 * pack and sold by the piece. Fixed data, so every shop demo is the same; only the dates move, ending today.
 *
 * <p>Prices are Lagos prices in naira, late 2026, rounded. Products and suppliers are made up: no real brands, and the
 * suppliers' emails are on demo.procurepaddy.com, which nothing from a demo company is ever sent to.
 */
public final class DemoShopCatalog {

    private DemoShopCatalog() {
    }

    public record Supplier(String key, String name, String phone, String notes) {

        public String email() {
            return key + "@demo.procurepaddy.com";
        }
    }

    /**
     * Every product is kept and sold by the piece (a bag, a bottle, a tin).
     *
     * @param key          stable id, also its SKU
     * @param packUnit     how it is bought (CARTON, BAG, PACK...), with {@code packSize} pieces in one
     * @param packCost     what one pack costs from {@code supplierKey}
     * @param sellPrice    the shelf price of one piece, the same at both branches
     * @param lowStock     the reorder level, in pieces, at each branch
     * @param dailySales   what the Surulere shop floor sells on an ordinary day, in pieces
     * @param deliverEvery days between deliveries to the warehouse
     * @param picture      one of the sample pictures in {@code demo/images/}, or null
     */
    public record Item(
            String key,
            String name,
            String category,
            String packUnit,
            int packSize,
            String supplierKey,
            BigDecimal packCost,
            BigDecimal sellPrice,
            int lowStock,
            BigDecimal dailySales,
            int deliverEvery,
            String picture) {

        public BigDecimal size() {
            return BigDecimal.valueOf(packSize);
        }
    }

    public static final String FOOD = "Food cupboard";
    public static final String DRINKS = "Drinks";
    public static final String BREAKFAST = "Milk & breakfast";
    public static final String HOUSEHOLD = "Household";
    public static final String CARE = "Personal care";

    public static final List<String> CATEGORIES = List.of(FOOD, DRINKS, BREAKFAST, HOUSEHOLD, CARE);

    public static final List<Supplier> SUPPLIERS = List.of(
            new Supplier("mushin-foods", "Mushin Foods Distributors", "+234 800 000 0201",
                    "Rice, pasta, noodles, flour and tins. Delivers Mondays and Thursdays."),
            new Supplier("oshodi-drinks", "Oshodi Drinks Depot", "+234 800 000 0202",
                    "Water, soft drinks, malt and juice by the pack."),
            new Supplier("apapa-dairy", "Apapa Dairy & Breakfast", "+234 800 000 0203",
                    "Milk, cereals, tea and chocolate drinks."),
            new Supplier("idumota-household", "Idumota Household Supplies", "+234 800 000 0204",
                    "Detergent, tissue, bleach and cleaning supplies."),
            new Supplier("trade-fair-care", "Trade Fair Personal Care", "+234 800 000 0205",
                    "Soap, toothpaste, body cream, diapers and pads."));

    private static Item item(String key, String name, String category, String packUnit, int packSize, String supplierKey,
            String packCost, String sellPrice, int lowStock, String dailySales, int deliverEvery, String picture) {
        return new Item(key, name, category, packUnit, packSize, supplierKey, new BigDecimal(packCost),
                new BigDecimal(sellPrice), lowStock, new BigDecimal(dailySales), deliverEvery, picture);
    }

    public static final List<Item> ITEMS = List.of(
            // Food cupboard
            item("rice-5kg", "Rice 5kg bag", FOOD, "BUNDLE", 5, "mushin-foods", "52500", "12500", 8, "4", 7, "rice-5kg"),
            item("spaghetti", "Spaghetti 500g", FOOD, "CARTON", 20, "mushin-foods", "21000", "1300", 30, "14", 7, "spaghetti"),
            item("macaroni", "Macaroni 500g", FOOD, "CARTON", 20, "mushin-foods", "20000", "1250", 20, "6", 10, "macaroni"),
            item("noodles", "Instant noodles 70g", FOOD, "CARTON", 40, "mushin-foods", "13600", "450", 60, "30", 5, "noodles"),
            item("beans", "Beans (oloyin) 1kg", FOOD, "BAG", 25, "mushin-foods", "52500", "2600", 10, "4", 10, "beans"),
            item("garri", "Garri (white) 2kg", FOOD, "BAG", 20, "mushin-foods", "34000", "2100", 10, "4", 10, "garri"),
            item("semolina", "Semolina 1kg", FOOD, "BAG", 10, "mushin-foods", "16500", "2000", 8, "3", 10, "semolina"),
            item("flour", "Flour 2kg", FOOD, "BAG", 10, "mushin-foods", "26000", "3100", 6, "2", 14, "flour"),
            item("sugar", "Sugar 500g", FOOD, "CARTON", 24, "mushin-foods", "26400", "1350", 24, "8", 10, "sugar"),
            item("salt", "Salt 500g", FOOD, "CARTON", 24, "mushin-foods", "7200", "400", 12, "3", 21, "salt"),
            item("veg-oil", "Vegetable oil 1L", FOOD, "CARTON", 12, "mushin-foods", "36000", "3600", 12, "5", 7, "veg-oil"),
            item("palm-oil", "Palm oil 1L", FOOD, "CARTON", 12, "mushin-foods", "30000", "3000", 8, "3", 10, "palm-oil"),
            item("tomato-paste", "Tomato paste 210g", FOOD, "CARTON", 50, "mushin-foods", "40000", "1000", 40, "16", 7, "tomato-paste"),
            item("seasoning", "Seasoning cubes (pack of 50)", FOOD, "CARTON", 24, "mushin-foods", "26400", "1300", 20, "8", 10, null),
            item("sardines", "Sardines in oil 125g", FOOD, "CARTON", 50, "mushin-foods", "50000", "1200", 30, "10", 10, null),
            item("corned-beef", "Corned beef 340g", FOOD, "CARTON", 24, "mushin-foods", "84000", "4200", 10, "3", 14, null),
            item("baked-beans", "Baked beans 415g", FOOD, "CARTON", 24, "mushin-foods", "36000", "1800", 10, "3", 14, "baked-beans"),
            item("eggs", "Eggs (crate of 30)", FOOD, "BUNDLE", 10, "mushin-foods", "52000", "6200", 6, "4", 4, "eggs"),
            // Drinks
            item("water", "Table water 75cl", DRINKS, "PACK", 12, "oshodi-drinks", "2400", "300", 72, "48", 3, "water"),
            item("cola", "Cola 50cl", DRINKS, "PACK", 12, "oshodi-drinks", "5400", "550", 48, "30", 3, "cola"),
            item("orange-soda", "Orange soda 50cl", DRINKS, "PACK", 12, "oshodi-drinks", "5400", "550", 24, "14", 4, "orange-soda"),
            item("lemon-soda", "Lemon soda 50cl", DRINKS, "PACK", 12, "oshodi-drinks", "5400", "550", 24, "10", 4, "lemon-soda"),
            item("malt", "Malt drink 33cl", DRINKS, "PACK", 24, "oshodi-drinks", "14400", "750", 36, "18", 4, null),
            item("energy", "Energy drink 33cl", DRINKS, "PACK", 24, "oshodi-drinks", "12000", "650", 24, "12", 5, "energy"),
            item("juice", "Fruit juice 1L", DRINKS, "CARTON", 12, "oshodi-drinks", "25200", "2600", 12, "6", 5, "juice"),
            item("lager", "Lager 60cl", DRINKS, "CRATE", 12, "oshodi-drinks", "11400", "1200", 24, "12", 4, "lager"),
            item("stout", "Stout 60cl", DRINKS, "CRATE", 12, "oshodi-drinks", "13200", "1400", 24, "10", 4, "stout"),
            // Milk & breakfast
            item("milk-tin", "Evaporated milk 160g", BREAKFAST, "CARTON", 48, "apapa-dairy", "33600", "900", 24, "10", 10, null),
            item("milk-powder", "Powdered milk 400g", BREAKFAST, "CARTON", 24, "apapa-dairy", "79200", "4100", 8, "3", 10, null),
            item("cocoa", "Chocolate drink 500g", BREAKFAST, "CARTON", 24, "apapa-dairy", "69600", "3600", 8, "3", 10, "cocoa"),
            item("cornflakes", "Cornflakes 500g", BREAKFAST, "CARTON", 12, "apapa-dairy", "33600", "3500", 6, "2", 14, "cornflakes"),
            item("oats", "Rolled oats 500g", BREAKFAST, "CARTON", 12, "apapa-dairy", "25200", "2600", 6, "2", 14, "oats"),
            item("tea", "Tea bags (box of 50)", BREAKFAST, "CARTON", 24, "apapa-dairy", "26400", "1350", 8, "2", 14, "tea"),
            item("bread", "Sliced bread (large)", BREAKFAST, "CRATE", 20, "apapa-dairy", "28000", "1700", 10, "12", 2, "bread"),
            // Household
            item("detergent", "Detergent 500g", HOUSEHOLD, "CARTON", 24, "idumota-household", "28800", "1500", 20, "8", 7, "detergent"),
            item("bleach", "Bleach 1L", HOUSEHOLD, "CARTON", 12, "idumota-household", "13200", "1350", 8, "2", 14, null),
            item("dish-soap", "Dishwashing liquid 500ml", HOUSEHOLD, "CARTON", 12, "idumota-household", "14400", "1450", 8, "3", 14, null),
            item("tissue", "Toilet tissue (pack of 4)", HOUSEHOLD, "BAG", 12, "idumota-household", "16800", "1700", 12, "6", 7, "tissue"),
            item("serviettes", "Serviettes (pack of 100)", HOUSEHOLD, "CARTON", 24, "idumota-household", "16800", "900", 10, "3", 14, "serviettes"),
            item("insecticide", "Insecticide spray 300ml", HOUSEHOLD, "CARTON", 12, "idumota-household", "24000", "2400", 6, "2", 14, null),
            item("candles", "Candles (pack of 6)", HOUSEHOLD, "CARTON", 24, "idumota-household", "12000", "650", 6, "1", 21, "candles"),
            item("matches", "Matches (pack of 10)", HOUSEHOLD, "CARTON", 50, "idumota-household", "10000", "300", 10, "2", 21, "matches"),
            // Personal care
            item("bath-soap", "Bath soap 110g", CARE, "CARTON", 48, "trade-fair-care", "28800", "750", 24, "8", 10, "bath-soap"),
            item("toothpaste", "Toothpaste 140g", CARE, "CARTON", 36, "trade-fair-care", "43200", "1500", 12, "4", 10, "toothpaste"),
            item("toothbrush", "Toothbrush", CARE, "BOX", 48, "trade-fair-care", "19200", "550", 12, "3", 14, "toothbrush"),
            item("body-cream", "Body cream 400ml", CARE, "CARTON", 12, "trade-fair-care", "33600", "3600", 6, "2", 14, "body-cream"),
            item("pads", "Sanitary pads (pack of 8)", CARE, "CARTON", 48, "trade-fair-care", "43200", "1200", 12, "4", 10, null),
            item("diapers", "Baby diapers (pack of 40)", CARE, "BAG", 6, "trade-fair-care", "48000", "9000", 4, "2", 10, "diapers"),
            item("deodorant", "Roll-on deodorant 50ml", CARE, "CARTON", 24, "trade-fair-care", "38400", "2000", 6, "2", 14, null));

    public static Item item(String key) {
        return ITEMS.stream().filter(item -> item.key().equals(key)).findFirst().orElseThrow();
    }
}
