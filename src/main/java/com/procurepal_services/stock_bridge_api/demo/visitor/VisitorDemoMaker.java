package com.procurepal_services.stock_bridge_api.demo.visitor;

import com.procurepal_services.stock_bridge_api.client.ClientProvisioning;
import com.procurepal_services.stock_bridge_api.demo.AppVersion;
import com.procurepal_services.stock_bridge_api.demo.DemoSeeder;
import com.procurepal_services.stock_bridge_api.demo.DemoShopSeeder;
import com.procurepal_services.stock_bridge_api.demo.DemoWorker;
import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.Role;
import com.procurepal_services.stock_bridge_api.entity.User;
import com.procurepal_services.stock_bridge_api.push.PushService;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.repository.RoleRepository;
import com.procurepal_services.stock_bridge_api.repository.UserRepository;
import com.procurepal_services.stock_bridge_api.tenant.TenantContext;
import com.procurepal_services.stock_bridge_api.tenant.TenantScopeExecutor;
import com.procurepal_services.stock_bridge_api.user.TenantRoles;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes one visitor demo (TRY_THE_DEMO_PLAN.md, version 1): a new company, flagged as a visitor demo from its first
 * moment, then the shared demo's restaurant - or, since version 4, the demo shop - played into it on
 * {@link DemoWorker}: the one fill at a time on this server.
 *
 * <p>Not through signup: signup sends a welcome email, books a setup request and counts as a new company. Nothing of
 * that may happen for a demo, and here nothing can, because the company is a demo before its first row is written.
 *
 * <p>The company and its {@code visitor_demos} row (FILLING) first, in a transaction of their own: the database lets
 * only one FILLING row exist, so a second server instance mid-deploy can't fill at the same time. Then the fill, in
 * pieces: a commit after each setup step and each day of sample data ({@link DemoSeeder.Progress}), and READY in the
 * last one. Before 2026-12-07 the fill was one transaction; on production it ran 40+ minutes, held the clients table
 * all that time and kept a migration (V114) out until the deploy failed. Nobody sees a half-filled demo: visitors are
 * only given READY ones. A fill that fails, or that a restart cuts off, leaves a FILLING row whose company is empty or
 * half-made; {@link VisitorDemoService#tick} ends and deletes it.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VisitorDemoMaker {

    static final String OWNER_EMAIL = "owner@demo.procurepaddy.com";

    private final ClientRepository clientRepository;
    private final AppVersion appVersion;
    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final ClientProvisioning clientProvisioning;
    private final PasswordEncoder passwordEncoder;
    private final TransactionTemplate transactions;
    private final TenantScopeExecutor tenantScopeExecutor;
    private final DemoSeeder demoSeeder;
    private final DemoShopSeeder demoShopSeeder;
    private final DemoWorker demoWorker;
    private final NamedParameterJdbcTemplate jdbc;
    private final ApplicationEventPublisher events;

    private final AtomicBoolean queued = new AtomicBoolean();
    private volatile String step;
    private volatile OffsetDateTime fillStartedAt;
    private volatile VisitorDemoKind fillingKind;

    /** What the fill under way is doing, for the waiting page; null when none is. */
    public String step() {
        return step;
    }

    /** When the fill under way started; null when none is. */
    public OffsetDateTime fillStartedAt() {
        return fillStartedAt;
    }

    /** Which kind the fill under way is making; null when none is. */
    public VisitorDemoKind fillingKind() {
        return fillingKind;
    }

    /** Whether this server has a fill queued or running. */
    public boolean busy() {
        return queued.get();
    }

    /** Queues one fill of that kind, unless this server already has one queued or running. */
    public void fillOne(VisitorDemoKind kind) {
        if (queued.compareAndSet(false, true)) {
            fillingKind = kind;
            demoWorker.submit(() -> {
                UUID made = null;
                try {
                    made = make(kind);
                } finally {
                    step = null;
                    fillStartedAt = null;
                    fillingKind = null;
                    queued.set(false);
                }
                // Only after a good fill: a failing one waits for the keeper rather than retrying back to back.
                if (made != null) {
                    events.publishEvent(new Filled(made));
                }
            });
        }
    }

    /** Makes and fills one demo now, on the calling thread. The keeper calls it through {@link #fillOne}. */
    UUID make(VisitorDemoKind kind) {
        OffsetDateTime startedAt = OffsetDateTime.now();
        fillStartedAt = startedAt;
        step = kind.firstStep();
        Made made;
        try {
            made = transactions.execute(tx -> create(kind));
        } catch (DataIntegrityViolationException e) {
            // Another server instance is filling one (the one-FILLING index). Its demo will do.
            log.info("A visitor demo is already being filled elsewhere; not starting another");
            return null;
        }
        UUID clientId = made.clientId();
        Pieces pieces = new Pieces(clientId);
        try {
            DemoSeeder.Result result = PushService.quietly(() -> {
                pieces.begin();
                // Played back quietly: tickets and requests in the sample data never reach a phone.
                DemoSeeder.Result seeded = kind == VisitorDemoKind.SHOP
                        ? demoShopSeeder.seed(clientId, made.ownerId(), pieces)
                        : demoSeeder.seed(clientId, made.ownerId(), pieces);
                pieces.stillWanted();
                // clock_timestamp(), not now(): now() is when this piece's transaction began.
                jdbc.update("""
                        UPDATE visitor_demos SET state = 'READY', ready_at = clock_timestamp()
                        WHERE client_id = :clientId AND state = 'FILLING'
                        """, new MapSqlParameterSource("clientId", clientId));
                pieces.commit();
                return seeded;
            });
            long seconds = java.time.Duration.between(startedAt, OffsetDateTime.now()).toSeconds();
            if (seconds > SLOW_FILL.toSeconds()) {
                log.warn("Visitor demo {} ({}) took {} s to fill, over {} min: {}", clientId, kind, seconds,
                        SLOW_FILL.toMinutes(), result);
            } else {
                log.info("Visitor demo {} ({}) ready in {} s: {}", clientId, kind, seconds, result);
            }
            return clientId;
        } catch (FillStopped e) {
            pieces.rollback();
            log.info("Visitor demo {} was given up on while filling; stopped, and it will be deleted", clientId);
            return null;
        } catch (Exception e) {
            pieces.rollback();
            log.error("Visitor demo {} could not be filled; it will be deleted", clientId, e);
            jdbc.update("UPDATE visitor_demos SET state = 'ENDING' WHERE client_id = :clientId AND state = 'FILLING'",
                    new MapSqlParameterSource("clientId", clientId));
            return null;
        } finally {
            TenantContext.clear();
        }
    }

    /** A fill longer than this is logged as a warning: on production one should take minutes. */
    static final java.time.Duration SLOW_FILL = java.time.Duration.ofMinutes(5);

    /** The keeper gave up on this fill (VisitorDemoService#tick): it stops at its next checkpoint. */
    static final class FillStopped extends RuntimeException {
        FillStopped() {
            super("The visitor demo is no longer FILLING", null, false, false);
        }
    }

    /**
     * One fill's transactions, a commit at each checkpoint. Each piece holds the fill lock while it runs and each
     * checkpoint notes the time ({@code fill_seen_at}), so the keeper can tell a live fill from one whose server
     * stopped: dead only when nobody holds the lock and it hasn't been seen for a minute.
     */
    private final class Pieces implements DemoSeeder.Progress {

        private final UUID clientId;
        private final PlatformTransactionManager manager = transactions.getTransactionManager();
        private TransactionStatus current;

        Pieces(UUID clientId) {
            this.clientId = clientId;
        }

        @Override
        public void accept(String message) {
            step = message;
        }

        @Override
        public void checkpoint() {
            stillWanted();
            commit();
            begin();
        }

        void begin() {
            current = manager.getTransaction(transactions);
            tenantScopeExecutor.scopeCurrentTransaction(clientId);
            jdbc.execute("SELECT 1 FROM (SELECT pg_advisory_xact_lock(:lock, hashtext(:clientId))) held",
                    new MapSqlParameterSource("lock", FILL_LOCK).addValue("clientId", clientId.toString()),
                    statement -> statement.execute());
        }

        /** Notes that the fill is alive, and stops it if the keeper has given up on it. */
        void stillWanted() {
            int seen = jdbc.update("""
                    UPDATE visitor_demos SET fill_seen_at = clock_timestamp()
                    WHERE client_id = :clientId AND state = 'FILLING'
                    """, new MapSqlParameterSource("clientId", clientId));
            if (seen == 0) {
                throw new FillStopped();
            }
        }

        void commit() {
            TransactionStatus done = current;
            current = null;
            manager.commit(done);
        }

        void rollback() {
            if (current != null && !current.isCompleted()) {
                manager.rollback(current);
            }
            current = null;
        }
    }

    /** A demo finished filling, so the next one (if wanted) can start now rather than at the keeper's next run. */
    public record Filled(UUID clientId) {
    }

    /** First key of the advisory lock a fill holds; the second is the demo's id, hashed. */
    static final int FILL_LOCK = 0x56444d4f; // "VDMO"

    private record Made(UUID clientId, UUID ownerId) {
    }

    /**
     * A ready demo with nothing in it, for tests of handing out, ending and limits: the fill itself takes minutes
     * and has its own test.
     */
    UUID makeEmpty(VisitorDemoKind kind) {
        Made made = transactions.execute(tx -> create(kind));
        jdbc.update("UPDATE visitor_demos SET state = 'READY', ready_at = now() WHERE client_id = :clientId",
                new MapSqlParameterSource("clientId", made.clientId()));
        return made.clientId();
    }

    private Made create(VisitorDemoKind kind) {
        Role ownerRole = roleRepository.findByName(TenantRoles.OWNER)
                .orElseThrow(() -> new IllegalStateException("OWNER role not seeded - run the Flyway migrations"));
        Client client = clientRepository.save(Client.builder()
                .name(kind.companyName())
                .slug(clientProvisioning.generateAvailableSlug(kind.slugBase()))
                .adminContactEmail(OWNER_EMAIL)
                .active(true)
                .demo(true)
                .visitorDemo(true)
                .build());
        TenantContext.set(client.getId());
        User owner;
        try {
            clientProvisioning.createDefaultBranch();
            // The visitor signs in without a password: this one is random and never shown (bcrypt reads 72 bytes).
            String password = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
            owner = userRepository.save(User.builder()
                    .username(OWNER_EMAIL)
                    .passwordHash(passwordEncoder.encode(password))
                    .role(ownerRole)
                    .active(true)
                    .root(true)
                    .firstName("Demo")
                    .lastName("Owner")
                    .email(OWNER_EMAIL)
                    // Nothing asks a demo visitor to confirm an address that isn't theirs.
                    .emailVerified(true)
                    .emailVerifiedAt(OffsetDateTime.now())
                    .build());
        } finally {
            TenantContext.clear();
        }
        // Flushed first: the row below is plain SQL with a foreign key to the company JPA hasn't written yet.
        clientRepository.flush();
        userRepository.flush();
        jdbc.update("""
                INSERT INTO visitor_demos (client_id, owner_id, state, kind, filled_by)
                VALUES (:clientId, :ownerId, 'FILLING', :kind, :version)
                """, new MapSqlParameterSource("clientId", client.getId()).addValue("ownerId", owner.getId())
                .addValue("kind", kind.name()).addValue("version", appVersion.current()));
        return new Made(client.getId(), owner.getId());
    }
}
