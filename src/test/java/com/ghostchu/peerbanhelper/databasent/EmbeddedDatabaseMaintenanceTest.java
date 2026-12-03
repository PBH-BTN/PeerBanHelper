package com.ghostchu.peerbanhelper.databasent;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.databasent.driver.h2.H2DatabaseDriver;
import com.ghostchu.peerbanhelper.databasent.driver.sqlite.SQLiteDatabaseDriver;
import com.ghostchu.peerbanhelper.util.CommonUtil;
import org.bspfsystems.yamlconfiguration.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.DriverManager;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmbeddedDatabaseMaintenanceTest {
    @TempDir
    Path directory;

    @Test
    void h2ReleasesLegacyStoreOnlyAfterLastPoolCloses() throws Exception {
        Path store = Files.createDirectory(directory.resolve("persist")).resolve("peerbanhelper-nt");
        String url = "jdbc:h2:" + store;
        try (var connection = DriverManager.getConnection(url + ";DB_CLOSE_DELAY=-1");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE sample(id INT PRIMARY KEY)");
            statement.execute("INSERT INTO sample VALUES(42)");
            statement.execute("SHUTDOWN");
        }
        try (var main = mockStatic(Main.class)) {
            main.when(Main::getDataDirectory).thenReturn(directory.toFile());
            var owner = new H2DatabaseDriver(new MemoryConfiguration());
            try (var connection = owner.getDataSource().getConnection()) {
                var probe = new H2DatabaseDriver(new MemoryConfiguration());
                try (var probeConnection = probe.getDataSource().getConnection()) {
                    assertTrue(probeConnection.isValid(1));
                } finally {
                    probe.close();
                }
                try (var statement = connection.createStatement();
                     var result = statement.executeQuery("SELECT id FROM sample")) {
                    assertTrue(result.next());
                    assertEquals(42, result.getInt(1));
                }
            } finally {
                owner.close();
            }
            try (var channel = FileChannel.open(Path.of(store + ".mv.db"), StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
                assertNotNull(lock);
            }
        }
    }

    @Test
    void sqliteChecksDueSpaceAndOptimizesEvenWhenVacuumIsDisabled() throws Exception {
        try (var main = mockStatic(Main.class)) {
            main.when(Main::getDataDirectory).thenReturn(directory.toFile());
            var setup = new SQLiteDatabaseDriver(new MemoryConfiguration());
            try (var connection = setup.getDataSource().getConnection();
                 var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE sample(id INTEGER PRIMARY KEY, name TEXT)");
                statement.execute("CREATE INDEX sample_name ON sample(name)");
                statement.execute("INSERT INTO sample(name) VALUES ('keep')");
                statement.execute("CREATE TABLE discarded(payload BLOB)");
                statement.execute("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<17) "
                        + "INSERT INTO discarded SELECT zeroblob(4194304) FROM n");
                statement.execute("DROP TABLE discarded");
            } finally {
                setup.close();
            }

            Path database = directory.resolve("persist/peerbanhelper-nt.db");
            Path marker = database.resolveSibling("peerbanhelper-nt.db.maintenance");
            long originalSize = Files.size(database);
            runSQLiteMaintenance(0);
            assertFalse(Files.exists(marker));
            assertEquals(originalSize, Files.size(database));
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                 var statement = connection.createStatement();
                 var result = statement.executeQuery("SELECT stat FROM sqlite_stat1 WHERE idx='sample_name'")) {
                assertTrue(result.next());
            }

            String recentCheck = Long.toString(System.currentTimeMillis());
            Files.writeString(marker, recentCheck);
            runSQLiteMaintenance(60);
            assertEquals(recentCheck, Files.readString(marker));
            assertEquals(originalSize, Files.size(database));

            Files.writeString(marker, "incomplete");
            runSQLiteMaintenance(60);
            assertTrue(Long.parseLong(Files.readString(marker)) > 0);
            assertTrue(originalSize - Files.size(database) >= 64L * 1024 * 1024);
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                 var statement = connection.createStatement();
                 var result = statement.executeQuery("SELECT name FROM sample")) {
                assertTrue(result.next());
                assertEquals("keep", result.getString(1));
            }
        }
    }

    @Test
    void sqliteOptimizesNewIndexesDailyAndCancelsOnClose() throws Exception {
        try (var main = mockStatic(Main.class); var common = mockStatic(CommonUtil.class)) {
            main.when(Main::getDataDirectory).thenReturn(directory.toFile());
            var scheduler = mock(ScheduledExecutorService.class);
            common.when(CommonUtil::getBgCleanupScheduler).thenReturn(scheduler);
            var task = mock(ScheduledFuture.class);
            var daily = ArgumentCaptor.forClass(Runnable.class);
            doReturn(task).when(scheduler).scheduleWithFixedDelay(any(Runnable.class), eq(1L), eq(1L), eq(TimeUnit.DAYS));

            var driver = new SQLiteDatabaseDriver(new MemoryConfiguration());
            try {
                driver.startMaintenance(60);
                driver.startMaintenance(60);
                verify(scheduler).scheduleWithFixedDelay(daily.capture(), eq(1L), eq(1L), eq(TimeUnit.DAYS));
                assertTrue(Files.exists(directory.resolve("persist/peerbanhelper-nt.db.maintenance")));
                try (var connection = driver.getDataSource().getConnection();
                     var statement = connection.createStatement()) {
                    statement.execute("CREATE TABLE recent(name TEXT)");
                    statement.execute("CREATE INDEX recent_name ON recent(name)");
                    statement.execute("INSERT INTO recent VALUES ('new')");
                }
                daily.getValue().run();
                try (var connection = driver.getDataSource().getConnection();
                     var statement = connection.createStatement();
                     var result = statement.executeQuery("SELECT stat FROM sqlite_stat1 WHERE idx='recent_name'")) {
                    assertTrue(result.next());
                }
            } finally {
                driver.close();
            }
            verify(task).cancel(false);
        }
    }

    private void runSQLiteMaintenance(int days) throws Exception {
        var driver = new SQLiteDatabaseDriver(new MemoryConfiguration());
        try {
            driver.startMaintenance(days);
        } finally {
            driver.close();
        }
    }
}
