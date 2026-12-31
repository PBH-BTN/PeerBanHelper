package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.DatabaseType;
import com.ghostchu.peerbanhelper.databasent.driver.AbstractDatabaseDriver;
import com.ghostchu.peerbanhelper.databasent.mapper.java.HistoryMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class MySqlCountFieldOptimizationTest {
    @Test
    void countFieldWorksOnH2MysqlMode() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:countfield_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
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
            var jdbc = new JdbcTemplate(ds);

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

            jdbc.update("INSERT INTO torrents (info_hash, name, size, private_torrent) VALUES ('hash1', 'Torrent A', 1000, 0)");
            jdbc.update("INSERT INTO torrents (info_hash, name, size, private_torrent) VALUES ('hash2', 'Torrent B', 2000, 0)");
            Long t1 = jdbc.queryForObject("SELECT id FROM torrents WHERE info_hash = 'hash1'", Long.class);
            Long t2 = jdbc.queryForObject("SELECT id FROM torrents WHERE info_hash = 'hash2'", Long.class);

            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_id, peer_client_name, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, '1.1.1.1', 1000, '-qB4600-aaaa', 'qBittorrent', 0.5, 0.5, ?, 'modA', 'r', 'd', 'qb1')", t1);
            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_id, peer_client_name, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, '1.1.1.2', 1001, '-qB4600-bbbb', 'qBittorrent', 0.5, 0.5, ?, 'modA', 'r', 'd', 'qb1')", t1);
            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_id, peer_client_name, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, '1.1.1.3', 1002, '-TR3000-cccc', 'Transmission', 0.5, 0.5, ?, 'modB', 'r', 'd', 'tr1')", t2);
            jdbc.update("INSERT INTO history (ban_at, unban_at, ip, port, peer_id, peer_client_name, peer_progress, downloader_progress, torrent_id, module_name, rule_name, description, downloader) VALUES (CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, '1.1.1.4', 1003, '', 'EmptyPeer', 0.5, 0.5, ?, 'modB', 'r', 'd', 'tr1')", t2);

            var byModule = mapper.countField("h.module_name", 0.0, null, null);
            assertEquals(2, byModule.size());
            var moduleMap = byModule.stream().collect(Collectors.toMap(r -> r.getData(), r -> r));
            assertEquals(2L, moduleMap.get("modA").getCount());
            assertEquals(0.5, moduleMap.get("modA").getPercent(), 1e-6);
            assertEquals(2L, moduleMap.get("modB").getCount());
            assertEquals(0.5, moduleMap.get("modB").getPercent(), 1e-6);

            var byTorrent = mapper.countField("t.name", 0.0, null, null);
            assertEquals(2, byTorrent.size());
            var torrentMap = byTorrent.stream().collect(Collectors.toMap(r -> r.getData(), r -> r));
            assertEquals(2L, torrentMap.get("Torrent A").getCount());
            assertEquals(2L, torrentMap.get("Torrent B").getCount());

            var byPeerId = mapper.countField("h.peer_id", 0.0, null, 8);
            assertEquals(2, byPeerId.size());
            assertEquals("-qB4600-", byPeerId.get(0).getData());
            assertEquals(2L, byPeerId.get(0).getCount());
            assertEquals(2.0 / 3.0, byPeerId.get(0).getPercent(), 1e-6);

            var byDownloader = mapper.countField("h.module_name", 0.0, "qb1", null);
            assertEquals(1, byDownloader.size());
            assertEquals("modA", byDownloader.getFirst().getData());
            assertEquals(1.0, byDownloader.getFirst().getPercent(), 1e-6);

            var byPercent = mapper.countField("h.module_name", 0.6, null, null);
            assertTrue(byPercent.isEmpty());

            var empty = mapper.countField("h.module_name", 0.0, "missing", null);
            assertTrue(empty.isEmpty());
        } finally {
            DatabaseDriverConfig.databaseDriver = previousDriver;
            driver.close();
        }
    }
}
