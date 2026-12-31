package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerRecordMapper;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerRecordServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class PeerRecordSummaryOptimizationTest {
    @TempDir(cleanup = CleanupMode.NEVER)
    Path directory;

    private static class TestPeerRecordService extends PeerRecordServiceImpl {
        TestPeerRecordService(TransactionTemplate tx, PeerRecordMapper mapper) {
            super(tx);
            this.baseMapper = mapper;
        }
    }

    @Test
    void queryAddressSummaryMatchesLegacyMethods() throws Exception {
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

            OffsetDateTime t1 = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime t2 = OffsetDateTime.of(2026, 1, 2, 0, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime t3 = OffsetDateTime.of(2026, 1, 3, 0, 0, 0, 0, ZoneOffset.UTC);

            jdbc.update("""
                    INSERT INTO peer_records (address, port, torrent_id, downloader, uploaded, uploaded_offset,
                        upload_speed, downloaded, downloaded_offset, download_speed, first_time_seen, last_time_seen)
                    VALUES ('1.2.3.4', 1000, 1, 'qb1', 100, 100, 0, 200, 200, 0, ?, ?)
                    """, t1.toInstant().toEpochMilli(), t2.toInstant().toEpochMilli());
            jdbc.update("""
                    INSERT INTO peer_records (address, port, torrent_id, downloader, uploaded, uploaded_offset,
                        upload_speed, downloaded, downloaded_offset, download_speed, first_time_seen, last_time_seen)
                    VALUES ('1.2.3.4', 1001, 2, 'qb1', 250, 250, 0, 50, 50, 0, ?, ?)
                    """, t2.toInstant().toEpochMilli(), t3.toInstant().toEpochMilli());

            InetAddress existing = InetAddress.getByName("1.2.3.4");
            var summary = service.queryAddressSummary(existing);
            assertEquals(service.countRecordsByIp(existing), summary.getRecordCount());
            assertEquals(service.queryAddressTotalTraffic(existing).getTotalUploaded(), summary.getTotalUploaded());
            assertEquals(service.queryAddressTotalTraffic(existing).getTotalDownloaded(), summary.getTotalDownloaded());
            assertEquals(service.queryAddressTimeSeen(existing).getFirstTimeSeen().toInstant(), summary.getFirstTimeSeen().toInstant());
            assertEquals(service.queryAddressTimeSeen(existing).getLastTimeSeen().toInstant(), summary.getLastTimeSeen().toInstant());

            InetAddress missing = InetAddress.getByName("9.9.9.9");
            var missingSummary = service.queryAddressSummary(missing);
            assertEquals(0L, missingSummary.getRecordCount());
            assertEquals(-1L, missingSummary.getTotalUploaded());
            assertEquals(-1L, missingSummary.getTotalDownloaded());
            assertEquals(service.queryAddressTimeSeen(missing).getFirstTimeSeen(), missingSummary.getFirstTimeSeen());
            assertEquals(service.queryAddressTimeSeen(missing).getLastTimeSeen(), missingSummary.getLastTimeSeen());
        } finally {
            DatabaseDriverConfig.databaseDriver = previousDriver;
            driver.close();
        }
    }
}
