package com.procurepal_services.stock_bridge_api.push;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Notifications on phones and computers, even with the app closed (Web Push; owner, 2026-11-01: "you get a
 * notification … so you can check and if it has been moved it goes away"). A person turns them on per device; a
 * message leaves after the caller's transaction commits and on another thread, as email does
 * ({@link com.procurepal_services.stock_bridge_api.email.EmailDispatcher}) - nothing is said about a request that
 * was rolled back, and a slow push service holds nobody up.
 */
@Service
@RequiredArgsConstructor
public class PushService {

    /** Set while sample data is played back (the demo's reset): nothing it does reaches anybody's phone. */
    private static final ThreadLocal<Boolean> QUIET = ThreadLocal.withInitial(() -> false);

    /** Runs {@code work} with notifications held back on this thread - the demo's reset, so prospects' phones stay still. */
    public static <T> T quietly(java.util.function.Supplier<T> work) {
        boolean was = QUIET.get();
        QUIET.set(true);
        try {
            return work.get();
        } finally {
            QUIET.set(was);
        }
    }

    public static boolean quiet() {
        return QUIET.get();
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final PushKeys pushKeys;
    private final PushSender sender;

    /** The key browsers subscribe with (applicationServerKey). */
    public String publicKey() {
        return pushKeys.vapid().publicKey();
    }

    /** This device, for this person: a device that moves to another account (a shared phone) goes with it. */
    @Transactional
    public void subscribe(UUID clientId, UUID userId, String endpoint, String p256dh, String auth, String userAgent) {
        jdbc.update("""
                INSERT INTO push_subscriptions (id, client_id, user_id, endpoint, p256dh, auth, user_agent)
                VALUES (:id, :clientId, :userId, :endpoint, :p256dh, :auth, :userAgent)
                ON CONFLICT (endpoint) DO UPDATE SET client_id = EXCLUDED.client_id, user_id = EXCLUDED.user_id,
                    p256dh = EXCLUDED.p256dh, auth = EXCLUDED.auth, user_agent = EXCLUDED.user_agent
                """, new MapSqlParameterSource()
                        .addValue("id", UUID.randomUUID())
                        .addValue("clientId", clientId)
                        .addValue("userId", userId)
                        .addValue("endpoint", endpoint)
                        .addValue("p256dh", p256dh)
                        .addValue("auth", auth)
                        .addValue("userAgent", userAgent == null ? null : userAgent.substring(0, Math.min(300, userAgent.length()))));
    }

    /** Turned off on this device (or signed out of it): only the person's own. */
    @Transactional
    public void unsubscribe(UUID userId, String endpoint) {
        jdbc.update("DELETE FROM push_subscriptions WHERE user_id = :userId AND endpoint = :endpoint",
                new MapSqlParameterSource().addValue("userId", userId).addValue("endpoint", endpoint));
    }

    /** Sends {@code message} to every device of these people, once the current transaction commits. */
    public void notify(Collection<UUID> userIds, PushMessage message) {
        if (userIds.isEmpty() || quiet()) {
            return;
        }
        List<PushSender.Device> devices = jdbc.query("""
                SELECT id, endpoint, p256dh, auth FROM push_subscriptions WHERE user_id = ANY(:users)
                """, new MapSqlParameterSource("users", userIds.toArray(UUID[]::new)),
                (rs, row) -> new PushSender.Device(rs.getObject("id", UUID.class), rs.getString("endpoint"),
                        rs.getString("p256dh"), rs.getString("auth")));
        send(devices, message);
    }

    /** The team's phone (a super admin's), for the team's own alerts: a new Talk to us message (V124). */
    @Transactional
    public void subscribeTeam(UUID superAdminId, String endpoint, String p256dh, String auth, String userAgent) {
        jdbc.update("""
                INSERT INTO team_push_subscriptions (id, super_admin_id, endpoint, p256dh, auth, user_agent)
                VALUES (:id, :superAdminId, :endpoint, :p256dh, :auth, :userAgent)
                ON CONFLICT (endpoint) DO UPDATE SET super_admin_id = EXCLUDED.super_admin_id,
                    p256dh = EXCLUDED.p256dh, auth = EXCLUDED.auth, user_agent = EXCLUDED.user_agent
                """, new MapSqlParameterSource()
                        .addValue("id", UUID.randomUUID())
                        .addValue("superAdminId", superAdminId)
                        .addValue("endpoint", endpoint)
                        .addValue("p256dh", p256dh)
                        .addValue("auth", auth)
                        .addValue("userAgent", userAgent == null ? null : userAgent.substring(0, Math.min(300, userAgent.length()))));
    }

    @Transactional
    public void unsubscribeTeam(UUID superAdminId, String endpoint) {
        jdbc.update("DELETE FROM team_push_subscriptions WHERE super_admin_id = :superAdminId AND endpoint = :endpoint",
                new MapSqlParameterSource().addValue("superAdminId", superAdminId).addValue("endpoint", endpoint));
    }

    /** Whether this device is one of this super admin's, so the switch on their screen shows the truth. */
    @Transactional(readOnly = true)
    public boolean teamDeviceOn(UUID superAdminId, String endpoint) {
        Boolean on = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM team_push_subscriptions WHERE super_admin_id = :superAdminId AND endpoint = :endpoint)",
                new MapSqlParameterSource().addValue("superAdminId", superAdminId).addValue("endpoint", endpoint), Boolean.class);
        return Boolean.TRUE.equals(on);
    }

    /** Sends {@code message} to every team phone, once the current transaction commits. */
    public void notifyTeam(PushMessage message) {
        notifyTeam(null, message);
    }

    /** As {@link #notifyTeam(PushMessage)}, to one super admin's phones only when {@code superAdminId} is given. */
    public void notifyTeam(UUID superAdminId, PushMessage message) {
        List<PushSender.Device> devices = jdbc.query(
                "SELECT id, endpoint, p256dh, auth FROM team_push_subscriptions"
                        + " WHERE CAST(:superAdminId AS UUID) IS NULL OR super_admin_id = :superAdminId",
                new MapSqlParameterSource("superAdminId", superAdminId),
                (rs, row) -> new PushSender.Device(rs.getObject("id", UUID.class), rs.getString("endpoint"),
                        rs.getString("p256dh"), rs.getString("auth"), true));
        send(devices, message);
    }

    private void send(List<PushSender.Device> devices, PushMessage message) {
        if (devices.isEmpty()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sender.sendAsync(devices, message);
                }
            });
        } else {
            sender.sendAsync(devices, message);
        }
    }
}
