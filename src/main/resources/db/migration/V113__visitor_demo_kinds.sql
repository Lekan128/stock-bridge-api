-- Try the demo, version 4 (TRY_THE_DEMO_PLAN.md; owner, 2026-12-05): the visitor chooses "Restaurant, hotel or bar"
-- or "Shop, supermarket or other business" on /try, and gets that kind of demo. Each kind has its own ready demos:
-- 2 restaurants and 1 shop.

ALTER TABLE visitor_demos
    ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'RESTAURANT' CHECK (kind IN ('RESTAURANT', 'SHOP'));
DROP INDEX idx_visitor_demos_state;
CREATE INDEX idx_visitor_demos_state ON visitor_demos (state, kind, ready_at);

-- What the visitor chose; a ready demo of the same kind is handed to them.
ALTER TABLE demo_visits
    ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'RESTAURANT' CHECK (kind IN ('RESTAURANT', 'SHOP'));

-- Of the demos opened that day, how many were the shop: which kind people choose (opened minus this = restaurants).
ALTER TABLE visitor_demo_daily ADD COLUMN opened_shop INTEGER NOT NULL DEFAULT 0;
