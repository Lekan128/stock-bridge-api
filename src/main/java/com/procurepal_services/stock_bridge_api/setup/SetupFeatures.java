package com.procurepal_services.stock_bridge_api.setup;

/**
 * Step 3, "What you'll use" (SIGNUP_SETUP_PLAN.md, owner 2026-12-07): the lines that can be off. Stock, deliveries,
 * counts, suppliers, purchase orders and staff are the app and aren't listed. Null on a line means off.
 *
 * @param bills  "Tabs (pay later)": a bill kept open for someone not at a table, paid at the end (V118 keeps_bills).
 * @param tables "Tables": a bill per table. Beside "Tabs", not under it (owner, 2026-12-07).
 * @param branchPrices "Different prices at each branch": only shown with more than one branch.
 * @param shareProducts "Share products" (V120 shares_products): links customers open. On for shops (owner, 2026-12-16).
 * @param groups "Groups" (V119 uses_groups): the same item in sizes or colours. Off for every kind.
 */
public record SetupFeatures(
        Boolean areas,
        Boolean recordSales,
        Boolean madeHere,
        Boolean bills,
        Boolean tables,
        Boolean tickets,
        Boolean charges,
        Boolean countCash,
        Boolean branchPrices,
        Boolean shareProducts,
        Boolean groups) {

    /** What businesses of that kind usually use: the switches step 3 starts with. Null kind: step 1 was skipped. */
    public static SetupFeatures suggested(String kind) {
        if (SetupService.RESTAURANT.equals(kind)) {
            return new SetupFeatures(true, true, true, true, true, true, true, false, false, false, false);
        }
        if (SetupService.SHOP.equals(kind)) {
            // Charges and taxes on for shops too (owner, round 2): nothing is added until the rates are set.
            return new SetupFeatures(true, true, false, false, false, false, true, false, false, true, false);
        }
        // No recommendations: Areas and Record sales on (owner, round 3).
        return new SetupFeatures(true, true, false, false, false, false, false, false, false, false, false);
    }

    /** Step 3 skipped: stock only, with Areas on (owner, round 3). */
    public static SetupFeatures stockOnly() {
        return new SetupFeatures(true, false, false, false, false, false, false, false, false, false, false);
    }

    static boolean on(Boolean line) {
        return Boolean.TRUE.equals(line);
    }
}
