package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.mapper.java.*;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.TorrentServiceImpl;
import com.ghostchu.peerbanhelper.databasent.table.PCBAddressEntity;
import com.ghostchu.peerbanhelper.databasent.table.PeerRecordEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.net.InetAddress;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.ghostchu.peerbanhelper.databasent.driver.sqlite.SQLiteDatabaseFile.*;
import static org.junit.jupiter.api.Assertions.*;

class SQLiteDatabaseManagerTest {
    @TempDir Path directory;

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void flywaySwitchDoesNotDisableTransferValidation() throws Exception {
        String key = "dbnt.flyway.validateOnMigrate";
        String previous = System.getProperty(key);
        try (var manager = new SQLiteDatabaseManager(directory)) {
            System.setProperty(key, "true");
            manager.initialize();
            manager.close();
            try (var peer = manager.open(PEER_RECORDING); var statement = peer.createStatement()) {
                statement.executeUpdate("UPDATE flyway_schema_history SET checksum=0 WHERE version='1'");
            }
            assertThrows(org.flywaydb.core.api.exception.FlywayValidateException.class, manager::initialize);
            System.setProperty(key, "false");
            manager.initialize();
            manager.close();
            try (var peer = manager.open(PEER_RECORDING); var statement = peer.createStatement()) {
                assertEquals(0, number(peer, "SELECT checksum FROM flyway_schema_history WHERE version='1'"));
                statement.executeUpdate("UPDATE pbh_transfer SET checksum='invalid'");
            }
            var failure = assertThrows(SQLException.class, manager::initialize);
            assertTrue(failure.getMessage().contains("transfer receipt"));
            try (var peer = manager.open(PEER_RECORDING); var statement = peer.createStatement()) {
                statement.executeUpdate("UPDATE pbh_transfer SET pair_id='invalid'");
            }
            failure = assertThrows(SQLException.class, manager::initialize);
            assertTrue(failure.getMessage().contains("another database"));
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
    }

    @Test
    void movesOldRowsAndRebuildsOnlyTheMissingPeerFile() throws Exception {
        try (var manager = new SQLiteDatabaseManager(directory.resolve("old data"))) {
            manager.migrate(MAIN, "1.2", true);
            try (var connection = manager.open(MAIN); var sql = connection.createStatement()) {
                sql.execute("INSERT INTO pcb_address VALUES (5,'::1',42,'hash',0.1,NULL,1,2,3,4,5,'d',6,7,8)");
                sql.execute("INSERT INTO pcb_range VALUES (6,'::/64','hash',0.1,NULL,1,2,3,4,5,'d',6,7,8)");
                sql.execute("INSERT INTO torrents VALUES (12,'hash','name',1,NULL)");
                sql.execute("INSERT INTO peer_records VALUES (7,'::1',42,12,'d',NULL,NULL,1,2,3,4,5,6,NULL,7,8,NULL)");
                sql.execute("INSERT INTO peer_connection_metrics VALUES (8,1,'d',2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18)");
                sql.execute("INSERT INTO peer_connection_metrics_track VALUES (9,1,'d',12,'::1',42,'id',NULL,NULL)");
                sql.execute("UPDATE sqlite_sequence SET seq=100 WHERE name='peer_records'");
            }
            manager.initialize();
            try (var backups = Files.newDirectoryStream(manager.path(MAIN).getParent(), "pre-split-*.db.bak");
                 var backup = java.sql.DriverManager.getConnection("jdbc:sqlite:" + backups.iterator().next())) {
                assertEquals(7, number(backup, "SELECT id FROM peer_records"));
                assertFalse(SQLiteFileTransfer.hasTable(backup, "pbh_file_split_state"));
            }
            try (var main = manager.open(MAIN); var pcb = manager.open(PROGRESS_CHEAT_BLOCKER);
                 var peer = manager.open(PEER_RECORDING); var session = manager.open(SESSION_ANALYSE)) {
                assertTrue(SQLiteFileTransfer.hasTable(main, "traffic_journal_v3"));
                assertFalse(SQLiteFileTransfer.hasTable(main, "peer_records"));
                assertEquals(5, number(pcb, "SELECT id FROM pcb_address WHERE last_report_uploaded IS NULL"));
                assertEquals(6, number(pcb, "SELECT id FROM pcb_range WHERE ip_range='::/64'"));
                assertEquals(7, number(peer, "SELECT id FROM peer_records"));
                assertEquals(100, number(peer, "SELECT seq FROM sqlite_sequence WHERE name='peer_records'"));
                assertEquals(8, number(session, "SELECT id FROM peer_connection_metrics"));
                assertEquals(9, number(session, "SELECT id FROM peer_connection_metrics_track"));
            }
            var main = new JdbcTemplate(manager.dataSource());
            assertEquals(1, main.queryForObject("SELECT count(*) FROM torrents JOIN peer_records ON torrents.id=peer_records.torrent_id", Integer.class));
            assertThrows(Exception.class, () -> main.update("DELETE FROM peer.peer_records"));
        }
        try (var manager = new SQLiteDatabaseManager(directory.resolve("old data"))) {
            manager.initialize();
            assertEquals(1, new JdbcTemplate(manager.dataSource()).queryForObject("SELECT count(*) FROM peer_records", Integer.class));
            manager.close();
            Files.move(manager.path(PEER_RECORDING), directory.resolve("saved.db"));
            manager.initialize();
            var main = new JdbcTemplate(manager.dataSource());
            assertEquals(0, main.queryForObject("SELECT count(*) FROM peer_records", Integer.class));
            assertEquals(12, main.queryForObject("SELECT id FROM torrents", Integer.class));
            try (var pcb = manager.open(PROGRESS_CHEAT_BLOCKER); var peer = manager.open(PEER_RECORDING);
                 var session = manager.open(SESSION_ANALYSE); var sql = peer.createStatement()) {
                assertEquals(5, number(pcb, "SELECT id FROM pcb_address"));
                assertEquals(9, number(session, "SELECT id FROM peer_connection_metrics_track"));
                sql.execute("INSERT INTO peer_records VALUES (10,'::1',42,12,'d',NULL,NULL,1,2,3,4,5,6,NULL,7,8,NULL)");
            }
            manager.close();
            manager.initialize();
            assertEquals(10, main.queryForObject("SELECT id FROM peer_records", Integer.class));
        }
    }

    @Test
    void rebuildsMultipleFilesAndPreservesOrphanJournals() throws Exception {
        try (var manager = new SQLiteDatabaseManager(directory)) {
            manager.initialize();
            manager.close();
            Files.delete(manager.path(PROGRESS_CHEAT_BLOCKER));
            Files.delete(manager.path(SESSION_ANALYSE));
            var wal = directory.resolve(SESSION_ANALYSE.filename + "-wal");
            Files.writeString(wal, "old journal");
            manager.initialize();
            try (var pcb = manager.open(PROGRESS_CHEAT_BLOCKER); var session = manager.open(SESSION_ANALYSE)) {
                assertEquals(0, number(pcb, "SELECT count(*) FROM pcb_address"));
                assertEquals(0, number(pcb, "SELECT count(*) FROM pcb_range"));
                assertEquals(0, number(session, "SELECT count(*) FROM peer_connection_metrics"));
                assertEquals(0, number(session, "SELECT count(*) FROM peer_connection_metrics_track"));
            }
            try (var archives = Files.newDirectoryStream(directory, SESSION_ANALYSE.filename + ".rebuild-*")) {
                assertEquals("old journal", Files.readString(archives.iterator().next().resolve("old-" + wal.getFileName())));
            }
            manager.close();
            Files.delete(manager.path(MAIN));
            assertThrows(java.io.IOException.class, manager::initialize);
            assertFalse(Files.exists(manager.path(MAIN)));
        }
    }

    @Test
    void neverOverwritesAnExistingInvalidFile() throws Exception {
        try (var manager = new SQLiteDatabaseManager(directory)) {
            manager.initialize();
            manager.close();
            var file = manager.path(SESSION_ANALYSE);
            Files.writeString(file, "invalid database");
            assertThrows(SQLException.class, manager::initialize);
            assertEquals("invalid database", Files.readString(file));
        }
    }

    @Test
    void resumesAfterTargetCommitAndRejectsWrongPair() throws Exception {
        try (var manager = new SQLiteDatabaseManager(directory)) {
            manager.migrate(MAIN, "1.8", true);
            try (var connection = manager.open(MAIN); var sql = connection.createStatement()) {
                sql.execute("INSERT INTO peer_records VALUES (7,'::1',42,12,'d',NULL,NULL,1,2,3,4,5,6,NULL,7,8,NULL)");
                sql.execute("""
                        CREATE TRIGGER interrupt_cutover BEFORE UPDATE ON pbh_file_split_state
                        WHEN NEW.file_name='peerbanhelper-peer.db' AND NEW.state='complete'
                        BEGIN SELECT RAISE(ABORT, 'interrupt'); END
                        """);
            }
            assertThrows(SQLException.class, manager::initialize);
            try (var main = manager.open(MAIN); var target = manager.open(PEER_RECORDING);
                 var statement = main.createStatement()) {
                assertEquals(7, number(main, "SELECT id FROM peer_records"));
                assertEquals(7, number(target, "SELECT id FROM peer_records"));
                statement.execute("DROP TRIGGER interrupt_cutover");
            }
            manager.initialize();
            manager.close();
            try (var target = manager.open(PEER_RECORDING); var statement = target.createStatement()) {
                assertEquals(1, number(target, "SELECT count(*) FROM peer_records"));
                statement.execute("UPDATE pbh_transfer SET pair_id='wrong'");
            }
            assertThrows(SQLException.class, manager::initialize);
        }
    }

    @Test
    void routesMyBatisAndCommitsWhileMainWriterIsHeld() throws Exception {
        var previous = DatabaseDriverConfig.databaseDriver;
        var driver = new SQLiteDatabaseDriver(directory);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            DatabaseDriverConfig.databaseDriver = driver;
            assertTrue(driver.probe());
            assertFalse(Files.exists(directory.resolve(MAIN.filename)));
            driver.initialize();
            var config = new DatabaseDriverConfig();
            var source = driver.getDataSource();
            var manager = new DataSourceTransactionManager(source);
            var main = config.transactionTemplate(manager, driver);
            var pcb = config.pcbTransactionTemplate(manager, driver);
            var session = config.sessionTransactionTemplate(manager, driver);
            var peer = config.peerTransactionTemplate(manager, driver);
            var jdbc = new JdbcTemplate(source);
            var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
            var template = new SqlSessionTemplate(factory);
            var records = template.getMapper(PeerRecordMapper.class);
            var addresses = template.getMapper(PCBAddressMapper.class);
            var metrics = template.getMapper(PeerConnectionMetricsMapper.class);
            assertEquals(0L, addresses.selectCount(null));
            assertEquals(0L, metrics.selectCount(null));
            assertEquals(0L, records.selectCount(null));
            assertEquals(0L, template.getMapper(PCBRangeMapper.class).selectCount(null));
            assertEquals(0L, template.getMapper(PeerConnectionMetricsTrackMapper.class).selectCount(null));
            main.executeWithoutResult(_ -> {
                jdbc.update("INSERT INTO metadata VALUES ('a','b')");
                // Each worker reaches the barrier with an uncommitted write on its own file.
                var writers = new CyclicBarrier(3);
                var first = workers.submit(() -> pcb.execute(_ -> holdWriter(jdbc, "pcb_address", writers)));
                var second = workers.submit(() -> session.execute(_ -> holdWriter(jdbc, "peer_connection_metrics", writers)));
                var third = workers.submit(() -> peer.execute(_ -> holdWriter(jdbc, "peer_records", writers)));
                assertDoesNotThrow(() -> {
                    assertEquals(0, first.get(5, TimeUnit.SECONDS));
                    assertEquals(0, second.get(5, TimeUnit.SECONDS));
                    assertEquals(0, third.get(5, TimeUnit.SECONDS));
                });
            });
            assertThrows(RuntimeException.class, () -> main.executeWithoutResult(_ -> {
                jdbc.update("INSERT INTO metadata VALUES ('rollback','x')");
                addresses.selectCount(null);
            }));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM metadata", Integer.class));
            assertEquals(0L, peer.<Long>execute(_ -> records.selectCount(null)));
            var now = OffsetDateTime.now();
            var ip = InetAddress.getByName("127.0.0.1");
            var address = new PCBAddressEntity(null, ip, 42, "hash", 0.5, 1, 2, 3, 4, now, now, "d", now, now, 5);
            var record = new PeerRecordEntity(null, ip, 42, 10L, "d", "id", "client", 1, 2, 3, 4, 5, 6, null, now, now, null);
            peer.executeWithoutResult(_ -> records.upsert(record));
            assertEquals(1L, records.selectCount(null));
            assertEquals(1L, records.sessionBetween("d", now.minusSeconds(1), now.plusSeconds(1)));
            jdbc.update("INSERT INTO torrents VALUES (10,'one','one',1,NULL),(11,'two','two',2,NULL)");
            var torrents = new TorrentServiceImpl(main) {{
                baseMapper = template.getMapper(TorrentMapper.class);
            }};
            var sorted = torrents.search(new Page<>(1, 1), null, null, "peerCount", false);
            assertEquals(2, sorted.getTotal());
            assertEquals(10L, sorted.getRecords().getFirst().getId());
            pcb.executeWithoutResult(_ -> {
                addresses.upsert(address);
                var write = workers.submit(() -> main.execute(_ -> jdbc.update("INSERT INTO metadata VALUES ('another','value')")));
                assertDoesNotThrow(() -> { assertEquals(1, write.get(5, TimeUnit.SECONDS)); });
            });
            assertEquals(1L, addresses.selectCount(null));
            assertThrows(IllegalStateException.class, () -> pcb.executeWithoutResult(_ -> main.executeWithoutResult(_ -> fail())));
            assertEquals(1L, addresses.selectCount(null));
        } finally {
            driver.close();
            DatabaseDriverConfig.databaseDriver = previous;
        }
    }

    private static int holdWriter(JdbcTemplate jdbc, String table, CyclicBarrier writers) {
        int count = jdbc.update("DELETE FROM " + table);
        assertDoesNotThrow(() -> { writers.await(4, TimeUnit.SECONDS); });
        return count;
    }

    private static long number(Connection connection, String sql) throws SQLException {
        try (var query = connection.createStatement(); var result = query.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getLong(1);
        }
    }
}
