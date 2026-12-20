package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import lombok.extern.slf4j.Slf4j;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteDataSource;
import org.stone.beecp.BeeDataSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;

import static com.ghostchu.peerbanhelper.databasent.driver.sqlite.SQLiteDatabaseFile.*;

@Slf4j
final class SQLiteDatabaseManager implements AutoCloseable {
    private final Path directory;
    private final EnumMap<SQLiteDatabaseFile, BeeDataSource> pools = new EnumMap<>(SQLiteDatabaseFile.class);
    private final SQLiteRoutingDataSource dataSource;
    private FileChannel lock;

    SQLiteDatabaseManager(Path directory) throws IOException {
        this.directory = Files.createDirectories(directory);
        this.dataSource = new SQLiteRoutingDataSource(pools, this.directory);
    }

    SQLiteRoutingDataSource dataSource() {
        return dataSource;
    }

    Path path(SQLiteDatabaseFile file) {
        return directory.resolve(file.filename);
    }

    // OOBE must not run migrations or acquire a second application lock.
    boolean probe() throws IOException, SQLException {
        Path temporary = Files.createTempFile(directory, "sqlite-probe-", ".db");
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + temporary.toUri());
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE probe (id INTEGER)");
            return statement.execute("SELECT 1");
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private SQLiteDataSource physical(SQLiteDatabaseFile file, boolean create) {
        var config = new SQLiteConfig();
        config.setBusyTimeout(60000);
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        var source = new SQLiteDataSource(config);
        source.setUrl("jdbc:sqlite:" + path(file).toUri() + (create ? "?mode=rwc" : "?mode=rw"));
        return source;
    }

    Connection open(SQLiteDatabaseFile file) throws SQLException {
        return physical(file, false).getConnection();
    }

    synchronized void initialize() throws Exception {
        if (lock != null) return;
        lock = FileChannel.open(directory.resolve("peerbanhelper-nt.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (lock.tryLock() == null) throw new IOException("SQLite database already in use: " + directory);
            boolean prepared = false;
            if (Files.exists(path(MAIN))) {
                try (var main = open(MAIN)) {
                    prepared = SQLiteFileTransfer.hasTable(main, "pbh_file_split_state");
                }
            }
            if (!prepared) {
                for (var file : SQLiteDatabaseFile.values()) {
                    if (file != MAIN && Files.exists(path(file))) throw new IOException("Unexpected SQLite file: " + path(file));
                }
                if (Files.exists(path(MAIN))) backupBeforeSplit();
                migrate(MAIN, "1.8", true);
            }
            for (var transfer : List.of(
                    new SQLiteFileTransfer(this, PROGRESS_CHEAT_BLOCKER, "T001", List.of("pcb_address", "pcb_range")),
                    new SQLiteFileTransfer(this, PEER_RECORDING, "T002", List.of("peer_records")),
                    new SQLiteFileTransfer(this, SESSION_ANALYSE, "T003", List.of("peer_connection_metrics", "peer_connection_metrics_track")))) {
                transfer.run();
            }
            for (var file : SQLiteDatabaseFile.values()) migrate(file, null, false);
            for (var file : SQLiteDatabaseFile.values()) {
                repeat(file);
                pools.put(file, SQLiteDatabaseDriver.pool(path(file), file == MAIN ? path(PEER_RECORDING) : null));
            }
        } catch (Exception | Error error) {
            close();
            throw error;
        }
    }

    // Use SQLite's online backup API so committed pages still in the WAL are included.
    private void backupBeforeSplit() throws SQLException, IOException {
        try (var connection = open(MAIN)) {
            log.info("SQLite backup started. This may take a while depending on the database size. Please wait...");
            if (!SQLiteFileTransfer.hasTable(connection, "peer_records")) return;
            var temporary = Files.createTempFile(directory, "pre-split-", ".partial");
            int result = connection.unwrap(SQLiteConnection.class).getDatabase()
                    .backup("main", temporary.toAbsolutePath().toString(), null);
            if (result != 0) throw new SQLException("SQLite backup failed with result " + result);
            var backup = directory.resolve(temporary.getFileName().toString().replace(".partial", ".db.bak"));
            Files.move(temporary, backup);
            log.info("SQLite backup before file split: {}", backup);
        }
    }

    void migrate(SQLiteDatabaseFile file, String target, boolean create) {
        var config = Flyway.configure().dataSource(physical(file, create))
                .locations("classpath:db/migration/sqlite/" + file.directory)
                .baselineOnMigrate(file == MAIN)
                .validateOnMigrate(ExternalSwitch.parseBoolean("dbnt.flyway.validateOnMigrate", true));
        if (target != null) config.target(MigrationVersion.fromVersion(target));
        config.load().migrate();
    }

    private void repeat(SQLiteDatabaseFile file) throws IOException, SQLException {
        var resolver = new PathMatchingResourcePatternResolver();
        Resource[] scripts = resolver.getResources("classpath:db/repeat/sqlite/" + file.directory + "/*.sql");
        Arrays.sort(scripts, Comparator.comparing(Resource::getFilename));
        try (var connection = open(file)) {
            for (var script : scripts) ScriptUtils.executeSqlScript(connection, script);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        try {
            pools.values().forEach(BeeDataSource::close);
            pools.clear();
        } finally {
            if (lock != null) lock.close();
            lock = null;
        }
    }
}
