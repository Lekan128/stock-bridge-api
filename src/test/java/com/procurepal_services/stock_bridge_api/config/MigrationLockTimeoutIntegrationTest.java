package com.procurepal_services.stock_bridge_api.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * A migration that can't get its table gives up after the limit instead of waiting (and making the
 * running app queue behind it), leaves nothing half-done, and goes through once the table is free
 * (2026-12-07: V114 waited behind a 20-minute visitor demo fill until the deploy failed).
 */
@SpringBootTest
@ActiveProfiles("local")
class MigrationLockTimeoutIntegrationTest {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Flyway flyway;

    @TempDir
    private Path migrations;

    @Autowired
    private org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy migrationStrategy;

    @Test
    void aDeployThatMeetsABusyTableWaitsItOutAndGoesThrough() throws Exception {
        String schema = "lock_probe_" + UUID.randomUUID().toString().substring(0, 8);
        Files.writeString(migrations.resolve("V1__add_a_column.sql"),
                "ALTER TABLE " + schema + ".held ADD COLUMN added TEXT;");
        try (Connection setup = dataSource.getConnection(); Statement sql = setup.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            sql.execute("CREATE TABLE " + schema + ".held (id INT)");
        }
        Flyway probe = Flyway.configure().dataSource(dataSource).schemas(schema + "_history")
                .locations("filesystem:" + migrations).callbacks(new MigrationLockTimeout(Duration.ofSeconds(1))).load();
        try {
            Connection longJob = dataSource.getConnection();
            longJob.setAutoCommit(false);
            try (Statement read = longJob.createStatement()) {
                read.executeQuery("SELECT * FROM " + schema + ".held").close();
            }
            // The long job ends a few seconds in, while the deploy is waiting between attempts.
            Thread ender = Thread.ofVirtual().start(() -> {
                try (longJob) {
                    Thread.sleep(3_000);
                    longJob.rollback();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            long started = System.nanoTime();
            new RetryingMigrations(Duration.ofSeconds(30), Duration.ofSeconds(1)).migrate(probe);
            ender.join();

            assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThan(Duration.ofSeconds(2));
            assertThat(probe.info().current().getVersion().getVersion()).isEqualTo("1");
        } finally {
            try (Connection cleanup = dataSource.getConnection(); Statement sql = cleanup.createStatement()) {
                sql.execute("DROP SCHEMA IF EXISTS " + schema + ", " + schema + "_history CASCADE");
            }
        }
    }

    @Test
    void anyOtherFailureStopsTheDeployWithoutTryingAgain() throws Exception {
        String schema = "lock_probe_" + UUID.randomUUID().toString().substring(0, 8);
        Files.writeString(migrations.resolve("V1__broken.sql"), "ALTER TABLE " + schema + ".missing ADD COLUMN x TEXT;");
        Flyway probe = Flyway.configure().dataSource(dataSource).schemas(schema + "_history")
                .locations("filesystem:" + migrations).callbacks(new MigrationLockTimeout(Duration.ofSeconds(1))).load();
        try {
            long started = System.nanoTime();
            assertThatThrownBy(() -> new RetryingMigrations(Duration.ofSeconds(30), Duration.ofSeconds(5)).migrate(probe))
                    .hasStackTraceContaining("does not exist");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        } finally {
            try (Connection cleanup = dataSource.getConnection(); Statement sql = cleanup.createStatement()) {
                sql.execute("DROP SCHEMA IF EXISTS " + schema + "_history CASCADE");
            }
        }
    }

    @Test
    void theAppsMigrationsRunWithTheLimit() {
        assertThat(migrationStrategy).isInstanceOf(RetryingMigrations.class);
        assertThat(Arrays.stream(flyway.getConfiguration().getCallbacks()))
                .anyMatch(MigrationLockTimeout.class::isInstance);
    }

    @Test
    void aMigrationThatCantGetItsTableStopsAndGoesThroughOnceItIsFree() throws Exception {
        String schema = "lock_probe_" + UUID.randomUUID().toString().substring(0, 8);
        Files.writeString(migrations.resolve("V1__add_a_column.sql"),
                "ALTER TABLE " + schema + ".held ADD COLUMN added TEXT;");
        try (Connection setup = dataSource.getConnection(); Statement sql = setup.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            sql.execute("CREATE TABLE " + schema + ".held (id INT)");
        }
        Flyway probe = Flyway.configure()
                .dataSource(dataSource)
                .schemas(schema + "_history")
                .locations("filesystem:" + migrations)
                .callbacks(new MigrationLockTimeout(Duration.ofSeconds(1)))
                .load();
        try {
            // A long transaction that has read the table, like a demo fill that added a company.
            try (Connection longJob = dataSource.getConnection()) {
                longJob.setAutoCommit(false);
                try (Statement read = longJob.createStatement()) {
                    read.executeQuery("SELECT * FROM " + schema + ".held").close();
                }
                long started = System.nanoTime();
                assertThatThrownBy(probe::migrate).hasStackTraceContaining("lock timeout");
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(20));
                // Undone and not recorded as failed: still waiting to run (beside Flyway's note that it made the schema).
                assertThat(Arrays.stream(probe.info().all()).map(m -> m.getVersion() + " " + m.getState()).toList())
                        .containsExactly("null SUCCESS", "1 PENDING");
                longJob.rollback();
            }

            probe.migrate();
            assertThat(probe.info().current().getVersion().getVersion()).isEqualTo("1");
            // SET LOCAL ended with the migration: the app's connections keep Postgres's default (no limit).
            for (int i = 0; i < 5; i++) {
                try (Connection app = dataSource.getConnection(); Statement sql = app.createStatement();
                        ResultSet shown = sql.executeQuery("SHOW lock_timeout")) {
                    shown.next();
                    assertThat(shown.getString(1)).isEqualTo("0");
                }
            }
        } finally {
            try (Connection cleanup = dataSource.getConnection(); Statement sql = cleanup.createStatement()) {
                sql.execute("DROP SCHEMA IF EXISTS " + schema + ", " + schema + "_history CASCADE");
            }
        }
    }
}
