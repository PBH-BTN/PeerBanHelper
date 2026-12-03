package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.databasent.DatabaseType;
import com.ghostchu.peerbanhelper.databasent.driver.AbstractDatabaseDriver;
import com.ghostchu.peerbanhelper.util.CommonUtil;
import lombok.extern.slf4j.Slf4j;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;
import org.jetbrains.annotations.NotNull;
import org.sqlite.SQLiteConfig;
import org.stone.beecp.BeeDataSource;
import org.stone.beecp.BeeDataSourceConfig;

import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Slf4j
public class SQLiteDatabaseDriver extends AbstractDatabaseDriver {
    private static final long MIN_RECLAIM_BYTES = 64L * 1024 * 1024;
    private final File dbFile;
    private final BeeDataSource dataSource;
    private ScheduledFuture<?> optimizeTask;

    public SQLiteDatabaseDriver(@NotNull ConfigurationSection section) throws IOException {
        super();
        BeeDataSourceConfig config = new BeeDataSourceConfig();
        File persistDir = new File(Main.getDataDirectory(), "persist");
        if (!persistDir.exists()) {
            if (!persistDir.mkdirs()) {
                throw new IOException("Unable to create persist directory at " + persistDir.getAbsolutePath() + ", permission denied?");
            }
        }
        this.dbFile = new File(persistDir, "peerbanhelper-nt.db");

        config.setJdbcUrl("jdbc:p6spy:sqlite:" + dbFile.getAbsolutePath());
        //config.setDriverClassName("org.sqlite.JDBC");
        config.setDriverClassName("com.p6spy.engine.spy.P6SpyDriver");
        config.setMaxActive(1);
        config.setMaxWait(30000);
        config.setIntervalOfClearTimeout(600000L);
        // 连接池验证配置
        config.setAliveTestSql("SELECT 1");

        // 启用公平排队 (FIFO)
        config.setFairMode(true);

        // 手动关闭连接池
        config.setRegisterJvmHook(false);

        // SQLite-specific connection properties
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.JOURNAL_MODE.getPragmaName(),
                SQLiteConfig.JournalMode.WAL.getValue());
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.SYNCHRONOUS.getPragmaName(),
                SQLiteConfig.SynchronousMode.NORMAL.getValue());
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.BUSY_TIMEOUT.getPragmaName(),
                String.valueOf(60000));
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.JOURNAL_SIZE_LIMIT.getPragmaName(),
                String.valueOf(67108864));
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.MMAP_SIZE.getPragmaName(),
                String.valueOf(134217728));

        dataSource = new BeeDataSource(config);
    }

    @Override
    public @NotNull DatabaseType getType() {
        return DatabaseType.SQLITE;
    }

    @Override
    protected @NotNull DataSource createDataSource() {
        return dataSource;
    }

    public synchronized void startMaintenance(int vacuumIntervalDays) {
        if (optimizeTask != null || dataSource.isClosed()) return;
        if (vacuumIntervalDays > 0) {
            try {
                vacuumIfDue(vacuumIntervalDays);
            } catch (IOException | SQLException e) {
                log.warn("SQLite startup VACUUM check failed", e);
            }
        }
        optimize(true);
        optimizeTask = CommonUtil.getBgCleanupScheduler().scheduleWithFixedDelay(
                () -> optimize(false), 1, 1, TimeUnit.DAYS);
    }

    private synchronized void optimize(boolean startup) {
        if (dataSource.isClosed()) return;
        try (var connection = getDataSource().getConnection();
             var statement = connection.createStatement()) {
            statement.execute(startup ? "PRAGMA optimize=0x10002" : "PRAGMA optimize");
        } catch (SQLException e) {
            log.warn("Failed to optimize SQLite query statistics", e);
        }
    }

    private void vacuumIfDue(int intervalDays) throws IOException, SQLException {
        Path marker = dbFile.toPath().resolveSibling(dbFile.getName() + ".maintenance");
        long now = System.currentTimeMillis();
        if (Files.exists(marker)) {
            try {
                long lastCheck = Long.parseLong(Files.readString(marker).trim());
                if (lastCheck > 0 && lastCheck <= now && now - lastCheck < TimeUnit.DAYS.toMillis(intervalDays)) {
                    return;
                }
            } catch (NumberFormatException e) {
                log.warn("Ignoring invalid SQLite maintenance timestamp in {}", marker);
            }
        }

        try (var connection = getDataSource().getConnection();
             var statement = connection.createStatement()) {
            long databaseBytes;
            long freeBytes;
            try (var pages = statement.executeQuery("""
                    SELECT page_count * page_size, freelist_count * page_size
                    FROM pragma_page_count(), pragma_freelist_count(), pragma_page_size()
                    """)) {
                pages.next();
                databaseBytes = pages.getLong(1);
                freeBytes = pages.getLong(2);
            }
            if (freeBytes >= MIN_RECLAIM_BYTES && freeBytes * 4 >= databaseBytes) {
                if (dbFile.getUsableSpace() < 2 * databaseBytes) {
                    log.warn("Skipping SQLite VACUUM: need {} bytes of free disk space", 2 * databaseBytes);
                    return;
                }
                log.info("Running SQLite VACUUM with {} reusable bytes in a {} byte database", freeBytes, databaseBytes);
                statement.execute("VACUUM");
            }
        }
        Files.writeString(marker, Long.toString(now));
    }

    @Override
    public synchronized void close() throws Exception {
        if (optimizeTask != null) optimizeTask.cancel(false);
        super.close();
    }
}
