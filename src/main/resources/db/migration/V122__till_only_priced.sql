-- "Only show products with a price" (owner, 2026-12-17): Record a sale's products. On, as the till has worked since
-- 2026-11-17, a product with no selling price stays off it (a restaurant's ingredients), found by search only. Off,
-- every product is there and the price is typed on the sale.
ALTER TABLE clients ADD COLUMN till_only_priced BOOLEAN NOT NULL DEFAULT TRUE;
