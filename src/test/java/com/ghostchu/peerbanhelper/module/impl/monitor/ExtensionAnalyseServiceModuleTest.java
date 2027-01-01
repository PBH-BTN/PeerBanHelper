package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.ghostchu.peerbanhelper.databasent.driver.common.InetTypeHandlerForwarder;
import com.ghostchu.peerbanhelper.databasent.driver.common.OffsetDateTimeTypeHandlerForwarder;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionExtensionsService;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionExtensionsTrackService;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsEntity;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsTrackEntity;
import com.ghostchu.peerbanhelper.util.Pair;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

class ExtensionAnalyseServiceModuleTest {
    @BeforeAll
    static void initTableInfo() {
        var config = new MybatisConfiguration();
        config.getTypeHandlerRegistry().register(new InetTypeHandlerForwarder());
        config.getTypeHandlerRegistry().register(new OffsetDateTimeTypeHandlerForwarder());
        var assistant = new MapperBuilderAssistant(config, "");
        TableInfoHelper.initTableInfo(assistant, PeerConnectionExtensionsTrackEntity.class);
        TableInfoHelper.initTableInfo(assistant, PeerConnectionExtensionsEntity.class);
    }

    private static PeerConnectionExtensionsTrackEntity track(long id, OffsetDateTime timeframeAt, String extension) {
        var entity = new PeerConnectionExtensionsTrackEntity();
        entity.setId(id);
        entity.setTimeframeAt(timeframeAt);
        entity.setDownloader("qb-test");
        entity.setExtension(extension);
        return entity;
    }

