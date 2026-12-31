package com.ghostchu.peerbanhelper.databasent;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerFlag;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.btn.ability.impl.BtnAbilitySubmitSwarm;
import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.driver.AbstractDatabaseDriver;
import com.ghostchu.peerbanhelper.databasent.driver.common.basic.BasicInetTypeHandler;
import com.ghostchu.peerbanhelper.databasent.driver.common.basic.BasicJsonTypeHandler;
import com.ghostchu.peerbanhelper.databasent.mapper.java.*;
import com.ghostchu.peerbanhelper.databasent.service.TorrentService;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerConnectionMetricsServiceImpl;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerConnectionMetricsTrackServiceImpl;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.TrackedSwarmServiceImpl;
import com.ghostchu.peerbanhelper.databasent.table.*;
import com.ghostchu.peerbanhelper.databasent.table.tmp.TrackedSwarmEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.Pair;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import com.ghostchu.peerbanhelper.util.iocache.WriteBehindStore;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import inet.ipaddr.IPAddress;
import inet.ipaddr.IPAddressString;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.sqlite.SQLiteConfig;
import org.springframework.transaction.support.TransactionTemplate;
import org.stone.beecp.BeeDataSource;
import org.stone.beecp.BeeDataSourceConfig;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class DatabaseRegressionTest {
    @TempDir
    Path tempDir;

    private static final class TestH2Driver extends AbstractDatabaseDriver {
        private final BeeDataSource dataSource;

        TestH2Driver(String dbName) {
            BeeDataSourceConfig config = new BeeDataSourceConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + dbName + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=60000");
            config.setDriverClassName("org.h2.Driver");
            config.setMaxActive(10);
            config.setMaxWait(30000);
            config.setAliveTestSql("SELECT 1");
            config.setFairMode(true);
            config.setRegisterJvmHook(false);
            this.dataSource = new BeeDataSource(config);
        }

        @Override
        public @NotNull DatabaseType getType() {
            return DatabaseType.H2;
        }

        @Override
        protected @NotNull DataSource createDataSource() {
            return dataSource;
        }

        @Override
        public void close() throws Exception {
            try (var conn = getDataSource().getConnection();
                 var stmt = conn.createStatement()) {
                stmt.execute("SHUTDOWN");
            } catch (Exception ignored) {
            } finally {
                super.close();
            }
        }
    }

    private static final class TestSQLiteDriver extends AbstractDatabaseDriver {
        private final BeeDataSource dataSource;

        TestSQLiteDriver(Path dir) throws IOException {
            java.nio.file.Files.createDirectories(dir);
            BeeDataSourceConfig config = new BeeDataSourceConfig();
            config.setJdbcUrl("jdbc:sqlite:" + dir.resolve("peerbanhelper-nt.db").toAbsolutePath());
            config.setDriverClassName("org.sqlite.JDBC");
            config.setMaxActive(1);
            config.setMaxWait(30000);
            config.setAliveTestSql("SELECT 1");
            config.setFairMode(true);
            config.setRegisterJvmHook(false);
            config.addConnectionFactoryProperty(SQLiteConfig.Pragma.TRANSACTION_MODE.getPragmaName(), SQLiteConfig.TransactionMode.IMMEDIATE.getValue());
            config.addConnectionFactoryProperty(SQLiteConfig.Pragma.JOURNAL_MODE.getPragmaName(), SQLiteConfig.JournalMode.WAL.getValue());
            config.addConnectionFactoryProperty(SQLiteConfig.Pragma.BUSY_TIMEOUT.getPragmaName(), "60000");
            this.dataSource = new BeeDataSource(config);
        }

        @Override
        public @NotNull DatabaseType getType() {
            return DatabaseType.SQLITE;
        }

        @Override
        protected @NotNull DataSource createDataSource() {
            return dataSource;
        }
    }

    private static SqlSessionFactory setupDatabase(DatabaseDriver driver) throws Exception {
        Flyway.configure()
                .dataSource(driver.getDataSource())
                .locations("classpath:db/migration/" + driver.getType().getMigrationType())
                .baselineOnMigrate(true)
                .load()
                .migrate();
        var config = new DatabaseDriverConfig();
        var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
        var mybatisConfig = factory.getConfiguration();
        mybatisConfig.addMapper(MetadataMapper.class);
        mybatisConfig.addMapper(HistoryMapper.class);
        mybatisConfig.addMapper(PeerRecordMapper.class);
        mybatisConfig.addMapper(TrackedSwarmMapper.class);
        mybatisConfig.addMapper(TrafficJournalMapper.class);
        mybatisConfig.addMapper(PeerConnectionMetricsMapper.class);
        mybatisConfig.addMapper(PeerConnectionMetricsTrackMapper.class);
        mybatisConfig.addMapper(TorrentMapper.class);
        return factory;
    }

    private static void withDriver(DatabaseDriver driver, ThrowingConsumer<SqlSessionFactory> body) throws Exception {
        try {
            SqlSessionFactory factory = setupDatabase(driver);
            body.accept(factory);
        } finally {
            driver.close();
        }
    }

    @FunctionalInterface
    private interface ThrowingConsumer<T> {
        void accept(T value) throws Exception;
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
        throw new IllegalArgumentException("Field not found: " + name + " on " + target.getClass());
    }

    private static Object getField(Object target, String name) {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            } catch (IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        }
        throw new IllegalArgumentException("Field not found: " + name + " on " + target.getClass());
    }

    private static PeerConnectionMetricsServiceImpl createMetricsService(TransactionTemplate tx, PeerConnectionMetricsMapper mapper) {
        var service = new PeerConnectionMetricsServiceImpl(tx);
        setField(service, "baseMapper", mapper);
        return service;
    }

    private static PeerConnectionMetricsTrackServiceImpl createMetricsTrackService(TransactionTemplate tx, PeerConnectionMetricsTrackMapper mapper, TorrentService torrentService) {
        var service = new PeerConnectionMetricsTrackServiceImpl(tx);
        setField(service, "baseMapper", mapper);
        setField(service, "torrentService", torrentService);
        return service;
    }

    @Test
    void h2MigrationsAndExtensionsRoundTrip() throws Exception {
        var driver = new TestH2Driver("ext_roundtrip_" + UUID.randomUUID());
        withDriver(driver, factory -> {
            var session = new SqlSessionTemplate(factory);
            var peerRecordMapper = session.getMapper(PeerRecordMapper.class);
            var historyMapper = session.getMapper(HistoryMapper.class);
            var trackedSwarmMapper = session.getMapper(TrackedSwarmMapper.class);

            List<String> expectedExtensions = List.of("ut_metadata", "ut_pex");
            OffsetDateTime now = OffsetDateTime.now().withNano(0);
            InetAddress ip = InetAddress.getByName("198.51.100.10");

            PeerRecordEntity record = new PeerRecordEntity(
                    null, ip, 6881, 1L, "dl-1", "-qB5000-", "qBittorrent/5.0.0",
                    100L, 100L, 10L, 200L, 200L, 20L,
                    "D", now, now, null, expectedExtensions
            );
            peerRecordMapper.upsert(record);
            PeerRecordEntity loadedRecord = peerRecordMapper.selectList(null).getFirst();
            assertEquals(expectedExtensions, loadedRecord.getExtensions());

            HistoryEntity history = new HistoryEntity(
                    null, now, now.plusHours(1), ip, 6881, "-qB5000-", "qBittorrent/5.0.0",
                    100L, 200L, 0.5, 0.8, 1L, "mod",
                    new TranslationComponent("rule.key"), new TranslationComponent("desc.key"),
                    "D", "dl-1", Map.of("k", "v"), null, expectedExtensions
            );
            historyMapper.insert(history);
            HistoryEntity loadedHistory = historyMapper.selectById(history.getId());
            assertEquals(expectedExtensions, loadedHistory.getExtensions());

            TrackedSwarmEntity swarm = new TrackedSwarmEntity(
                    null, ip, 6881, "abcd1234", null, 1024L, "dl-1", 0.5,
                    "-qB5000-", "qBittorrent/5.0.0", 0.5, 10L, 10L, 1L,
                    20L, 20L, 2L, "D", now, now, 2L, 1L, expectedExtensions
            );
            trackedSwarmMapper.upsert(swarm);
            TrackedSwarmEntity loadedSwarm = trackedSwarmMapper.selectList(null).getFirst();
            assertEquals(expectedExtensions, loadedSwarm.getExtensions());
            assertNull(loadedSwarm.getTorrentIsPrivate());

            // Verify legacy double-encoded H2 JSON string recovery
            Field extensionsField = PeerRecordEntity.class.getDeclaredField("extensions");
            var handler = new BasicJsonTypeHandler(List.class, extensionsField);
            @SuppressWarnings("unchecked")
            List<String> unwrapped = (List<String>) handler.parse("\"[\"ut_metadata\",\"ut_pex\"]\"".replace("[\"ut_metadata\",\"ut_pex\"]", "[\\\"ut_metadata\\\",\\\"ut_pex\\\"]"));
            assertEquals(expectedExtensions, unwrapped);
            assertNull(handler.parse(""));
            assertNull(handler.parse(null));
        });
    }

    @Test
    void h2ConcurrentMetricsTrackNoDeadlock() throws Exception {
        var driver = new TestH2Driver("deadlock_test_" + UUID.randomUUID());
        withDriver(driver, factory -> {
            var config = new DatabaseDriverConfig();
            var tx = config.transactionTemplate(config.transactionManager(driver));
            var session = new SqlSessionTemplate(factory);
            var trackMapper = session.getMapper(PeerConnectionMetricsTrackMapper.class);
            var metricsMapper = session.getMapper(PeerConnectionMetricsMapper.class);
            var torrentService = mock(TorrentService.class, withSettings().stubOnly());
            when(torrentService.createIfNotExists(any())).thenReturn(new TorrentEntity(1L, "hash1", "name1", 1024L, false));

            var trackService = createMetricsTrackService(tx, trackMapper, torrentService);
            var metricsService = createMetricsService(tx, metricsMapper);

            Downloader downloader = mock(Downloader.class, withSettings().stubOnly());
            when(downloader.getId()).thenReturn("dl-1");
            Torrent torrent = mock(Torrent.class, withSettings().stubOnly());
            when(torrent.getHash()).thenReturn("hash1");
            when(torrent.getName()).thenReturn("name1");
            when(torrent.getSize()).thenReturn(1024L);
            when(torrent.isPrivate()).thenReturn(false);

            List<Peer> peers = new ArrayList<>();
            for (int i = 1; i <= 40; i++) {
                Peer p = mock(Peer.class, withSettings().stubOnly());
                IPAddress ipAddress = new IPAddressString("192.0.2." + i).getAddress();
                PeerAddress addr = mock(PeerAddress.class, withSettings().stubOnly());
                when(addr.getAddress()).thenReturn(ipAddress);
                when(addr.getPort()).thenReturn(5000 + i);
                when(addr.getIp()).thenReturn("192.0.2." + i);
                when(p.isHandshaking()).thenReturn(false);
                when(p.getPeerAddress()).thenReturn(addr);
                when(p.getPeerId()).thenReturn("-qB5000-");
                when(p.getClientName()).thenReturn("qBittorrent");
                when(p.getFlags()).thenReturn(new PeerFlag("D I"));
                peers.add(p);
            }

            WriteBehindStore<?, ?> store = (WriteBehindStore<?, ?>) getField(trackService, "store");
            assertNotNull(store);

            List<Throwable> errors = new CopyOnWriteArrayList<>();
            ExecutorService pool = Executors.newFixedThreadPool(4);
            List<Future<?>> futures = new ArrayList<>();
            try {
                CountDownLatch start = new CountDownLatch(1);
                for (int w = 0; w < 2; w++) {
                    int workerId = w;
                    futures.add(pool.submit(() -> {
                        try {
                            start.await();
                            for (int i = 0; i < 60; i++) {
                                List<Peer> slice = new ArrayList<>(peers);
                                if (workerId == 1) Collections.reverse(slice);
                                trackService.syncPeers(downloader, torrent, slice);
                            }
                        } catch (Throwable t) {
                            errors.add(t);
                        }
                    }));
                }
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 60; i++) {
                            store.flushPending();
                            trackService.flushAll();
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 40; i++) {
                            trackService.flushAndRun(() -> tx.executeWithoutResult(_ -> {
                                var rows = trackService.list();
                                if (!rows.isEmpty()) {
                                    metricsService.saveAggregating(metricsService.aggregating(rows), false);
                                    trackService.deleteEntries(rows);
                                }
                            }));
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
                start.countDown();
                for (Future<?> f : futures) {
                    f.get(30, TimeUnit.SECONDS);
                }
            } finally {
                futures.forEach(f -> f.cancel(true));
                pool.shutdownNow();
                pool.awaitTermination(5, TimeUnit.SECONDS);
                trackService.closeCache();
            }
            assertTrue(errors.isEmpty(), () -> "Unexpected concurrent errors: " + errors);
        });
    }

    @Test
    void metricsOverwriteTimezoneMergeAndLocalNotInterested() throws Exception {
        var driver = new TestH2Driver("metrics_agg_" + UUID.randomUUID());
        withDriver(driver, factory -> {
            var config = new DatabaseDriverConfig();
            var tx = config.transactionTemplate(config.transactionManager(driver));
            var session = new SqlSessionTemplate(factory);
            var mapper = session.getMapper(PeerConnectionMetricsMapper.class);
            var service = createMetricsService(tx, mapper);

            OffsetDateTime utcTime = OffsetDateTime.of(2026, 12, 31, 0, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime plus8SameInstant = utcTime.withOffsetSameInstant(ZoneOffset.ofHours(8));

            var t1 = new PeerConnectionMetricsTrackEntity(null, utcTime, "dl-1", 1L, InetAddress.getByName("198.51.100.1"), 1001, "-qB", "qB", "K");
            var t2 = new PeerConnectionMetricsTrackEntity(null, plus8SameInstant, "dl-1", 1L, InetAddress.getByName("198.51.100.2"), 1002, "-qB", "qB", "K");

            List<PeerConnectionMetricsEntity> agg = service.aggregating(List.of(t1, t2));
            assertEquals(1, agg.size());
            assertEquals(2L, agg.getFirst().getTotalConnections());
            assertEquals(2L, agg.getFirst().getLocalNotInterested());

            service.saveAggregating(agg, false);
            PeerConnectionMetricsEntity replacement = new PeerConnectionMetricsEntity();
            replacement.setTimeframeAt(agg.getFirst().getTimeframeAt());
            replacement.setDownloader("dl-1");
            replacement.setTotalConnections(99L);
            replacement.setLocalNotInterested(42L);
            service.saveAggregating(List.of(replacement), true);

            PeerConnectionMetricsEntity stored = mapper.selectList(null).getFirst();
            assertEquals(99L, stored.getTotalConnections());
            assertEquals(42L, stored.getLocalNotInterested());

            PeerConnectionMetricsEntity a = new PeerConnectionMetricsEntity();
            a.setLocalNotInterested(5L);
            PeerConnectionMetricsEntity b = new PeerConnectionMetricsEntity();
            b.setLocalNotInterested(7L);
            a.merge(b);
            assertEquals(12L, a.getLocalNotInterested());
        });
    }

    @Test
    void mappersAndQueriesWorkOnH2AndSQLite() throws Exception {
        runMapperAssertions(new TestH2Driver("mappers_h2_" + UUID.randomUUID()));
        runMapperAssertions(new TestSQLiteDriver(tempDir.resolve("sqlite-mappers")));
    }

    private void runMapperAssertions(DatabaseDriver driver) throws Exception {
        withDriver(driver, factory -> {
            var session = new SqlSessionTemplate(factory);
            var peerRecordMapper = session.getMapper(PeerRecordMapper.class);
            var historyMapper = session.getMapper(HistoryMapper.class);
            var trafficMapper = session.getMapper(TrafficJournalMapper.class);
            var swarmMapper = session.getMapper(TrackedSwarmMapper.class);
            var metadataMapper = session.getMapper(MetadataMapper.class);
            var torrentMapper = session.getMapper(TorrentMapper.class);

            OffsetDateTime base = TimeUtil.getStartOfHour(System.currentTimeMillis());
            torrentMapper.insert(new TorrentEntity(null, "hash-a", "Torrent A", 4096L, false));
            Long torrentId = torrentMapper.selectList(null).getFirst().getId();

            InetAddress ip1 = InetAddress.getByName("203.0.113.1");
            InetAddress ip2 = InetAddress.getByName("203.0.113.2");
            peerRecordMapper.upsert(new PeerRecordEntity(null, ip1, 6881, torrentId, "dl-1", "-qB5000-", "qBittorrent", 500L, 500L, 10L, 250L, 250L, 5L, "D", base, base.plusMinutes(5), null, List.of("ut_pex")));
            peerRecordMapper.upsert(new PeerRecordEntity(null, ip2, 6882, torrentId, "dl-2", "-TR4000-", "Transmission", 800L, 800L, 20L, 400L, 400L, 8L, "U", base, base.plusMinutes(5), null, List.of("ut_metadata")));

            // sessionBetween with specific downloader, null, and "%"
            assertEquals(1L, peerRecordMapper.sessionBetween("dl-1", base.minusMinutes(1), base.plusMinutes(10)));
            assertEquals(2L, peerRecordMapper.sessionBetween(null, base.minusMinutes(1), base.plusMinutes(10)));
            assertEquals(2L, peerRecordMapper.sessionBetween("%", base.minusMinutes(1), base.plusMinutes(10)));

            // queryClientAnalyse maps peer_id and client_name
            var analysePage = peerRecordMapper.queryClientAnalyse(new Page<>(1, 10), base.minusMinutes(1), base.plusMinutes(10), null, "uploaded DESC");
            assertEquals(2, analysePage.getRecords().size());
            assertNotNull(analysePage.getRecords().getFirst().getPeerId());
            assertNotNull(analysePage.getRecords().getFirst().getClientName());

            // queryAccessHistoryByIp deserializes extensions via TypeHandler
            var accessPage = peerRecordMapper.queryAccessHistoryByIp(new Page<>(1, 10), ip1, "last_time_seen DESC");
            assertEquals(1, accessPage.getRecords().size());
            assertEquals(List.of("ut_pex"), accessPage.getRecords().getFirst().getExtensions());

            // HistoryMapper.sumField on numeric column h.peer_uploaded
            historyMapper.insert(new HistoryEntity(null, base, base.plusHours(1), ip1, 6881, "-qB5000-", "qBittorrent", 1024L, 2048L, 0.5, 0.5, torrentId, "mod", new TranslationComponent("r"), new TranslationComponent("d"), "D", "dl-1", Map.of(), null, List.of("ut_pex")));
            var summed = historyMapper.sumField("h.peer_uploaded", 0.0, null, null);
            assertEquals(1, summed.size());
            assertEquals(1024L, summed.getFirst().getCount());

            // TrafficJournal underflow clamping on both queries
            trafficMapper.insert(new TrafficJournalEntity(null, base, "dl-1", 1000L, 500L, 1000L, 800L, 0L, 0L, 0L, 0L));
            trafficMapper.insert(new TrafficJournalEntity(null, base, "dl-2", 100L, 350L, 100L, 200L, 0L, 0L, 0L, 0L));
            var allTraffic = trafficMapper.selectAllDownloadersOverallData(base.minusMinutes(1), base.plusMinutes(1));
            assertEquals(1, allTraffic.size());
            assertEquals(250L, allTraffic.getFirst().getDataOverallUploaded());
            assertEquals(100L, allTraffic.getFirst().getDataOverallDownloaded());
            var dl1Traffic = trafficMapper.selectSpecificDownloaderOverallData("dl-1", base.minusMinutes(1), base.plusMinutes(1));
            assertEquals(1, dl1Traffic.size());
            assertEquals(0L, dl1Traffic.getFirst().getDataOverallUploaded());
            assertEquals(0L, dl1Traffic.getFirst().getDataOverallDownloaded());

            // TrackedSwarm upsert and resetTable
            swarmMapper.upsert(new TrackedSwarmEntity(null, ip1, 6881, "hash-a", false, 4096L, "dl-1", 0.5, "-qB5000-", "qB", 0.5, 10L, 10L, 1L, 20L, 20L, 2L, "D", base, base, 2L, 1L, List.of("ut_pex")));
            assertEquals(1L, swarmMapper.selectCount(null));
            swarmMapper.resetTable();
            assertEquals(0L, swarmMapper.selectCount(null));

            // Concurrent MetadataMapper.upsert
            try (var pool = Executors.newFixedThreadPool(4)) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    String val = "v" + i;
                    futures.add(pool.submit(() -> {
                        start.await();
                        metadataMapper.upsert("concurrent.key", val);
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            }
            assertNotNull(metadataMapper.selectById("concurrent.key").getValue());

            // Ensure BasicInetTypeHandler handles null ResultSet value cleanly
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString("ip")).thenReturn(null);
            assertNull(BasicInetTypeHandler.INSTANCE.getResult(rs, "ip"));
        });
    }

    @Test
    void pbhCacheIgnoresReplacedDeduplicatesAndClears() throws Exception {
        AtomicInteger callbackCount = new AtomicInteger();
        List<Pair<String, String>> flushed = new CopyOnWriteArrayList<>();
        try (var cache = new PBHCache<String, String>(100, null, null, false, false, false, stream -> {
            callbackCount.incrementAndGet();
            stream.forEach(flushed::add);
        })) {
            cache.put("k1", "v1");
            cache.put("k1", "v2");
            cache.flushPendingRemovals();
            assertEquals(0, callbackCount.get(), "RemovalCause.REPLACED must not enqueue removal callbacks");

            cache.invalidate("k1");
            cache.put("k1", "v3");
            cache.flushAll();
            assertEquals(1, flushed.size());
            assertEquals("k1", flushed.getFirst().getLeft());
            assertEquals("v3", flushed.getFirst().getRight());

            flushed.clear();
            cache.put("k2", "a");
            cache.flushAndInvalidateAll();
            assertEquals(2, flushed.size());
            assertEquals(0, cache.size());

            flushed.clear();
            cache.put("k3", "discard");
            cache.invalidate("k3");
            cache.clear();
            cache.flushPendingRemovals();
            assertTrue(flushed.isEmpty());
        }
    }

    @Test
    void writeBehindStoreCoalescesRetriesWithBackoffAndFallsBack() throws Exception {
        Map<String, String> written = new ConcurrentHashMap<>();
        AtomicInteger attempts = new AtomicInteger();
        List<String> fallbackItems = new CopyOnWriteArrayList<>();
        AtomicLong now = new AtomicLong(1_000_000L);

        try (var store = WriteBehindStore.<String, StringBuilder>builder("TestStore")
                .maxCapacity(100)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .maxRetries(2)
                .initialBackoffMillis(200)
                .clockMillis(now::get)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .comparator(Comparator.comparing(StringBuilder::toString))
                .batchWriter(batch -> {
                    int n = attempts.incrementAndGet();
                    if (n <= 2) {
                        throw new IllegalStateException("transient failure #" + n);
                    }
                    for (StringBuilder sb : batch) {
                        String[] parts = sb.toString().split("=");
                        written.put(parts[0], parts[1]);
                    }
                })
                .singleWriterFallback(sb -> fallbackItems.add(sb.toString()))
                .build()) {
            // Update twice for same key; stays in live cache without pushing to 1s eviction/retry queue
            store.update("k1", StringBuilder::new, sb -> sb.append("k1=v1"));
            store.update("k1", StringBuilder::new, sb -> {
                sb.setLength(0);
                sb.append("k1=v2");
            });
            assertEquals(0, store.pendingSize());
            store.flushPending();
            assertEquals(0, attempts.get());

            // 1st explicit flush fails -> retains coalesced entry in pending queue with backoff
            assertThrows(IllegalStateException.class, store::flushAll);
            assertEquals(1, attempts.get());
            assertEquals(1, store.pendingSize());
            assertTrue(written.isEmpty());
            assertTrue(fallbackItems.isEmpty());

            // Flush before backoff deadline must skip retry
            now.set(1_000_199L);
            store.flushPending();
            assertEquals(1, attempts.get());
            assertTrue(fallbackItems.isEmpty());

            // 2nd periodic flush at backoff deadline hits maxRetries -> invokes single-item fallback
            now.set(1_000_200L);
            store.flushPending();
            assertEquals(2, attempts.get());
            assertEquals(List.of("k1=v2"), fallbackItems);
            assertEquals(0, store.pendingSize());

            // 3rd write succeeds via batchWriter and flushAndRun invalidates flushed entries
            store.update("k2", StringBuilder::new, sb -> sb.append("k2=ok"));
            AtomicInteger ran = new AtomicInteger();
            store.flushAndRun(true, () -> {
                assertEquals("ok", written.get("k2"));
                ran.incrementAndGet();
            });
            assertEquals(1, ran.get());
            assertEquals(0, store.size());

            // removeIfAndRun cancels pending write and clears cache
            store.update("k3", StringBuilder::new, sb -> sb.append("k3=drop"));
            store.removeIfAndRun("k3"::equals, () -> {});
            store.flushAll();
            assertFalse(written.containsKey("k3"));
        }
    }

    @Test
    void postgresXmlMappersContainNoMysqlArtifacts() throws IOException {
        try (var in = getClass().getClassLoader().getResourceAsStream("mapper/postgres/TrafficJournalMapper.xml")) {
            assertNotNull(in);
            String xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(xml.contains("`"), "PostgreSQL TrafficJournalMapper.xml must not contain MySQL backticks");
        }
        try (var in = getClass().getClassLoader().getResourceAsStream("mapper/postgres/TrackedSwarmMapper.xml")) {
            assertNotNull(in);
            String xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(xml.contains("<select id=\"resetTable\""), "PostgreSQL TrackedSwarmMapper.xml must not declare resetTable as <select>");
        }
    }

    @Test
    void writeBehindStoreVersionedInvalidationFallbackRequeueAndCloseDrain() throws Exception {
        // 1. Versioned invalidation preserves concurrent updates and clears consumed pending entries
        Map<String, String> written = new ConcurrentHashMap<>();
        AtomicInteger batchCalls = new AtomicInteger();
        CountDownLatch inFirstBatch = new CountDownLatch(1);
        CountDownLatch allowFirstBatchToFinish = new CountDownLatch(1);

        try (var store = WriteBehindStore.<String, StringBuilder>builder("VersionTest")
                .maxCapacity(100)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    int call = batchCalls.incrementAndGet();
                    if (call == 1) {
                        inFirstBatch.countDown();
                        try {
                            assertTrue(allowFirstBatchToFinish.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                    }
                    for (StringBuilder sb : batch) {
                        String[] parts = sb.toString().split("=");
                        written.put(parts[0], parts[1]);
                    }
                })
                .build()) {
            store.update("k1", StringBuilder::new, sb -> sb.append("k1=v1"));
            try (var exec = Executors.newSingleThreadExecutor()) {
                Future<?> flushFuture = exec.submit(() -> store.flushAndRun(true, () -> {}));
                assertTrue(inFirstBatch.await(5, TimeUnit.SECONDS));
                // Concurrent update while v1 is being written
                store.update("k1", StringBuilder::new, sb -> {
                    sb.setLength(0);
                    sb.append("k1=v2");
                });
                allowFirstBatchToFinish.countDown();
                flushFuture.get(5, TimeUnit.SECONDS);
            }
            // Newer entry must NOT have been invalidated or dropped; it remains dirty in live cache
            assertEquals(1, store.size());
            assertEquals(0, store.pendingSize());
            store.flushAndRun(true, () -> {});
            assertEquals("v2", written.get("k1"));
            assertEquals(0, store.size());
            assertEquals(0, store.pendingSize());
        }

        // 2. Fallback failure requeues entry with backoff instead of silently dropping it
        AtomicInteger fallbackCalls = new AtomicInteger();
        AtomicLong fallbackNow = new AtomicLong(2_000_000L);
        try (var store = WriteBehindStore.<String, StringBuilder>builder("FallbackRequeueTest")
                .maxCapacity(100)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .maxRetries(1)
                .initialBackoffMillis(10)
                .clockMillis(fallbackNow::get)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    throw new IllegalStateException("batch fail");
                })
                .singleWriterFallback(sb -> {
                    fallbackCalls.incrementAndGet();
                    throw new IllegalStateException("single fail");
                })
                .build()) {
            store.update("r1", StringBuilder::new, sb -> sb.append("r1=keep"));
            assertThrows(IllegalStateException.class, store::flushAll);
            assertEquals(1, store.pendingSize());
            fallbackNow.addAndGet(100);
            store.flushPending();
            assertEquals(1, fallbackCalls.get());
            assertEquals(1, store.pendingSize());
        }

        // 3. Close drain runs retries and single-entry fallback when batch writes fail
        List<String> closeFallback = new CopyOnWriteArrayList<>();
        var closeStore = WriteBehindStore.<String, StringBuilder>builder("CloseDrainTest")
                .maxCapacity(100)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .maxRetries(5)
                .initialBackoffMillis(10)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    throw new IllegalStateException("persistent batch failure");
                })
                .singleWriterFallback(sb -> closeFallback.add(sb.toString()))
                .build();
        closeStore.update("c1", StringBuilder::new, sb -> sb.append("c1=saved"));
        closeStore.close();
        assertEquals(List.of("c1=saved"), closeFallback);
    }

    @Test
    @SuppressWarnings("unchecked")
    void trackedSwarmServiceReactivatesStoreAfterClose() throws Exception {
        var tx = mock(TransactionTemplate.class);
        doAnswer(inv -> {
            ((Consumer<Object>) inv.getArgument(0)).accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        var mapper = mock(TrackedSwarmMapper.class);
        var service = new TrackedSwarmServiceImpl(tx);
        setField(service, "baseMapper", mapper);

        service.closeCache();
        assertDoesNotThrow(service::resetTable);
        verify(mapper).resetTable();
        Downloader downloader = mock(Downloader.class, withSettings().stubOnly());
        when(downloader.getId()).thenReturn("dl-1");
        Torrent torrent = mock(Torrent.class, withSettings().stubOnly());
        when(torrent.getHash()).thenReturn("hash1");
        when(torrent.isPrivate()).thenReturn(false);
        when(torrent.getSize()).thenReturn(1024L);
        when(torrent.getProgress()).thenReturn(0.5);
        Peer peer = mock(Peer.class, withSettings().stubOnly());
        IPAddress ipAddress = new IPAddressString("192.0.2.10").getAddress();
        PeerAddress addr = mock(PeerAddress.class, withSettings().stubOnly());
        when(addr.getAddress()).thenReturn(ipAddress);
        when(addr.getPort()).thenReturn(6881);
        when(peer.getPeerAddress()).thenReturn(addr);
        when(peer.getPeerId()).thenReturn("-qB5000-");
        when(peer.getClientName()).thenReturn("qBittorrent");
        when(peer.getFlags()).thenReturn(new PeerFlag("D"));

        assertDoesNotThrow(() -> service.syncPeers(downloader, torrent, peer));
        assertDoesNotThrow(service::flushAll);
        verify(mapper).upsert(argThat(e ->
                e.getIp().equals(ipAddress.toInetAddress())
                        && e.getPort() == 6881
                        && "hash1".equals(e.getInfoHash())
                        && "dl-1".equals(e.getDownloader())));
        service.closeCache();
    }

    @Test
    void writeBehindStoreLoadsRetainedSnapshotOnCacheMiss() throws Exception {
        AtomicLong now = new AtomicLong(1_000_000L);
        AtomicInteger loaderCalls = new AtomicInteger();
        AtomicInteger batchCalls = new AtomicInteger();

        try (var store = WriteBehindStore.<String, StringBuilder>builder("RetainedReloadTest")
                .maxCapacity(1)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .maxRetries(5)
                .initialBackoffMillis(500)
                .clockMillis(now::get)
                .dirtyPredicate(sb -> sb.length() > 0)
                .clearDirty(sb -> {})
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    if (batchCalls.incrementAndGet() == 1) {
                        throw new IllegalStateException("transient DB failure");
                    }
                })
                .build()) {
            store.update("k1", StringBuilder::new, sb -> sb.append("k1=retained"));
            // Fail first explicit flush so "k1=retained" stays retained in pendingState with backoff
            assertThrows(IllegalStateException.class, store::flushAll);
            assertEquals(1, store.pendingSize());

            // Evict k1 from the 1-entry cache by loading k2
            store.getOrLoad("k2", () -> new StringBuilder("k2=other"));
            // Cache miss on k1 must reload retained snapshot without calling DB loader
            StringBuilder reloaded = store.getOrLoad("k1", () -> {
                loaderCalls.incrementAndGet();
                return new StringBuilder("k1=stale-db");
            });
            assertEquals(0, loaderCalls.get());
            assertEquals("k1=retained", reloaded.toString());
        }
    }

    @Test
    void writeBehindStoreFlushKeyAndDirtyOnlyFlushAll() throws Exception {
        List<String> written = new CopyOnWriteArrayList<>();
        AtomicBoolean failWrite = new AtomicBoolean(false);

        try (var store = WriteBehindStore.<String, com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity>builder("FlushKeyTest")
                .maxCapacity(100)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .maxRetries(3)
                .initialBackoffMillis(100)
                .dirtyPredicate(com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity::isDirty)
                .clearDirty(e -> e.setDirty(false))
                .snapshotter(e -> {
                    var copy = new com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity();
                    copy.setRange(e.getRange());
                    copy.setDirty(true);
                    return copy;
                })
                .batchWriter(batch -> {
                    if (failWrite.get()) {
                        throw new IllegalStateException("forced write failure");
                    }
                    for (var e : batch) {
                        written.add(e.getRange());
                    }
                })
                .build()) {
            var e1 = new com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity();
            e1.setRange("r1");
            e1.setDirty(true);
            var e2 = new com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity();
            e2.setRange("r2");
            e2.setDirty(true);
            // Insert via getOrLoad so entries stay live & dirty until flushed
            store.getOrLoad("k1", () -> e1);
            store.getOrLoad("k2", () -> e2);

            // flushKey("k1") must persist only k1 and leave k2 dirty
            store.flushKey("k1");
            assertEquals(List.of("r1"), written);
            assertTrue(e2.isDirty());
            assertFalse(e1.isDirty());

            // flushAll() must skip clean k1 and write only dirty k2
            written.clear();
            store.flushAll();
            assertEquals(List.of("r2"), written);

            // flushAll() again must write nothing when all live entries are clean
            written.clear();
            store.flushAll();
            assertTrue(written.isEmpty());

            // flushKey must propagate failure and retain entry in pending queue
            var e3 = new com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity();
            e3.setRange("r3");
            e3.setDirty(true);
            store.getOrLoad("k3", () -> e3);
            failWrite.set(true);
            assertThrows(IllegalStateException.class, () -> store.flushKey("k3"));
            assertEquals(1, store.pendingSize());

            // put() must keep entry in live cache without pushing to 1s pending queue
            failWrite.set(false);
            written.clear();
            var e4 = new com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity();
            e4.setRange("r4");
            e4.setDirty(true);
            store.put("k4", e4);
            assertEquals(1, store.pendingSize()); // only failed k3 is queued
            store.flushPending(); // k3 still in backoff, k4 stays live
            assertTrue(written.isEmpty());
        }
    }

    @Test
    void writeBehindStoreStaleRetryDoesNotOverwriteNewerState() throws Exception {
        AtomicLong now = new AtomicLong(0L);
        AtomicBoolean fail = new AtomicBoolean(true);
        List<String> persistedValues = new CopyOnWriteArrayList<>();

        try (var store = WriteBehindStore.<String, StringBuilder>builder("StaleRetryTest")
                .maxCapacity(100)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .maxRetries(5)
                .initialBackoffMillis(200)
                .clockMillis(now::get)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    if (fail.get()) {
                        throw new IllegalStateException("db down");
                    }
                    for (StringBuilder sb : batch) {
                        persistedValues.add(sb.toString());
                    }
                })
                .build()) {
            // 0ms, 200ms, 600ms: value 100 fails 3 times -> next retry deadline at 1400ms
            store.update("k1", StringBuilder::new, sb -> sb.append("100"));
            assertThrows(IllegalStateException.class, store::flushAll);
            now.set(200L);
            store.flushPending();
            now.set(600L);
            store.flushPending();
            assertEquals(1, store.pendingSize());

            // 1000ms: DB recovers, live entry updates to 200 and succeeds via flushAll
            now.set(1000L);
            fail.set(false);
            store.update("k1", StringBuilder::new, sb -> {
                sb.setLength(0);
                sb.append("200");
            });
            store.flushAll();
            assertEquals(List.of("200"), persistedValues);
            assertEquals(0, store.pendingSize());

            // 1500ms (past old 1400ms retry deadline): old snapshot 100 must NOT be written
            now.set(1500L);
            store.flushPending();
            assertEquals(List.of("200"), persistedValues);
        }
    }

    @Test
    void writeBehindStoreFlushAllVsConcurrentPutPreservesReplacement() throws Exception {
        List<String> persisted = new CopyOnWriteArrayList<>();
        CountDownLatch inBatch = new CountDownLatch(1);
        CountDownLatch releaseBatch = new CountDownLatch(1);
        AtomicInteger batchNum = new AtomicInteger();

        try (var store = WriteBehindStore.<String, StringBuilder>builder("ReplaceRaceTest")
                .maxCapacity(100)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    int n = batchNum.incrementAndGet();
                    if (n == 1) {
                        inBatch.countDown();
                        try {
                            assertTrue(releaseBatch.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                    }
                    batch.forEach(sb -> persisted.add(sb.toString()));
                })
                .build()) {
            store.put("k1", new StringBuilder("A"));
            try (var exec = Executors.newSingleThreadExecutor()) {
                Future<?> f = exec.submit(store::flushAll);
                assertTrue(inBatch.await(5, TimeUnit.SECONDS));
                store.put("k1", new StringBuilder("B"));
                releaseBatch.countDown();
                f.get(5, TimeUnit.SECONDS);
            }
            store.flushAll();
            assertEquals("B", persisted.getLast());
        }
    }

    @Test
    void writeBehindStoreBoundsPendingBacklogAndChunksBatches() throws Exception {
        // 1. maxPendingSize caps queued backlog on eviction during sustained DB outage
        try (var bounded = WriteBehindStore.<String, StringBuilder>builder("BoundedBacklogCheck")
                .maxCapacity(1)
                .maxPendingSize(5)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .maxRetries(5)
                .initialBackoffMillis(60_000)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    throw new IllegalStateException("sustained outage");
                })
                .build()) {
            for (int i = 0; i < 12; i++) {
                String val = "v" + i;
                bounded.update("k" + i, StringBuilder::new, sb -> sb.append(val));
            }
            assertTrue(bounded.pendingSize() <= 5, "pendingSize=" + bounded.pendingSize());
        }

        // 2. maxBatchSize splits large recovery flush into bounded chunks
        List<Integer> chunkSizes = new CopyOnWriteArrayList<>();
        List<String> persisted = new CopyOnWriteArrayList<>();
        try (var chunked = WriteBehindStore.<String, StringBuilder>builder("ChunkedBatchTest")
                .maxCapacity(100)
                .maxBatchSize(3)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    chunkSizes.add(batch.size());
                    batch.forEach(sb -> persisted.add(sb.toString()));
                })
                .build()) {
            for (int i = 0; i < 7; i++) {
                String val = "v" + i;
                chunked.update("k" + i, StringBuilder::new, sb -> sb.append(val));
            }
            chunked.flushAll();
            assertEquals(List.of(3, 3, 1), chunkSizes);
            assertEquals(7, persisted.size());
        }
    }

    @Test
    void writeBehindStoreEvictionDuringFlushDoesNotDuplicate() throws Exception {
        List<String> written = new CopyOnWriteArrayList<>();
        CountDownLatch inWriteA = new CountDownLatch(1);
        CountDownLatch releaseWriteA = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger();

        try (var store = WriteBehindStore.<String, StringBuilder>builder("EvictNoDupTest")
                .maxCapacity(1)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    int n = callCount.incrementAndGet();
                    if (n == 1) {
                        inWriteA.countDown();
                        try {
                            assertTrue(releaseWriteA.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                    }
                    batch.forEach(sb -> written.add(sb.toString()));
                })
                .build()) {
            store.update("kA", StringBuilder::new, sb -> sb.append("A"));
            try (var exec = Executors.newSingleThreadExecutor()) {
                Future<?> f = exec.submit(() -> store.flushAndRun(true, () -> {}));
                assertTrue(inWriteA.await(5, TimeUnit.SECONDS));
                // Evict A while A is actively being flushed
                store.update("kB", StringBuilder::new, sb -> sb.append("B"));
                releaseWriteA.countDown();
                f.get(5, TimeUnit.SECONDS);
            }
            store.flushAll();
            assertEquals(1, written.stream().filter("A"::equals).count(), "A must be written only once, got: " + written);
            assertEquals(1, written.stream().filter("B"::equals).count(), "B must be written once, got: " + written);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void writeBehindStoreIsolatesPoisonPillAndStripsNulBytes() throws Exception {
        List<String> persisted = new CopyOnWriteArrayList<>();
        AtomicInteger actionRuns = new AtomicInteger();

        try (var store = WriteBehindStore.<String, StringBuilder>builder("PoisonPillTest")
                .maxCapacity(100)
                .flushIntervalMillis(0)
                .batchThreshold(1000)
                .maxRetries(3)
                .snapshotter(sb -> new StringBuilder(sb.toString()))
                .batchWriter(batch -> {
                    for (StringBuilder sb : batch) {
                        if (sb.toString().contains("poison")) {
                            throw new RuntimeException("bad row", new java.sql.SQLException("invalid byte sequence", "22021"));
                        }
                    }
                    batch.forEach(sb -> persisted.add(sb.toString()));
                })
                .singleWriterFallback(sb -> {
                    if (sb.toString().contains("poison")) {
                        throw new RuntimeException("bad row", new java.sql.SQLException("invalid byte sequence", "22021"));
                    }
                    persisted.add(sb.toString());
                })
                .build()) {
            store.update("good", StringBuilder::new, sb -> sb.append("good=ok"));
            store.update("bad", StringBuilder::new, sb -> sb.append("poison=bad"));

            // Non-transient SQLState 22021 isolates poison pill, writes healthy row, discards poison, and runs action
            assertDoesNotThrow(() -> store.flushAndRun(true, actionRuns::incrementAndGet));
            assertEquals(List.of("good=ok"), persisted);
            assertEquals(1, actionRuns.get());
            assertEquals(0, store.pendingSize());
            assertEquals(0, store.size());
        }

        // Verify NUL bytes in peerId/clientName are stripped before persistence
        var tx = mock(TransactionTemplate.class);
        doAnswer(inv -> {
            ((Consumer<Object>) inv.getArgument(0)).accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        var mapper = mock(PeerConnectionMetricsTrackMapper.class);
        var torrentService = mock(TorrentService.class, withSettings().stubOnly());
        when(torrentService.createIfNotExists(any())).thenReturn(new TorrentEntity(1L, "h1", "t1", 100L, false));
        var trackService = createMetricsTrackService(tx, mapper, torrentService);

        Downloader dl = mock(Downloader.class, withSettings().stubOnly());
        when(dl.getId()).thenReturn("dl-1");
        Torrent torrent = mock(Torrent.class, withSettings().stubOnly());
        when(torrent.getHash()).thenReturn("h1");
        Peer peer = mock(Peer.class, withSettings().stubOnly());
        IPAddress ip = new IPAddressString("192.0.2.55").getAddress();
        PeerAddress addr = mock(PeerAddress.class, withSettings().stubOnly());
        when(addr.getAddress()).thenReturn(ip);
        when(addr.getPort()).thenReturn(51413);
        when(peer.getPeerAddress()).thenReturn(addr);
        when(peer.getPeerId()).thenReturn("-TR\u00004000-");
        when(peer.getClientName()).thenReturn("Trans\u0000mission");
        when(peer.getFlags()).thenReturn(new PeerFlag("D"));

        try {
            trackService.syncPeers(dl, torrent, List.of(peer));
            trackService.flushAll();
            verify(mapper).upsert(argThat(e ->
                    "-TR4000-".equals(e.getPeerId()) && "Transmission".equals(e.getClientName())));
        } finally {
            trackService.closeCache();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void btnSubmitSwarmCursorPreservesMicrosecondsAndReadsLegacyFormat() throws Exception {
        var formatMethod = BtnAbilitySubmitSwarm.class.getDeclaredMethod("formatCursor", Instant.class, long.class);
        formatMethod.setAccessible(true);
        var parseMethod = BtnAbilitySubmitSwarm.class.getDeclaredMethod("parseCursor", String.class);
        parseMethod.setAccessible(true);

        Instant microInstant = Instant.ofEpochSecond(1_700_000_000L, 123_456_000L);
        String encoded = (String) formatMethod.invoke(null, microInstant, 99L);
        assertTrue(encoded.startsWith("v2,"));
        Pair<Instant, Long> parsed = (Pair<Instant, Long>) parseMethod.invoke(null, encoded);
        assertEquals(microInstant, parsed.getLeft());
        assertEquals(99L, parsed.getRight());

        Pair<Instant, Long> legacy = (Pair<Instant, Long>) parseMethod.invoke(null, "1700000000123,42");
        assertEquals(Instant.ofEpochMilli(1_700_000_000_123L), legacy.getLeft());
        assertEquals(42L, legacy.getRight());
    }

    @Test
    void pbhCacheFlushAndInvalidateAllSuppressesOnlyFlushedKeys() throws Exception {
        Set<String> observed = ConcurrentHashMap.newKeySet();
        try (var cache = new PBHCache<String, String>(
                100,
                60L,
                null,
                false,
                false,
                false,
                stream -> stream.forEach(p -> observed.add(p.getLeft()))
        )) {
            for (int i = 0; i < 16; i++) {
                cache.put("exp-" + i, "v");
            }
            Thread.sleep(90);
            for (int i = 0; i < 16; i++) {
                cache.put("live-" + i, "v");
            }
            cache.flushAndInvalidateAll();
            cache.flushPendingRemovals();
            cache.cleanUp();
            cache.flushPendingRemovals();

            for (int i = 0; i < 16; i++) {
                assertTrue(observed.contains("live-" + i), "Missing live-" + i);
                assertTrue(observed.contains("exp-" + i), "Missing exp-" + i);
            }
        }
    }
}
