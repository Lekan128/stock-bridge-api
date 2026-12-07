-- A visitor demo is filled in pieces, a commit after each day of sample data, not in one transaction (2026-12-07:
-- one fill ran 40+ minutes on production, held the clients table the whole time and kept V114 from deploying).
-- Each piece notes the time here, so the keeper can tell a fill that is still going from one whose server stopped.
ALTER TABLE visitor_demos ADD COLUMN fill_seen_at TIMESTAMPTZ;

-- Deleting an area checks stock_movements for rows that point at it. With no index, every area deleted (a demo
-- wiped or reset) read the whole table: locally one DELETE FROM areas took two minutes.
CREATE INDEX idx_stock_movements_area_id ON stock_movements (area_id) WHERE area_id IS NOT NULL;
CREATE INDEX idx_stock_movements_used_area_id ON stock_movements (used_area_id) WHERE used_area_id IS NOT NULL;
