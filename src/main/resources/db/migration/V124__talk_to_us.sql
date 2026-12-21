-- Talk to us (owner, 2026-12-21: "we want to always hear from users"). WhatsApp is the main way in; this is the
-- written message for people who can't use it, from "Can't use WhatsApp? Write to us here".

-- One row per message. The company's name and Business ID are kept on the row, so a message outlives a visitor's demo
-- company (deleted when the visit ends) and the team still sees who wrote.
CREATE TABLE contact_messages (
    id            UUID PRIMARY KEY,
    client_id     UUID          REFERENCES clients (id) ON DELETE SET NULL,
    user_id       UUID          REFERENCES users (id) ON DELETE SET NULL,
    company_name  VARCHAR(255)  NOT NULL,
    business_id   VARCHAR(255)  NOT NULL,
    sender_name   VARCHAR(255)  NOT NULL,
    body          TEXT          NOT NULL,
    -- Where they were when they wrote: the page's name ("Record a sale") and address, their branch, their device.
    page_label    VARCHAR(120),
    page_path     VARCHAR(300),
    branch_name   VARCHAR(255),
    device        VARCHAR(300),
    reply_on      VARCHAR(10)   NOT NULL CHECK (reply_on IN ('WHATSAPP', 'EMAIL')),
    reply_to      VARCHAR(255)  NOT NULL,
    photo_name    VARCHAR(255),
    photo_type    VARCHAR(120),
    photo_data    BYTEA,
    -- WAITING until somebody replies; REPLIED stamps replied_at (the 2-hour promise), and nothing later moves it.
    status        VARCHAR(10)   NOT NULL DEFAULT 'WAITING' CHECK (status IN ('WAITING', 'REPLIED', 'DONE', 'IDEA')),
    team_note     TEXT,
    replied_at    TIMESTAMPTZ,
    created_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ   NOT NULL DEFAULT now()
);

CREATE INDEX idx_contact_messages_status ON contact_messages (status, created_at);
CREATE INDEX idx_contact_messages_user ON contact_messages (user_id, created_at);

-- The team's own phones (super admins), told the moment a message arrives. Apart from push_subscriptions, whose rows
-- belong to a company's people: the same phone can be both, and turning one off mustn't take the other.
CREATE TABLE team_push_subscriptions (
    id             UUID PRIMARY KEY,
    super_admin_id UUID          NOT NULL REFERENCES super_admins (id) ON DELETE CASCADE,
    endpoint       VARCHAR(1000) NOT NULL,
    p256dh         VARCHAR(200)  NOT NULL,
    auth           VARCHAR(100)  NOT NULL,
    user_agent     VARCHAR(300),
    created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    last_sent_at   TIMESTAMPTZ,
    CONSTRAINT uq_team_push_subscriptions_endpoint UNIQUE (endpoint)
);
