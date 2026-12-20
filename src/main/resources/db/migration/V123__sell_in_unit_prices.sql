-- Sell in other units, a price per unit (SELL_IN_UNITS_PLAN.md; owner 2026-12-20). Stew kept in litres is sold as
-- portions of 0.2 L at 1,500 and buckets of 10 L at 70,000.
--
-- sell_in: the units a product is sold in, as unit keys ("Portion", "BUCKET:10", "L"), in order - the first is what a
-- sale line opens in. Empty: every unit it has, as before.
-- unit_prices: a price typed for one of a unit other than the main price's ({"BUCKET:10": 70000}). A unit without
-- one is worked out from the main price (unit_price per stock unit, times what one holds), as before.
-- The main price stays in unit_price / unit_price_entered / unit_price_entered_unit, so whatever reads one price
-- keeps reading it.
ALTER TABLE products
    ADD COLUMN sell_in JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN unit_prices JSONB NOT NULL DEFAULT '{}'::jsonb;

-- The same per set of branch prices (BRANCH_PRICES_PLAN.md): a branch's own price for one of each unit.
ALTER TABLE price_list_prices
    ADD COLUMN unit_prices JSONB NOT NULL DEFAULT '{}'::jsonb;
