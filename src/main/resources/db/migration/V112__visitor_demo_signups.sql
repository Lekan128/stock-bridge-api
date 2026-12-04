-- Try the demo, version 3 (TRY_THE_DEMO_PLAN.md; owner 2026-12-04): a visitor who makes their own company from the demo.
-- Their demo is deleted (ended_how SIGNED_UP), and the new company is marked so the team sees it in First week.

-- The company's owner had tried the demo on the same browser before signing up.
ALTER TABLE clients ADD COLUMN tried_demo BOOLEAN NOT NULL DEFAULT FALSE;

-- How many opened demos ended with the visitor making their own company.
ALTER TABLE visitor_demo_daily ADD COLUMN signed_up INTEGER NOT NULL DEFAULT 0;
