package com.procurepal_services.stock_bridge_api.config;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * How long a migration waits for a table it changes before it gives up (default 15 seconds).
 *
 * <p>On 2026-12-07 V114 (columns on {@code clients}) waited behind a visitor demo being filled - one
 * transaction of 20+ minutes on production that had added a company - until Render gave up on the
 * deploy. While a schema change waits for its lock, Postgres makes every other query on that table
 * queue behind it, so the running version stalls too. With this limit the migration stops instead:
 * Postgres undoes it (each migration is one transaction, so nothing half-done is left and Flyway
 * records nothing), this version doesn't start, the running one carries on, and a redeploy once the
 * long transaction has ended goes through.
 *
 * <p>{@code SET LOCAL}, inside each migration's own transaction: it ends with that migration, so it
 * never stays on a connection the app reuses, and it holds through Neon's pooler, which keeps a
 * transaction on one connection but not a session. A migration that runs outside a transaction (none
 * today) just has no limit.
 */
@Component
public class MigrationLockTimeout implements Callback {

    private final Duration timeout;

    public MigrationLockTimeout(@Value("${app.flyway.lock-timeout:15s}") Duration timeout) {
        this.timeout = timeout;
    }

    @Override
    public boolean supports(Event event, Context context) {
        return event == Event.BEFORE_EACH_MIGRATE;
    }

    @Override
    public boolean canHandleInTransaction(Event event, Context context) {
        return true;
    }

    @Override
    public void handle(Event event, Context context) {
        try (Statement statement = context.getConnection().createStatement()) {
            statement.execute("SET LOCAL lock_timeout = '" + timeout.toMillis() + "ms'");
        } catch (SQLException e) {
            throw new FlywayException("Could not set the migration's lock time limit", e);
        }
    }

    @Override
    public String getCallbackName() {
        return "lockTimeout";
    }
}
