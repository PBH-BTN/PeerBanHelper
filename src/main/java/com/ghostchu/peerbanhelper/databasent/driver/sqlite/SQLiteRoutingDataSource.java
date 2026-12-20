package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

public final class SQLiteRoutingDataSource extends AbstractDataSource {
    private final ScopedValue<SQLiteDatabaseFile> route = ScopedValue.newInstance();
    private final Map<SQLiteDatabaseFile, ? extends DataSource> pools;

    SQLiteRoutingDataSource(Map<SQLiteDatabaseFile, ? extends DataSource> pools) {
        this.pools = pools;
    }

    private SQLiteDatabaseFile current() {
        return route.orElse(SQLiteDatabaseFile.MAIN);
    }

    void checkRoute(SQLiteDatabaseFile file) {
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
        var pool = pools.get(current());
        if (pool == null) throw new SQLException("SQLite file unavailable: " + current());
        return pool.getConnection();
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new java.sql.SQLFeatureNotSupportedException();
    }
}
