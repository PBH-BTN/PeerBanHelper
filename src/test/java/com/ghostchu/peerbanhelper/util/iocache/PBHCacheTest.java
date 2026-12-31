package com.ghostchu.peerbanhelper.util.iocache;

import com.ghostchu.peerbanhelper.util.helpstatus.CanDirty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PBHCacheTest {

    @Test
    void readWriteCoalescing() {
        AtomicInteger flushCalls = new AtomicInteger();
        AtomicInteger flushedItems = new AtomicInteger();
        Map<String, MutableValue> db = new ConcurrentHashMap<>();

        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-coalesce")
                .maxSize(100)
                .flushInterval(null)
                .memoryGuard(false)
                .flusher(entries -> {
                    flushCalls.incrementAndGet();
                    flushedItems.addAndGet(entries.size());
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), new MutableValue(e.getValue().value));
                    }
                })
                .build()) {

            for (int i = 1; i <= 10; i++) {
                int v = i;
                cache.update("k1", _ -> new MutableValue(0), mv -> mv.value = v);
            }
            cache.put("k2", new MutableValue(1));
            cache.put("k2", new MutableValue(2));
            cache.put("k2", new MutableValue(3));

            assertEquals(0, flushCalls.get(), "No flush should happen before explicit flush()");
            assertEquals(2, cache.stats().dirtyCount());

            cache.flush();

            assertEquals(1, flushCalls.get());
            assertEquals(2, flushedItems.get());
            assertEquals(10, db.get("k1").value);
            assertEquals(3, db.get("k2").value);
            assertEquals(0, cache.stats().dirtyCount());
            assertEquals(10, cache.getIfPresent("k1").value);
        }
    }

    @Test
    @Timeout(5)
    void hotObjectPeriodicFlushWithoutEviction() throws Exception {
        AtomicInteger loaderCalls = new AtomicInteger();
        AtomicInteger flushCount = new AtomicInteger();
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-periodic")
                .maxSize(100)
                .expireAfterAccess(Duration.ofSeconds(10))
                .flushInterval(Duration.ofMillis(60))
                .scheduler(scheduler)
                .memoryGuard(false)
                .loader(k -> {
                    loaderCalls.incrementAndGet();
                    return new MutableValue(db.getOrDefault(k, 0));
                })
                .flusher(entries -> {
                    flushCount.incrementAndGet();
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build()) {

            for (int i = 1; i <= 5; i++) {
                int v = i;
                cache.update("hot", mv -> mv.value = v);
                Thread.sleep(25);
            }

            // Wait for at least one periodic flush
            long deadline = System.currentTimeMillis() + 2000;
            while (db.getOrDefault("hot", 0) < 5 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            assertTrue(flushCount.get() >= 1, "Periodic flush should have persisted hot object");
            assertEquals(5, db.get("hot"));
            assertEquals(1, loaderCalls.get(), "Hot object should remain cached and not be reloaded");
            assertEquals(5, cache.get("hot").value);
            assertEquals(1, loaderCalls.get());
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    @Timeout(5)
    void concurrentWriteDuringFlushPreservesDirtyState() throws Exception {
        CountDownLatch flushStarted = new CountDownLatch(1);
        CountDownLatch allowFlushFinish = new CountDownLatch(1);
        AtomicInteger flushCalls = new AtomicInteger();
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();

        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-versioning")
                .maxSize(100)
                .flushInterval(null)
                .memoryGuard(false)
                .flusher(entries -> {
                    int call = flushCalls.incrementAndGet();
                    if (call == 1) {
                        flushStarted.countDown();
                        try {
                            allowFlushFinish.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build()) {

            cache.put("k", new MutableValue(1));

            ExecutorService pool = Executors.newSingleThreadExecutor();
            var flushFuture = pool.submit(cache::flush);
            assertTrue(flushStarted.await(2, TimeUnit.SECONDS));

            // Write a newer value while the first flush is in flight
            cache.put("k", new MutableValue(2));

            allowFlushFinish.countDown();
            flushFuture.get(2, TimeUnit.SECONDS);
            pool.shutdownNow();

            assertEquals(1, cache.stats().dirtyCount(), "Entry written during flush must remain dirty");

            // Second flush must persist value 2
            cache.flush();
            assertEquals(2, flushCalls.get());
            assertEquals(2, db.get("k"));
            assertEquals(0, cache.stats().dirtyCount());
        }
    }

    @Test
    @Timeout(5)
    void readAfterEvictionConsistency() throws Exception {
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();
        db.put("k", 1);
        CountDownLatch flushEntered = new CountDownLatch(1);
        CountDownLatch releaseFlush = new CountDownLatch(1);
        CountDownLatch flushCompleted = new CountDownLatch(1);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-evict-consistency")
                .maxSize(100)
                .expireAfterAccess(Duration.ofMillis(50))
                .flushInterval(Duration.ofMillis(80))
                .scheduler(scheduler)
                .memoryGuard(false)
                .loader(k -> new MutableValue(db.getOrDefault(k, 0)))
                .flusher(entries -> {
                    flushEntered.countDown();
                    try {
                        releaseFlush.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                    flushCompleted.countDown();
                })
                .build()) {

            cache.put("k", new MutableValue(42));
            assertTrue(flushEntered.await(2, TimeUnit.SECONDS));

            // While dirty entry is being flushed, reading it MUST return 42 (not stale DB value 1)
            assertEquals(42, cache.get("k").value);
            releaseFlush.countDown();

            assertTrue(flushCompleted.await(2, TimeUnit.SECONDS), "Flush should complete within timeout");
            assertEquals(42, db.get("k"));
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void maxSizeEviction() throws Exception {
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-maxsize")
                .maxSize(5)
                .flushInterval(Duration.ofMillis(50))
                .scheduler(scheduler)
                .memoryGuard(false)
                .flusher(entries -> {
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build()) {

            for (int i = 0; i < 10; i++) {
                cache.put("k" + i, new MutableValue(i));
                Thread.sleep(5);
            }

            long deadline = System.currentTimeMillis() + 2000;
            while (cache.size() > 5 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            assertTrue(cache.size() <= 5, "Cache size should be bounded to maxSize=5, got " + cache.size());
            // All evicted dirty entries must have been flushed to DB first
            for (int i = 0; i < 5; i++) {
                assertEquals(i, db.get("k" + i), "Evicted dirty entry k" + i + " must be flushed before removal");
            }
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    @Timeout(5)
    void expireAfterAccess() throws Exception {
        AtomicInteger flushed = new AtomicInteger();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-expire")
                .maxSize(100)
                .expireAfterAccess(Duration.ofMillis(60))
                .flushInterval(Duration.ofMillis(50))
                .scheduler(scheduler)
                .memoryGuard(false)
                .loader(k -> new MutableValue(99))
                .flusher(entries -> flushed.addAndGet(entries.size()))
                .build()) {

            // Load a clean entry and put a dirty entry
            assertEquals(99, cache.get("clean").value);
            cache.put("dirty", new MutableValue(1));

            long deadline = System.currentTimeMillis() + 2000;
            while (cache.size() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            assertEquals(0, cache.size());
            assertEquals(1, flushed.get(), "Only dirty entry should be flushed on idle expiry");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void flusherExceptionRetainsDirtyState() {
        AtomicInteger attempts = new AtomicInteger();
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();

        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-retry")
                .maxSize(100)
                .flushInterval(null)
                .memoryGuard(false)
                .flusher(entries -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new IllegalStateException("Transient DB lock");
                    }
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build()) {

            cache.put("k", new MutableValue(77));
            assertThrows(IllegalStateException.class, cache::flush); // First attempt fails and propagates
            assertEquals(1, attempts.get());
            assertEquals(1, cache.stats().dirtyCount(), "Failed flush must retain dirty state");
            assertNull(db.get("k"));

            cache.flush(); // Second attempt succeeds
            assertEquals(2, attempts.get());
            assertEquals(0, cache.stats().dirtyCount());
            assertEquals(77, db.get("k"));
        }
    }

    @Test
    @Timeout(5)
    void memoryPressureWarnAndCriticalRelease() throws Exception {
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();
        AtomicInteger emergencyFail = new AtomicInteger(0);

        PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-memory-guard")
                .maxSize(100)
                .flushInterval(null)
                .memoryGuard(true)
                .loader(k -> new MutableValue(0))
                .flusher(entries -> {
                    if (emergencyFail.get() == 1) {
                        throw new OutOfMemoryError("Simulated OOM during flush");
                    }
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build();

        try {
            PBHCacheMemoryGuard guard = PBHCacheMemoryGuard.getInstance();
            guard.resetCooldowns();

            for (int i = 0; i < 10; i++) {
                cache.put("k" + i, new MutableValue(i));
            }
            // Warn-level trim flushes dirty and trims half of clean entries
            cache.trimOnMemoryPressure(0.5);
            assertEquals(5, cache.size());
            assertEquals(10, db.size());
            assertTrue(cache.stats().memoryPressureEvictions() >= 5);

            // Simulate critical pressure through guard when flush throws OOM
            emergencyFail.set(1);
            cache.put("hot", new MutableValue(123));
            guard.resetCooldowns();
            guard.onMemoryPressure(0.95);

            long deadline = System.currentTimeMillis() + 2000;
            while (cache.size() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(0, cache.size(), "Critical memory pressure must clear cache even if flush throws OOM");
        } finally {
            cache.close();
        }
    }

    @Test
    void softCleanValuesReclaimableAndDirtyStrong() {
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();
        try (PBHCache<String, DirtyTrackedValue> cache = PBHCache.<String, DirtyTrackedValue>builder()
                .name("test-soft-clean")
                .maxSize(100)
                .flushInterval(null)
                .softCleanValues(true)
                .memoryGuard(false)
                .loader(k -> new DirtyTrackedValue(0, false))
                .flusher(entries -> {
                    for (Map.Entry<String, DirtyTrackedValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build()) {

            DirtyTrackedValue clean = cache.get("clean");
            assertNotNull(clean);
            assertEquals(0, cache.stats().dirtyCount());

            cache.put("dirty", new DirtyTrackedValue(5, true));
            assertEquals(1, cache.stats().dirtyCount());

            // releaseCleanEntries drops clean entries immediately while keeping dirty ones strongly held
            cache.releaseCleanEntries();
            assertNull(cache.getIfPresent("clean"));
            assertNotNull(cache.getIfPresent("dirty"));
            assertEquals(5, cache.getIfPresent("dirty").value);

            cache.flush();
            assertEquals(5, db.get("dirty"));
            assertEquals(0, cache.stats().dirtyCount());
            assertFalse(cache.getIfPresent("dirty").isDirty());
        }
    }

    @Test
    @Timeout(5)
    void closeFlushesAllAndIsIdempotent() throws Exception {
        CountDownLatch inFlush = new CountDownLatch(1);
        CountDownLatch releaseFlush = new CountDownLatch(1);
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();

        PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-close")
                .maxSize(100)
                .flushInterval(null)
                .memoryGuard(false)
                .flusher(entries -> {
                    inFlush.countDown();
                    try {
                        releaseFlush.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build();

        cache.put("a", new MutableValue(1));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var flushFuture = pool.submit(cache::flush);
        assertTrue(inFlush.await(2, TimeUnit.SECONDS));

        cache.put("b", new MutableValue(2));
        var closeFuture = pool.submit(cache::close);

        releaseFlush.countDown();
        flushFuture.get(2, TimeUnit.SECONDS);
        closeFuture.get(2, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(1, db.get("a"));
        assertEquals(2, db.get("b"));
        assertEquals(0, cache.size());
        assertTrue(cache.isClosed());

        // Calling close again must be a no-op
        assertDoesNotThrow(cache::close);
    }

    @Test
    @Timeout(10)
    void multiThreadedStressTest() throws Exception {
        int threads = 8;
        int iterationsPerThread = 500;
        ConcurrentHashMap<String, Long> db = new ConcurrentHashMap<>();
        AtomicReference<Throwable> error = new AtomicReference<>();

        try (PBHCache<String, AtomicLong> cache = PBHCache.<String, AtomicLong>builder()
                .name("test-stress")
                .maxSize(500)
                .flushInterval(null)
                .memoryGuard(false)
                .loader(_ -> new AtomicLong(0))
                .flusher(entries -> {
                    for (Map.Entry<String, AtomicLong> e : entries) {
                        db.put(e.getKey(), e.getValue().get());
                    }
                })
                .build()) {

            ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
            CountDownLatch done = new CountDownLatch(threads);
            List<String> keys = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                keys.add("k" + i);
            }

            // Background flusher thread
            var flushTask = pool.submit(() -> {
                while (done.getCount() > 0) {
                    try {
                        cache.flush();
                    } catch (Throwable t) {
                        error.compareAndSet(null, t);
                    }
                }
            });

            for (int t = 0; t < threads; t++) {
                int tid = t;
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < iterationsPerThread; i++) {
                            String key = keys.get((i + tid) % keys.size());
                            cache.update(key, AtomicLong::incrementAndGet);
                            if (i % 5 == 0) {
                                assertNotNull(cache.get(key));
                            }
                        }
                    } catch (Throwable ex) {
                        error.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                });
            }

            assertTrue(done.await(8, TimeUnit.SECONDS));
            flushTask.get(2, TimeUnit.SECONDS);
            pool.shutdownNow();
            cache.flush();

            assertNull(error.get(), "No exceptions should occur during concurrent stress test");
            long total = db.values().stream().mapToLong(Long::longValue).sum();
            assertEquals((long) threads * iterationsPerThread, total);
        }
    }

    @Test
    @Timeout(5)
    void expireAfterAccessEnforcedWhenFlushIntervalIsNull() throws Exception {
        AtomicInteger flushed = new AtomicInteger();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-expire-null-flush")
                .maxSize(100)
                .expireAfterAccess(Duration.ofMillis(60))
                .flushInterval(null)
                .scheduler(scheduler)
                .memoryGuard(false)
                .loader(_ -> new MutableValue(11))
                .flusher(entries -> flushed.addAndGet(entries.size()))
                .build()) {

            assertEquals(11, cache.get("clean").value);
            cache.put("dirty", new MutableValue(22));

            long deadline = System.currentTimeMillis() + 2000;
            while (cache.size() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            assertEquals(0, cache.size(), "Expired entries must be evicted even when flushInterval is null");
            assertEquals(1, flushed.get(), "Expired dirty entry should be flushed before eviction");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void closeRetainsEntriesOnFlushFailureAndAllowsRetry() {
        AtomicInteger attempts = new AtomicInteger();
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();

        PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-close-retry")
                .maxSize(100)
                .flushInterval(null)
                .memoryGuard(false)
                .flusher(entries -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new IllegalStateException("Transient close flush error");
                    }
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build();

        cache.put("k", new MutableValue(88));
        assertThrows(IllegalStateException.class, cache::close);
        assertFalse(cache.isClosed(), "Cache must remain open after failed close()");
        assertEquals(1, cache.size(), "Entries must be retained after failed close()");
        assertEquals(88, cache.getIfPresent("k").value);

        assertDoesNotThrow(cache::close);
        assertTrue(cache.isClosed());
        assertEquals(0, cache.size());
        assertEquals(88, db.get("k"));
    }

    @Test
    @Timeout(5)
    void closedCacheRejectsOperationsAndReopenRestoresMaintenanceAndMaxSize() throws Exception {
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-reopen")
                .maxSize(1024)
                .flushInterval(Duration.ofMillis(50))
                .scheduler(scheduler)
                .memoryGuard(false)
                .loader(_ -> new MutableValue(0))
                .flusher(entries -> {
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build();

        try {
            cache.put("initial", new MutableValue(1));
            cache.close();
            assertTrue(cache.isClosed());

            assertThrows(IllegalStateException.class, () -> cache.getIfPresent("initial"));
            assertThrows(IllegalStateException.class, () -> cache.get("initial"));
            assertThrows(IllegalStateException.class, () -> cache.put("x", new MutableValue(2)));
            assertThrows(IllegalStateException.class, () -> cache.update("x", v -> v.value = 3));
            assertThrows(IllegalStateException.class, () -> cache.markDirty("x"));

            cache.reopen();
            assertFalse(cache.isClosed());

            for (int i = 0; i < 1200; i++) {
                cache.put("k" + i, new MutableValue(i));
            }

            long deadline = System.currentTimeMillis() + 3000;
            while ((cache.size() > 1024 || db.size() < 1201) && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }

            assertTrue(cache.size() <= 1024, "Reopened cache must enforce 1024 maxSize, got " + cache.size());
            assertEquals(1201, db.size(), "Reopened cache must flush initial and all reopened entries");
        } finally {
            cache.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    @Timeout(5)
    void criticalMemoryPressureSuccessPreservesConcurrentWrites() throws Exception {
        CountDownLatch flushStarted = new CountDownLatch(1);
        CountDownLatch allowFlushFinish = new CountDownLatch(1);
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();

        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-critical-preserve")
                .maxSize(100)
                .flushInterval(null)
                .memoryGuard(false)
                .flusher(entries -> {
                    flushStarted.countDown();
                    try {
                        allowFlushFinish.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build()) {

            cache.put("old", new MutableValue(1));
            ExecutorService pool = Executors.newSingleThreadExecutor();
            var evictFuture = pool.submit(cache::evictAllOnCriticalMemory);
            assertTrue(flushStarted.await(2, TimeUnit.SECONDS));

            // Concurrent write made during successful emergency flush must be preserved
            cache.put("old", new MutableValue(2));
            cache.put("newKey", new MutableValue(3));

            allowFlushFinish.countDown();
            evictFuture.get(2, TimeUnit.SECONDS);
            pool.shutdownNow();

            assertEquals(2, cache.getIfPresent("old").value);
            assertEquals(3, cache.getIfPresent("newKey").value);
            cache.flush();
            assertEquals(2, db.get("old"));
            assertEquals(3, db.get("newKey"));
        }
    }

    @Test
    @Timeout(5)
    void poisonRecordDroppedWithoutBlockingHealthyEntriesOrMaxSize() throws Exception {
        ConcurrentHashMap<String, Integer> db = new ConcurrentHashMap<>();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try (PBHCache<String, MutableValue> cache = PBHCache.<String, MutableValue>builder()
                .name("test-poison")
                .maxSize(1)
                .flushInterval(Duration.ofMillis(50))
                .scheduler(scheduler)
                .memoryGuard(false)
                .flusher(entries -> {
                    for (Map.Entry<String, MutableValue> e : entries) {
                        if ("poison".equals(e.getKey())) {
                            throw new IllegalArgumentException("Simulated permanent failure for poison record");
                        }
                    }
                    for (Map.Entry<String, MutableValue> e : entries) {
                        db.put(e.getKey(), e.getValue().value);
                    }
                })
                .build()) {

            cache.put("poison", new MutableValue(0));
            Thread.sleep(5);
            cache.put("healthy1", new MutableValue(1));
            Thread.sleep(5);
            cache.put("healthy2", new MutableValue(2));

            long deadline = System.currentTimeMillis() + 3000;
            while ((!db.containsKey("healthy1") || !db.containsKey("healthy2") || cache.size() > 1)
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }

            assertEquals(1, db.get("healthy1"), "Healthy record 1 must be persisted despite poison record");
            assertEquals(2, db.get("healthy2"), "Healthy record 2 must be persisted despite poison record");
            assertFalse(db.containsKey("poison"), "Poison record must not be persisted");
            assertNull(cache.getIfPresent("poison"), "Poison record must be dropped from cache");
            assertTrue(cache.size() <= 1, "Cache size must recover under maxSize=1, got " + cache.size());
        } finally {
            scheduler.shutdownNow();
        }
    }

    private static final class MutableValue {
        volatile int value;

        MutableValue(int value) {
            this.value = value;
        }
    }

    private static final class DirtyTrackedValue implements CanDirty {
        volatile int value;
        private volatile boolean dirty;

        DirtyTrackedValue(int value, boolean dirty) {
            this.value = value;
            this.dirty = dirty;
        }

        @Override
        public void setDirty(boolean dirty) {
            this.dirty = dirty;
        }

        @Override
        public boolean isDirty() {
            return dirty;
        }
    }
}
