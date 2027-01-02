package com.procurepal_services.stock_bridge_api.demo.visitor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.procurepal_services.stock_bridge_api.auth.ApiError;
import com.procurepal_services.stock_bridge_api.auth.dto.RefreshRequest;
import com.procurepal_services.stock_bridge_api.auth.dto.SuperAdminLoginRequest;
import com.procurepal_services.stock_bridge_api.auth.dto.SuperAdminLoginResponse;
import com.procurepal_services.stock_bridge_api.auth.dto.TenantLoginResponse;
import com.procurepal_services.stock_bridge_api.client.dto.ClientSignupRequest;
import com.procurepal_services.stock_bridge_api.entity.SuperAdmin;
import com.procurepal_services.stock_bridge_api.repository.SuperAdminRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Try the demo (TRY_THE_DEMO_PLAN.md, version 1): handing out, one demo per browser, the limits, ending, and that a
 * deleted demo leaves nothing behind. Cloudflare is stood in for; the background fills are held so the test decides
 * what's ready.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
@TestPropertySource(properties = {
        "app.selling.rollout=pilot", "app.branches.rollout=pilot",
        "app.demo.visitor.enabled=true", "app.demo.visitor.sweep=false"})
class VisitorDemoIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private com.procurepal_services.stock_bridge_api.storage.S3ImageService s3ImageService;

    @Autowired
    private VisitorDemoService service;

    @Autowired
    private com.procurepal_services.stock_bridge_api.expense.ExpenseService expenseService;

    @Autowired
    private javax.sql.DataSource dataSource;

    @Autowired
    private org.springframework.context.ApplicationEventPublisher events;

    @Autowired
    private VisitorDemoRemover remover;

    @MockitoSpyBean
    private VisitorDemoMaker maker;

    @MockitoBean
    private TurnstileVerifier turnstile;

    @Autowired
    private SuperAdminRepository superAdminRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @BeforeEach
    void setUp() {
        when(turnstile.verify(any(), any())).thenReturn(TurnstileVerifier.Outcome.PASSED);
        doNothing().when(maker).fillOne(any());
        // Each test starts from no visitor demos and no visits, as on a fresh server.
        for (UUID clientId : jdbc.queryForList("SELECT id FROM clients WHERE is_visitor_demo", UUID.class)) {
            remover.delete(clientId);
        }
        jdbc.update("DELETE FROM demo_visits");
        jdbc.update("DELETE FROM visitor_demo_daily");
        jdbc.update("UPDATE visitor_demo_settings SET idle_minutes = 120");
    }

    @Test
    void aBrowserGetsItsOwnDemoAndAskingAgainFindsTheSameOne() {
        UUID ready = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        String browser = browserKey();

        Map<String, Object> first = start(browser, "token", HttpStatus.OK);
        assertThat(first.get("state")).isEqualTo("IN");
        assertThat(first.get("idleMinutes")).isEqualTo(120);
        String accessToken = accessToken(first);
        assertThat(clientIdIn(accessToken)).isEqualTo(ready);
        assertThat(restTemplate.exchange("/api/products", HttpMethod.GET, new HttpEntity<>(null, bearer(accessToken)),
                String.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Again from the same browser - no check needed - the same demo, not a new one.
        Map<String, Object> again = start(browser, null, HttpStatus.OK);
        assertThat(clientIdIn(accessToken(again))).isEqualTo(ready);
        assertThat(count("SELECT count(*) FROM demo_visits")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT state FROM visitor_demos WHERE client_id = ?", String.class, ready))
                .isEqualTo("IN_USE");
    }

    @Test
    void aNewDemoNeedsThePersonCheck() {
        maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        when(turnstile.verify(any(), any())).thenReturn(TurnstileVerifier.Outcome.FAILED);
        ResponseEntity<ApiError> refused = restTemplate.postForEntity("/api/public/demo/start",
                new VisitorDemoController.StartRequest(browserKey(), "bad"), ApiError.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().message()).contains("confirm you're a person");

        when(turnstile.verify(any(), any())).thenReturn(TurnstileVerifier.Outcome.UNREACHABLE);
        assertThat(restTemplate.postForEntity("/api/public/demo/start",
                new VisitorDemoController.StartRequest(browserKey(), "x"), ApiError.class).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(count("SELECT count(*) FROM demo_visits")).isZero();
    }

    @Test
    void withNoneReadyTheVisitorWaitsAndGetsTheNextInLine() {
        String early = browserKey();
        String late = browserKey();
        Map<String, Object> waiting = start(early, "token", HttpStatus.OK);
        assertThat(waiting.get("state")).isEqualTo("WAITING");
        assertThat(waiting.get("position")).isEqualTo(1);
        assertThat(status(late).get("state")).isEqualTo("NONE");
        // A second visitor from another address queues behind.
        assertThat(startFrom(late, "10.9.9.9").get("position")).isEqualTo(2);

        UUID made = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        // The later visitor asks first, but the earlier one is still waiting: it isn't theirs.
        assertThat(status(late).get("state")).isEqualTo("WAITING");
        Map<String, Object> in = status(early);
        assertThat(in.get("state")).isEqualTo("IN");
        assertThat(clientIdIn(accessToken(in))).isEqualTo(made);
        assertThat(status(late).get("position")).isEqualTo(1);
    }

    @Test
    void oneAddressHoldsAtMostTwoDemosAtOnce() {
        maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        start(browserKey(), "token", HttpStatus.OK);
        start(browserKey(), "token", HttpStatus.OK);
        ResponseEntity<ApiError> third = restTemplate.postForEntity("/api/public/demo/start",
                new VisitorDemoController.StartRequest(browserKey(), "token"), ApiError.class);
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getBody().message()).contains("2 demos open from your connection");
    }

    @Test
    void endDemoStopsTheSignInAndTheDemoIsDeletedWithNothingLeft() {
        UUID demo = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        String browser = browserKey();
        Map<String, Object> in = start(browser, "token", HttpStatus.OK);
        String refreshToken = (String) ((Map<?, ?>) ((Map<?, ?>) in.get("session")).get("tokens")).get("refreshToken");
        List<UUID> people = jdbc.queryForList("SELECT id FROM users WHERE client_id = ?", UUID.class, demo);

        ResponseEntity<Map> ended = restTemplate.exchange("/api/demo/end", HttpMethod.POST,
                new HttpEntity<>(null, bearer(accessToken(in))), Map.class);
        assertThat(ended.getBody().get("ended")).isEqualTo(true);
        assertThat(restTemplate.postForEntity("/api/auth/refresh", new RefreshRequest(refreshToken), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        Map<String, Object> after = status(browser);
        assertThat(after.get("state")).isEqualTo("ENDED");
        assertThat(after.get("endedHow")).isEqualTo("VISITOR");

        service.tick();
        assertNothingLeft(demo, people);
    }

    @Test
    void aDemoUnusedForTheSetTimeEnds() {
        UUID demo = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        String browser = browserKey();
        start(browser, "token", HttpStatus.OK);
        jdbc.update("UPDATE visitor_demos SET last_seen_at = now() - interval '119 minutes' WHERE client_id = ?", demo);
        service.tick();
        assertThat(status(browser).get("state")).isEqualTo("IN");

        jdbc.update("UPDATE visitor_demos SET last_seen_at = now() - interval '121 minutes' WHERE client_id = ?", demo);
        service.tick();
        assertThat(status(browser).get("endedHow")).isEqualTo("IDLE");
        assertThat(count("SELECT count(*) FROM clients WHERE id = '" + demo + "'")).isZero();
    }

    @Test
    void aDemoEndsAfterADayHoweverMuchItIsUsed() {
        UUID demo = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        String browser = browserKey();
        start(browser, "token", HttpStatus.OK);
        jdbc.update("UPDATE visitor_demos SET claimed_at = now() - interval '25 hours', last_seen_at = now() WHERE client_id = ?", demo);
        service.tick();
        assertThat(status(browser).get("endedHow")).isEqualTo("DAY");
    }

    @Test
    void aFillCutOffByARestartIsDeleted() {
        UUID demo = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        jdbc.update("UPDATE visitor_demos SET state = 'FILLING', created_at = now() - interval '1 hour' WHERE client_id = ?", demo);
        service.tick();
        assertThat(count("SELECT count(*) FROM clients WHERE id = '" + demo + "'")).isZero();
    }

    @Test
    void aFillWhoseServerStoppedIsDeletedAtOnceButALiveFillIsLeftAlone() throws Exception {
        // Alive: its server holds the fill lock, on a connection of its own, as VisitorDemoMaker does.
        UUID live = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        jdbc.update("UPDATE visitor_demos SET state = 'FILLING', created_at = now() - interval '3 minutes' WHERE client_id = ?", live);
        try (java.sql.Connection filling = dataSource.getConnection()) {
            filling.setAutoCommit(false);
            try (var lock = filling.prepareStatement("SELECT pg_advisory_xact_lock(?, hashtext(?))")) {
                lock.setInt(1, VisitorDemoMaker.FILL_LOCK);
                lock.setString(2, live.toString());
                lock.execute();
            }
            service.tick();
            assertThat(jdbc.queryForObject("SELECT state FROM visitor_demos WHERE client_id = ?", String.class, live))
                    .isEqualTo("FILLING");
            filling.rollback();
        }
        // Its server stopped: the lock went with the connection, so the next minute deletes it, not 40 minutes on.
        service.tick();
        assertThat(count("SELECT count(*) FROM clients WHERE id = '" + live + "'")).isZero();
    }

    @Test
    void aFillBetweenTwoPiecesIsLeftAlone() {
        // Half an hour in, its lock free for the moment between two commits, but seen a moment ago: alive.
        UUID filling = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        jdbc.update("UPDATE visitor_demos SET state = 'FILLING', created_at = now() - interval '30 minutes', "
                + "fill_seen_at = now() - interval '5 seconds' WHERE client_id = ?", filling);
        service.tick();
        assertThat(jdbc.queryForObject("SELECT state FROM visitor_demos WHERE client_id = ?", String.class, filling))
                .isEqualTo("FILLING");
        // Not seen for over a minute, and nobody holds its lock: its server stopped.
        jdbc.update("UPDATE visitor_demos SET fill_seen_at = now() - interval '2 minutes' WHERE client_id = ?", filling);
        service.tick();
        assertThat(count("SELECT count(*) FROM clients WHERE id = '" + filling + "'")).isZero();
    }

    /**
     * A real fill commits as it goes, so it never holds the company's tables for long (2026-12-07: one 40-minute
     * transaction kept a migration out until the deploy failed), and stops at its next checkpoint once given up on.
     */
    @Test
    void aFillCommitsAsItGoesAndStopsWhenGivenUpOn() throws Exception {
        var running = java.util.concurrent.CompletableFuture.supplyAsync(() -> maker.make(VisitorDemoKind.SHOP));
        UUID demo = null;
        long giveUpAt = System.nanoTime() + java.time.Duration.ofMinutes(3).toNanos();
        while (demo == null && System.nanoTime() < giveUpAt) {
            // Read from outside the fill: only what it has committed shows.
            demo = jdbc.queryForList("""
                    SELECT d.client_id FROM visitor_demos d
                    WHERE d.state = 'FILLING' AND d.fill_seen_at IS NOT NULL
                      AND EXISTS (SELECT 1 FROM stock_movements m WHERE m.client_id = d.client_id)
                    """, UUID.class).stream().findFirst().orElse(null);
            if (demo == null) {
                Thread.sleep(500);
            }
        }
        assertThat(demo).as("a fill whose first days are committed while it is still going").isNotNull();

        jdbc.update("UPDATE visitor_demos SET state = 'ENDING' WHERE client_id = ?", demo);
        assertThat(running.get(2, java.util.concurrent.TimeUnit.MINUTES)).isNull();
        service.tick();
        assertThat(count("SELECT count(*) FROM clients WHERE id = '" + demo + "'")).isZero();
    }

    @Test
    void visitsAreCountedIntoTheDayAndDeletedADayAfterTheyEnd() {
        // Two days ago, Lagos time: one opened straight away and ended after 40 minutes, one waited 5 minutes then
        // sat unused, one left the waiting page. Today: one still in its first day after ending, kept.
        jdbc.update("""
                INSERT INTO demo_visits (browser_key_hash, ip_hash, state, requested_at, started_at, ended_at, ended_how)
                VALUES ('b1', 'ip', 'ENDED', now() - interval '2 days', now() - interval '2 days', now() - interval '2 days' + interval '40 minutes', 'VISITOR'),
                       ('b2', 'ip', 'ENDED', now() - interval '2 days', now() - interval '2 days' + interval '5 minutes', now() - interval '2 days' + interval '85 minutes', 'IDLE'),
                       ('b3', 'ip', 'ENDED', now() - interval '2 days', NULL, now() - interval '2 days' + interval '3 minutes', 'LEFT'),
                       ('b4', 'ip', 'ENDED', now() - interval '3 hours', now() - interval '3 hours', now() - interval '2 hours', 'VISITOR')
                """);
        service.countAndDeleteOldVisits();

        assertThat(count("SELECT count(*) FROM demo_visits")).isOne();
        assertThat(count("SELECT count(*) FROM demo_visits WHERE browser_key_hash = 'b4'")).isOne();
        Map<String, Object> day = jdbc.queryForMap("SELECT * FROM visitor_demo_daily");
        assertThat(day).containsEntry("asked", 3).containsEntry("opened", 2).containsEntry("waited", 1)
                .containsEntry("left_waiting", 1).containsEntry("ended_by_visitor", 1).containsEntry("ended_idle", 1)
                .containsEntry("demo_minutes", 120L);
        // Counting again adds nothing: the counted visits are gone.
        service.countAndDeleteOldVisits();
        assertThat(jdbc.queryForObject("SELECT asked FROM visitor_demo_daily", Integer.class)).isEqualTo(3);

        // SuperAdmin's last 30 days: the counted day and the visit not yet counted, together.
        VisitorDemoService.Month month = service.summary().last30Days();
        assertThat(month.opened()).isEqualTo(3);
        assertThat(month.waited()).isEqualTo(1);
        assertThat(month.leftWaiting()).isEqualTo(1);
        assertThat(month.averageMinutes()).isEqualTo(60); // (40 + 80 + 60) / 3
    }

    @Test
    void aFinishedFillStartsTheNextOneWithoutWaitingForTheKeeper() {
        clearInvocations(maker);
        events.publishEvent(new VisitorDemoMaker.Filled(UUID.randomUUID()));
        verify(maker).fillOne(VisitorDemoKind.RESTAURANT); // none ready: the next fill starts now
    }

    @Test
    void aVisitorGetsTheKindTheyChose() {
        UUID restaurant = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        UUID shop = maker.makeEmpty(VisitorDemoKind.SHOP);

        Map<String, Object> asShop = startKind(browserKey(), "SHOP");
        assertThat(asShop).containsEntry("state", "IN").containsEntry("kind", "SHOP");
        assertThat(clientIdIn(accessToken(asShop))).isEqualTo(shop);

        // No shop left: the next shop visitor waits, though a restaurant is ready - it isn't theirs.
        UUID spare = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        String waiting = browserKey();
        assertThat(startKind(waiting, "SHOP")).containsEntry("state", "WAITING").containsEntry("kind", "SHOP")
                .containsEntry("position", 1);
        assertThat(jdbc.queryForObject("SELECT state FROM visitor_demos WHERE client_id = ?", String.class, spare))
                .isEqualTo("READY");

        // A restaurant visitor isn't behind the shop visitor in line: theirs is ready.
        Map<String, Object> asRestaurant = startKind(browserKey(), "RESTAURANT");
        assertThat(asRestaurant).containsEntry("state", "IN").containsEntry("kind", "RESTAURANT");
        assertThat(List.of(restaurant, spare)).contains(clientIdIn(accessToken(asRestaurant)));

        // An older page sends no kind: the restaurant.
        assertThat(start(browserKey(), "token", HttpStatus.OK)).containsEntry("kind", "RESTAURANT");

        // The shop the waiting visitor gets once one is made.
        UUID next = maker.makeEmpty(VisitorDemoKind.SHOP);
        Map<String, Object> now = status(waiting);
        assertThat(now).containsEntry("state", "IN").containsEntry("kind", "SHOP");
        assertThat(clientIdIn(accessToken(now))).isEqualTo(next);
        assertThat(jdbc.queryForObject("SELECT name FROM clients WHERE id = ?", String.class, next))
                .isEqualTo("Demo Supermarket");
    }

    @Test
    void eachKindKeepsItsOwnReadyDemosAndAWaitingVisitorsKindIsMadeFirst() {
        // Two restaurants ready, no shop: the shop is made next.
        maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        clearInvocations(maker);
        service.fillIfNeeded();
        verify(maker).fillOne(VisitorDemoKind.SHOP);

        // All three ready: nothing to make.
        maker.makeEmpty(VisitorDemoKind.SHOP);
        clearInvocations(maker);
        service.fillIfNeeded();
        verify(maker, org.mockito.Mockito.never()).fillOne(any());

        // A shop visitor takes the shop and a second one waits: a shop before the restaurant a visitor took.
        startKind(browserKey(), "SHOP");
        startKind(browserKey(), "RESTAURANT");
        clearInvocations(maker);
        startKind(browserKey(), "SHOP");
        verify(maker, org.mockito.Mockito.atLeastOnce()).fillOne(VisitorDemoKind.SHOP);
        verify(maker, org.mockito.Mockito.never()).fillOne(VisitorDemoKind.RESTAURANT);
    }

    @Test
    void afterADeployAnOlderReadyDemoIsSwappedOneForOneAndADemoInUseKeepsWhatItHas() {
        UUID inUse = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        assertThat(clientIdIn(accessToken(start(browserKey(), "token", HttpStatus.OK)))).isEqualTo(inUse);
        UUID olderA = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        UUID olderB = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        maker.makeEmpty(VisitorDemoKind.SHOP);
        // Everything so far was filled before the deploy.
        jdbc.update("UPDATE visitor_demos SET filled_by = 'an older build'");

        // None filled by this version: the older ones stay, so nobody waits, and a new one is made.
        clearInvocations(maker);
        service.fillIfNeeded();
        verify(maker).fillOne(VisitorDemoKind.RESTAURANT);
        assertThat(stateOf(olderA)).isEqualTo("READY");
        assertThat(stateOf(olderB)).isEqualTo("READY");

        // One new one ready: one older one goes (the pool stays at two), and a visitor gets the new one.
        UUID fresh = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        service.fillIfNeeded();
        assertThat(olderReadyRestaurants()).isEqualTo(1);
        assertThat(clientIdIn(accessToken(start(browserKey(), "token", HttpStatus.OK)))).isEqualTo(fresh);

        // Two new ones ready: no older one is left waiting.
        maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        service.fillIfNeeded();
        assertThat(olderReadyRestaurants()).isZero();
        assertThat(stateOf(olderA)).isEqualTo("GONE");
        assertThat(stateOf(olderB)).isEqualTo("GONE");

        // The demo in use is never touched: it keeps what it was filled with until it ends.
        assertThat(stateOf(inUse)).isEqualTo("IN_USE");
        assertThat(jdbc.queryForObject("SELECT filled_by FROM visitor_demos WHERE client_id = ?", String.class, inUse))
                .isEqualTo("an older build");
    }

    private long olderReadyRestaurants() {
        return count("SELECT count(*) FROM visitor_demos WHERE state = 'READY' AND kind = 'RESTAURANT' AND filled_by = 'an older build'");
    }

    private String stateOf(UUID clientId) {
        return jdbc.query("SELECT state FROM visitor_demos WHERE client_id = ?", (rs, n) -> rs.getString(1), clientId)
                .stream().findFirst().orElse("GONE");
    }

    @Test
    void theShopsPeopleAreOfferedInTheShop() {
        maker.makeEmpty(VisitorDemoKind.SHOP);
        String owner = accessToken(startKind(browserKey(), "SHOP"));
        addStaff(owner, "chidi.eze", "Chidi", "Eze", "Storekeeper");
        addStaff(owner, "funmi.adebayo", "Funmi", "Adebayo", "Branch manager");
        addStaff(owner, "ngozi.obi", "Ngozi", "Obi", "Cashier");
        assertThat(people(owner, HttpStatus.OK)).extracting(person -> person.get("role"))
                .containsExactly("Owner", "Storekeeper", "Branch manager", "Cashier");
    }

    /** The slow one for the shop: a real fill, with what a prospect should find in it. */
    @Test
    void aFilledShopHasItsBranchesPeopleAndHistoryAndIsDeletedWithEverythingItMade() {
        long startedAt = System.nanoTime();
        UUID demo = maker.make(VisitorDemoKind.SHOP);
        long seconds = (System.nanoTime() - startedAt) / 1_000_000_000L;
        org.slf4j.LoggerFactory.getLogger(getClass()).info("Shop fill took {} s", seconds);
        assertThat(demo).isNotNull();
        String id = "'" + demo + "'";
        assertThat(jdbc.queryForObject("SELECT state FROM visitor_demos WHERE client_id = ?", String.class, demo))
                .isEqualTo("READY");
        assertThat(jdbc.queryForList("SELECT name FROM branches WHERE client_id = ? ORDER BY name", String.class, demo))
                .containsExactly("Surulere", "Yaba");
        if (s3ImageService.isConfigured()) {
            assertThat(count("SELECT count(*) FROM products WHERE client_id = " + id + " AND image_url LIKE '%/demo/sample/%'"))
                    .isEqualTo(com.procurepal_services.stock_bridge_api.demo.DemoShopCatalog.ITEMS.stream()
                            .filter(item -> item.picture() != null).count());
        }
        assertThat(jdbc.queryForList("""
                SELECT b.name || ': ' || a.name FROM areas a JOIN branches b ON b.id = a.branch_id
                WHERE a.client_id = ? AND a.sells ORDER BY 1
                """, String.class, demo)).containsExactly("Surulere: Shop floor", "Yaba: Shop floor");
        assertThat(count("SELECT count(*) FROM products WHERE client_id = " + id)).isEqualTo(DemoShopCatalogSize.ITEMS);
        assertThat(count("SELECT count(*) FROM sales WHERE client_id = " + id)).isGreaterThan(300);
        assertThat(count("SELECT count(*) FROM stock_transfers WHERE client_id = " + id)).isGreaterThan(15);
        assertAProfitWorthReading(demo);
        // One transfer still on the road to Yaba, three purchase orders, the shop floor's request.
        assertThat(count("SELECT count(*) FROM stock_transfers WHERE client_id = " + id + " AND received_at IS NULL"))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM expected_deliveries WHERE client_id = " + id)).isEqualTo(3);
        // Nothing on a shelf below zero, anywhere.
        assertThat(count("SELECT count(*) FROM branch_stock WHERE client_id = " + id + " AND quantity_on_hand < 0")).isZero();
        assertThat(count("SELECT count(*) FROM area_stock WHERE client_id = " + id + " AND quantity_on_hand < 0")).isZero();
        // A few low or out at Yaba, for Low stock to show - the ones held back, not the whole shop.
        long lowAtYaba = count("""
                SELECT count(*) FROM branch_stock s JOIN products p ON p.id = s.product_id JOIN branches b ON b.id = s.branch_id
                WHERE s.client_id = %s AND b.name = 'Yaba' AND s.quantity_on_hand <= p.low_stock_threshold
                """.formatted(id));
        assertThat(lowAtYaba).isBetween(4L, 8L);
        assertThat(count("""
                SELECT count(*) FROM branch_stock s JOIN products p ON p.id = s.product_id JOIN branches b ON b.id = s.branch_id
                WHERE s.client_id = %s AND b.name = 'Surulere' AND s.quantity_on_hand <= p.low_stock_threshold
                """.formatted(id))).isLessThanOrEqualTo(2);
        // The cashier works the Surulere shop floor only, so the till opens there.
        assertThat(jdbc.queryForList("""
                SELECT a.name FROM user_areas ua JOIN areas a ON a.id = ua.area_id JOIN users u ON u.id = ua.user_id
                WHERE u.client_id = ? AND u.username = 'ngozi.obi'
                """, String.class, demo)).containsExactly("Shop floor");
        assertThat(jdbc.queryForObject("SELECT starts_in_quick FROM users WHERE client_id = ? AND username = 'ngozi.obi'",
                Boolean.class, demo)).isTrue();
        List<UUID> people = jdbc.queryForList("SELECT id FROM users WHERE client_id = ?", UUID.class, demo);
        assertThat(people).hasSize(4);

        Map<String, Object> in = startKind(browserKey(), "SHOP");
        assertThat(people(accessToken(in), HttpStatus.OK)).extracting(person -> person.get("where"))
                .containsExactly("All branches", "Surulere", "Yaba", "Surulere");
        // Version 5: the owner's things to try, none done yet, each on something the fill left waiting.
        List<Map<String, Object>> tasks = tourTasks(accessToken(in), HttpStatus.OK);
        assertThat(tasks).extracting(task -> task.get("id"))
                .containsExactly("shop.owner.approve", "shop.owner.sell", "shop.owner.send");
        assertThat(tasks).extracting(task -> task.get("done")).containsOnly(false);
        String approval = (String) tasks.get(0).get("ref");
        assertThat(jdbc.queryForObject("SELECT approval FROM expected_deliveries WHERE id = ?::uuid", String.class, approval))
                .isEqualTo("WAITING");
        // Done as soon as the data says so, however it was done.
        jdbc.update("UPDATE expected_deliveries SET approval = 'APPROVED' WHERE id = ?::uuid", approval);
        assertThat(tourTasks(accessToken(in), HttpStatus.OK).get(0)).containsEntry("done", true);
        restTemplate.exchange("/api/demo/end", HttpMethod.POST, new HttpEntity<>(null, bearer(accessToken(in))), Map.class);
        service.tick();
        assertNothingLeft(demo, people);
    }

    /** The shop's product count, kept in one place for the slow test. */
    private static final class DemoShopCatalogSize {
        static final long ITEMS = com.procurepal_services.stock_bridge_api.demo.DemoShopCatalog.ITEMS.size();
    }

    /** A visitor of their own, from their own address: these tests open more demos than one address may. */
    private Map<String, Object> startKind(String browser, String kind) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Forwarded-For", "198.51.100." + (1 + Math.floorMod(browser.hashCode(), 250)));
        ResponseEntity<Map> response = restTemplate.exchange("/api/public/demo/start", HttpMethod.POST,
                new HttpEntity<>(new VisitorDemoController.StartRequest(browser, "token", kind), headers), Map.class);
        assertThat(response.getStatusCode()).as(String.valueOf(response.getBody())).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    @Test
    void aVisitorTriesTheAppAsEachOfTheirDemosPeopleAndBack() {
        maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        String owner = accessToken(start(browserKey(), "token", HttpStatus.OK));
        UUID ownerId = userIdIn(owner);
        UUID waiter = addStaff(owner, "tunde.bello", "Tunde", "Bello", "Waiter");
        UUID visitorsOwn = addStaff(owner, "someone.new", "Some", "One", "Cook"); // added by the visitor: not offered

        List<Map<String, Object>> people = people(owner, HttpStatus.OK);
        assertThat(people).extracting(person -> person.get("role")).containsExactly("Owner", "Waiter");
        assertThat(people.get(0)).containsEntry("where", "All branches").containsEntry("current", true);
        assertThat(people.get(1)).containsEntry("name", "Tunde Bello").containsEntry("current", false);
        assertThat((String) people.get(1).get("can")).contains("Can’t change prices");

        // As the waiter: signed in as him, no password; the list now marks him.
        ResponseEntity<TenantLoginResponse> asWaiter = switchTo(owner, waiter);
        assertThat(asWaiter.getStatusCode()).isEqualTo(HttpStatus.OK);
        String waiterToken = asWaiter.getBody().tokens().accessToken();
        assertThat(userIdIn(waiterToken)).isEqualTo(waiter);
        assertThat(people(waiterToken, HttpStatus.OK).get(1)).containsEntry("current", true);
        // Each person has their own things to try (version 5).
        assertThat(tourTasks(owner, HttpStatus.OK)).extracting(task -> task.get("id"))
                .containsExactly("restaurant.owner.approve", "restaurant.owner.sell", "restaurant.owner.receive");
        assertThat(tourTasks(waiterToken, HttpStatus.OK)).extracting(task -> task.get("id"))
                .containsExactly("restaurant.tunde.send", "restaurant.tunde.pay");

        // Back to the owner, from the waiter.
        assertThat(userIdIn(switchTo(waiterToken, ownerId).getBody().tokens().accessToken())).isEqualTo(ownerId);
        // Never someone outside the sample people.
        assertThat(switchTo(owner, visitorsOwn).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void tryingItAsSomeoneIsOnlyForYourOwnDemoWhileItLasts() {
        // A real company: nobody can sign in as someone else, and there are no things to try.
        String real = signup().tokens().accessToken();
        people(real, HttpStatus.FORBIDDEN);
        tourTasks(real, HttpStatus.FORBIDDEN);
        assertThat(switchTo(real, userIdIn(real)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // Another visitor's demo: its people can't be reached from mine.
        maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        String mine = accessToken(start(browserKey(), "token", HttpStatus.OK));
        String theirs = accessToken(start(browserKey(), "token", HttpStatus.OK));
        UUID theirWaiter = addStaff(theirs, "tunde.bello", "Tunde", "Bello", "Waiter");
        assertThat(switchTo(mine, theirWaiter).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // An ended demo: refused, even with a token that hasn't run out yet.
        restTemplate.exchange("/api/demo/end", HttpMethod.POST, new HttpEntity<>(null, bearer(mine)), Map.class);
        people(mine, HttpStatus.FORBIDDEN);
        assertThat(switchTo(mine, userIdIn(mine)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void signingUpFromTheDemoDeletesItAndMarksTheNewCompany() {
        UUID demo = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        String browser = browserKey();
        start(browser, "token", HttpStatus.OK);
        List<UUID> people = jdbc.queryForList("SELECT id FROM users WHERE client_id = ?", UUID.class, demo);

        TenantLoginResponse own = signup(browser);
        assertThat(own.tokens().accessToken()).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT tried_demo FROM clients WHERE slug = ?", Boolean.class,
                own.user().clientIdentifier())).isTrue();
        // Set-up's step 1 (V117) starts with the kind of demo they tried already picked.
        assertThat(jdbc.queryForObject("SELECT business_kind FROM clients WHERE slug = ?", String.class,
                own.user().clientIdentifier())).isEqualTo("RESTAURANT");
        Map<String, Object> after = status(browser);
        assertThat(after.get("state")).isEqualTo("ENDED");
        assertThat(after.get("endedHow")).isEqualTo("SIGNED_UP");
        service.tick();
        assertNothingLeft(demo, people);
        assertThat(service.summary().last30Days().signedUp()).isOne();

        // A plain signup, or one with a key that never opened a demo, isn't marked; a made-up key ends nothing.
        TenantLoginResponse plain = signup();
        TenantLoginResponse stranger = signup(browserKey());
        assertThat(jdbc.queryForList("SELECT tried_demo FROM clients WHERE slug IN (?, ?)", Boolean.class,
                plain.user().clientIdentifier(), stranger.user().clientIdentifier())).containsOnly(false);
    }

    @Test
    void theRemoverNeverTouchesARealCompany() {
        TenantLoginResponse owner = signup();
        UUID clientId = UUID.fromString(jdbc.queryForObject("SELECT id::text FROM clients WHERE slug = ?", String.class,
                owner.user().clientIdentifier()));
        assertThat(remover.delete(clientId)).isFalse();
        assertThat(count("SELECT count(*) FROM clients WHERE id = '" + clientId + "'")).isOne();
    }

    @Test
    void superAdminSetsTheTimeAndVisitorDemosStayOutOfTheCompanyList() {
        UUID demo = maker.makeEmpty(VisitorDemoKind.RESTAURANT);
        String token = superAdminToken();

        ResponseEntity<ApiError> tooShort = restTemplate.exchange("/api/superadmin/visitor-demos/settings", HttpMethod.PUT,
                new HttpEntity<>(Map.of("idleMinutes", 5), bearer(token)), ApiError.class);
        assertThat(tooShort.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> saved = restTemplate.exchange("/api/superadmin/visitor-demos/settings", HttpMethod.PUT,
                new HttpEntity<>(Map.of("idleMinutes", 45), bearer(token)), Map.class);
        assertThat(saved.getBody().get("idleMinutes")).isEqualTo(45);
        assertThat(saved.getBody().get("readyNow")).isEqualTo(1);
        assertThat((List<?>) saved.getBody().get("changes")).isNotEmpty();
        assertThat(service.idleMinutes()).isEqualTo(45);

        String slug = jdbc.queryForObject("SELECT slug FROM clients WHERE id = ?", String.class, demo);
        ResponseEntity<String> list = restTemplate.exchange("/api/superadmin/clients?search=" + slug, HttpMethod.GET,
                new HttpEntity<>(null, bearer(token)), String.class);
        assertThat(list.getBody()).doesNotContain(slug);
    }

    /** The slow one: a real fill (minutes), then deleting it leaves no row anywhere. */
    @Test
    void aFilledDemoIsDeletedWithEverythingItMade() {
        UUID demo = maker.make(VisitorDemoKind.RESTAURANT);
        assertThat(demo).isNotNull();
        assertThat(jdbc.queryForObject("SELECT state FROM visitor_demos WHERE client_id = ?", String.class, demo))
                .isEqualTo("READY");
        // Ready when the fill ended, not when it began: the waiting page's guess is taken from this.
        assertThat(count("SELECT extract(epoch FROM ready_at - created_at)::bigint FROM visitor_demos WHERE client_id = '"
                + demo + "'")).isGreaterThan(10);
        assertThat(count("SELECT count(*) FROM stock_movements WHERE client_id = '" + demo + "'")).isGreaterThan(1000);
        assertAProfitWorthReading(demo);
        assertThat(count("SELECT count(*) FROM users WHERE client_id = '" + demo + "'")).isGreaterThan(4);
        // Shared sample pictures, never a copy in the demo's own folder.
        assertThat(count("SELECT count(*) FROM products WHERE client_id = '" + demo + "' AND image_url LIKE '%/demo/visitors/%'"))
                .isZero();
        // Every product with a sample picture still has it when the fill ends (a held copy once wrote 8 of them back empty).
        if (s3ImageService.isConfigured()) {
            long pictures = com.procurepal_services.stock_bridge_api.demo.DemoCatalog.ITEMS.stream()
                    .filter(item -> new org.springframework.core.io.ClassPathResource("demo/images/" + item.key() + ".jpg").exists())
                    .count();
            assertThat(count("SELECT count(*) FROM products WHERE client_id = '" + demo + "' AND image_url LIKE '%/demo/sample/%'"))
                    .isEqualTo(pictures);
        }
        List<UUID> people = jdbc.queryForList("SELECT id FROM users WHERE client_id = ?", UUID.class, demo);

        Map<String, Object> in = start(browserKey(), "token", HttpStatus.OK);
        restTemplate.exchange("/api/demo/end", HttpMethod.POST, new HttpEntity<>(null, bearer(accessToken(in))), Map.class);
        service.tick();
        assertNothingLeft(demo, people);
    }

    /**
     * The figures a prospect reads make sense (owner, 2027-01-02: the restaurant cooked every day, sold almost nothing and
     * showed a loss): each of the last two whole months, and each branch, sells more than it costs, by a believable margin,
     * with running costs in every month.
     */
    private void assertAProfitWorthReading(UUID demo) {
        UUID owner = jdbc.queryForObject("SELECT id FROM users WHERE client_id = ? ORDER BY created_at LIMIT 1", UUID.class, demo);
        List<UUID> places = new java.util.ArrayList<>(jdbc.queryForList("SELECT id FROM branches WHERE client_id = ? ORDER BY name", UUID.class, demo));
        places.addFirst(null);
        java.time.ZoneId lagos = java.time.ZoneId.of("Africa/Lagos");
        com.procurepal_services.stock_bridge_api.tenant.TenantContext.set(demo);
        try {
            for (int back = 2; back >= 1; back--) {
                java.time.LocalDate first = java.time.LocalDate.now(lagos).withDayOfMonth(1).minusMonths(back);
                java.time.LocalDate next = first.plusMonths(1);
                for (UUID place : places) {
                    var report = expenseService.report(demo, owner, true, new com.procurepal_services.stock_bridge_api.expense.ExpenseService.Days(
                            first.atStartOfDay(lagos).toOffsetDateTime(), next.atStartOfDay(lagos).toOffsetDateTime(), first, next.minusDays(1)), place);
                    org.slf4j.LoggerFactory.getLogger(getClass()).info("DEMO PROFIT {} {}: {}", first, place, report.profit());
                    assertThat(report.profit().margin()).as("%s at %s: %s", first, place, report.profit())
                            .isBetween(new java.math.BigDecimal("0.03"), new java.math.BigDecimal("0.45"));
                    assertThat(report.total()).as("running costs in %s at %s", first, place).isPositive();
                }
            }
        } finally {
            com.procurepal_services.stock_bridge_api.tenant.TenantContext.clear();
        }
        assertThat(count("SELECT count(*) FROM branch_stock WHERE client_id = '" + demo + "' AND quantity_on_hand < 0")).isZero();
        assertThat(count("SELECT count(*) FROM area_stock WHERE client_id = '" + demo + "' AND quantity_on_hand < 0")).isZero();
    }

    private void assertNothingLeft(UUID clientId, List<UUID> people) {
        for (String table : jdbc.queryForList("""
                SELECT table_name FROM information_schema.columns
                WHERE table_schema = current_schema() AND column_name = 'client_id' AND table_name <> 'demo_visits'
                """, String.class)) {
            assertThat(count("SELECT count(*) FROM " + table + " WHERE client_id = '" + clientId + "'"))
                    .as(table).isZero();
        }
        assertThat(count("SELECT count(*) FROM clients WHERE id = '" + clientId + "'")).isZero();
        for (UUID person : people) {
            assertThat(count("SELECT count(*) FROM refresh_tokens WHERE subject_id = '" + person + "'")).isZero();
            assertThat(count("SELECT count(*) FROM users WHERE id = '" + person + "'")).isZero();
        }
    }

    private Map<String, Object> start(String browser, String token, HttpStatus expected) {
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/public/demo/start",
                new VisitorDemoController.StartRequest(browser, token), Map.class);
        assertThat(response.getStatusCode()).as(String.valueOf(response.getBody())).isEqualTo(expected);
        return response.getBody();
    }

    private Map<String, Object> startFrom(String browser, String address) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Forwarded-For", address);
        return restTemplate.exchange("/api/public/demo/start", HttpMethod.POST,
                new HttpEntity<>(new VisitorDemoController.StartRequest(browser, "token"), headers), Map.class).getBody();
    }

    private Map<String, Object> status(String browser) {
        return restTemplate.postForObject("/api/public/demo/status", new VisitorDemoController.StatusRequest(browser), Map.class);
    }

    private static String accessToken(Map<String, Object> state) {
        return (String) ((Map<?, ?>) ((Map<?, ?>) state.get("session")).get("tokens")).get("accessToken");
    }

    private UUID clientIdIn(String accessToken) {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"clientId\"\\s*:\\s*\"([^\"]+)\"").matcher(payload);
        assertThat(m.find()).as(payload).isTrue();
        return UUID.fromString(m.group(1));
    }

    private UUID addStaff(String ownerToken, String username, String first, String last, String job) {
        UUID storekeeper = jdbc.queryForObject("SELECT id FROM roles WHERE client_id IS NULL AND name = 'STOREKEEPER'", UUID.class);
        ResponseEntity<Map> made = restTemplate.exchange("/api/users", HttpMethod.POST, new HttpEntity<>(
                new com.procurepal_services.stock_bridge_api.user.dto.CreateUserRequest(username, PASSWORD, storekeeper,
                        first, last, null, null, job, null, null), bearer(ownerToken)), Map.class);
        assertThat(made.getStatusCode().is2xxSuccessful()).as(String.valueOf(made.getBody())).isTrue();
        return UUID.fromString((String) made.getBody().get("id"));
    }

    /** "Things to try" (version 5) for whoever the token is. */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> tourTasks(String accessToken, HttpStatus expected) {
        ResponseEntity<Map> response = restTemplate.exchange("/api/demo/tour", HttpMethod.GET,
                new HttpEntity<>(null, bearer(accessToken)), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(expected);
        return expected == HttpStatus.OK ? (List<Map<String, Object>>) response.getBody().get("tasks") : List.of();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> people(String token, HttpStatus expected) {
        ResponseEntity<Object> response = restTemplate.exchange("/api/demo/people", HttpMethod.GET,
                new HttpEntity<>(null, bearer(token)), Object.class);
        assertThat(response.getStatusCode()).isEqualTo(expected);
        return expected == HttpStatus.OK ? (List<Map<String, Object>>) response.getBody() : List.of();
    }

    private ResponseEntity<TenantLoginResponse> switchTo(String token, UUID userId) {
        return restTemplate.exchange("/api/demo/switch", HttpMethod.POST,
                new HttpEntity<>(new VisitorDemoController.SwitchRequest(userId), bearer(token)), TenantLoginResponse.class);
    }

    private static UUID userIdIn(String accessToken) {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"sub\"\\s*:\\s*\"([^\"]+)\"").matcher(payload);
        assertThat(m.find()).as(payload).isTrue();
        return UUID.fromString(m.group(1));
    }

    private static String browserKey() {
        return UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0 : value;
    }

    private TenantLoginResponse signup() {
        return signup(null);
    }

    private TenantLoginResponse signup(String demoBrowserKey) {
        String unique = UUID.randomUUID().toString();
        return restTemplate.postForObject("/api/clients/signup",
                new ClientSignupRequest("Real Shop " + unique.substring(0, 8), null,
                        "owner-" + unique + "@example.com", PASSWORD, PASSWORD, null, null, null, demoBrowserKey),
                TenantLoginResponse.class);
    }

    private String superAdminToken() {
        String username = "superadmin-" + UUID.randomUUID();
        superAdminRepository.save(SuperAdmin.builder().username(username).passwordHash(passwordEncoder.encode(PASSWORD)).build());
        SuperAdminLoginResponse response = restTemplate.postForObject("/api/superadmin/auth/login",
                new SuperAdminLoginRequest(username, PASSWORD), SuperAdminLoginResponse.class);
        return response.tokens().accessToken();
    }

    private static HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }
}
