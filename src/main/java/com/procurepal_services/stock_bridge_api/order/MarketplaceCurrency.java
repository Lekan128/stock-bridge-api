package com.procurepal_services.stock_bridge_api.order;

import com.procurepal_services.stock_bridge_api.currency.Currencies;
import com.procurepal_services.stock_bridge_api.entity.Client;

/**
 * The marketplace is Nigeria only (SIGNUP_SETUP_PLAN.md, owner 2026-12-07): sellers in Lagos, paid in Naira. A company
 * in another currency (V116) doesn't see it in the app, and checkout refuses it here.
 */
final class MarketplaceCurrency {

    private MarketplaceCurrency() {
    }

    /** Null for a company in Naira; otherwise the sentence saying why it can't buy on the marketplace. */
    static String whyNot(Client client) {
        if (client == null || Currencies.NAIRA.equals(client.getCurrency())) {
            return null;
        }
        return "The marketplace is in Naira, for businesses in Nigeria. Your prices are in "
                + Currencies.sign(client.getCurrency()) + " (" + client.getCurrency() + ").";
    }
}
