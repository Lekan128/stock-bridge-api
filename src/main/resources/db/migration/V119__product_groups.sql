-- Groups (GADGET_SELLERS_PLAN.md §4, owner 2026-12-15): the same product in different sizes or colours, kept together
-- ("iPhone 13" holds "iPhone 13 128GB Black" and "iPhone 13 256GB Blue"). Each one stays its own product; a group
-- only puts them side by side, on shared links among other places. A company switch, off until turned on.
CREATE TABLE product_groups (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    client_id   UUID NOT NULL REFERENCES clients (id) ON DELETE CASCADE,
    name        VARCHAR(80) NOT NULL,
    -- The name as compared: lower case, accents, spaces, dashes and dots taken out ("IPhone-13" = "iPhone 13").
    name_key    VARCHAR(80) NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_product_groups_name_not_blank CHECK (btrim(name) <> '')
);

-- One "iPhone 13" per company, however it's spelt.
CREATE UNIQUE INDEX uq_product_groups_client_key ON product_groups (client_id, name_key);

-- Removing a group leaves its products on their own, never deletes them.
ALTER TABLE products ADD COLUMN product_group_id UUID REFERENCES product_groups (id) ON DELETE SET NULL;
CREATE INDEX idx_products_product_group ON products (product_group_id) WHERE product_group_id IS NOT NULL;

ALTER TABLE clients ADD COLUMN uses_groups BOOLEAN NOT NULL DEFAULT FALSE;
