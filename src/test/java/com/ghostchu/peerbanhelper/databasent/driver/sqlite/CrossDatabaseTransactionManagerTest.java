package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.DatabaseDriver;
import com.ghostchu.peerbanhelper.databasent.mapper.java.MetadataMapper;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PCBAddressMapper;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerRecordMapper;
import com.ghostchu.peerbanhelper.databasent.table.MetadataEntity;
import com.ghostchu.peerbanhelper.databasent.table.PeerRecordEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.ghostchu.peerbanhelper.databasent.driver.sqlite.SQLiteDatabaseFile.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CrossDatabaseTransactionManagerTest {
    @TempDir Path directory;

    @Test
    void singleDatabaseBackendUsesLocalTransaction() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:cross_db_test;MODE=MySQL");
        var driver = mock(DatabaseDriver.class);
        when(driver.getDataSource()).thenReturn(source);
        var cross = new CrossDatabaseTransactionManager(driver, new DataSourceTransactionManager(source));
        var jdbc = new JdbcTemplate(source);
        var pair = Set.of(MAIN, PEER_RECORDING);
        try (var keepAlive = source.getConnection()) {
            jdbc.execute("CREATE TABLE sample(id INT)");
            cross.execute(pair, _ -> jdbc.update("INSERT INTO sample VALUES (1)"));
            assertThrows(IllegalArgumentException.class, () -> cross.execute(pair, _ -> {
                jdbc.update("INSERT INTO sample VALUES (2)");
                throw new IllegalArgumentException("rollback");
            }));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM sample", Integer.class));
        }
    }

    @Test
    void sharedConnectionCommitsRollsBackAndEnforcesParticipants() throws Exception {
        var previous = DatabaseDriverConfig.databaseDriver;
        var driver = new SQLiteDatabaseDriver(directory);
        try {
            DatabaseDriverConfig.databaseDriver = driver;
            driver.initialize();
            var config = new DatabaseDriverConfig();
            var manager = new DataSourceTransactionManager(driver.getDataSource());
            var cross = new CrossDatabaseTransactionManager(driver, manager);
            var main = config.transactionTemplate(manager, driver);
            var peer = config.peerTransactionTemplate(manager, driver);
            var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
            var template = new SqlSessionTemplate(factory);
            var metadata = template.getMapper(MetadataMapper.class);
            var records = template.getMapper(PeerRecordMapper.class);
            var addresses = template.getMapper(PCBAddressMapper.class);
            var pair = Set.of(MAIN, PEER_RECORDING);
            var now = OffsetDateTime.now();
            var record = new PeerRecordEntity(null, InetAddress.getLoopbackAddress(), 42, 10L, "d", "id", "client",
                    1, 2, 3, 4, 5, 6, null, now, now, null);
            var count = cross.execute(pair, connection -> {
                assertFalse(connection.getAutoCommit());
                metadata.insert(new MetadataEntity("commit", "value"));
                peer.executeWithoutResult(_ -> records.upsert(record));
                try (var query = connection.createStatement();
                     var result = query.executeQuery("SELECT count(*) FROM main.metadata CROSS JOIN peer.peer_records")) {
                    assertTrue(result.next());
                    return result.getInt(1);
                }
            });
            assertEquals(1, count);
            assertEquals(1L, records.selectCount(null));
            var independent = new TransactionTemplate(manager);
            independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThrows(CannotCreateTransactionException.class, () -> cross.execute(pair, _ -> {
                metadata.deleteById("commit");
                records.delete(null);
                independent.executeWithoutResult(_ -> fail("Must not reuse the outer connection"));
                return null;
            }));
            assertEquals(1L, metadata.selectCount(null));
            assertEquals(1L, records.selectCount(null));
            assertThrows(DataAccessException.class, () -> cross.execute(pair, connection -> {
                metadata.deleteById("commit");
                records.delete(null);
                try (var sql = connection.createStatement()) {
                    return sql.execute("INSERT INTO missing_table VALUES (1)");
                }
            }));
            assertEquals(1L, metadata.selectCount(null));
            assertEquals(1L, records.selectCount(null));
            assertThrows(IllegalArgumentException.class, () -> cross.execute(pair, _ -> {
                metadata.deleteById("commit");
                records.delete(null);
                throw new IllegalArgumentException("rollback");
            }));
            assertEquals(1L, metadata.selectCount(null));
            assertEquals(1L, records.selectCount(null));
            assertThrows(UnexpectedRollbackException.class, () -> cross.execute(pair, _ -> {
                metadata.deleteById("commit");
                assertThrows(RuntimeException.class, () -> addresses.selectCount(null));
                return null;
            }));
            assertEquals(1L, metadata.selectCount(null));
            assertThrows(IllegalStateException.class, () -> main.executeWithoutResult(_ -> cross.execute(pair, _ -> fail())));
            assertThrows(RuntimeException.class, () -> main.executeWithoutResult(_ -> records.selectCount(null)));
            assertEquals(1L, records.selectCount(null));
        } finally {
            driver.close();
            DatabaseDriverConfig.databaseDriver = previous;
        }
    }

    @Test
    void overlappingSecondaryWritersSerializeWithoutReservingMain() throws Exception {
        var driver = new SQLiteDatabaseDriver(directory);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            driver.initialize();
            var jdbc = new JdbcTemplate(driver.getDataSource());
            var cross = new CrossDatabaseTransactionManager(driver, new DataSourceTransactionManager(driver.getDataSource()));
            var pair = Set.of(PROGRESS_CHEAT_BLOCKER, SESSION_ANALYSE);
            var second = cross.execute(pair, connection -> {
                jdbc.update("INSERT INTO pcb.pcb_address VALUES (5,'::1',42,'hash',0.1,NULL,1,2,3,4,5,'d',6,7,8)");
                jdbc.update("INSERT INTO session.peer_connection_metrics_track VALUES (9,1,'d',12,'::1',42,'id',NULL,NULL)");
                assertDoesNotThrow(() -> {
                    var main = workers.submit(() -> jdbc.update("INSERT INTO metadata VALUES ('other','writer')"));
                    assertEquals(1, main.get(5, TimeUnit.SECONDS));
                });
                return workers.submit(() -> cross.execute(pair, _ -> jdbc.queryForObject(
                        "SELECT count(*) FROM pcb.pcb_address CROSS JOIN session.peer_connection_metrics_track", Integer.class)));
            });
            assertEquals(1, second.get(5, TimeUnit.SECONDS));
        } finally {
            driver.close();
        }
    }
}
