package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.ghostchu.peerbanhelper.databasent.DatabaseDriver;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteConfig;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static com.ghostchu.peerbanhelper.databasent.driver.sqlite.SQLiteDatabaseFile.MAIN;

/**
 * Explicit outer transaction for JDBC and MyBatis work spanning multiple files.
 * SQLite WAL provides rollback on failure, but not crash-atomic commits across files.
 */
@Component
public final class CrossDatabaseTransactionManager {
    private final TransactionTemplate transactions;
    private final JdbcTemplate jdbc;

    public CrossDatabaseTransactionManager(DatabaseDriver driver, PlatformTransactionManager manager) {
        transactions = new TransactionTemplate(manager);
        jdbc = new JdbcTemplate(driver.getDataSource());
    }

    /**
     * Declare all participants up front. Use the supplied connection or Spring-managed mappers
     * on this thread and leave commit, rollback and close to Spring. Other engines use one local transaction.
     */
    public <T> T execute(Set<SQLiteDatabaseFile> files, ConnectionCallback<T> action) {
        if (files.size() < 2) throw new IllegalArgumentException("Declare at least two database files");
        Supplier<T> work = () -> transactions.execute(_ -> jdbc.execute(action));
        if (!(jdbc.getDataSource() instanceof SQLiteRoutingDataSource source)) return work.get();
        try {
            return source.withFiles(List.copyOf(EnumSet.copyOf(files)), work);
        } catch (SQLException e) {
            throw new CannotGetJdbcConnectionException("Cannot coordinate SQLite files " + files, e);
        }
    }

    static Connection open(Path directory, List<SQLiteDatabaseFile> files) throws SQLException {
        // Keep stable schema names even for a transaction involving only secondary files.
        String database = files.contains(MAIN) ? directory.resolve(MAIN.filename).toUri() + "?mode=rw" : ":memory:";
        var config = new SQLiteConfig();
        config.setBusyTimeout(60000);
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        var connection = config.createConnection("jdbc:sqlite:" + database);
        try {
            for (var file : files) {
                if (file == MAIN) continue;
                try (var attach = connection.prepareStatement("ATTACH DATABASE ? AS " + file.directory)) {
                    attach.setString(1, directory.resolve(file.filename).toUri() + "?mode=rw");
                    attach.execute();
                }
                try (var statement = connection.createStatement()) {
                    statement.execute("PRAGMA " + file.directory + ".synchronous=FULL");
                }
            }
            return connection;
        } catch (SQLException | RuntimeException e) {
            connection.close();
            throw e;
        }
    }
}
