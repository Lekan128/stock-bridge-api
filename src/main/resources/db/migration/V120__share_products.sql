-- Share products (GADGET_SELLERS_PLAN.md §9, owner 2026-12-15): each branch has a catalogue link, procurepaddy.com/s/<name>,
-- that a customer opens without an account to see that branch's products (with or without prices) and ask about
-- several on WhatsApp in one message. A company switch, off until turned on. No customer details are kept.

ALTER TABLE clients ADD COLUMN shares_products BOOLEAN NOT NULL DEFAULT FALSE;

-- "Show on shared catalogue": on for every product; off keeps it off the catalogue (it can still be picked on purpose).
ALTER TABLE products ADD COLUMN on_catalogue BOOLEAN NOT NULL DEFAULT TRUE;

-- One per branch, made the first time someone shares it. Turning sharing off for the company never stops one already
-- sent (owner, D8): only turning this link off does.
CREATE TABLE catalogue_links (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    client_id    UUID        NOT NULL REFERENCES clients (id) ON DELETE CASCADE,
    branch_id    UUID        NOT NULL REFERENCES branches (id) ON DELETE CASCADE,
    shows_prices BOOLEAN     NOT NULL DEFAULT TRUE,
    is_on        BOOLEAN     NOT NULL DEFAULT TRUE,
    -- The number customers message; none falls back to the branch's phone, then the company's.
    whatsapp     VARCHAR(32),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_catalogue_links_branch ON catalogue_links (branch_id);
CREATE INDEX idx_catalogue_links_client ON catalogue_links (client_id);

-- The names in the address. Unique across the whole app however it's spelt (name_key: lower case, dashes out). A link
-- has one current name (retired_at null). A name given up when renaming keeps opening the link for 30 days and is
-- held from everyone else for 90 (§9.3), then the row can go.
CREATE TABLE link_names (
    name_key            VARCHAR(40) PRIMARY KEY,
    name                VARCHAR(40) NOT NULL,
    catalogue_link_id   UUID        NOT NULL REFERENCES catalogue_links (id) ON DELETE CASCADE,
    client_id           UUID        NOT NULL REFERENCES clients (id) ON DELETE CASCADE,
    retired_at          TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_link_names_current ON link_names (catalogue_link_id) WHERE retired_at IS NULL;

-- SHARE_PRODUCTS (§9.8): send the catalogue link and links to picked products, and see and edit the shared links at
-- their branch. Every role that manages products gets it, so nobody who could share loses it; the owner can tick it
-- for others, like sales staff.
INSERT INTO permissions (code, description) VALUES
    ('SHARE_PRODUCTS', 'Share products: send the catalogue link and links to picked products, and see and edit the shared links at their branch')
ON CONFLICT (code) DO NOTHING;

INSERT INTO role_permissions (role_id, permission_id)
SELECT rp.role_id, p.id
FROM role_permissions rp
JOIN permissions mp ON mp.id = rp.permission_id AND mp.code = 'MANAGE_PRODUCTS'
JOIN permissions p ON p.code = 'SHARE_PRODUCTS'
ON CONFLICT (role_id, permission_id) DO NOTHING;
