package com.ghostchu.peerbanhelper.databasent.driver.h2;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.databasent.DatabaseType;
import com.ghostchu.peerbanhelper.databasent.driver.AbstractDatabaseDriver;
import lombok.extern.slf4j.Slf4j;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;
import org.jetbrains.annotations.NotNull;
import org.stone.beecp.BeeDataSource;
import org.stone.beecp.BeeDataSourceConfig;

import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
public class H2DatabaseDriver extends AbstractDatabaseDriver {
    private final AtomicBoolean requestCompactOnShutdown = new AtomicBoolean(false);
    private final BeeDataSource dataSource;
    private final String rawH2Url;
    private final boolean shutdownOnClose;

    public H2DatabaseDriver(@NotNull ConfigurationSection section) throws IOException {
        this(section, true);
    }

    public H2DatabaseDriver(@NotNull ConfigurationSection section, boolean shutdownOnClose) throws IOException {
        super();
        this.shutdownOnClose = shutdownOnClose;
        BeeDataSourceConfig config = new BeeDataSourceConfig();
        File persistDir = new File(Main.getDataDirectory(), "persist");
        if (!persistDir.exists()) {
            if (!persistDir.mkdirs()) {
                throw new IOException("Unable to create persist directory at " + persistDir.getAbsolutePath() + ", permission denied?");
            }
        }
        File dbFile = new File(persistDir, "peerbanhelper-nt");
        String dbPath = dbFile.getAbsolutePath();

        this.rawH2Url = "jdbc:h2:" + dbPath + ";MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=60000;RETENTION_TIME=5000;MAX_LOG_SIZE=8";
        config.setJdbcUrl("jdbc:p6spy:h2:" + dbPath + ";MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=60000;RETENTION_TIME=5000;MAX_LOG_SIZE=8");
        //config.setDriverClassName("org.h2.Driver");
        config.setDriverClassName("com.p6spy.engine.spy.P6SpyDriver");
        config.setMaxActive(10);
        config.setMaxWait(30000);
        config.setIntervalOfClearTimeout(600000L);

        // 连接池验证配置
        config.setAliveTestSql("SELECT 1");

        // 启用公平排队 (FIFO)
        config.setFairMode(true);

        // 手动关闭连接池
        config.setRegisterJvmHook(false);

        dataSource = new BeeDataSource(config);
    }

    @Override
    public @NotNull DatabaseType getType() {
        return DatabaseType.H2;
    }

    @Override
    public @NotNull DataSource createDataSource() {
        return dataSource;
    }

    @Override
    public void close() throws Exception {
        try {
            super.close();
        } finally {
            if (shutdownOnClose) {
                try (Connection connection = new org.h2.Driver().connect(rawH2Url, new Properties())) {
                    if (connection != null) {
                        try (var statement = connection.createStatement()) {
                            statement.execute(requestCompactOnShutdown.get() ? "SHUTDOWN COMPACT" : "SHUTDOWN");
                        }
                    }
                } catch (SQLException e) {
                    if (e.getErrorCode() != 90121) {
                        log.warn("Failed to cleanly shut down H2 database", e);
                    }
                } catch (Exception e) {
                    log.warn("Failed to cleanly shut down H2 database", e);
                }
            }
        }
    }
}
