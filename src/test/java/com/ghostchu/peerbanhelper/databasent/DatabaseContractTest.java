package com.ghostchu.peerbanhelper.databasent;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.alert.AlertLevel;
import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.driver.AbstractDatabaseDriver;
import com.ghostchu.peerbanhelper.databasent.mapper.java.*;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerConnectionExtensionsServiceImpl;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerConnectionMetricsServiceImpl;
import com.ghostchu.peerbanhelper.databasent.table.*;
import com.ghostchu.peerbanhelper.databasent.table.tmp.TrackedSwarmEntity;
import com.ghostchu.peerbanhelper.module.IPBanRuleUpdateType;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.sqlite.SQLiteConfig;
import org.springframework.transaction.support.TransactionTemplate;
import org.stone.beecp.BeeDataSource;
import org.stone.beecp.BeeDataSourceConfig;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseContractTest {
    @TempDir
    Path tempDir;

    private static final String SELECTED_DB = System.getProperty("pbh.test.db", "").trim().toLowerCase(Locale.ROOT);

    private static boolean shouldRun(String dbKey) {
        return SELECTED_DB.isEmpty() || SELECTED_DB.equals(dbKey);
    }

    private static void ensureDocker(String dbKey) {
        boolean dockerAvailable = DockerClientFactory.instance().isDockerAvailable();
        if (SELECTED_DB.equals(dbKey)) {
            assertTrue(dockerAvailable, "Docker must be available when -Dpbh.test.db=" + dbKey);
        } else {
            Assumptions.assumeTrue(dockerAvailable, "Skipping " + dbKey + " contract test: Docker unavailable");
        }
    }

    private static final class SimpleDriver extends AbstractDatabaseDriver {
        private final DatabaseType type;
        private final BeeDataSource dataSource;
        private final boolean shutdownH2;

        SimpleDriver(DatabaseType type, BeeDataSource dataSource, boolean shutdownH2) {
            this.type = type;
            this.dataSource = dataSource;
            this.shutdownH2 = shutdownH2;
        }

        @Override
        public @NotNull DatabaseType getType() {
            return type;
        }

        @Override
        protected @NotNull DataSource createDataSource() {
            return dataSource;
        }

        @Override
        public void close() throws Exception {
            if (shutdownH2) {
                try (var conn = getDataSource().getConnection();
                     var stmt = conn.createStatement()) {
                    stmt.execute("SHUTDOWN");
                } catch (Exception ignored) {
                }
            }
            super.close();
        }
    }

    private static BeeDataSource createPool(String jdbcUrl, String driverClass, String user, String pass, int maxActive, Map<String, String> props) {
        BeeDataSourceConfig config = new BeeDataSourceConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setDriverClassName(driverClass);
        if (user != null) config.setUsername(user);
        if (pass != null) config.setPassword(pass);
        config.setMaxActive(maxActive);
        config.setMaxWait(30000);
        config.setAliveTestSql("SELECT 1");
        config.setFairMode(true);
        config.setRegisterJvmHook(false);
        props.forEach(config::addConnectionFactoryProperty);
        return new BeeDataSource(config);
    }

    @Test
    void contractH2() throws Exception {
        Assumptions.assumeTrue(shouldRun("h2"));
        var ds = createPool(
                "jdbc:h2:mem:contract_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=60000",
                "org.h2.Driver", null, null, 10, Map.of());
        try (var driver = new AutoCloseableDriver(new SimpleDriver(DatabaseType.H2, ds, true))) {
            runContractSuite(driver.delegate);
        }
    }

    @Test
    void contractSQLite() throws Exception {
        Assumptions.assumeTrue(shouldRun("sqlite"));
        Path dir = tempDir.resolve("sqlite-contract");
        Files.createDirectories(dir);
        var props = Map.of(
                SQLiteConfig.Pragma.TRANSACTION_MODE.getPragmaName(), SQLiteConfig.TransactionMode.IMMEDIATE.getValue(),
                SQLiteConfig.Pragma.JOURNAL_MODE.getPragmaName(), SQLiteConfig.JournalMode.WAL.getValue(),
                SQLiteConfig.Pragma.BUSY_TIMEOUT.getPragmaName(), "60000"
        );
        var ds = createPool("jdbc:sqlite:" + dir.resolve("contract.db").toAbsolutePath(), "org.sqlite.JDBC", null, null, 1, props);
        try (var driver = new AutoCloseableDriver(new SimpleDriver(DatabaseType.SQLITE, ds, false))) {
            runContractSuite(driver.delegate);
        }
    }

    @Test
    void contractMySQL8() throws Exception {
        Assumptions.assumeTrue(shouldRun("mysql"));
        ensureDocker("mysql");
        try (MySQLContainer mysql = new MySQLContainer("mysql:8.4")
                .withDatabaseName("pbh_test")
                .withUsername("pbh")
                .withPassword("pbh_pass")) {
            mysql.start();
            var ds = createPool(
                    mysql.getJdbcUrl() + "?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true",
                    "com.mysql.cj.jdbc.Driver",
                    mysql.getUsername(),
                    mysql.getPassword(),
                    10,
                    Map.of());
            try (var driver = new AutoCloseableDriver(new SimpleDriver(DatabaseType.MYSQL, ds, false))) {
                runContractSuite(driver.delegate);
            }
        }
    }

    @Test
    void contractPostgreSQL16() throws Exception {
        Assumptions.assumeTrue(shouldRun("postgres"));
        ensureDocker("postgres");
        try (PostgreSQLContainer pg = new PostgreSQLContainer("postgres:16")
                .withDatabaseName("pbh_test")
                .withUsername("pbh")
                .withPassword("pbh_pass")) {
            pg.start();
            var ds = createPool(
                    pg.getJdbcUrl(),
                    "org.postgresql.Driver",
                    pg.getUsername(),
                    pg.getPassword(),
                    10,
                    Map.of());
            try (var driver = new AutoCloseableDriver(new SimpleDriver(DatabaseType.POSTGRES, ds, false))) {
                runContractSuite(driver.delegate);
            }
        }
    }

    private record AutoCloseableDriver(DatabaseDriver delegate) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            delegate.close();
        }
    }

    private static void setField(Object target, String name, Object value) {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            } catch (IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        }
        throw new IllegalArgumentException("Field not found: " + name);
    }

    private void runContractSuite(DatabaseDriver driver) throws Exception {
        // Deliberately do NOT set DatabaseDriverConfig.databaseDriver to prove zero static dependency.
        Flyway.configure()
                .dataSource(driver.getDataSource())
                .locations("classpath:db/migration/" + driver.getType().getMigrationType())
                .baselineOnMigrate(true)
                .load()
                .migrate();

        var config = new DatabaseDriverConfig();
        var tx = new TransactionTemplate(config.transactionManager(driver));
        SqlSessionFactory factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
        var mybatisConfig = factory.getConfiguration();
        for (Class<?> mapper : List.of(
                AlertMapper.class, BanListMapper.class, HistoryMapper.class, MetadataMapper.class,
                PCBAddressMapper.class, PCBRangeMapper.class,
                PeerConnectionExtensionsMapper.class, PeerConnectionExtensionsTrackMapper.class,
                PeerConnectionMetricsMapper.class, PeerConnectionMetricsTrackMapper.class,
                PeerRecordMapper.class, RuleSubInfoMapper.class, RuleSubLogMapper.class,
                TorrentMapper.class, TrackedSwarmMapper.class, TrafficJournalMapper.class)) {
            mybatisConfig.addMapper(mapper);
        }

        var session = new SqlSessionTemplate(factory);
        OffsetDateTime base = TimeUtil.getStartOfHour(System.currentTimeMillis());
        InetAddress ip1 = InetAddress.getByName("198.51.100.1");
        InetAddress ip2 = InetAddress.getByName("198.51.100.2");
        IPGeoData geo = new IPGeoData(
                new IPGeoData.CityData("TestCity", 1L, "P", "C", "D"),
                new IPGeoData.CountryData("TestCountry", "TC"),
                new IPGeoData.ASData(64512L, "TestAS", "198.51.100.1", null),
                new IPGeoData.NetworkData("TestISP", "Broadband")
        );
        List<String> exts = List.of("ut_metadata", "ut_pex");

        // 1. MetadataMapper atomic upsert (sequential + concurrent)
        var metadataMapper = session.getMapper(MetadataMapper.class);
        metadataMapper.upsert("k.one", "v1");
        assertEquals("v1", metadataMapper.selectById("k.one").getValue());
        metadataMapper.upsert("k.one", "v2");
        assertEquals("v2", metadataMapper.selectById("k.one").getValue());
        metadataMapper.upsert("k.one", "v2");
        assertEquals("v2", metadataMapper.selectById("k.one").getValue());
        try (var pool = Executors.newFixedThreadPool(4)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String value = "concurrent-" + i;
                futures.add(pool.submit(() -> {
                    start.await();
                    metadataMapper.upsert("k.concurrent", value);
                    return null;
                }));
            }
            start.countDown();
            for (var f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        }
        assertNotNull(metadataMapper.selectById("k.concurrent").getValue());

        // 2. TorrentMapper upsert + backfill
        var torrentMapper = session.getMapper(TorrentMapper.class);
        torrentMapper.upsert(new TorrentEntity(null, "hash-contract-1", "Contract Torrent", 0L, null));
        torrentMapper.upsert(new TorrentEntity(null, "hash-contract-1", "Contract Torrent Updated", 8192L, true));
        TorrentEntity torrent = torrentMapper.selectList(null).getFirst();
        assertEquals(8192L, torrent.getSize());
        assertEquals(Boolean.TRUE, torrent.getPrivateTorrent());
        Long torrentId = torrent.getId();

        // 3. RuleSubInfo (verifies PG boolean enabled) + RuleSubLog
        var ruleSubInfoMapper = session.getMapper(RuleSubInfoMapper.class);
        ruleSubInfoMapper.insert(new RuleSubInfoEntity("rule-1", true, "Rule One", "https://example.com/list?" + "a=1&".repeat(80), base, 42));
        RuleSubInfoEntity loadedRule = ruleSubInfoMapper.selectById("rule-1");
        assertTrue(loadedRule.isEnabled());
        assertTrue(loadedRule.getSubUrl().length() > 255);
        var ruleSubLogMapper = session.getMapper(RuleSubLogMapper.class);
        ruleSubLogMapper.insert(new RuleSubLogEntity(null, "rule-1", base, 42, IPBanRuleUpdateType.AUTO));
        assertEquals(1L, ruleSubLogMapper.selectCount(null));

        // 4. AlertMapper
        var alertMapper = session.getMapper(AlertMapper.class);
        alertMapper.insert(new AlertEntity(null, base, null, AlertLevel.WARN, "alert-1",
                new TranslationComponent("alert.title." + "x".repeat(260)), new TranslationComponent("alert.content")));
        alertMapper.markAsRead("alert-1", base.plusMinutes(1));
        assertNotNull(alertMapper.selectList(null).getFirst().getReadAt());
        alertMapper.markAllAsRead(base.plusMinutes(2));

        // 5. BanListMapper
        var banListMapper = session.getMapper(BanListMapper.class);
        banListMapper.insert(new BanListEntity("198.51.100.1", "{}"));
        assertEquals(1L, banListMapper.selectCount(null));
        banListMapper.delete(null);

        // 6. PCBAddressMapper & PCBRangeMapper
        var pcbAddrMapper = session.getMapper(PCBAddressMapper.class);
        pcbAddrMapper.upsert(new PCBAddressEntity(null, ip1, 6881, "t1", 0.1, 100L, 100L, 0, 0, base, base, "dl-1", base, base, 50L));
        pcbAddrMapper.upsert(new PCBAddressEntity(null, ip1, 6881, "t1", 0.5, 500L, 400L, 1, 1, base, base.plusMinutes(1), "dl-1", base, base, 250L));
        assertEquals(1L, pcbAddrMapper.selectCount(null));
        var pcbRangeMapper = session.getMapper(PCBRangeMapper.class);
        pcbRangeMapper.upsert(new PCBRangeEntity(null, "198.51.100.0/24", "t1", 0.2, 200L, 200L, 0, 0, base, base, "dl-1", base, base, 100L));
        pcbRangeMapper.upsert(new PCBRangeEntity(null, "198.51.100.0/24", "t1", 0.6, 600L, 400L, 1, 1, base, base.plusMinutes(1), "dl-1", base, base, 300L));
        assertEquals(1L, pcbRangeMapper.selectCount(null));

        // 7. PeerRecordMapper full contract
        var peerRecordMapper = session.getMapper(PeerRecordMapper.class);
        peerRecordMapper.upsert(new PeerRecordEntity(null, ip1, 6881, torrentId, "dl-1", "-qB5000-", "qBittorrent", 500L, 500L, 10L, 250L, 250L, 5L, "D", base, base.plusMinutes(5), geo, exts));
        peerRecordMapper.upsert(new PeerRecordEntity(null, ip2, 6882, torrentId, "dl-2", "-TR4000-", "Transmission", 800L, 800L, 20L, 400L, 400L, 8L, "U", base, base.plusMinutes(5), geo, List.of("ut_metadata")));
        assertEquals(1L, peerRecordMapper.sessionBetween("dl-1", base.minusMinutes(1), base.plusMinutes(10)));
        assertEquals(2L, peerRecordMapper.sessionBetween(null, base.minusMinutes(1), base.plusMinutes(10)));
        assertEquals(2L, peerRecordMapper.sessionBetween("%", base.minusMinutes(1), base.plusMinutes(10)));
        var analyse = peerRecordMapper.queryClientAnalyse(new Page<>(1, 10), base.minusMinutes(1), base.plusMinutes(10), null, "uploaded DESC");
        assertEquals(2, analyse.getRecords().size());
        assertNotNull(analyse.getRecords().getFirst().getPeerId());
        assertNotNull(analyse.getRecords().getFirst().getClientName());
        var access = peerRecordMapper.queryAccessHistoryByIp(new Page<>(1, 10), ip1, "last_time_seen DESC");
        assertEquals(1, access.getRecords().size());
        assertEquals(exts, access.getRecords().getFirst().getExtensions());
        assertEquals("TestCity", access.getRecords().getFirst().getPeerGeoIp().getCity().getName());
        assertEquals(500L, peerRecordMapper.queryAddressTotalTraffic(ip1).getTotalUploaded());
        assertNotNull(peerRecordMapper.queryAddressTimeSeen(ip1).getLastTimeSeen());
        assertEquals(2L, peerRecordMapper.countByTorrentIds(List.of(torrentId)).getFirst().getCount());
        assertEquals(2, peerRecordMapper.getDistinctIps(base.minusMinutes(1), base.plusMinutes(10), null).size());

        // 8. HistoryMapper full contract
        var historyMapper = session.getMapper(HistoryMapper.class);
        HistoryEntity history = new HistoryEntity(null, base, base.plusHours(1), ip1, 6881, "-qB5000-", "qBittorrent",
                1024L, 2048L, 0.5, 0.5, torrentId, "mod",
                new TranslationComponent("rule." + "r".repeat(260)), new TranslationComponent("desc"),
                "D", "dl-1", Map.of("reason", "cheat", "score", 9.5), geo, exts);
        historyMapper.insert(history);
        HistoryEntity loadedHistory = historyMapper.selectById(history.getId());
        assertEquals(exts, loadedHistory.getExtensions());
        assertEquals("cheat", loadedHistory.getStructuredData().get("reason"));
        assertEquals("TestCountry", loadedHistory.getPeerGeoIp().getCountry().getName());
        assertEquals(1, historyMapper.getBannedIpsWithFilter(new Page<>(1, 10), "198.51.100").getRecords().size());
        assertEquals(1, historyMapper.getBannedIpsWithoutFilter(new Page<>(1, 10)).getRecords().size());
        assertEquals(1L, historyMapper.countDistinctIpWithFilter("198.51.100"));
        assertEquals(1L, historyMapper.countDistinctIp());
        assertEquals(1, historyMapper.countField("h.peer_id", 0.0, null, 4).size());
        assertEquals(1, historyMapper.countField("t.name", 0.0, null, null).size());
        assertEquals(1024L, historyMapper.sumField("h.peer_uploaded", 0.0, null, null).getFirst().getCount());
        assertEquals(1L, historyMapper.countByTorrentIds(List.of(torrentId)).getFirst().getCount());
        assertEquals(1, historyMapper.getDistinctIps(base.minusMinutes(1), base.plusMinutes(1), null).size());

        // 9. TrafficJournalMapper atomic upsert + underflow clamping
        var trafficMapper = session.getMapper(TrafficJournalMapper.class);
        trafficMapper.upsert(new TrafficJournalEntity(null, base, "dl-1", 1000L, 1000L, 1000L, 1000L, 0L, 0L, 0L, 0L));
        trafficMapper.upsert(new TrafficJournalEntity(null, base, "dl-1", 9999L, 1500L, 9999L, 1200L, 0L, 0L, 0L, 0L));
        trafficMapper.upsert(new TrafficJournalEntity(null, base, "dl-1", 9999L, 1100L, 9999L, 1100L, 0L, 0L, 0L, 0L)); // lower value must NOT regress GREATEST/MAX
        var specific = trafficMapper.selectSpecificDownloaderOverallData("dl-1", base.minusMinutes(1), base.plusMinutes(1));
        assertEquals(500L, specific.getFirst().getDataOverallUploaded());
        assertEquals(200L, specific.getFirst().getDataOverallDownloaded());
        // Direct row with overall < at_start tests underflow clamping
        trafficMapper.insert(new TrafficJournalEntity(null, base, "dl-underflow", 1000L, 500L, 1000L, 800L, 0L, 0L, 0L, 0L));
        var allTraffic = trafficMapper.selectAllDownloadersOverallData(base.minusMinutes(1), base.plusMinutes(1));
        assertEquals(500L, allTraffic.getFirst().getDataOverallUploaded());
        assertEquals(200L, allTraffic.getFirst().getDataOverallDownloaded());

        // 10. PeerConnectionMetricsTrack + PeerConnectionMetrics atomic upsertMerge / upsertOverwrite
        var metricsTrackMapper = session.getMapper(PeerConnectionMetricsTrackMapper.class);
        OffsetDateTime utcDay = OffsetDateTime.of(2026, 12, 31, 0, 0, 0, 0, ZoneOffset.UTC);
        metricsTrackMapper.upsert(new PeerConnectionMetricsTrackEntity(null, utcDay, "dl-1", torrentId, ip1, 6881, "-qB", "qB", "K"));
        var metricsMapper = session.getMapper(PeerConnectionMetricsMapper.class);
        var metricsService = new PeerConnectionMetricsServiceImpl(tx);
        setField(metricsService, "baseMapper", metricsMapper);
        var m1 = metricsService.aggregating(List.of(
                new PeerConnectionMetricsTrackEntity(null, utcDay, "dl-1", torrentId, ip1, 1001, "-qB", "qB", "K"),
                new PeerConnectionMetricsTrackEntity(null, utcDay.withOffsetSameInstant(ZoneOffset.ofHours(8)), "dl-1", torrentId, ip2, 1002, "-qB", "qB", "K")
        ));
        assertEquals(1, m1.size());
        metricsService.saveAggregating(m1, false);
        metricsService.saveAggregating(m1, false);
        var merged = metricsMapper.selectList(null).getFirst();
        assertEquals(4L, merged.getTotalConnections());
        assertEquals(4L, merged.getLocalNotInterested());
        m1.getFirst().setTotalConnections(77L);
        m1.getFirst().setLocalNotInterested(33L);
        metricsService.saveAggregating(m1, true);
        var overwritten = metricsMapper.selectList(null).getFirst();
        assertEquals(77L, overwritten.getTotalConnections());
        assertEquals(33L, overwritten.getLocalNotInterested());

        // 11. PeerConnectionExtensionsTrack + PeerConnectionExtensions atomic upsertMerge / upsertOverwrite
        var extTrackMapper = session.getMapper(PeerConnectionExtensionsTrackMapper.class);
        extTrackMapper.upsert(new PeerConnectionExtensionsTrackEntity(null, utcDay, "dl-1", torrentId, ip1, 6881, "-qB", "qB", "ut_pex"));
        var extMapper = session.getMapper(PeerConnectionExtensionsMapper.class);
        var extService = new PeerConnectionExtensionsServiceImpl(tx);
        setField(extService, "baseMapper", extMapper);
        var e1 = extService.aggregating(List.of(
                new PeerConnectionExtensionsTrackEntity(null, utcDay, "dl-1", torrentId, ip1, 1001, "-qB", "qB", "ut_pex"),
                new PeerConnectionExtensionsTrackEntity(null, utcDay.withOffsetSameInstant(ZoneOffset.ofHours(8)), "dl-1", torrentId, ip2, 1002, "-qB", "qB", "ut_pex")
        ));
        assertEquals(1, e1.size());
        extService.saveAggregating(e1, false);
        extService.saveAggregating(e1, false);
        assertEquals(4L, extMapper.selectList(null).getFirst().getSupportCounter());
        e1.getFirst().setSupportCounter(9L);
        extService.saveAggregating(e1, true);
        assertEquals(9L, extMapper.selectList(null).getFirst().getSupportCounter());

        // 12. TrackedSwarmMapper upsert + resetTable (TRUNCATE on MySQL/H2/PG, DELETE on SQLite)
        var swarmMapper = session.getMapper(TrackedSwarmMapper.class);
        Boolean isPrivate = driver.getType() == DatabaseType.SQLITE ? Boolean.FALSE : null;
        swarmMapper.upsert(new TrackedSwarmEntity(null, ip1, 6881, "hash-contract-1", isPrivate, 8192L, "dl-1", 0.5, "-qB5000-", "qB", 0.5, 10L, 10L, 1L, 20L, 20L, 2L, "D", base, base, 2L, 1L, exts));
        TrackedSwarmEntity loadedSwarm = swarmMapper.selectList(null).getFirst();
        assertEquals(exts, loadedSwarm.getExtensions());
        swarmMapper.resetTable();
        assertEquals(0L, swarmMapper.selectCount(null));
    }
}
