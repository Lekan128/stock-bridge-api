package com.procurepal_services.stock_bridge_api.config;

import java.sql.SQLException;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.stereotype.Component;

/**
 * Runs the migrations at start-up, and tries again when one stopped only because a table was busy
 * ({@link MigrationLockTimeout}): a deploy that arrives while something holds a table for a while waits it out,
 * instead of failing. Every other failure stops the start at once, as before. After {@code app.flyway.lock-retry-for}
 * (6 minutes, inside the time Render gives a new version to open its port) it gives up, and the running version
 * carries on.
 *
 * <p>A migration stopped by its lock limit is undone and left pending, so trying it again is safe.
 */
@Slf4j
@Component
public class RetryingMigrations implements FlywayMigrationStrategy {

    /** Postgres's code for "lock_not_available", which lock_timeout raises. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private final Duration retryFor;
    private final Duration pause;

    public RetryingMigrations(@Value("${app.flyway.lock-retry-for:6m}") Duration retryFor,
            @Value("${app.flyway.lock-retry-pause:20s}") Duration pause) {
        this.retryFor = retryFor;
        this.pause = pause;
    }

    @Override
    public void migrate(Flyway flyway) {
        long giveUpAt = System.nanoTime() + retryFor.toNanos();
        for (int attempt = 1; ; attempt++) {
            try {
                flyway.migrate();
                return;
            } catch (FlywayException e) {
                if (!stoppedByALock(e) || System.nanoTime() + pause.toNanos() > giveUpAt) {
                    throw e;
                }
                log.warn("Migration attempt {} stopped: a table it changes is busy. Trying again in {} s",
                        attempt, pause.toSeconds());
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    static boolean stoppedByALock(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && LOCK_NOT_AVAILABLE.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
