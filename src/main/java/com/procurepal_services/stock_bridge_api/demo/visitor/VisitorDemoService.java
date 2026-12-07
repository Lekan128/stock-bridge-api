package com.procurepal_services.stock_bridge_api.demo.visitor;

import com.procurepal_services.stock_bridge_api.auth.AuthService;
import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.User;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.repository.UserRepository;
import com.procurepal_services.stock_bridge_api.storage.S3ImageService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * "Try the demo" (TRY_THE_DEMO_PLAN.md, version 1). A visitor's browser asks for a demo; it gets a ready one, or
 * waits while one is made, and is signed in as its owner. One browser holds one demo: asking again finds the same
 * one. It ends when the visitor ends it, after the SuperAdmin-set time unused (2 hours), or 24 hours after it
 * started; then it is deleted, never handed to anyone else.
 *
 * <h2>The limits (owner, 2026-12-03)</h2>
 * At most {@code max-total} (20) demo companies at once, ready ones included; {@code ready} (2) kept ready; per
 * address, {@code ip-open-limit} (2) waiting or in use and {@code ip-hour-limit} (4) started an hour - loose, because
 * a mobile network puts many people behind one address. A new demo needs Cloudflare Turnstile's check; going back
 * to your own doesn't.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VisitorDemoService {

    /** A waiting visitor who hasn't asked for this long has left the page. */
    static final Duration WAITING_GONE_AFTER = Duration.ofMinutes(2);
    /** An older waiting visitor keeps their place in line only while their page is still asking. */
    static final Duration STILL_WAITING = Duration.ofSeconds(30);
    /**
     * The most a fill may take, even while it is still going; it stops at its next checkpoint. Not the test of a dead
     * fill (that is the lock and fill_seen_at, in tick): 40 minutes used to be, and on production it gave up on fills
     * that were still running and started another, over and over (2026-12-07).
     */
    static final Duration STALE_FILL = Duration.ofHours(2);
    /** A visit is kept this long after it ends (the ended page, the per-address limits), then counted and deleted. */
    static final Duration KEEP_VISIT = Duration.ofDays(1);
    /** How often S3 is listed for picture folders left behind (owner, 2026-12-03: hourly was more than needed). */
    static final Duration FOLDER_SWEEP = Duration.ofHours(2);
    /** What the first wait is guessed at before any fill has been timed on this server. */
    static final int FIRST_FILL_MINUTES = 7;

    private final VisitorDemoProperties properties;
    private final TurnstileVerifier turnstile;
    private final VisitorDemoMaker maker;
    private final com.procurepal_services.stock_bridge_api.demo.AppVersion appVersion;
    private final VisitorDemoRemover remover;
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AuthService authService;
    private final ClientRepository clientRepository;
    private final UserRepository userRepository;
    private final S3ImageService s3ImageService;

    private volatile OffsetDateTime lastFolderSweep = OffsetDateTime.MIN;

    /**
     * What the visitor's page shows.
     *
     * @param state          NONE (no demo: show the start), WAITING, IN (session holds the sign-in), ENDED
     * @param session        the owner's sign-in, when IN
     * @param idleMinutes    how long unused before the demo ends, for the demo bar
     * @param position       1 = next, when WAITING
     * @param readyInMinutes a guess, when WAITING
     * @param progress       what the fill is doing, when WAITING
     * @param busy           every demo is taken, when WAITING
     * @param endedHow       VISITOR, IDLE, DAY..., when ENDED
     * @param kind           RESTAURANT or SHOP (version 4), when WAITING or IN
     */
    public record DemoState(String state, TenantLoginResponse session, Integer idleMinutes, Integer position,
            Integer readyInMinutes, String progress, Boolean busy, String endedHow, String kind) {

        static DemoState none() {
            return new DemoState("NONE", null, null, null, null, null, null, null, null);
        }

        static DemoState ended(String how) {
            return new DemoState("ENDED", null, null, null, null, null, null, how, null);
        }
    }

    /** Refused, with a sentence for the visitor. */
    public static class DemoRefusedException extends RuntimeException {
        private final HttpStatus status;

        DemoRefusedException(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }

        public HttpStatus status() {
            return status;
        }
    }

    public boolean available() {
        return properties.whyUnavailable() == null;
    }

    // ------------------------------------------------------------------------------------------ the visitor

    /**
     * "Try the demo": the browser's own demo if it has one, whatever kind it is, otherwise a new one of the kind chosen
     * (after the Turnstile check).
     */
    public DemoState start(String browserKey, String turnstileToken, String ip, VisitorDemoKind kind) {
        String browser = hash(requireBrowserKey(browserKey));
        String address = hash(ip == null ? "" : ip);
        Map<String, Object> live = liveVisit(browser);
        if (live != null) {
            return follow(live);
        }
        String unavailable = properties.whyUnavailable();
        if (unavailable != null) {
            log.warn("A visitor asked for a demo, refused: {}", unavailable);
            throw new DemoRefusedException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The demo isn't open right now. Please try again later.");
        }
        Long open = jdbc.queryForObject("""
                SELECT count(*) FROM demo_visits WHERE ip_hash = :ip AND state <> 'ENDED'
                """, new MapSqlParameterSource("ip", address), Long.class);
        if (open != null && open >= properties.ipOpenLimit()) {
            throw new DemoRefusedException(HttpStatus.TOO_MANY_REQUESTS,
                    "There are already " + properties.ipOpenLimit() + " demos open from your connection. "
                            + "End one of them first, or try again later.");
        }
        Long lastHour = jdbc.queryForObject("""
                SELECT count(*) FROM demo_visits WHERE ip_hash = :ip AND requested_at > now() - interval '1 hour'
                """, new MapSqlParameterSource("ip", address), Long.class);
        if (lastHour != null && lastHour >= properties.ipHourLimit()) {
            throw new DemoRefusedException(HttpStatus.TOO_MANY_REQUESTS,
                    "Lots of demos have been started from your connection this hour. Please try again later.");
        }
        switch (turnstile.verify(turnstileToken, ip)) {
            case PASSED -> {
            }
            case FAILED -> throw new DemoRefusedException(HttpStatus.BAD_REQUEST,
                    "We couldn't confirm you're a person. Please do the check again.");
            case UNREACHABLE -> throw new DemoRefusedException(HttpStatus.SERVICE_UNAVAILABLE,
                    "We couldn't check your browser just now. Please try again.");
        }
        try {
            jdbc.update("""
                    INSERT INTO demo_visits (browser_key_hash, ip_hash, state, kind) VALUES (:browser, :ip, 'WAITING', :kind)
                    """, new MapSqlParameterSource("browser", browser).addValue("ip", address).addValue("kind", kind.name()));
        } catch (DuplicateKeyException e) {
            // The same browser asked twice at once: the other request made the visit.
        }
        Map<String, Object> visit = liveVisit(browser);
        if (visit == null) {
            return DemoState.none();
        }
        log.info("Visitor demo asked for (visit {}, {})", visit.get("id"), kind);
        DemoState state = follow(visit);
        fillIfNeeded();
        return state;
    }

    /** The waiting page and the demo ask this: where the browser's demo stands. No check needed. */
    public DemoState status(String browserKey) {
        String browser = hash(requireBrowserKey(browserKey));
        Map<String, Object> live = liveVisit(browser);
        if (live != null) {
            return follow(live);
        }
        // Ended in the last day: the page says so rather than offering a start as if nothing happened.
        return jdbc.query("""
                SELECT ended_how FROM demo_visits
                WHERE browser_key_hash = :browser AND state = 'ENDED' AND ended_at > now() - interval '1 day'
                ORDER BY ended_at DESC LIMIT 1
                """, new MapSqlParameterSource("browser", browser), (rs, n) -> DemoState.ended(rs.getString(1)))
                .stream().findFirst().orElse(DemoState.none());
    }

    /** The visitor did something in their demo (the page says so at most once a minute). */
    public void seen(UUID clientId) {
        jdbc.update("""
                UPDATE visitor_demos SET last_seen_at = now()
                WHERE client_id = :clientId AND state = 'IN_USE' AND last_seen_at < now() - interval '30 seconds'
                """, new MapSqlParameterSource("clientId", clientId));
    }

    /**
     * "End demo" (and "Start over", which ends it first). The sign-ins stop at once; the rows go at the keeper's next run (5 minutes at most),
     * deleted by {@link #tick}.
     */
    public boolean end(UUID clientId) {
        Boolean ended = transactions.execute(tx -> {
            List<UUID> visits = jdbc.query("""
                    UPDATE visitor_demos SET state = 'ENDING'
                    WHERE client_id = :clientId AND state = 'IN_USE' RETURNING visit_id
                    """, new MapSqlParameterSource("clientId", clientId), (rs, n) -> rs.getObject(1, UUID.class));
            if (visits.isEmpty()) {
                return false;
            }
            stopSignIns(clientId);
            endVisits(visits, "VISITOR");
            return true;
        });
        if (Boolean.TRUE.equals(ended)) {
            log.info("Visitor demo {} ended by its visitor", clientId);
            fillIfNeeded();
        }
        return Boolean.TRUE.equals(ended);
    }

    /**
     * The visitor made their own company from the demo (version 3; owner, 2026-12-04: "the demo will be deleted when
     * they sign up"). Called after the signup has been saved, with the browser's demo key: the new company is marked
     * "Tried the demo" for First week, and a demo still in use on that browser ends at once and is deleted at the
     * keeper's next run. A demo that already ended in the last day still marks the company. Never fails a signup.
     *
     * @return whether a demo in use was ended
     */
    public boolean signedUp(String browserKey, UUID newOwnerId) {
        if (browserKey == null || browserKey.length() < 16 || browserKey.length() > 200 || newOwnerId == null) {
            return false;
        }
        MapSqlParameterSource params = new MapSqlParameterSource("browser", hash(browserKey)).addValue("owner", newOwnerId);
        Boolean ended = transactions.execute(tx -> {
            List<Map<String, Object>> visits = jdbc.query("""
                    SELECT id, state, client_id FROM demo_visits
                    WHERE browser_key_hash = :browser AND started_at IS NOT NULL
                      AND (state <> 'ENDED' OR ended_at > now() - interval '1 day')
                    """, params, (rs, n) -> {
                Map<String, Object> row = new HashMap<>();
                row.put("id", rs.getObject("id", UUID.class));
                row.put("state", rs.getString("state"));
                row.put("client_id", rs.getObject("client_id", UUID.class));
                return row;
            });
            if (visits.isEmpty()) {
                return false;
            }
            jdbc.update("""
                    UPDATE clients SET tried_demo = TRUE,
                        -- Set-up's step 1 (V117) starts with the kind of demo they tried already picked.
                        business_kind = coalesce(business_kind, (
                            SELECT v.kind FROM demo_visits v
                            WHERE v.browser_key_hash = :browser AND v.started_at IS NOT NULL AND v.kind IN ('RESTAURANT', 'SHOP')
                            ORDER BY v.started_at DESC LIMIT 1))
                    WHERE id = (SELECT client_id FROM users WHERE id = :owner) AND NOT is_demo
                    """, params);
            boolean endedOne = false;
            for (Map<String, Object> visit : visits) {
                if (!"IN_DEMO".equals(visit.get("state")) || visit.get("client_id") == null) {
                    continue;
                }
                UUID demo = (UUID) visit.get("client_id");
                int taken = jdbc.update("""
                        UPDATE visitor_demos SET state = 'ENDING'
                        WHERE client_id = :demo AND state = 'IN_USE' AND visit_id = :visit
                        """, new MapSqlParameterSource("demo", demo).addValue("visit", visit.get("id")));
                if (taken > 0) {
                    stopSignIns(demo);
                    endedOne = true;
                }
                endVisits(List.of((UUID) visit.get("id")), "SIGNED_UP");
            }
            return endedOne;
        });
        if (Boolean.TRUE.equals(ended)) {
            log.info("Visitor demo ended: its visitor made their own company");
            fillIfNeeded();
        }
        return Boolean.TRUE.equals(ended);
    }

    /** Where a live visit stands, claiming a ready demo for it when it's its turn. */
    private DemoState follow(Map<String, Object> visit) {
        UUID visitId = (UUID) visit.get("id");
        String state = (String) visit.get("state");
        VisitorDemoKind kind = VisitorDemoKind.from((String) visit.get("kind"));
        if ("WAITING".equals(state)) {
            jdbc.update("UPDATE demo_visits SET last_poll_at = now() WHERE id = :id", new MapSqlParameterSource("id", visitId));
            UUID claimed = transactions.execute(tx -> claim(visitId, (OffsetDateTime) visit.get("requested_at"), kind));
            if (claimed == null) {
                return waiting((OffsetDateTime) visit.get("requested_at"), kind);
            }
            log.info("Visitor demo {} handed to visit {}", claimed, visitId);
            fillIfNeeded();
            return signedIn(claimed);
        }
        UUID clientId = (UUID) visit.get("client_id");
        Boolean inUse = jdbc.query("SELECT state = 'IN_USE' FROM visitor_demos WHERE client_id = :clientId",
                new MapSqlParameterSource("clientId", clientId), (rs, n) -> rs.getBoolean(1)).stream().findFirst()
                .orElse(false);
        if (!inUse) {
            return DemoState.ended((String) visit.get("ended_how"));
        }
        return signedIn(clientId);
    }

    /**
     * The oldest ready demo of the kind chosen, for this visit - unless someone who asked earlier for the same kind is
     * still waiting for one. One filled by this version of the app first; one filled before the last deploy only when
     * there's no other, rather than make the visitor wait (V114).
     */
    private UUID claim(UUID visitId, OffsetDateTime requestedAt, VisitorDemoKind kind) {
        if (ahead(requestedAt, kind) > 0) {
            return null;
        }
        UUID clientId = jdbc.query("""
                UPDATE visitor_demos SET state = 'IN_USE', claimed_at = now(), last_seen_at = now(), visit_id = :visitId
                WHERE client_id = (SELECT client_id FROM visitor_demos WHERE state = 'READY' AND kind = :kind
                                   ORDER BY filled_by IS NOT DISTINCT FROM :version DESC, ready_at
                                   LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING client_id
                """, new MapSqlParameterSource("visitId", visitId).addValue("kind", kind.name())
                        .addValue("version", appVersion.current()),
                (rs, n) -> rs.getObject(1, UUID.class))
                .stream().findFirst().orElse(null);
        if (clientId != null) {
            jdbc.update("""
                    UPDATE demo_visits SET state = 'IN_DEMO', started_at = now(), client_id = :clientId WHERE id = :id
                    """, new MapSqlParameterSource("clientId", clientId).addValue("id", visitId));
        }
        return clientId;
    }

    /** Visitors who asked for the same kind earlier and are still on the waiting page. */
    private long ahead(OffsetDateTime requestedAt, VisitorDemoKind kind) {
        Long ahead = jdbc.queryForObject("""
                SELECT count(*) FROM demo_visits
                WHERE state = 'WAITING' AND kind = :kind AND requested_at < :requestedAt
                  AND last_poll_at > now() - make_interval(secs => :still)
                """, new MapSqlParameterSource("requestedAt", requestedAt).addValue("kind", kind.name())
                .addValue("still", STILL_WAITING.toSeconds()), Long.class);
        return ahead == null ? 0 : ahead;
    }

    private DemoState waiting(OffsetDateTime requestedAt, VisitorDemoKind kind) {
        int position = (int) ahead(requestedAt, kind) + 1;
        Long total = jdbc.queryForObject("SELECT count(*) FROM visitor_demos", Map.of(), Long.class);
        boolean busy = total != null && total >= properties.maxTotal();
        int fillMinutes = averageFillMinutes(kind);
        // The fill under way counts for what's left of it: towards this visitor when it is their kind, before them
        // when it is the other kind. Each visitor ahead needs one more.
        OffsetDateTime started = maker.fillStartedAt();
        VisitorDemoKind filling = maker.fillingKind();
        double done = started == null ? 0 : Duration.between(started, OffsetDateTime.now()).toSeconds() / 60.0;
        double offset = filling == null || started == null ? 0
                : filling == kind ? -done : Math.max(0, averageFillMinutes(filling) - done);
        int readyIn = (int) Math.max(1, Math.ceil(fillMinutes * position + offset));
        return new DemoState("WAITING", null, null, position, busy ? null : readyIn,
                filling == kind ? maker.step() : null, busy, null, kind.name());
    }

    /** How long the last few fills of that kind took here; a first guess before any. */
    private int averageFillMinutes(VisitorDemoKind kind) {
        Double seconds = jdbc.queryForObject("""
                SELECT avg(extract(epoch FROM ready_at - created_at)) FROM (
                    SELECT ready_at, created_at FROM visitor_demos WHERE ready_at IS NOT NULL AND kind = :kind
                    ORDER BY ready_at DESC LIMIT 5) t
                """, new MapSqlParameterSource("kind", kind.name()), Double.class);
        return seconds == null ? FIRST_FILL_MINUTES : (int) Math.max(1, Math.ceil(seconds / 60));
    }

    private DemoState signedIn(UUID clientId) {
        TenantLoginResponse session = transactions.execute(tx -> {
            Client client = clientRepository.findById(clientId).orElseThrow();
            User owner = userRepository.findFirstByClientIdAndRootTrue(clientId).orElseThrow();
            return authService.issueLoginResponse(owner, client);
        });
        String kind = jdbc.queryForObject("SELECT kind FROM visitor_demos WHERE client_id = :clientId",
                new MapSqlParameterSource("clientId", clientId), String.class);
        return new DemoState("IN", session, idleMinutes(), null, null, null, null, null, kind);
    }

    private Map<String, Object> liveVisit(String browser) {
        return jdbc.query("""
                SELECT id, state, requested_at, client_id, ended_how, kind FROM demo_visits
                WHERE browser_key_hash = :browser AND state <> 'ENDED'
                """, new MapSqlParameterSource("browser", browser), (rs, n) -> {
                    Map<String, Object> row = new java.util.HashMap<>();
                    row.put("kind", rs.getString("kind"));
                    row.put("id", rs.getObject("id", UUID.class));
                    row.put("state", rs.getString("state"));
                    row.put("requested_at", rs.getObject("requested_at", OffsetDateTime.class));
                    row.put("client_id", rs.getObject("client_id", UUID.class));
                    row.put("ended_how", rs.getString("ended_how"));
                    return row;
                }).stream().findFirst().orElse(null);
    }

    // ------------------------------------------------------------------------------------------ the keeper

    /**
     * Every minute: end demos that ran out, let go of visitors who left the waiting page, delete what ended (and
     * anything half-made or left behind), then start a fill if one is needed.
     */
    public void tick() {
        int idle = idleMinutes();
        List<Map<String, Object>> runOut = jdbc.queryForList("""
                UPDATE visitor_demos SET state = 'ENDING'
                WHERE state = 'IN_USE' AND (last_seen_at < now() - make_interval(mins => :idle)
                                            OR claimed_at < now() - make_interval(secs => :maxAge))
                RETURNING client_id, visit_id, claimed_at < now() - make_interval(secs => :maxAge) AS day
                """, new MapSqlParameterSource("idle", idle).addValue("maxAge", properties.maxAge().toSeconds()));
        for (Map<String, Object> demo : runOut) {
            stopSignIns((UUID) demo.get("client_id"));
            endVisits(List.of((UUID) demo.get("visit_id")), Boolean.TRUE.equals(demo.get("day")) ? "DAY" : "IDLE");
        }
        jdbc.update("""
                UPDATE demo_visits SET state = 'ENDED', ended_at = now(), ended_how = 'LEFT'
                WHERE state = 'WAITING' AND last_poll_at < now() - make_interval(secs => :gone)
                """, new MapSqlParameterSource("gone", WAITING_GONE_AFTER.toSeconds()));
        // A fill cut off by a restart or a deploy: its last piece rolled back, but the company, the pieces before
        // and the FILLING row stayed. The fill commits in pieces (VisitorDemoMaker); each piece holds a lock while it
        // runs, and each checkpoint notes fill_seen_at. Postgres drops the lock when the server goes, so a fill whose
        // lock is free and that hasn't been seen for a minute is nobody's: deleted now, and the next fill starts on
        // this run. The minute covers the moment between two pieces, when the lock is free. STALE_FILL is the
        // backstop for a fill that runs too long while its server lives: it stops at its next checkpoint.
        jdbc.update("""
                UPDATE visitor_demos SET state = 'ENDING'
                WHERE state = 'FILLING'
                  AND (created_at < now() - make_interval(secs => :stale)
                       OR (coalesce(fill_seen_at, created_at) < now() - interval '1 minute'
                           AND pg_try_advisory_xact_lock(:lock, hashtext(client_id::text))))
                """, new MapSqlParameterSource("stale", STALE_FILL.toSeconds())
                        .addValue("lock", VisitorDemoMaker.FILL_LOCK));
        // A demo whose visit ended by any other road.
        jdbc.update("""
                UPDATE visitor_demos d SET state = 'ENDING' FROM demo_visits v
                WHERE d.state = 'IN_USE' AND v.id = d.visit_id AND v.state = 'ENDED'
                """, Map.of());

        for (UUID clientId : jdbc.queryForList("SELECT client_id FROM visitor_demos WHERE state = 'ENDING'",
                Map.of(), UUID.class)) {
            deleteQuietly(clientId);
        }
        // Left behind with no row at all (a failure between the company and its row can't, but nothing is assumed).
        for (UUID clientId : jdbc.queryForList("""
                SELECT c.id FROM clients c WHERE c.is_visitor_demo
                  AND NOT EXISTS (SELECT 1 FROM visitor_demos d WHERE d.client_id = c.id)
                  AND c.created_at < now() - interval '10 minutes'
                """, Map.of(), UUID.class)) {
            deleteQuietly(clientId);
        }
        // A visit whose demo is gone without it being ended (deleted above).
        jdbc.update("""
                UPDATE demo_visits v SET state = 'ENDED', ended_at = now(), ended_how = 'GONE'
                WHERE v.state = 'IN_DEMO' AND NOT EXISTS (SELECT 1 FROM visitor_demos d WHERE d.client_id = v.client_id)
                """, Map.of());
        countAndDeleteOldVisits();
        sweepFolders();
        fillIfNeeded();
    }

    /** A fill finished: start the next one now if it's wanted, rather than at the keeper's next run. */
    @EventListener
    public void afterFill(VisitorDemoMaker.Filled filled) {
        try {
            fillIfNeeded();
        } catch (Exception e) {
            log.error("Could not start the next visitor demo; the keeper will", e);
        }
    }

    /**
     * Visits ended over a day ago are added into their day's totals and deleted, in one statement (owner, 2026-12-03:
     * keep the statistics, not the visit records).
     */
    void countAndDeleteOldVisits() {
        int counted = jdbc.update("""
                WITH gone AS (
                    DELETE FROM demo_visits
                    WHERE state = 'ENDED' AND ended_at < now() - make_interval(secs => :keep)
                    RETURNING requested_at, started_at, ended_at, ended_how, kind
                )
                INSERT INTO visitor_demo_daily AS d (day, asked, opened, opened_shop, waited, left_waiting,
                                                     ended_by_visitor, ended_idle, ended_day, signed_up, demo_minutes)
                SELECT (requested_at AT TIME ZONE 'Africa/Lagos')::date,
                       count(*),
                       count(started_at),
                       count(started_at) FILTER (WHERE kind = 'SHOP'),
                       count(*) FILTER (WHERE started_at > requested_at + interval '30 seconds'),
                       count(*) FILTER (WHERE ended_how = 'LEFT'),
                       count(*) FILTER (WHERE started_at IS NOT NULL AND ended_how = 'VISITOR'),
                       count(*) FILTER (WHERE started_at IS NOT NULL AND ended_how = 'IDLE'),
                       count(*) FILTER (WHERE started_at IS NOT NULL AND ended_how = 'DAY'),
                       count(*) FILTER (WHERE started_at IS NOT NULL AND ended_how = 'SIGNED_UP'),
                       coalesce(round(sum(extract(epoch FROM ended_at - started_at) / 60)
                                FILTER (WHERE started_at IS NOT NULL)), 0)
                FROM gone
                GROUP BY 1
                ON CONFLICT (day) DO UPDATE SET
                    asked = d.asked + excluded.asked,
                    opened = d.opened + excluded.opened,
                    opened_shop = d.opened_shop + excluded.opened_shop,
                    waited = d.waited + excluded.waited,
                    left_waiting = d.left_waiting + excluded.left_waiting,
                    ended_by_visitor = d.ended_by_visitor + excluded.ended_by_visitor,
                    ended_idle = d.ended_idle + excluded.ended_idle,
                    ended_day = d.ended_day + excluded.ended_day,
                    signed_up = d.signed_up + excluded.signed_up,
                    demo_minutes = d.demo_minutes + excluded.demo_minutes
                """, new MapSqlParameterSource("keep", KEEP_VISIT.toSeconds()));
        if (counted > 0) {
            log.info("Visitor demo visits counted into {} day(s) and deleted", counted);
        }
    }

    /**
     * Starts a fill when fewer of a kind are ready (or on the way) than wanted - more when visitors are waiting for that
     * kind - and the cap allows. One fill at a time, so a kind someone is waiting for goes first (the longest wait
     * first), then the restaurant, then the shop.
     */
    void fillIfNeeded() {
        if (!available()) {
            return;
        }
        retireOlder();
        if (maker.busy()) {
            return;
        }
        Long total = jdbc.queryForObject("SELECT count(*) FROM visitor_demos", Map.of(), Long.class);
        if (total != null && total >= properties.maxTotal()) {
            return;
        }
        Map<VisitorDemoKind, Long> coming = new java.util.EnumMap<>(VisitorDemoKind.class);
        // Only demos filled by this version count: an older one waiting is swapped out once a new one is ready.
        jdbc.query("""
                SELECT kind, count(*) FROM visitor_demos
                WHERE state IN ('READY', 'FILLING') AND filled_by IS NOT DISTINCT FROM :version GROUP BY kind
                """, new MapSqlParameterSource("version", appVersion.current()), rs -> {
            coming.put(VisitorDemoKind.from(rs.getString(1)), rs.getLong(2));
        });
        Map<VisitorDemoKind, Long> waiting = new java.util.EnumMap<>(VisitorDemoKind.class);
        Map<VisitorDemoKind, OffsetDateTime> longest = new java.util.EnumMap<>(VisitorDemoKind.class);
        jdbc.query("""
                SELECT kind, count(*), min(requested_at) FROM demo_visits
                WHERE state = 'WAITING' AND last_poll_at > now() - make_interval(secs => :gone) GROUP BY kind
                """, new MapSqlParameterSource("gone", WAITING_GONE_AFTER.toSeconds()), rs -> {
            VisitorDemoKind kind = VisitorDemoKind.from(rs.getString(1));
            waiting.put(kind, rs.getLong(2));
            longest.put(kind, rs.getObject(3, OffsetDateTime.class));
        });
        VisitorDemoKind next = null;
        for (VisitorDemoKind kind : VisitorDemoKind.values()) {
            boolean someoneWillWait = waiting.getOrDefault(kind, 0L) > coming.getOrDefault(kind, 0L);
            if (someoneWillWait && (next == null || longest.get(kind).isBefore(longest.get(next)))) {
                next = kind;
            }
        }
        if (next == null) {
            for (VisitorDemoKind kind : VisitorDemoKind.values()) {
                if (coming.getOrDefault(kind, 0L) < properties.readyFor(kind) + waiting.getOrDefault(kind, 0L)) {
                    next = kind;
                    break;
                }
            }
        }
        if (next != null) {
            maker.fillOne(next);
        }
    }

    /**
     * After a deploy (owner, 2026-12-06): a ready demo filled by an older version of the app goes once a new one of
     * the same kind is ready to take its place - one for one, so the pool never runs short and no visitor waits
     * longer. A demo in use is never touched: it keeps what it was filled with until it ends.
     */
    void retireOlder() {
        String version = appVersion.current();
        for (VisitorDemoKind kind : VisitorDemoKind.values()) {
            MapSqlParameterSource params = new MapSqlParameterSource("kind", kind.name()).addValue("version", version);
            Long fresh = jdbc.queryForObject("""
                    SELECT count(*) FROM visitor_demos
                    WHERE state = 'READY' AND kind = :kind AND filled_by IS NOT DISTINCT FROM :version
                    """, params, Long.class);
            long keep = Math.max(0, properties.readyFor(kind) - (fresh == null ? 0 : fresh));
            List<UUID> older = jdbc.queryForList("""
                    UPDATE visitor_demos SET state = 'ENDING'
                    WHERE client_id IN (SELECT client_id FROM visitor_demos
                                        WHERE state = 'READY' AND kind = :kind AND filled_by IS DISTINCT FROM :version
                                        ORDER BY ready_at DESC OFFSET :keep FOR UPDATE SKIP LOCKED)
                      AND state = 'READY'
                    RETURNING client_id
                    """, params.addValue("keep", keep), UUID.class);
            for (UUID clientId : older) {
                log.info("Visitor demo {} was filled by an older version; replaced", clientId);
                deleteQuietly(clientId);
            }
        }
    }

    private void deleteQuietly(UUID clientId) {
        try {
            remover.delete(clientId);
        } catch (Exception e) {
            log.error("Could not delete visitor demo {}; the next sweep tries again", clientId, e);
        }
    }

    /** S3 folders under demo/visitors/ whose company is gone, at most every 2 hours (listing the bucket costs). */
    private void sweepFolders() {
        if (lastFolderSweep.isAfter(OffsetDateTime.now().minus(FOLDER_SWEEP))) {
            return;
        }
        lastFolderSweep = OffsetDateTime.now();
        for (UUID folder : s3ImageService.visitorFolders()) {
            Long company = jdbc.queryForObject("SELECT count(*) FROM clients WHERE id = :id",
                    new MapSqlParameterSource("id", folder), Long.class);
            if (company != null && company == 0) {
                s3ImageService.deleteVisitorFolder(folder);
            }
        }
    }

    /** Its sign-ins stop at once: refresh refused, the company inactive (sign-in and refresh both check it). */
    private void stopSignIns(UUID clientId) {
        MapSqlParameterSource params = new MapSqlParameterSource("clientId", clientId);
        jdbc.update("""
                DELETE FROM refresh_tokens WHERE subject_type = 'USER'
                  AND subject_id IN (SELECT id FROM users WHERE client_id = :clientId)
                """, params);
        jdbc.update("UPDATE clients SET is_active = FALSE WHERE id = :clientId AND is_visitor_demo", params);
    }

    private void endVisits(List<UUID> visitIds, String how) {
        List<UUID> ids = visitIds.stream().filter(java.util.Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return;
        }
        jdbc.update("""
                UPDATE demo_visits SET state = 'ENDED', ended_at = now(), ended_how = :how
                WHERE id IN (:ids) AND state <> 'ENDED'
                """, new MapSqlParameterSource("ids", ids).addValue("how", how));
    }

    // ------------------------------------------------------------------------------------------ SuperAdmin

    public int idleMinutes() {
        Integer minutes = jdbc.queryForObject("SELECT idle_minutes FROM visitor_demo_settings", Map.of(), Integer.class);
        return minutes == null ? 120 : minutes;
    }

    /** SuperAdmin's setting: 15 minutes to 24 hours, logged with who changed it. */
    public void setIdleMinutes(int minutes, UUID superAdminId) {
        if (minutes < 15 || minutes > 1440) {
            throw new DemoRefusedException(HttpStatus.BAD_REQUEST, "Choose between 15 minutes and 24 hours.");
        }
        transactions.executeWithoutResult(tx -> {
            int old = idleMinutes();
            if (old == minutes) {
                return;
            }
            jdbc.update("UPDATE visitor_demo_settings SET idle_minutes = :minutes, updated_at = now()",
                    new MapSqlParameterSource("minutes", minutes));
            String username = jdbc.query("SELECT username FROM super_admins WHERE id = :id",
                    new MapSqlParameterSource("id", superAdminId), (rs, n) -> rs.getString(1))
                    .stream().findFirst().orElse(null);
            jdbc.update("""
                    INSERT INTO visitor_demo_settings_changes (old_idle_minutes, new_idle_minutes, changed_by, changed_by_username)
                    VALUES (:old, :new, :by, :username)
                    """, new MapSqlParameterSource("old", old).addValue("new", minutes)
                    .addValue("by", superAdminId).addValue("username", username));
            log.warn("Visitor demos now end after {} minutes unused (was {}) - by super admin {}", minutes, old, username);
        });
    }

    /** The Visitor demos panel. */
    public record Summary(boolean available, String unavailableReason, int idleMinutes, int ready, int shopReady,
            int maxTotal, long readyNow, long readyShops, long filling, long inUse, long ending, long waiting, long startedToday, long endedToday,
            Integer averageMinutesToday, Month last30Days, String fillStep, List<Change> changes) {
    }

    /**
     * The last 30 days, visit records deleted or not. signedUp: demos that ended with the visitor making their own
     * company. averageMinutes is over the demos that have ended.
     */
    public record Month(long opened, long openedShop, long waited, long leftWaiting, long signedUp,
            Integer averageMinutes) {
    }

    public record Change(int oldMinutes, int newMinutes, String by, OffsetDateTime at) {
    }

    public Summary summary() {
        Map<String, Object> demos = jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE state = 'READY') AS ready,
                       count(*) FILTER (WHERE state = 'READY' AND kind = 'SHOP') AS ready_shops,
                       count(*) FILTER (WHERE state = 'FILLING') AS filling,
                       count(*) FILTER (WHERE state = 'IN_USE') AS in_use,
                       count(*) FILTER (WHERE state = 'ENDING') AS ending
                FROM visitor_demos
                """, Map.of());
        // "Today" in Lagos.
        Map<String, Object> visits = jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE state = 'WAITING') AS waiting,
                       count(*) FILTER (WHERE started_at >= date_trunc('day', now() AT TIME ZONE 'Africa/Lagos') AT TIME ZONE 'Africa/Lagos') AS started,
                       count(*) FILTER (WHERE state = 'ENDED' AND started_at IS NOT NULL
                           AND ended_at >= date_trunc('day', now() AT TIME ZONE 'Africa/Lagos') AT TIME ZONE 'Africa/Lagos') AS ended,
                       round(avg(extract(epoch FROM ended_at - started_at) / 60) FILTER (WHERE state = 'ENDED' AND started_at IS NOT NULL
                           AND ended_at >= date_trunc('day', now() AT TIME ZONE 'Africa/Lagos') AT TIME ZONE 'Africa/Lagos')) AS average
                FROM demo_visits
                """, Map.of());
        // The last 30 days: the days already counted, plus the visits not yet counted (the last day or so).
        Map<String, Object> month = jdbc.queryForMap("""
                SELECT sum(opened) AS opened, sum(opened_shop) AS opened_shop, sum(waited) AS waited,
                       sum(left_waiting) AS left_waiting, sum(signed_up) AS signed_up, sum(demo_minutes) AS minutes,
                       sum(ended) AS ended
                FROM (
                    SELECT opened, opened_shop, waited, left_waiting, signed_up, demo_minutes,
                           ended_by_visitor + ended_idle + ended_day + signed_up AS ended
                    FROM visitor_demo_daily
                    WHERE day > (now() AT TIME ZONE 'Africa/Lagos')::date - 30
                    UNION ALL
                    SELECT count(started_at),
                           count(started_at) FILTER (WHERE kind = 'SHOP'),
                           count(*) FILTER (WHERE started_at > requested_at + interval '30 seconds'),
                           count(*) FILTER (WHERE ended_how = 'LEFT'),
                           count(*) FILTER (WHERE started_at IS NOT NULL AND ended_how = 'SIGNED_UP'),
                           coalesce(round(sum(extract(epoch FROM ended_at - started_at) / 60)
                                    FILTER (WHERE state = 'ENDED' AND started_at IS NOT NULL)), 0),
                           count(*) FILTER (WHERE state = 'ENDED' AND started_at IS NOT NULL
                                            AND ended_how IN ('VISITOR', 'IDLE', 'DAY', 'SIGNED_UP'))
                    FROM demo_visits
                    WHERE (requested_at AT TIME ZONE 'Africa/Lagos')::date > (now() AT TIME ZONE 'Africa/Lagos')::date - 30
                ) counted
                """, Map.of());
        long monthEnded = num(month, "ended");
        Month last30 = new Month(num(month, "opened"), num(month, "opened_shop"), num(month, "waited"), num(month, "left_waiting"),
                num(month, "signed_up"),
                monthEnded == 0 ? null : (int) Math.round((double) num(month, "minutes") / monthEnded));
        List<Change> changes = jdbc.query("""
                SELECT old_idle_minutes, new_idle_minutes, changed_by_username, changed_at
                FROM visitor_demo_settings_changes ORDER BY changed_at DESC LIMIT 5
                """, Map.of(), (rs, n) -> new Change(rs.getInt(1), rs.getInt(2), rs.getString(3),
                rs.getObject(4, OffsetDateTime.class)));
        Number average = (Number) visits.get("average");
        return new Summary(available(), properties.whyUnavailable(), idleMinutes(), properties.ready(),
                properties.shopReady(), properties.maxTotal(), num(demos, "ready"), num(demos, "ready_shops"),
                num(demos, "filling"), num(demos, "in_use"),
                num(demos, "ending"), num(visits, "waiting"), num(visits, "started"), num(visits, "ended"),
                average == null ? null : average.intValue(), last30, maker.step(), changes);
    }

    private static long num(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? 0 : ((Number) value).longValue();
    }

    // ------------------------------------------------------------------------------------------ helpers

    private static String requireBrowserKey(String browserKey) {
        if (browserKey == null || browserKey.length() < 16 || browserKey.length() > 200) {
            throw new DemoRefusedException(HttpStatus.BAD_REQUEST, "Please reload the page and try again.");
        }
        return browserKey;
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
