package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

public final class SQLiteRoutingDataSource extends AbstractDataSource {
    private final ScopedValue<SQLiteDatabaseFile> route = ScopedValue.newInstance();
    private final ScopedValue<CrossScope> cross = ScopedValue.newInstance();
    private final Map<SQLiteDatabaseFile, ? extends DataSource> pools;
    private final Path directory;

    private static final class CrossScope {
        private final Thread owner = Thread.currentThread();
        private final List<SQLiteDatabaseFile> files;
        private Connection available;

        private CrossScope(List<SQLiteDatabaseFile> files, Connection connection) {
            this.files = files;
            this.available = connection;
        }

        // Spring binds this connection once. A suspended outer transaction must never lend
        // its connection to REQUIRES_NEW, which could otherwise commit the outer work.
        private Connection acquire() throws SQLException {
            if (available == null) throw new SQLException("Cannot start another transaction inside a SQLite cross-database transaction");
            var connection = available;
            available = null;
            return connection;
        }
    }

    SQLiteRoutingDataSource(Map<SQLiteDatabaseFile, ? extends DataSource> pools, Path directory) {
        this.pools = pools;
        this.directory = directory;
    }

    <T> T withFiles(List<SQLiteDatabaseFile> files, Supplier<T> work) throws SQLException {
        if (cross.isBound() || route.isBound() || TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.hasResource(this)) {
            if (TransactionSynchronizationManager.getResource(this) instanceof ConnectionHolder holder) {
                holder.setRollbackOnly();
            }
            throw new IllegalStateException("A cross-database transaction must be the outermost transaction");
        }
        return reserve(files, 0, work);
    }

    // Each pool has one slot. Reserve in enum order, release in reverse, including on partial acquisition.
    private <T> T reserve(List<SQLiteDatabaseFile> files, int index, Supplier<T> work) throws SQLException {
        if (index < files.size()) {
            var pool = pools.get(files.get(index));
            if (pool == null) throw new SQLException("SQLite file unavailable: " + files.get(index));
            try (var ignored = pool.getConnection()) {
                return reserve(files, index + 1, work);
            }
        }
        try (var connection = CrossDatabaseTransactionManager.open(directory, files)) {
            var scope = new CrossScope(files, connection);
            return ScopedValue.where(cross, scope).call(work::get);
        }
    }

    private CrossScope crossScope() {
        var scope = cross.get();
        if (scope.owner != Thread.currentThread()) {
            throw new IllegalStateException("SQLite transactions cannot be shared across threads");
        }
        return scope;
    }

    private SQLiteDatabaseFile current() {
        return route.orElse(SQLiteDatabaseFile.MAIN);
    }

    void checkRoute(SQLiteDatabaseFile file) {
        if (cross.isBound()) {
            if (crossScope().files.contains(file)) return;
            if (TransactionSynchronizationManager.getResource(this) instanceof ConnectionHolder holder) {
                holder.setRollbackOnly();
            }
            throw new IllegalStateException("Undeclared SQLite transaction participant: " + file);
        }
        if (current() == file) return;
        if (TransactionSynchronizationManager.getResource(this) instanceof ConnectionHolder holder) {
            holder.setRollbackOnly();
            throw new IllegalStateException("SQLite transaction on " + current() + " cannot access " + file);
        }
        if (route.isBound()) {
            throw new IllegalStateException("Nested SQLite route from " + current() + " to " + file);
        }
    }

    ScopedValue.Carrier select(SQLiteDatabaseFile file) {
        checkRoute(file);
        return ScopedValue.where(route, file);
    }

    public TransactionTemplate template(PlatformTransactionManager manager, Class<?> entity) {
        var file = SQLiteDatabaseFile.of(entity);
        return new TransactionTemplate(manager) {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                // Spring acquires the physical connection before invoking the callback.
                return select(file).call(() -> super.execute(action));
            }
        };
    }

    @Override
    public Connection getConnection() throws SQLException {
        if (cross.isBound()) return crossScope().acquire();
        var pool = pools.get(current());
        if (pool == null) throw new SQLException("SQLite file unavailable: " + current());
        return pool.getConnection();
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new java.sql.SQLFeatureNotSupportedException();
    }
}
