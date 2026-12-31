package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.dto.ClientAnalyseResult;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerRecordMapper;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerRecordServiceImpl;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ClientAnalyseOptimizationTest {
    @TempDir(cleanup = CleanupMode.NEVER)
    Path directory;

    private static class TestPeerRecordService extends PeerRecordServiceImpl {
        TestPeerRecordService(TransactionTemplate tx, PeerRecordMapper mapper) {
            super(tx);
            this.baseMapper = mapper;
        }
    }

    @Test
    void migrationAndQueryClientAnalyseWorkOnSqlite() throws Exception {
        var driver = new SQLiteDatabaseDriver(directory.toFile(), 1);
        var previousDriver = DatabaseDriverConfig.databaseDriver;
        DatabaseDriverConfig.databaseDriver = driver;
        try {
            var config = new DatabaseDriverConfig();
            var tx = config.transactionTemplate(config.transactionManager(driver));
            var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
            var mapper = new SqlSessionTemplate(factory).getMapper(PeerRecordMapper.class);
            var service = new TestPeerRecordService(tx, mapper);
            var jdbc = new JdbcTemplate(driver.getDataSource());

            jdbc.execute("""
                    CREATE TABLE peer_records (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        address TEXT NOT NULL,
                        port INTEGER NOT NULL,
                        torrent_id INTEGER NOT NULL,
                        downloader TEXT NOT NULL,
                        peer_id TEXT NULL,
                        client_name TEXT NULL,
                        uploaded INTEGER NOT NULL,
                        uploaded_offset INTEGER NOT NULL,
                        upload_speed INTEGER NOT NULL,
                        downloaded INTEGER NOT NULL,
                        downloaded_offset INTEGER NOT NULL,
                        download_speed INTEGER NOT NULL,
                        last_flags TEXT NULL,
                        first_time_seen INTEGER NOT NULL,
                        last_time_seen INTEGER NOT NULL,
                        peer_geoip TEXT NULL
                    )
                    """);
            jdbc.execute("CREATE INDEX idx_peer_records_client_analyse ON peer_records (downloader, uploaded, downloaded, first_time_seen, last_time_seen)");

            try (var stream = getClass().getClassLoader().getResourceAsStream("db/migration/sqlite/V1_9__optimize_client_analyse_index.sql")) {
                assertNotNull(stream);
                String sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                for (String stmt : sql.split(";")) {
                    String trimmed = stmt.trim();
                    if (!trimmed.isEmpty()) {
                        jdbc.execute(trimmed);
                    }
                }
            }

            OffsetDateTime t1 = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime t2 = OffsetDateTime.of(2026, 1, 2, 0, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime t3 = OffsetDateTime.of(2026, 1, 3, 0, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime t0 = OffsetDateTime.of(2025, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

            jdbc.update("""
                    INSERT INTO peer_records (address, port, torrent_id, downloader, peer_id, client_name,
                        uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed,
                        first_time_seen, last_time_seen)
                    VALUES ('1.2.3.4', 1000, 1, 'qb1', '-qB4600-', 'qBittorrent 4.6.0', 100, 100, 0, 200, 200, 0, ?, ?)
                    """, t1.toInstant().toEpochMilli(), t2.toInstant().toEpochMilli());
            jdbc.update("""
                    INSERT INTO peer_records (address, port, torrent_id, downloader, peer_id, client_name,
                        uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed,
                        first_time_seen, last_time_seen)
                    VALUES ('1.2.3.5', 1001, 2, 'qb1', '-qB4600-', 'qBittorrent 4.6.0', 50, 50, 0, 100, 100, 0, ?, ?)
                    """, t1.toInstant().toEpochMilli(), t2.toInstant().toEpochMilli());
            jdbc.update("""
                    INSERT INTO peer_records (address, port, torrent_id, downloader, peer_id, client_name,
                        uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed,
                        first_time_seen, last_time_seen)
                    VALUES ('5.6.7.8', 2000, 1, 'tr1', '-TR3000-', 'Transmission 3.0', 300, 300, 0, 400, 400, 0, ?, ?)
                    """, t2.toInstant().toEpochMilli(), t3.toInstant().toEpochMilli());
            jdbc.update("""
                    INSERT INTO peer_records (address, port, torrent_id, downloader, peer_id, client_name,
                        uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed,
                        first_time_seen, last_time_seen)
                    VALUES ('9.9.9.9', 3000, 1, 'qb1', '-ZERO00-', 'Zero', 0, 0, 0, 100, 100, 0, ?, ?)
                    """, t1.toInstant().toEpochMilli(), t2.toInstant().toEpochMilli());

            Page<ClientAnalyseResult> allPage = new Page<>(1, 10);
            var allRes = service.queryClientAnalyse(allPage, t1, t3, null, "uploaded DESC");
            assertEquals(2L, allRes.getTotal());
            assertEquals(2, allRes.getRecords().size());
            assertEquals(300L, allRes.getRecords().get(0).getUploaded());
            assertEquals(150L, allRes.getRecords().get(1).getUploaded());
            assertTrue(allPage.searchCount());

            Page<ClientAnalyseResult> filteredPage = new Page<>(1, 10);
            var filteredRes = service.queryClientAnalyse(filteredPage, t1, t3, "qb1", "uploaded DESC");
            assertEquals(1L, filteredRes.getTotal());
            assertEquals(1, filteredRes.getRecords().size());
            assertEquals(2L, filteredRes.getRecords().getFirst().getCount());
            assertTrue(filteredPage.searchCount());

            Page<ClientAnalyseResult> emptyPage = new Page<>(1, 10);
            var emptyRes = service.queryClientAnalyse(emptyPage, t0, t0.plusDays(1), null, "uploaded DESC");
            assertEquals(0L, emptyRes.getTotal());
            assertTrue(emptyRes.getRecords().isEmpty());
            assertTrue(emptyPage.searchCount());
        } finally {
            DatabaseDriverConfig.databaseDriver = previousDriver;
            driver.close();
        }
    }

    @Test
    void mysqlMigrationsApplySequentiallyOnH2() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:clientanalyse_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE peer_records (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    address VARCHAR(255) NOT NULL,
                    port INT NOT NULL,
                    torrent_id BIGINT NOT NULL,
                    downloader VARCHAR(255) NOT NULL,
                    peer_id VARCHAR(255) NULL,
                    client_name TEXT NULL,
                    uploaded BIGINT NOT NULL,
                    uploaded_offset BIGINT NOT NULL,
                    upload_speed BIGINT NOT NULL,
                    downloaded BIGINT NOT NULL,
                    downloaded_offset BIGINT NOT NULL,
                    download_speed BIGINT NOT NULL,
                    last_flags VARCHAR(255) NULL,
                    first_time_seen DATETIME NOT NULL,
                    last_time_seen DATETIME NOT NULL,
                    peer_geoip TEXT NULL
                )
                """);
        jdbc.execute("CREATE INDEX idx_peer_records_client_analyse ON peer_records (downloader, uploaded, downloaded, first_time_seen, last_time_seen)");

        for (String path : List.of(
                "db/migration/mysql/V1_8__add_client_analyse_index.sql",
                "db/migration/mysql/V1_9__add_client_analyse_all_index.sql",
                "db/migration/mysql/V1_10__drop_legacy_client_analyse_index.sql"
        )) {
            try (var stream = getClass().getClassLoader().getResourceAsStream(path)) {
                assertNotNull(stream, "Missing migration: " + path);
                String sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim();
                jdbc.execute(sql);
            }
        }
    }
}
