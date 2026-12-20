package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.databasent.DatabaseType;
import com.ghostchu.peerbanhelper.databasent.driver.AbstractDatabaseDriver;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;
import org.jetbrains.annotations.NotNull;
import org.sqlite.SQLiteConfig;
import org.stone.beecp.BeeDataSource;
import org.stone.beecp.BeeDataSourceConfig;

import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;

public class SQLiteDatabaseDriver extends AbstractDatabaseDriver {
    private final SQLiteDatabaseManager manager;

    public SQLiteDatabaseDriver(@NotNull ConfigurationSection section) throws IOException {
        this(new File(Main.getDataDirectory(), "persist").toPath());
    }

    public SQLiteDatabaseDriver(Path directory) throws IOException {
        manager = new SQLiteDatabaseManager(directory);
    }

    public void initialize() throws Exception {
        manager.initialize();
    }

    public boolean probe() throws IOException, SQLException {
        return manager.probe();
    }

    static BeeDataSource pool(Path file, Path peerFile) {
        BeeDataSourceConfig config = new BeeDataSourceConfig();
        config.setMaxActive(1);
        config.setMaxWait(30000);
        config.setIntervalOfClearTimeout(600000L);
        // 连接池验证配置
        config.setAliveTestSql("SELECT 1");

        // 启用公平排队 (FIFO)
        config.setFairMode(true);

        // 手动关闭连接池
        config.setRegisterJvmHook(false);

        var sqlite = new SQLiteConfig();
        sqlite.setJournalMode(SQLiteConfig.JournalMode.WAL);
        sqlite.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        sqlite.setBusyTimeout(60000);
        sqlite.setPragma(SQLiteConfig.Pragma.JOURNAL_SIZE_LIMIT, "67108864");
        sqlite.setPragma(SQLiteConfig.Pragma.MMAP_SIZE, "134217728");
        config.setConnectionFactory(() -> {
            var connection = DriverManager.getConnection("jdbc:p6spy:sqlite:" + file.toUri() + "?mode=rw", sqlite.toProperties());
            // TorrentServiceImpl sorts by a correlated peer_records count. Attach once per physical connection.
            if (peerFile != null) {
                try (var attach = connection.prepareStatement("ATTACH DATABASE ? AS peer")) {
                    attach.setString(1, peerFile.toUri() + "?mode=ro");
                    attach.execute();
                } catch (SQLException e) {
                    connection.close();
                    throw e;
                }
            }
            return connection;
        });
        return new BeeDataSource(config);
    }

    @Override
    public @NotNull DatabaseType getType() {
        return DatabaseType.SQLITE;
    }

    @Override
    protected @NotNull DataSource createDataSource() {
        return manager.dataSource();
    }

    @Override
    public void close() throws IOException {
        manager.close();
    }
}
