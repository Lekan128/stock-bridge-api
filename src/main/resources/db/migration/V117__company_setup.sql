-- Set-up after signup (SIGNUP_SETUP_PLAN.md step 3, owner 2026-12-07): three steps you can skip - your business,
-- your branches, what you'll use - straight after Create account.

-- What kind of business it is: RESTAURANT (restaurant, hotel or bar) or SHOP (shop, supermarket or other).
-- Null when never said: every company from before set-up, and one that skipped step 1.
ALTER TABLE clients ADD COLUMN business_kind VARCHAR(12)
    CONSTRAINT chk_clients_business_kind CHECK (business_kind IN ('RESTAURANT', 'SHOP'));

-- Where set-up stands. Null: a company from before set-up, which never sees it. 1 to 3: the step it is on (where
-- "Finish later" left it, and where Continue on the checklist reopens it). 4: finished.
ALTER TABLE clients ADD COLUMN setup_step SMALLINT
    CONSTRAINT chk_clients_setup_step CHECK (setup_step BETWEEN 1 AND 4);

-- The answers so far, kept until set-up finishes and applies them all at once: {"branches": ["Head Office", "Yaba"]}
-- and, once step 3 is answered, {"features": {...}}. Nothing in the company changes before Finish.
ALTER TABLE clients ADD COLUMN setup_answers JSONB;

-- Step 3 was skipped: the checklist shows "Choose what you use" until the owner opens Settings → Features.
ALTER TABLE clients ADD COLUMN features_unchosen BOOLEAN NOT NULL DEFAULT FALSE;

-- Charges and taxes was switched on at set-up: the checklist shows "Set your charges and taxes" until a branch has a
-- rate. Nothing is added to a sale before then.
ALTER TABLE clients ADD COLUMN charges_wanted BOOLEAN NOT NULL DEFAULT FALSE;

-- A choice made at set-up is a setting change like any other, with its own source.
ALTER TABLE client_setting_changes DROP CONSTRAINT chk_client_setting_changes_source;
ALTER TABLE client_setting_changes ADD CONSTRAINT chk_client_setting_changes_source
    CHECK (source IN ('OWNER', 'SUPPORT', 'FIRST_WEEK', 'IN_CONTEXT', 'SETUP'));
