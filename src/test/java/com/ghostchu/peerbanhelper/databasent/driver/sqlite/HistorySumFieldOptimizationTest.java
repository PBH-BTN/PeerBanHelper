package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.DatabaseType;
import com.ghostchu.peerbanhelper.databasent.driver.AbstractDatabaseDriver;
import com.ghostchu.peerbanhelper.databasent.mapper.java.HistoryMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class HistorySumFieldOptimizationTest {
    @TempDir(cleanup = CleanupMode.NEVER)
    Path directory;

    private void seedSqlite(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE torrents (id INTEGER PRIMARY KEY AUTOINCREMENT, info_hash TEXT NOT NULL, name TEXT NOT NULL, size INTEGER NOT NULL, private_torrent INTEGER NULL)");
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
        // Intentionally insert history rows without matching torrents to verify no unconditional JOIN is required
        jdbc.update("INSERT INTO torrents (id, info_hash, name, size, private_torrent) VALUES (1, 'h1', 'T1', 500, 0)");
        jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_uploaded, peer_downloaded, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (1, 2, '1.1.1.1', 1000, 100, 50, 0.5, 0.5, 999, 'm', 'r', 'd', 'qb1')");
        jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_uploaded, peer_downloaded, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (1, 2, '1.1.1.2', 1001, 100, 50, 0.5, 0.5, 999, 'm', 'r', 'd', 'qb1')");
        jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_uploaded, peer_downloaded, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (1, 2, '1.1.1.3', 1002, 200, 10, 0.5, 0.5, 999, 'm', 'r', 'd', 'tr1')");
        jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_uploaded, peer_downloaded, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (1, 2, '1.1.1.4', 1003, NULL, NULL, 0.5, 0.5, 999, 'm', 'r', 'd', 'qb1')");
    }

    private void seedH2(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE torrents (id BIGINT AUTO_INCREMENT PRIMARY KEY, info_hash VARCHAR(255) NOT NULL, name VARCHAR(255) NOT NULL, size BIGINT NOT NULL, private_torrent TINYINT NULL)");
        jdbc.execute("""
                CREATE TABLE history (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    ban_at DATETIME NOT NULL,
                    unban_at DATETIME NOT NULL,
                    ip VARCHAR(255) NOT NULL,
                    port INT NOT NULL,
                    peer_id VARCHAR(255) NULL,
                    peer_client_name TEXT NULL,
                    peer_uploaded BIGINT NULL,
                    peer_downloaded BIGINT NULL,
                    peer_progress DOUBLE NOT NULL,
                    downloader_progress DOUBLE NOT NULL,
                    torrent_id BIGINT NOT NULL,
                    module_name VARCHAR(255) NOT NULL,
                    rule_name VARCHAR(255) NOT NULL,
                    description TEXT NOT NULL,
                    flags VARCHAR(255) NULL,
                    downloader VARCHAR(255) NOT NULL,
                    structured_data TEXT NULL,
                    peer_geoip TEXT NULL
                )
                """);
        jdbc.update("INSERT INTO torrents (id, info_hash, name, size, private_torrent) VALUES (1, 'h1', 'T1', 500, 0)");
        jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_uploaded, peer_downloaded, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, '1.1.1.1', 1000, 100, 50, 0.5, 0.5, 999, 'm', 'r', 'd', 'qb1')");
        jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_uploaded, peer_downloaded, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, '1.1.1.2', 1001, 100, 50, 0.5, 0.5, 999, 'm', 'r', 'd', 'qb1')");
        jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_uploaded, peer_downloaded, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, '1.1.1.3', 1002, 200, 10, 0.5, 0.5, 999, 'm', 'r', 'd', 'tr1')");
        jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_uploaded, peer_downloaded, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, '1.1.1.4', 1003, NULL, NULL, 0.5, 0.5, 999, 'm', 'r', 'd', 'qb1')");
    }

    private void assertSumFieldBehavior(HistoryMapper mapper) {
        var all = mapper.sumField("h.peer_uploaded", 0.0, null, null);
        assertEquals(2, all.size());
        var byData = all.stream().collect(java.util.stream.Collectors.toMap(
                com.ghostchu.peerbanhelper.databasent.dto.UniversalFieldNumResult::getData,
                dto -> dto
        ));
        assertNotNull(byData.get("100"));
        assertEquals(200L, byData.get("100").getCount());
        assertEquals(0.5, byData.get("100").getPercent(), 1e-6);
        assertNotNull(byData.get("200"));
        assertEquals(200L, byData.get("200").getCount());
        assertEquals(0.5, byData.get("200").getPercent(), 1e-6);

        var filteredDownloader = mapper.sumField("h.peer_uploaded", 0.0, "qb1", null);
        assertEquals(1, filteredDownloader.size());
        assertEquals(200L, filteredDownloader.getFirst().getCount());
        assertEquals(1.0, filteredDownloader.getFirst().getPercent(), 1e-6);

        var filteredPercent = mapper.sumField("h.peer_uploaded", 0.6, null, null);
        assertTrue(filteredPercent.isEmpty());

        var emptyDownloader = mapper.sumField("h.peer_uploaded", 0.0, "missing", null);
        assertTrue(emptyDownloader.isEmpty());

        var substr = mapper.sumField("h.peer_uploaded", 0.0, null, 2);
        assertEquals(2, substr.size());

        var torrentSize = mapper.sumField("t.size", 0.0, null, null);
        assertTrue(torrentSize.isEmpty());
    }

    @Test
    void sumFieldWorksOnSqlite() throws Exception {
        var driver = new SQLiteDatabaseDriver(directory.toFile(), 1);
        var previousDriver = DatabaseDriverConfig.databaseDriver;
        DatabaseDriverConfig.databaseDriver = driver;
        try {
            var config = new DatabaseDriverConfig();
            var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
            var mapper = new SqlSessionTemplate(factory).getMapper(HistoryMapper.class);
            seedSqlite(new JdbcTemplate(driver.getDataSource()));
            assertSumFieldBehavior(mapper);
        } finally {
            DatabaseDriverConfig.databaseDriver = previousDriver;
            driver.close();
        }
    }

    @Test
    void sumFieldWorksOnH2MysqlMode() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:sumfield_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var driver = new AbstractDatabaseDriver() {
            @Override
            public @NotNull DatabaseType getType() {
                return DatabaseType.H2;
            }

            @Override
            public @NotNull DataSource createDataSource() {
                return ds;
            }
        };
        var previousDriver = DatabaseDriverConfig.databaseDriver;
        DatabaseDriverConfig.databaseDriver = driver;
        try {
            var config = new DatabaseDriverConfig();
            var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
            var mapper = new SqlSessionTemplate(factory).getMapper(HistoryMapper.class);
            seedH2(new JdbcTemplate(ds));
            assertSumFieldBehavior(mapper);
        } finally {
            DatabaseDriverConfig.databaseDriver = previousDriver;
            driver.close();
        }
    }
}
