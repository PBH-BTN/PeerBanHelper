package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.ghostchu.peerbanhelper.databasent.driver.common.InetTypeHandlerForwarder;
import com.ghostchu.peerbanhelper.databasent.driver.common.OffsetDateTimeTypeHandlerForwarder;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerConnectionMetricsMapper;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionMetricsService;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionMetricsTrackService;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerConnectionMetricsServiceImpl;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsEntity;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsTrackEntity;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionAnalyseServiceModuleTest {
    @BeforeAll
    static void initTableInfo() {
        var config = new MybatisConfiguration();
        config.getTypeHandlerRegistry().register(new InetTypeHandlerForwarder());
        config.getTypeHandlerRegistry().register(new OffsetDateTimeTypeHandlerForwarder());
        var assistant = new MapperBuilderAssistant(config, "");
        TableInfoHelper.initTableInfo(assistant, PeerConnectionMetricsTrackEntity.class);
        TableInfoHelper.initTableInfo(assistant, PeerConnectionMetricsEntity.class);
    }

    private static PeerConnectionMetricsTrackEntity track(long id, OffsetDateTime timeframeAt) {
        var entity = new PeerConnectionMetricsTrackEntity();
        entity.setId(id);
        entity.setTimeframeAt(timeframeAt);
        entity.setDownloader("qb-test");
        return entity;
    }

    @Test
    void flushDataHoldsFlushLockAroundFlushAllAndFlushSessionsAndSkipsEmptyTable() {
        PeerConnectionMetricsTrackService trackService = mock(PeerConnectionMetricsTrackService.class);
        PeerConnectionMetricsService metricsService = mock(PeerConnectionMetricsService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        AtomicBoolean inFlushLock = new AtomicBoolean(false);
        AtomicBoolean flushAllRanInLock = new AtomicBoolean(false);
        AtomicBoolean getOneRanInLock = new AtomicBoolean(false);

        doAnswer(inv -> {
            Runnable action = inv.getArgument(0);
            inFlushLock.set(true);
            try {
                action.run();
            } finally {
                inFlushLock.set(false);
            }
            return null;
        }).when(trackService).withFlushLock(any());

        doAnswer(_ -> {
            flushAllRanInLock.set(inFlushLock.get());
            return null;
        }).when(trackService).flushAll();

        when(trackService.getOne(any())).thenAnswer(_ -> {
            getOneRanInLock.set(inFlushLock.get());
            return null;
        });

        SessionAnalyseServiceModule module = new SessionAnalyseServiceModule(trackService, metricsService, tx);
        module.flushData();

        assertTrue(flushAllRanInLock.get());
        assertTrue(getOneRanInLock.get());
        verify(tx, never()).execute(any());
        verify(trackService, never()).list(any(Wrapper.class));
        verify(trackService, never()).deleteEntries(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void flushSessionsBatchesByKeysetAndStopsAtMaxIdSnapshot() {
        PeerConnectionMetricsTrackService trackService = mock(PeerConnectionMetricsTrackService.class);
        PeerConnectionMetricsService metricsService = mock(PeerConnectionMetricsService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);

        OffsetDateTime day1 = OffsetDateTime.parse("2026-12-30T00:00:00Z");
        OffsetDateTime day2 = OffsetDateTime.parse("2026-12-31T00:00:00Z");
        List<PeerConnectionMetricsTrackEntity> allRows = List.of(
                track(1L, day1),
                track(2L, day2),
                track(3L, day1),
                track(4L, day2),
                track(5L, day1),
                // Row inserted after maxId snapshot (id=6) must not be fetched in this pass.
                track(6L, day1)
        );
        List<List<PeerConnectionMetricsTrackEntity>> expectedBatches = List.of(
                List.of(allRows.get(0), allRows.get(1)),
                List.of(allRows.get(2), allRows.get(3)),
                List.of(allRows.get(4))
        );

        when(trackService.getOne(any())).thenReturn(track(5L, day1));

        AtomicInteger txCount = new AtomicInteger(0);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });

        List<String> capturedSql = new ArrayList<>();
        List<Long> lowerBounds = new ArrayList<>();
        List<Long> upperBounds = new ArrayList<>();
        var gtPattern = java.util.regex.Pattern.compile("id\\s*>\\s*#\\{ew\\.paramNameValuePairs\\.(\\w+)}");
        var lePattern = java.util.regex.Pattern.compile("id\\s*<=\\s*#\\{ew\\.paramNameValuePairs\\.(\\w+)}");
        when(trackService.list(any(Wrapper.class))).thenAnswer(inv -> {
            LambdaQueryWrapper<PeerConnectionMetricsTrackEntity> wrapper = inv.getArgument(0);
            String sql = wrapper.getSqlSegment();
            capturedSql.add(sql);
            var params = wrapper.getParamNameValuePairs();
            var gtMatcher = gtPattern.matcher(sql);
            var leMatcher = lePattern.matcher(sql);
            assertTrue(gtMatcher.find(), "Expected keyset lower bound parameter in SQL: " + sql);
            assertTrue(leMatcher.find(), "Expected snapshot upper bound parameter in SQL: " + sql);
            long lower = ((Number) params.get(gtMatcher.group(1))).longValue();
            long upper = ((Number) params.get(leMatcher.group(1))).longValue();
            lowerBounds.add(lower);
            upperBounds.add(upper);
            txCount.incrementAndGet();
            return allRows.stream()
                    .filter(row -> row.getId() > lower && row.getId() <= upper)
                    .sorted(java.util.Comparator.comparingLong(PeerConnectionMetricsTrackEntity::getId))
                    .limit(2)
                    .toList();
        });

        when(metricsService.aggregating(any())).thenAnswer(inv -> List.of(new PeerConnectionMetricsEntity()));

        SessionAnalyseServiceModule module = new SessionAnalyseServiceModule(trackService, metricsService, tx);
        module.flushSessions(2);

        assertEquals(3, txCount.get());
        assertEquals(List.of(0L, 2L, 4L), lowerBounds);
        assertEquals(List.of(5L, 5L, 5L), upperBounds);
        verify(tx, times(3)).execute(any());

        // Verify each batch orders by id, uses LIMIT 2, and calls aggregating -> saveAggregating(false) -> deleteEntries.
        for (String sql : capturedSql) {
            assertTrue(sql.contains("id >"), "Expected keyset lower bound in SQL: " + sql);
            assertTrue(sql.contains("id <="), "Expected snapshot upper bound in SQL: " + sql);
            assertTrue(sql.contains("ORDER BY id ASC"), "Expected ascending id ordering in SQL: " + sql);
            assertTrue(sql.contains("LIMIT 2"), "Expected LIMIT 2 in SQL: " + sql);
            assertFalse(sql.contains("timeframe_at"), "Should not filter by timeframe_at: " + sql);
        }

        InOrder order = inOrder(metricsService, trackService);
        for (List<PeerConnectionMetricsTrackEntity> batch : expectedBatches) {
            order.verify(metricsService).aggregating(batch);
            order.verify(metricsService).saveAggregating(any(), eq(false));
            order.verify(trackService).deleteEntries(batch);
        }
        verify(metricsService, never()).aggregating(org.mockito.ArgumentMatchers.argThat(
                list -> list.stream().anyMatch(e -> e.getId() == 6L)
        ));
        verify(trackService, never()).deleteEntries(org.mockito.ArgumentMatchers.argThat(
                list -> list.stream().anyMatch(e -> e.getId() == 6L)
        ));
        verify(trackService, times(3)).list(any(Wrapper.class));
    }

    @Test
    void entityMergeIncludesLocalNotInterestedAndAllCounters() {
        PeerConnectionMetricsEntity base = new PeerConnectionMetricsEntity()
                .setTotalConnections(1)
                .setIncomingConnections(2)
                .setRemoteRefuseTransferToClient(3)
                .setRemoteAcceptTransferToClient(4)
                .setLocalRefuseTransferToPeer(5)
                .setLocalAcceptTransferToPeer(6)
                .setLocalNotInterested(7)
                .setQuestionStatus(8)
                .setOptimisticUnchoke(9)
                .setFromDHT(10)
                .setFromPEX(11)
                .setFromLSD(12)
                .setFromTrackerOrOther(13)
                .setRc4Encrypted(14)
                .setPlainTextEncrypted(15)
                .setUtpSocket(16)
                .setTcpSocket(17);

        PeerConnectionMetricsEntity appender = new PeerConnectionMetricsEntity()
                .setTotalConnections(10)
                .setIncomingConnections(20)
                .setRemoteRefuseTransferToClient(30)
                .setRemoteAcceptTransferToClient(40)
                .setLocalRefuseTransferToPeer(50)
                .setLocalAcceptTransferToPeer(60)
                .setLocalNotInterested(70)
                .setQuestionStatus(80)
                .setOptimisticUnchoke(90)
                .setFromDHT(100)
                .setFromPEX(110)
                .setFromLSD(120)
                .setFromTrackerOrOther(130)
                .setRc4Encrypted(140)
                .setPlainTextEncrypted(150)
                .setUtpSocket(160)
                .setTcpSocket(170);

        base.merge(appender);

        assertEquals(11, base.getTotalConnections());
        assertEquals(22, base.getIncomingConnections());
        assertEquals(33, base.getRemoteRefuseTransferToClient());
        assertEquals(44, base.getRemoteAcceptTransferToClient());
        assertEquals(55, base.getLocalRefuseTransferToPeer());
        assertEquals(66, base.getLocalAcceptTransferToPeer());
        assertEquals(77, base.getLocalNotInterested());
        assertEquals(88, base.getQuestionStatus());
        assertEquals(99, base.getOptimisticUnchoke());
        assertEquals(110, base.getFromDHT());
        assertEquals(121, base.getFromPEX());
        assertEquals(132, base.getFromLSD());
        assertEquals(143, base.getFromTrackerOrOther());
        assertEquals(154, base.getRc4Encrypted());
        assertEquals(165, base.getPlainTextEncrypted());
        assertEquals(176, base.getUtpSocket());
        assertEquals(187, base.getTcpSocket());
    }

    @Test
    void saveAggregatingWritesOverwritingEntityAndMergesWhenNotOverwriting() {
        PeerConnectionMetricsMapper mapper = mock(PeerConnectionMetricsMapper.class);
        PeerConnectionMetricsServiceImpl service = new PeerConnectionMetricsServiceImpl(mock(TransactionTemplate.class)) {
            {
                this.baseMapper = mapper;
            }
        };

        OffsetDateTime ts = OffsetDateTime.parse("2026-12-31T00:00:00Z");

        // overwrite = true
        PeerConnectionMetricsEntity existingOverwrite = new PeerConnectionMetricsEntity()
                .setId(42L)
                .setTimeframeAt(ts)
                .setDownloader("qb-test")
                .setTotalConnections(100)
                .setLocalNotInterested(5);
        PeerConnectionMetricsEntity incomingOverwrite = new PeerConnectionMetricsEntity()
                .setTimeframeAt(ts)
                .setDownloader("qb-test")
                .setTotalConnections(7)
                .setLocalNotInterested(2);
        when(mapper.selectOne(any())).thenReturn(existingOverwrite);

        service.saveAggregating(List.of(incomingOverwrite), true);

        ArgumentCaptor<PeerConnectionMetricsEntity> captor = ArgumentCaptor.forClass(PeerConnectionMetricsEntity.class);
        verify(mapper).insertOrUpdate(captor.capture());
        PeerConnectionMetricsEntity overwritten = captor.getValue();
        assertEquals(42L, overwritten.getId());
        assertEquals(7, overwritten.getTotalConnections());
        assertEquals(2, overwritten.getLocalNotInterested());

        // overwrite = false
        PeerConnectionMetricsEntity existingMerge = new PeerConnectionMetricsEntity()
                .setId(99L)
                .setTimeframeAt(ts)
                .setDownloader("qb-test")
                .setTotalConnections(10)
                .setLocalNotInterested(3);
        PeerConnectionMetricsEntity incomingMerge = new PeerConnectionMetricsEntity()
                .setTimeframeAt(ts)
                .setDownloader("qb-test")
                .setTotalConnections(5)
                .setLocalNotInterested(4);
        when(mapper.selectOne(any())).thenReturn(existingMerge);

        service.saveAggregating(List.of(incomingMerge), false);

        verify(mapper, times(2)).insertOrUpdate(captor.capture());
        PeerConnectionMetricsEntity merged = captor.getValue();
        assertEquals(99L, merged.getId());
        assertEquals(15, merged.getTotalConnections());
        assertEquals(7, merged.getLocalNotInterested());
    }
}
