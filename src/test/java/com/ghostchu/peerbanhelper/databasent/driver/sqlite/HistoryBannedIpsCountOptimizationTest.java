package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.dto.PeerBanCount;
import com.ghostchu.peerbanhelper.databasent.mapper.java.HistoryMapper;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.HistoryServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class HistoryBannedIpsCountOptimizationTest {
    @TempDir(cleanup = CleanupMode.NEVER)
    Path directory;

    private static class TestHistoryService extends HistoryServiceImpl {
        TestHistoryService(TransactionTemplate write, TransactionTemplate readOnly, HistoryMapper mapper) {
            super(write, readOnly);
            this.baseMapper = mapper;
        }
    }

    @Test
    void getBannedIpsUsesDistinctCountAndPaginatesCorrectly() throws Exception {
        var driver = new SQLiteDatabaseDriver(directory.toFile(), 1);
        var previousDriver = DatabaseDriverConfig.databaseDriver;
        DatabaseDriverConfig.databaseDriver = driver;
        try {
            var config = new DatabaseDriverConfig();
            var manager = config.transactionManager(driver);
            var write = config.transactionTemplate(manager);
            var readOnly = config.readOnlyTransactionTemplate(manager);
            var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
            var mapper = new SqlSessionTemplate(factory).getMapper(HistoryMapper.class);
            var service = new TestHistoryService(write, readOnly, mapper);

            var jdbc = new JdbcTemplate(driver.getDataSource());
            jdbc.execute("""
                    CREATE TABLE history (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        ban_at INTEGER NOT NULL,
                        unban_at INTEGER NOT NULL,
                        ip TEXT NOT NULL,
                        port INTEGER NOT NULL,
                        peer_id TEXT NULL,
                        peer_client_name TEXT NULL,
                        peer_uploaded INTEGER NULL,
                        peer_downloaded INTEGER NULL,
                        peer_progress REAL NOT NULL,
                        downloader_progress REAL NOT NULL,
                        torrent_id INTEGER NOT NULL,
                        module_name TEXT NOT NULL,
                        rule_name TEXT NOT NULL,
                        description TEXT NOT NULL,
                        flags TEXT NULL,
                        downloader TEXT NOT NULL,
                        structured_data TEXT NULL,
                        peer_geoip TEXT NULL
                    )
                    """);
            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (1, 2, '10.0.0.1', 1, 0, 0, 1, 'm', 'r', 'd', 'qb')");
            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (2, 3, '10.0.0.1', 2, 0, 0, 1, 'm', 'r', 'd', 'qb')");
            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (3, 4, '10.0.0.1', 3, 0, 0, 1, 'm', 'r', 'd', 'qb')");
            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (4, 5, '10.0.0.2', 4, 0, 0, 1, 'm', 'r', 'd', 'qb')");
            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (5, 6, '10.0.0.2', 5, 0, 0, 1, 'm', 'r', 'd', 'qb')");
            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (6, 7, '192.168.1.1', 6, 0, 0, 1, 'm', 'r', 'd', 'qb')");

            Page<PeerBanCount> page1 = new Page<>(1, 2);
            var res1 = service.getBannedIps(page1, null);
            assertEquals(3L, res1.getTotal());
            assertEquals(2, res1.getRecords().size());
            assertEquals("10.0.0.1", res1.getRecords().get(0).getPeerIp());
            assertEquals(3L, res1.getRecords().get(0).getCount());
            assertEquals("10.0.0.2", res1.getRecords().get(1).getPeerIp());
            assertEquals(2L, res1.getRecords().get(1).getCount());
            assertTrue(page1.searchCount());

            Page<PeerBanCount> page2 = new Page<>(2, 2);
            var res2 = service.getBannedIps(page2, null);
            assertEquals(3L, res2.getTotal());
            assertEquals(1, res2.getRecords().size());
            assertEquals("192.168.1.1", res2.getRecords().getFirst().getPeerIp());
            assertEquals(1L, res2.getRecords().getFirst().getCount());
            assertTrue(page2.searchCount());

            Page<PeerBanCount> filtered = new Page<>(1, 10);
            var resFiltered = service.getBannedIps(filtered, "10.0.");
            assertEquals(2L, resFiltered.getTotal());
            assertEquals(2, resFiltered.getRecords().size());
            assertTrue(filtered.searchCount());

            Page<PeerBanCount> empty = new Page<>(1, 10);
            var resEmpty = service.getBannedIps(empty, "203.0.113.");
            assertEquals(0L, resEmpty.getTotal());
            assertTrue(resEmpty.getRecords().isEmpty());
            assertTrue(empty.searchCount());
        } finally {
            DatabaseDriverConfig.databaseDriver = previousDriver;
            driver.close();
        }
    }
}
