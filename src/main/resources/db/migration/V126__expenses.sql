-- Expenses (owner, 2026-12-31): what a company spends to run - rent, salaries, fuel - so its profit can be worked out.
-- Never the goods it buys to sell: those are stock, and their cost comes off profit as they sell. Money taken out of a
-- drawer for "A cost" (cash_money_out, V97) is an expense too, read from there and never copied here.
CREATE TABLE expenses (
    id          UUID PRIMARY KEY,
    client_id   UUID           NOT NULL REFERENCES clients (id) ON DELETE CASCADE,
    -- Null: the whole company's (head-office rent, salaries), not one branch's.
    branch_id   UUID           REFERENCES branches (id) ON DELETE CASCADE,
    kind        VARCHAR(20)    NOT NULL,
    amount      NUMERIC(14, 2) NOT NULL CHECK (amount > 0),
    paid_on     DATE           NOT NULL,
    -- ONCE; MONTHLY, asked for again each month; YEAR, shared over 12 months from the month it was paid.
    covers      VARCHAR(10)    NOT NULL DEFAULT 'ONCE' CHECK (covers IN ('ONCE', 'MONTHLY', 'YEAR')),
    -- The first of a monthly expense: each month's points at it. Its own id for every other expense.
    series_id   UUID           NOT NULL,
    note        VARCHAR(300),
    created_by  UUID           REFERENCES users (id) ON DELETE SET NULL,
    created_at  TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_by  UUID           REFERENCES users (id) ON DELETE SET NULL,
    updated_at  TIMESTAMPTZ,
    -- Taken off: kept, with who and when, and counted nowhere.
    removed_by  UUID           REFERENCES users (id) ON DELETE SET NULL,
    removed_at  TIMESTAMPTZ
);
CREATE INDEX idx_expenses_client_paid ON expenses (client_id, paid_on) WHERE removed_at IS NULL;
CREATE INDEX idx_expenses_series ON expenses (series_id);

-- What a cost out of the drawer was for, said afterwards by whoever sees the expenses. Null counts under Other.
ALTER TABLE cash_money_out ADD COLUMN expense_kind VARCHAR(20);
CREATE INDEX idx_cash_money_out_costs ON cash_money_out (client_id, created_at) WHERE kind = 'COST';

-- Every role that sees profit today can add expenses; an owner can take it away, or give it to someone who should add
-- expenses without seeing profit.
INSERT INTO permissions (code, description) VALUES
    ('RECORD_EXPENSES', 'Add and change expenses')
ON CONFLICT (code) DO NOTHING;

INSERT INTO role_permissions (role_id, permission_id)
SELECT rp.role_id, p.id
FROM role_permissions rp
JOIN permissions va ON va.id = rp.permission_id AND va.code = 'VIEW_ANALYTICS'
JOIN permissions p ON p.code = 'RECORD_EXPENSES'
JOIN roles r ON r.id = rp.role_id AND r.name <> 'PROCUREPADDY_SUPPORT'
ON CONFLICT (role_id, permission_id) DO NOTHING;