    private static TransactionTemplate immediateTx() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        doAnswer(inv -> {
            Consumer<TransactionStatus> callback = inv.getArgument(0);
            callback.accept(mock(TransactionStatus.class));
            return null;
        }).when(tx).executeWithoutResult(any());
        return tx;
    }

    @Test
    @SuppressWarnings("unchecked")
    void flushDataLockedRetainsTodaysEntriesAndOverwritesSummaryAcrossRepeatedFlushes() {
        PeerConnectionExtensionsTrackService trackService = mock(PeerConnectionExtensionsTrackService.class);
        PeerConnectionExtensionsService extService = mock(PeerConnectionExtensionsService.class);
        TransactionTemplate tx = immediateTx();

        OffsetDateTime today = OffsetDateTime.parse("2027-01-02T00:00:00Z");
        List<PeerConnectionExtensionsTrackEntity> todayRows = List.of(
                track(1L, today, "ut_metadata"),
                track(2L, today, "ut_pex")
        );
        List<PeerConnectionExtensionsEntity> aggregated = List.of(
                new PeerConnectionExtensionsEntity().setTimeframeAt(today).setDownloader("qb-test").setExtension("ut_metadata").setSupportCounter(1L)
        );

        AtomicInteger listCall = new AtomicInteger(0);
        when(trackService.list(any(Wrapper.class))).thenAnswer(inv -> {
            LambdaQueryWrapper<PeerConnectionExtensionsTrackEntity> wrapper = inv.getArgument(0);
            String sql = wrapper.getSqlSegment();
            listCall.incrementAndGet();
            if (sql.contains("<>") || sql.contains("!=")) {
                return List.of();
            }
            return todayRows;
        });
        when(extService.aggregating(todayRows)).thenReturn(aggregated);

        ExtensionAnalyseServiceModule module = new ExtensionAnalyseServiceModule(trackService, extService, tx);
        module.flushDataLocked(today);
        module.flushDataLocked(today);

        assertEquals(4, listCall.get());
        verify(extService, times(2)).aggregating(todayRows);
        verify(extService, times(2)).saveAggregating(aggregated, true);
        verify(extService, never()).saveAggregating(any(), eq(false));
        verify(trackService, never()).deleteEntries(any());
        verify(trackService, times(2)).discardCacheExcept(today);
        verify(trackService, times(2)).flushAll();
    }

    @Test
    @SuppressWarnings("unchecked")
    void flushDataLockedFinalizesOldDayWithOverwriteDeletesOldEntriesAndDiscardsCacheBeforeToday() {
        PeerConnectionExtensionsTrackService trackService = mock(PeerConnectionExtensionsTrackService.class);
        PeerConnectionExtensionsService extService = mock(PeerConnectionExtensionsService.class);
        TransactionTemplate tx = immediateTx();

        OffsetDateTime yesterday = OffsetDateTime.parse("2027-01-01T00:00:00Z");
        OffsetDateTime today = OffsetDateTime.parse("2027-01-02T00:00:00Z");
        List<PeerConnectionExtensionsTrackEntity> oldRows = List.of(
                track(1L, yesterday, "ut_metadata"),
                track(2L, yesterday, "ut_metadata")
        );
        List<PeerConnectionExtensionsTrackEntity> todayRows = List.of(
                track(3L, today, "ut_pex")
        );
        List<PeerConnectionExtensionsEntity> oldAgg = List.of(
                new PeerConnectionExtensionsEntity().setTimeframeAt(yesterday).setDownloader("qb-test").setExtension("ut_metadata").setSupportCounter(2L)
        );
        List<PeerConnectionExtensionsEntity> todayAgg = List.of(
                new PeerConnectionExtensionsEntity().setTimeframeAt(today).setDownloader("qb-test").setExtension("ut_pex").setSupportCounter(1L)
        );

        when(trackService.list(any(Wrapper.class))).thenAnswer(inv -> {
            LambdaQueryWrapper<PeerConnectionExtensionsTrackEntity> wrapper = inv.getArgument(0);
            String sql = wrapper.getSqlSegment();
            if (sql.contains("<>") || sql.contains("!=")) {
                return oldRows;
            }
            return todayRows;
        });
        when(extService.aggregating(oldRows)).thenReturn(oldAgg);
        when(extService.aggregating(todayRows)).thenReturn(todayAgg);

        ExtensionAnalyseServiceModule module = new ExtensionAnalyseServiceModule(trackService, extService, tx);
        module.flushDataLocked(today);

        InOrder order = inOrder(trackService, extService);
        order.verify(trackService).flushAll();
        order.verify(extService).aggregating(oldRows);
        order.verify(extService).saveAggregating(oldAgg, true);
        order.verify(trackService).deleteEntries(oldRows);
        order.verify(trackService).discardCacheExcept(today);
        order.verify(extService).aggregating(todayRows);
        order.verify(extService).saveAggregating(todayAgg, true);
        verify(trackService, never()).deleteEntries(todayRows);
    }

    @Test
    void pbhCacheDiscardIfRemovesMatchingKeysFromCacheAndPendingRemovalsWithoutWriteBack() throws Exception {
        List<String> flushedKeys = new ArrayList<>();
        Consumer<Stream<Pair<String, String>>> callback = stream ->
                stream.forEach(pair -> flushedKeys.add(pair.getLeft()));

        PBHCache<String, String> cache = new PBHCache<>(null, null, null, false, false, false, callback);
        try {
            cache.put("old-live", "v1");
            cache.put("old-evicted", "v2");
            cache.put("today-live", "v3");
            // Explicit invalidate queues "old-evicted" into pendingRemovals without flushing yet.
            cache.invalidate("old-evicted");

            cache.discardIf(key -> key.startsWith("old-"));

            assertNull(cache.getIfPresent("old-live"));
            assertNull(cache.getIfPresent("old-evicted"));
            assertEquals("v3", cache.getIfPresent("today-live"));

            cache.flushPendingRemovals();
            assertTrue(flushedKeys.isEmpty(), "Discarded pending removal must not be flushed back: " + flushedKeys);

            cache.flushAll();
            assertEquals(List.of("today-live"), flushedKeys);
            assertFalse(flushedKeys.contains("old-live"));
            assertFalse(flushedKeys.contains("old-evicted"));
        } finally {
            cache.close();
        }
    }

    @Test
    void pbhCacheFlushAllPropagatesPendingRemovalFailureAndRetainsBatchForRetry() throws Exception {
        List<String> flushedKeys = new ArrayList<>();
        AtomicInteger attempt = new AtomicInteger(0);
        Consumer<Stream<Pair<String, String>>> callback = stream -> {
            List<Pair<String, String>> items = stream.toList();
            if (items.isEmpty()) {
                return;
            }
            if (attempt.getAndIncrement() == 0) {
                throw new IllegalStateException("simulated write failure");
            }
            items.forEach(pair -> flushedKeys.add(pair.getLeft()));
        };

        PBHCache<String, String> cache = new PBHCache<>(null, null, null, false, false, false, callback);
        try {
            cache.put("evicted-key", "v1");
            cache.invalidate("evicted-key");

            assertThrows(IllegalStateException.class, cache::flushAll);
            assertTrue(flushedKeys.isEmpty());

            cache.flushAll();
            assertEquals(List.of("evicted-key"), flushedKeys);
        } finally {
            cache.close();
        }
    }
}
