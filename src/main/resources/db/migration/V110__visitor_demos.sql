-- Try the demo (TRY_THE_DEMO_PLAN.md, version 1; owner 2026-12-03). A visitor clicks "Try the demo" on the landing
-- page and lands, with no signup, in a demo company of their own. A few are kept ready; one is made in the
-- background when one is taken. Each is the visitor's alone and is deleted when they end it, after 2 hours unused
-- (SuperAdmin can change that) or after 24 hours at most.

-- A visitor demo is always a demo too (is_demo, V86), so every guard that keeps a demo from reaching the outside
-- world holds for it. The shared demo of V86 is is_demo without this.
ALTER TABLE clients
    ADD COLUMN is_visitor_demo BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT clients_visitor_demo_is_demo CHECK (NOT is_visitor_demo OR is_demo);

-- The demo companies themselves: being filled, ready for a visitor, or in use. A row goes when its company is
-- deleted. At most 20 at a time, ready ones included (app.demo.visitor.max-total).
CREATE TABLE visitor_demos (
    client_id     UUID PRIMARY KEY REFERENCES clients (id) ON DELETE CASCADE,
    owner_id      UUID        NOT NULL,
    state         VARCHAR(16) NOT NULL CHECK (state IN ('FILLING', 'READY', 'IN_USE', 'ENDING')),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    ready_at      TIMESTAMPTZ,
    claimed_at    TIMESTAMPTZ,
    last_seen_at  TIMESTAMPTZ,
    visit_id      UUID UNIQUE
);
CREATE INDEX idx_visitor_demos_state ON visitor_demos (state, ready_at);
-- One fill at a time, across every server instance (a deploy runs two for a moment).
CREATE UNIQUE INDEX uq_visitor_demos_one_filling ON visitor_demos ((TRUE)) WHERE state = 'FILLING';

-- A visitor: waiting for a demo, in one, or done. Kept after the demo company is deleted, for SuperAdmin's numbers,
-- so client_id is not a foreign key. The browser key and the address are kept only as SHA-256 hashes.
CREATE TABLE demo_visits (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    browser_key_hash VARCHAR(64) NOT NULL,
    ip_hash          VARCHAR(64) NOT NULL,
    state            VARCHAR(16) NOT NULL CHECK (state IN ('WAITING', 'IN_DEMO', 'ENDED')),
    requested_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_poll_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at       TIMESTAMPTZ,
    ended_at         TIMESTAMPTZ,
    -- VISITOR (End demo or Start over), IDLE, DAY (24 hours), LEFT (stopped waiting), GONE (its company was swept)
    ended_how        VARCHAR(16),
    client_id        UUID
);
-- One live visit per browser: clicking again finds the same one.
CREATE UNIQUE INDEX uq_demo_visits_browser ON demo_visits (browser_key_hash) WHERE state <> 'ENDED';
CREATE INDEX idx_demo_visits_ip ON demo_visits (ip_hash, requested_at);
CREATE INDEX idx_demo_visits_waiting ON demo_visits (requested_at) WHERE state = 'WAITING';
CREATE INDEX idx_demo_visits_ended ON demo_visits (ended_at) WHERE state = 'ENDED';

-- SuperAdmin's one setting for visitor demos (owner: "2 hours is fine as default. Add a config to super admin").
CREATE TABLE visitor_demo_settings (
    id           BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (id),
    idle_minutes INTEGER     NOT NULL DEFAULT 120 CHECK (idle_minutes BETWEEN 15 AND 1440),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO visitor_demo_settings (id) VALUES (TRUE);

-- Every change to it: who and when.
CREATE TABLE visitor_demo_settings_changes (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    old_idle_minutes    INTEGER     NOT NULL,
    new_idle_minutes    INTEGER     NOT NULL,
    changed_by          UUID        NOT NULL,
    changed_by_username VARCHAR(255),
    changed_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
