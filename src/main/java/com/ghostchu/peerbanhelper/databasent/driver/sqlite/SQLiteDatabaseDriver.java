package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.databasent.DatabaseType;
import com.ghostchu.peerbanhelper.databasent.driver.AbstractDatabaseDriver;
import lombok.extern.slf4j.Slf4j;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;
import org.jetbrains.annotations.NotNull;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.sqlite.SQLiteConfig;
import org.stone.beecp.BeeDataSource;
import org.stone.beecp.BeeDataSourceConfig;

import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.sql.Connection;
import java.time.Duration;

@Slf4j
public class SQLiteDatabaseDriver extends AbstractDatabaseDriver {
    private final File dbFile;
    private final String dbPath;
    private final BeeDataSource writer;
    private final BeeDataSource reader;
    private final DataSource dataSource;

    public SQLiteDatabaseDriver(@NotNull ConfigurationSection section) throws IOException {
        this(new File(Main.getDataDirectory(), "persist"),
                section.getInt("sqlite.read-pool-size", 4),
                section.getBoolean("sqlite.fast-mode", false));
    }

    SQLiteDatabaseDriver(File persistDir, int readers) throws IOException {
        this(persistDir, readers, false);
    }

    SQLiteDatabaseDriver(File persistDir, int readers, boolean fastMode) throws IOException {
        if (!persistDir.exists()) {
            if (!persistDir.mkdirs()) {
                throw new IOException("Unable to create persist directory at " + persistDir.getAbsolutePath() + ", permission denied?");
            }
        }
        this.dbFile = new File(persistDir, "peerbanhelper-nt.db");
        this.dbPath = dbFile.getAbsolutePath();

        writer = createPool(false, 1, fastMode);
        if (readers <= 0) {
            reader = null;
            dataSource = writer;
            return;
        }
        reader = createPool(true, readers, fastMode);
        var proxy = new LazyConnectionDataSourceProxy(writer);
        proxy.setReadOnlyDataSource(reader);
        proxy.setDefaultAutoCommit(true);
        proxy.setDefaultTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        dataSource = proxy;
    }

    private BeeDataSource createPool(boolean readOnly, int size, boolean fastMode) {
        BeeDataSourceConfig config = new BeeDataSourceConfig();
        config.setJdbcUrl("jdbc:p6spy:sqlite:" + this.dbPath);
        //config.setDriverClassName("org.sqlite.JDBC");
        config.setDriverClassName("com.p6spy.engine.spy.P6SpyDriver");
        config.setMaxActive(size);
        config.setMaxWait(30000);
        config.setIntervalOfClearTimeout(600000L);
        // 连接池验证配置
        config.setAliveTestSql("SELECT 1");

        // 启用公平排队 (FIFO)
        config.setFairMode(true);

        // 手动关闭连接池
        config.setRegisterJvmHook(false);

        // SQLite-specific connection properties
        if (readOnly) {
            SQLiteConfig sqlite = new SQLiteConfig();
            sqlite.setReadOnly(true);
            config.addConnectionFactoryProperty(SQLiteConfig.Pragma.OPEN_MODE.getPragmaName(),
                    String.valueOf(sqlite.getOpenModeFlags()));
        } else {
            config.setInitialSize(1);
            // Acquire the WAL write lock before the first SELECT in read-modify-write transactions.
            config.addConnectionFactoryProperty(SQLiteConfig.Pragma.TRANSACTION_MODE.getPragmaName(),
                    SQLiteConfig.TransactionMode.IMMEDIATE.getValue());
            config.addConnectionFactoryProperty(SQLiteConfig.Pragma.JOURNAL_MODE.getPragmaName(),
                    SQLiteConfig.JournalMode.WAL.getValue());
        }
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.SYNCHRONOUS.getPragmaName(),
                SQLiteConfig.SynchronousMode.NORMAL.getValue());
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.BUSY_TIMEOUT.getPragmaName(),
                String.valueOf(60000));
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.JOURNAL_SIZE_LIMIT.getPragmaName(),
                String.valueOf(67108864));
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.WAL_AUTOCHECKPOINT.getPragmaName(),
                String.valueOf(6000));
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.CACHE_SIZE.getPragmaName(),
                String.valueOf(-16000));
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.TEMP_STORE.getPragmaName(),
                fastMode ? String.valueOf(SQLiteConfig.TempStore.MEMORY.getValue()) : String.valueOf(SQLiteConfig.TempStore.FILE.getValue()));
        config.addConnectionFactoryProperty(SQLiteConfig.Pragma.MMAP_SIZE.getPragmaName(),
                String.valueOf(134217728));

        return new BeeDataSource(config);
    }

    @Override
    public @NotNull DatabaseType getType() {
        return DatabaseType.SQLITE;
    }

    @Override
    protected @NotNull DataSource createDataSource() {
        return dataSource;
    }

    @Override
    public void close() throws Exception {
        // Perform VACUUM if needed (based on last maintenance time)
//        if (ExternalSwitch.parse("pbh.database.disableSQLiteVacuum") == null) {
//            performVacuumIfNeeded();
//        }
        try {
            if (reader != null) reader.close();
        } finally {
            writer.close();
        }
    }

    private void performVacuumIfNeeded() {
        try {
            File maintenanceFile = new File(dbFile.getParentFile(), "peerbanhelper-nt.db.maintenance");
            long lastMaintenance = 0;

            if (maintenanceFile.exists()) {
                String content = java.nio.file.Files.readString(maintenanceFile.toPath());
                lastMaintenance = Long.parseLong(content.trim());
            }

            long vacuumIntervalDays = Main.getMainConfig().getInt("persist.vacuum-interval-days", 7);
            long timeSinceLastMaintenance = System.currentTimeMillis() - lastMaintenance;

            if (timeSinceLastMaintenance >= Duration.ofDays(vacuumIntervalDays).toMillis()) {
                log.debug("Performing SQLite VACUUM maintenance (last performed {} days ago)", timeSinceLastMaintenance / (1000 * 60 * 60 * 24));
                try (Connection conn = getDataSource().getConnection();
                     var stmt = conn.createStatement()) {
                    stmt.execute("VACUUM");

                    // Update maintenance timestamp
                    java.nio.file.Files.writeString(maintenanceFile.toPath(),
                            String.valueOf(System.currentTimeMillis()));

                    log.info("SQLite database VACUUM completed successfully");
                }
            }
        } catch (Exception e) {
            log.warn("Failed to perform SQLite VACUUM", e);
        }
    }
}