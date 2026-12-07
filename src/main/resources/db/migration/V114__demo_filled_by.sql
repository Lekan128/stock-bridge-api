-- Which version of the app filled each demo (owner, 2026-12-06). The screens always follow the code, but sample data
-- is written once, by the code of that day. A visitor demo keeps what it was filled with while it's in use; one still
-- waiting in the pool is swapped for a fresh one after a deploy. The shared demo is never refilled on its own:
-- SuperAdmin shows when it was filled by an older version, and its Reset brings it up to date.
ALTER TABLE visitor_demos ADD COLUMN filled_by TEXT;

ALTER TABLE clients
    ADD COLUMN demo_filled_by TEXT,
    ADD COLUMN demo_filled_at TIMESTAMPTZ;
