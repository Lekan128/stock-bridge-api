-- Try the demo: keep the numbers, not the visits (owner, 2026-12-03: "delete the visit records and just keep the
-- statistics"). A visit is kept one day after it ends - the "Your demo has ended" page and the per-address limits
-- read it - then added into its day's totals here and deleted. Nothing here leads back to a browser or an address.
CREATE TABLE visitor_demo_daily (
    -- The day the visitor asked for a demo, in Lagos.
    day              DATE PRIMARY KEY,
    -- Asked for a demo.
    asked            INTEGER NOT NULL DEFAULT 0,
    -- Got into one.
    opened           INTEGER NOT NULL DEFAULT 0,
    -- Got into one after waiting for it to be made (more than 30 seconds).
    waited           INTEGER NOT NULL DEFAULT 0,
    -- Left the waiting page before theirs was ready.
    left_waiting     INTEGER NOT NULL DEFAULT 0,
    -- How the opened ones ended.
    ended_by_visitor INTEGER NOT NULL DEFAULT 0,
    ended_idle       INTEGER NOT NULL DEFAULT 0,
    ended_day        INTEGER NOT NULL DEFAULT 0,
    -- Minutes spent in the opened ones, all added up (the average is this over opened).
    demo_minutes     BIGINT  NOT NULL DEFAULT 0
);
