package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerRecordMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class MapperSqlBugFixTest {
    @TempDir
    Path directory;

    private void createPeerRecordsTable(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE peer_records (
                    id                INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    address           TEXT NOT NULL,
                    port              INTEGER NOT NULL,
                    torrent_id        INTEGER NOT NULL,
                    downloader        TEXT NOT NULL,
                    peer_id           TEXT NULL,
                    client_name       TEXT NULL,
                    uploaded          INTEGER NOT NULL,
                    uploaded_offset   INTEGER NOT NULL,
                    upload_speed      INTEGER NOT NULL,
                    downloaded        INTEGER NOT NULL,
                    downloaded_offset INTEGER NOT NULL,
                    download_speed    INTEGER NOT NULL,
                    last_flags        TEXT NULL,
                    first_time_seen   INTEGER NOT NULL,
                    last_time_seen    INTEGER NOT NULL,
                    peer_geoip        TEXT NULL
                )
                """);
    }

    @Test
    void sessionBetweenAndQueryClientAnalyseWorkOnSqlite() throws Exception {
        var driver = new SQLiteDatabaseDriver(directory.toFile(), 1);
        var previousDriver = DatabaseDriverConfig.databaseDriver;
        DatabaseDriverConfig.databaseDriver = driver;
        try {
            var config = new DatabaseDriverConfig();
            var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
            var mapper = new SqlSessionTemplate(factory).getMapper(PeerRecordMapper.class);
            var jdbc = new JdbcTemplate(driver.getDataSource());
            createPeerRecordsTable(jdbc);

            OffsetDateTime t1 = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime t2 = OffsetDateTime.of(2026, 1, 2, 0, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime t3 = OffsetDateTime.of(2026, 1, 3, 0, 0, 0, 0, ZoneOffset.UTC);

            jdbc.update("""
                    INSERT INTO peer_records (address, port, torrent_id, downloader, peer_id, client_name,
                        uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed,
                        last_flags, first_time_seen, last_time_seen, peer_geoip)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, "1.2.3.4", 12345, 1, "qb1", "-qB4600-", "qBittorrent 4.6.0",
                    100, 100, 10, 200, 200, 20, "", t1.toInstant().toEpochMilli(), t2.toInstant().toEpochMilli(), null);
            jdbc.update("""
                    INSERT INTO peer_records (address, port, torrent_id, downloader, peer_id, client_name,
                        uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed,
                        last_flags, first_time_seen, last_time_seen, peer_geoip)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, "1.2.3.4", 12346, 2, "qb1", "-qB4600-", "qBittorrent 4.6.0",
                    50, 50, 5, 100, 100, 10, "", t1.toInstant().toEpochMilli(), t2.toInstant().toEpochMilli(), null);
            jdbc.update("""
                    INSERT INTO peer_records (address, port, torrent_id, downloader, peer_id, client_name,
                        uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed,
                        last_flags, first_time_seen, last_time_seen, peer_geoip)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, "5.6.7.8", 23456, 1, "tr1", "-TR3000-", "Transmission 3.0",
                    300, 300, 30, 400, 400, 40, "", t2.toInstant().toEpochMilli(), t3.toInstant().toEpochMilli(), null);

            assertEquals(1L, mapper.sessionBetween("qb1", t1, t2));
            assertEquals(2L, mapper.sessionBetween(null, t1, t3));
            assertEquals(2L, mapper.sessionBetween("", t1, t3));
            assertEquals(2L, mapper.sessionBetween("%", t1, t3));
            assertEquals(1L, mapper.sessionBetween("tr1", t1, t3));

            var page = mapper.queryClientAnalyse(new Page<>(1, 10), t1, t3, null, "uploaded DESC");
            assertEquals(2L, page.getTotal());
            assertEquals(2, page.getRecords().size());
            var first = page.getRecords().getFirst();
            assertEquals("-TR3000-", first.getPeerId());
            assertEquals("Transmission 3.0", first.getClientName());
            assertEquals(300L, first.getUploaded());
            assertEquals(400L, first.getDownloaded());
            assertEquals(1L, first.getCount());

            var second = page.getRecords().get(1);
            assertEquals("-qB4600-", second.getPeerId());
            assertEquals("qBittorrent 4.6.0", second.getClientName());
            assertEquals(150L, second.getUploaded());
            assertEquals(300L, second.getDownloaded());
            assertEquals(2L, second.getCount());
        } finally {
            DatabaseDriverConfig.databaseDriver = previousDriver;
            driver.close();
        }
    }

    @Test
    void postgresTrafficJournalMapperContainsNoBackticks() throws Exception {
        try (var stream = getClass().getClassLoader().getResourceAsStream("mapper/postgres/TrafficJournalMapper.xml")) {
            assertNotNull(stream);
            String xml = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(xml.contains("`"), "PostgreSQL mapper XML must not contain MySQL backticks");
        }
    }
}
