-- Each company's currency (SIGNUP_SETUP_PLAN.md, owner 2026-12-07): picked once at signup from the currencies SuperAdmin
-- has turned on, kept with the sign-in so the app knows it offline, and never changed in the app. SuperAdmin can fix a
-- wrong pick only while the company has no prices, stock, sales or orders (CompanyCurrency). Every company so far is in
-- Naira.
ALTER TABLE clients ADD COLUMN currency VARCHAR(3) NOT NULL DEFAULT 'NGN';

-- The currencies people can pick at signup. Naira is always on (SignupCurrencies); one a company uses is never removed,
-- only turned off for new signups. A currency added here starts off, so SuperAdmin can check how it shows first.
CREATE TABLE signup_currencies (
    code VARCHAR(3) PRIMARY KEY,
    on_at_signup BOOLEAN NOT NULL DEFAULT FALSE,
    added_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO signup_currencies (code, on_at_signup) VALUES ('NGN', TRUE);
