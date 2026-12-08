-- Bills without tables (SIGNUP_SETUP_PLAN.md step 3c, owner 2026-12-07): "Bills (pay later)" becomes a company switch.
-- On, Record a sale opens on Bills at a branch with no tables (a bill per customer, a room or a group, paid at the end);
-- a branch with tables shows Tables, as before, whatever the switch says.
ALTER TABLE clients ADD COLUMN keeps_bills BOOLEAN NOT NULL DEFAULT FALSE;

-- On for the companies that already keep bills: any with a table (their tables open bills today), and any that turned
-- Bills on at set-up (kept in setup_answers until now, V117).
UPDATE clients c SET keeps_bills = TRUE
WHERE EXISTS (SELECT 1 FROM branch_tables t WHERE t.client_id = c.id)
   OR ((c.setup_answers -> 'features' ->> 'bills') = 'true' AND c.sells_stock);
