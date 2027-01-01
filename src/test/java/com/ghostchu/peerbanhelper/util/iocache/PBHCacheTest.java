package com.ghostchu.peerbanhelper.util.iocache;

import com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class PBHCacheTest {
    @Test
    void sameKeyLoadsOnceAndDifferentKeysProceedWhileLoading() throws Exception {
        var loads = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var writes = new ArrayList<Integer>();
        var cache = new PBHCache<Integer, AtomicInteger>(16, v -> new AtomicInteger(v.get()),
                batch -> batch.forEach(v -> writes.add(v.get())));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = IntStream.range(0, 100).mapToObj(_ -> executor.submit(() ->
                    cache.compute(1, () -> {
                        loads.incrementAndGet();
                        entered.countDown();
                        await(release);
                        return new AtomicInteger();
                    }, AtomicInteger::incrementAndGet))).toList();
            try {
                await(entered);
                // Same initial map bin as 1. The loader must not hold a map bin lock.
                assertEquals(1, executor.submit(() -> cache.compute(17, AtomicInteger::new,
                        AtomicInteger::incrementAndGet)).get(3, TimeUnit.SECONDS));
            } finally {
                release.countDown();
            }
            for (var result : results) result.get();
        }
        assertEquals(1, loads.get());
        cache.flushAll();
        assertEquals(List.of(1, 100), writes.stream().sorted().toList());
    }

    @Test
    void slowWriteCannotClearANewerVersionOrReleaseItUnderPressure() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var saved = new ArrayList<Long>();
        var cache = new PBHCache<Integer, PCBRangeEntity>(16, PCBRangeEntity::snapshot, batch -> {
            entered.countDown();
            await(release);
            saved.add(batch.getFirst().getLastReportUploaded());
        });
        cache.compute(1, PCBRangeEntity::new, v -> { v.setLastReportUploaded(10); return null; });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var flush = executor.submit(() -> cache.maintain(true));
            try {
                await(entered);
                cache.compute(1, () -> fail("reloaded before commit"), v -> {
                    v.setLastReportUploaded(11);
                    return null;
                });
            } finally {
                release.countDown();
            }
            flush.get();
        }
        cache.flushAll();
        cache.flushAll();
        assertEquals(List.of(10L, 11L), saved);
        cache.maintain(true);
        assertEquals(0L, cache.compute(1, PCBRangeEntity::new, PCBRangeEntity::getLastReportUploaded).longValue());
    }

    @Test
    void failureRetainsDirtyDataButDoesNotPinCleanEntries() {
        var failures = new AtomicInteger();
        var saved = new ArrayList<Integer>();
        var cache = new PBHCache<Integer, Integer>(16, v -> v, batch -> {
            if (failures.getAndDecrement() > 0) throw new IllegalStateException("rollback");
            saved.addAll(batch);
        });
        cache.put(1, 10);
        cache.flushAll();
        cache.put(2, 20);
        failures.set(3);
        assertThrows(IllegalStateException.class, () -> cache.maintain(true));
        PBHCache.periodic(cache::flushAll).run();
        assertEquals(11, cache.compute(1, () -> 11, v -> v).intValue());
        assertEquals(20, cache.compute(2, () -> fail("lost pending write"), v -> v).intValue());
        assertThrows(IllegalStateException.class, cache::close);
        assertThrows(IllegalStateException.class, () -> cache.put(3, 30));
        cache.start();
        cache.start();
        cache.close();
        assertEquals(List.of(10, 11, 20), saved.stream().sorted().toList());
    }

    @Test
    void activeSetWithinCapacityFlushesInSmallBatches() {
        var loads = new AtomicInteger();
        var writes = new AtomicInteger();
        var cache = new PBHCache<Integer, AtomicInteger>(10_000, v -> new AtomicInteger(v.get()), batch -> {
            assertTrue(batch.size() <= 256);
            writes.addAndGet(batch.size());
        });
        for (int wave = 0; wave < 4; wave++) {
            for (int key = 0; key < 10_000; key++) {
                int count = cache.compute(key, () -> {
                    loads.incrementAndGet();
                    return new AtomicInteger();
                }, AtomicInteger::incrementAndGet);
                assertEquals(wave + 1, count);
            }
            cache.maintain(false);
            assertEquals(wave * 10_000, writes.get());
            cache.flushAll();
        }
        cache.close();
        assertEquals(10_000, loads.get());
        assertEquals(40_000, writes.get());
    }

    @Test
    void consumedObservationsRequireANewSampleAndResetDiscardsOldWrites() {
        var saved = new ArrayList<String>();
        var cache = new PBHCache<String, String>(16, v -> v, saved::addAll);
        cache.put("today", "a");
        cache.put("today", "b");
        cache.withFlushLock(() -> {
            cache.flushAll();
            cache.put("tomorrow", "c");
        });
        cache.flushAll();
        cache.flushAll();
        assertEquals(List.of("b", "c"), saved);
        cache.put("today", "b");
        cache.put("tomorrow", "d");
        assertThrows(IllegalStateException.class, () -> cache.discard(_ -> true, () -> {
            throw new IllegalStateException("delete failed");
        }));
        cache.discard("tomorrow"::equals, () -> {});
        cache.close();
        assertEquals(List.of("b", "c", "b"), saved);
    }

    @Test
    void idleWriteEvictsAndMaintenanceRestartsAfterClose() throws Exception {
        var saved = new ArrayList<Integer>();
        var cache = new PBHCache<Integer, Integer>(16, Duration.ZERO, v -> v, saved::addAll);
        cache.put(1, 1);
        cache.maintain(false);
        assertEquals(List.of(1), saved);
        assertEquals(2, cache.compute(1, () -> 2, v -> v).intValue());
        cache.start();
        var task = PBHCache.class.getDeclaredField("maintenance");
        task.setAccessible(true);
        var first = (java.util.concurrent.ScheduledFuture<?>) task.get(cache);
        cache.close();
        assertTrue(first.isCancelled());
        cache.start();
        try {
            assertNotSame(first, task.get(cache));
            cache.put(1, 3);
        } finally {
            cache.close();
        }
        assertEquals(List.of(1, 2, 3), saved);
    }

    @Test
    void loaderFailureDoesNotPoisonTheKeyOrFlushOtherEntries() {
        var saved = new ArrayList<Integer>();
        var cache = new PBHCache<Integer, Integer>(16, v -> v, saved::addAll);
        cache.put(1, 1);
        assertThrows(IllegalStateException.class, () ->
                cache.compute(2, () -> { throw new IllegalStateException("load"); }, v -> v));
        cache.compute(2, () -> 2, v -> v);
        assertTrue(saved.isEmpty());
        cache.flush(2);
        assertEquals(List.of(2), saved);
        cache.close();
        assertEquals(List.of(2, 1), saved);
    }

    @Test
    void hitPromotesAnEntryAndFlushDoesNotChangeRecency() {
        var saved = new ArrayList<Integer>();
        var cache = new PBHCache<Integer, Integer>(2, v -> v, saved::addAll);
        cache.put(1, 10);
        cache.put(2, 20);
        cache.compute(1, () -> fail("unexpected miss"), v -> v);
        cache.flushAll();
        cache.put(3, 30);
        assertEquals(10, cache.compute(1, () -> fail("lost hot key"), v -> v).intValue());
        assertEquals(22, cache.compute(2, () -> 22, v -> v).intValue());
        assertTrue(saved.contains(30));
    }

    @Test
    void failedEvictionKeepsTheOldValueAndBlocksAdmissionUntilRetry() {
        var attempts = new AtomicInteger();
        var saved = new ArrayList<Integer>();
        var cache = new PBHCache<Integer, Integer>(1, v -> v, batch -> {
            if (attempts.getAndIncrement() == 0) throw new IllegalStateException("rollback");
            saved.addAll(batch);
        });
        cache.put(1, 10);
        assertThrows(IllegalStateException.class, () -> cache.compute(2, () -> fail("admitted"), v -> v));
        assertEquals(10, cache.compute(1, () -> fail("lost dirty value"), v -> v).intValue());
        cache.put(2, 20);
        assertEquals(List.of(10), saved);
        cache.close();
        assertEquals(List.of(10, 20), saved);
    }

    @Test
    void promotionDuringEvictionPreservesTheNewVersion() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var saved = new ArrayList<Integer>();
        var cache = new PBHCache<Integer, Integer>(2, v -> v, batch -> {
            entered.countDown();
            await(release);
            saved.addAll(batch);
        });
        cache.put(1, 10);
        cache.put(2, 20);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var eviction = executor.submit(() -> cache.put(3, 30));
            try {
                await(entered);
                cache.put(1, 11);
            } finally {
                release.countDown();
            }
            eviction.get();
        }
        assertEquals(11, cache.compute(1, () -> fail("evicted a promoted key"), v -> v).intValue());
        assertEquals(List.of(10, 20), saved);
        cache.close();
        assertEquals(List.of(10, 11, 20, 30), saved.stream().sorted().toList());
    }

    @Test
    void zeroCapacityWritesThroughAndNegativeCapacityFails() {
        var saved = new ArrayList<Integer>();
        assertThrows(IllegalArgumentException.class, () -> new PBHCache<Integer, Integer>(-1, v -> v, saved::addAll));
        var cache = new PBHCache<Integer, Integer>(0, v -> v, saved::addAll);
        cache.put(1, 10);
        cache.compute(1, () -> 11, v -> v);
        assertEquals(List.of(10, 11), saved);
    }

    @Test
    void concurrentChurnPreservesEveryIncrementAcrossEvictions() throws Exception {
        record Counter(int key, AtomicInteger value) {}
        var stored = new java.util.concurrent.atomic.AtomicIntegerArray(32);
        var cache = new PBHCache<Integer, Counter>(4,
                c -> new Counter(c.key(), new AtomicInteger(c.value().get())),
                batch -> batch.forEach(c -> stored.set(c.key(), c.value().get())));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = IntStream.range(0, 8).mapToObj(offset -> executor.submit(() -> {
                for (int i = 0; i < 320; i++) {
                    int key = (offset + i) % stored.length();
                    cache.compute(key, () -> new Counter(key, new AtomicInteger(stored.get(key))),
                            c -> c.value().incrementAndGet());
                }
            })).toList();
            for (var job : jobs) job.get();
        }
        cache.close();
        for (int key = 0; key < stored.length(); key++) assertEquals(80, stored.get(key));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
