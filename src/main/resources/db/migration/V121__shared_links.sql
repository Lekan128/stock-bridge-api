-- Links to picked products (GADGET_SELLERS_PLAN.md §9.2, §9.5; owner 2026-12-15): ticked products shared with one
-- customer, procurepaddy.com/s/<catalogue name>/<code>. Prices start at today's and can be changed for this link only.
-- It works for 24 hours unless 3 or 7 days are picked, can be edited in place (the customer sees "Updated 2:40pm"),
-- and ends early on request. The name ("Tunde") is only for the seller and is deleted when the link ends. No customer
-- details are kept.
CREATE TABLE shared_links (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    client_id    UUID        NOT NULL REFERENCES clients (id) ON DELETE CASCADE,
    branch_id    UUID        NOT NULL REFERENCES branches (id) ON DELETE CASCADE,
    -- In the address: random, so nobody can guess another customer's prices. Found by this alone, so renaming the
    -- catalogue link doesn't break it.
    code         VARCHAR(16) NOT NULL,
    name         VARCHAR(80),
    shows_prices BOOLEAN     NOT NULL DEFAULT TRUE,
    ends_at      TIMESTAMPTZ NOT NULL,
    created_by   UUID        REFERENCES users (id) ON DELETE SET NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Set when its products or prices change after it was sent, for "Updated 2:40pm".
    changed_at   TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_shared_links_code ON shared_links (code);
CREATE INDEX idx_shared_links_branch_working ON shared_links (client_id, branch_id, ends_at);

CREATE TABLE shared_link_items (
    shared_link_id UUID           NOT NULL REFERENCES shared_links (id) ON DELETE CASCADE,
    product_id     UUID           NOT NULL REFERENCES products (id) ON DELETE CASCADE,
    client_id      UUID           NOT NULL REFERENCES clients (id) ON DELETE CASCADE,
    position       INT            NOT NULL,
    -- This link's own price, as typed per the product's priced unit; null shows today's price.
    price          NUMERIC(14, 2) CHECK (price IS NULL OR price >= 0),
    price_unit     VARCHAR(32),
    PRIMARY KEY (shared_link_id, product_id)
);
CREATE INDEX idx_shared_link_items_product ON shared_link_items (product_id);
