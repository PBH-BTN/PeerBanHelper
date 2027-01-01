package com.ghostchu.peerbanhelper.util.iocache;

import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.helpstatus.CanDirty;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.SoftReference;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Simple, thread-safe, write-back read/write cache with:
 * <ul>
 *     <li>Lock-free hot reads and fine-grained per-entry updates backed by {@link ConcurrentHashMap}.</li>
 *     <li>Periodic batch flushing of dirty entries without evicting hot objects.</li>
 *     <li>Versioned flush-then-evict semantics with retired-entry coordination so concurrent writes
 *         during flush or eviction are never lost.</li>
 *     <li>Two-layer OOM protection: dirty entries stay strongly referenced while clean entries
 *         automatically demote to {@link SoftReference}, plus active pressure relief via
 *         {@link PBHCacheMemoryGuard}.</li>
 * </ul>
 * <p>
 * Strict acyclic lock order:
 * {@code lifecycleLock -> flushLock -> ConcurrentHashMap bucket lock -> CacheEntry monitor}.
 */
@Slf4j
public class PBHCache<K, V> implements AutoCloseable {
    private static final int DEFAULT_MAX_FLUSH_FAILURES = 3;

    private final String name;
    private final int maxSize;
    private final int maxFlushFailures;
    private final long expireAfterAccessNanos;
    private final @Nullable Duration flushInterval;
    private final @Nullable Function<@NotNull K, @Nullable V> defaultLoader;
    private final @Nullable Consumer<@NotNull List<Map.@NotNull Entry<@NotNull K, @NotNull V>>> flusher;
    private final boolean softCleanValues;
    private final boolean memoryGuardEnabled;
    private final ScheduledExecutorService scheduler;

    private final ConcurrentHashMap<K, CacheEntry<V>> map = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();
    private final ReentrantLock flushLock = new ReentrantLock();
    private volatile boolean closed = false;
    private final AtomicBoolean evictionScheduled = new AtomicBoolean(false);
    private volatile @Nullable ScheduledFuture<?> maintenanceTask;

    private final LongAdder hitCount = new LongAdder();
    private final LongAdder missCount = new LongAdder();
    private final LongAdder flushCount = new LongAdder();
    private final LongAdder flushedEntryCount = new LongAdder();
    private final LongAdder memoryPressureEvictionCount = new LongAdder();

    private PBHCache(Builder<K, V> builder) {
        this.name = builder.name;
        this.maxSize = builder.maxSize;
        this.maxFlushFailures = Math.max(1, builder.maxFlushFailures);
        this.expireAfterAccessNanos = builder.expireAfterAccess != null && !builder.expireAfterAccess.isZero() && !builder.expireAfterAccess.isNegative()
                ? builder.expireAfterAccess.toNanos()
                : 0L;
        this.flushInterval = builder.flushInterval != null && !builder.flushInterval.isZero() && !builder.flushInterval.isNegative()
                ? builder.flushInterval
                : null;
        this.defaultLoader = builder.loader;
        this.flusher = builder.flusher;
        this.softCleanValues = builder.softCleanValues;
        this.memoryGuardEnabled = builder.memoryGuard;
        this.scheduler = builder.scheduler != null ? builder.scheduler : CommonUtil.getScheduler();

        if (this.memoryGuardEnabled) {
            PBHCacheMemoryGuard.getInstance().register(this);
        }
        startMaintenance();
    }

    public static <K, V> @NotNull Builder<K, V> builder() {
        return new Builder<>();
    }

    public @NotNull String getName() {
        return name;
    }

    private void startMaintenance() {
        if (this.maintenanceTask != null) {
            return;
        }
        if (this.flushInterval != null) {
            long delayMillis = Math.max(1L, this.flushInterval.toMillis());
            this.maintenanceTask = this.scheduler.scheduleWithFixedDelay(
                    this::runMaintenance, delayMillis, delayMillis, TimeUnit.MILLISECONDS
            );
        } else if (this.expireAfterAccessNanos > 0) {
            long expiryIntervalMillis = Math.max(50L, Math.min(30_000L, Math.max(1L, this.expireAfterAccessNanos / 2_000_000L)));
            this.maintenanceTask = this.scheduler.scheduleWithFixedDelay(
                    this::runExpiryOnlyMaintenance, expiryIntervalMillis, expiryIntervalMillis, TimeUnit.MILLISECONDS
            );
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("PBHCache '" + name + "' is closed");
        }
    }

    private boolean isExpired(@NotNull CacheEntry<V> entry, long nowNanos) {
        return expireAfterAccessNanos > 0 && (nowNanos - entry.getLastAccessNanos()) > expireAfterAccessNanos;
    }

    /**
     * Atomically retires and removes {@code expected} from {@code map} only if it is currently clean.
     * Preserves lock order: map bucket lock -> entry monitor.
     */
    private boolean removeIfClean(@NotNull K key, @NotNull CacheEntry<V> expected) {
        boolean[] removed = {false};
        map.computeIfPresent(key, (_, cur) -> {
            if (cur != expected) {
                return cur;
            }
            synchronized (cur) {
                if (!cur.isDirty()) {
                    cur.retired = true;
                    removed[0] = true;
                    return null;
                }
                return cur;
            }
        });
        return removed[0];
    }

    /**
     * Returns the cached value if present in memory, without invoking any loader.
     */
    public @Nullable V getIfPresent(@NotNull K key) {
        Objects.requireNonNull(key, "key must not be null");
        lifecycleLock.readLock().lock();
        try {
            ensureOpen();
            long now = System.nanoTime();
            CacheEntry<V> entry = map.get(key);
            if (entry == null) {
                missCount.increment();
                return null;
            }
            if (isExpired(entry, now) && removeIfClean(key, entry)) {
                missCount.increment();
                return null;
            }
            V value = entry.getValue(now);
            if (value == null) {
                removeIfClean(key, entry);
                missCount.increment();
                return null;
            }
            hitCount.increment();
            return value;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Returns the cached value for {@code key}, loading it via the configured default loader if absent.
     */
    public @Nullable V get(@NotNull K key) {
        return get(key, defaultLoader);
    }

    /**
     * Returns the cached value for {@code key}, loading it via {@code loader} if absent.
     * Concurrent misses for the same key are coalesced via {@link ConcurrentHashMap#compute}.
     */
    public @Nullable V get(@NotNull K key, @Nullable Function<@NotNull K, @Nullable V> loader) {
        Objects.requireNonNull(key, "key must not be null");
        lifecycleLock.readLock().lock();
        try {
            ensureOpen();
            ResolvedEntry<V> resolved = getOrLoadEntry(key, loader, true);
            return resolved != null ? resolved.value() : null;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Inserts or replaces the value for {@code key} and marks it dirty.
     * Overwriting an existing entry coalesces writes and does not trigger an immediate flush.
     */
    public void put(@NotNull K key, @NotNull V value) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(value, "value must not be null");
        lifecycleLock.readLock().lock();
        try {
            ensureOpen();
            long now = System.nanoTime();
            map.compute(key, (_, existing) -> {
                if (existing != null && existing.setDirtyValueIfActive(value, now)) {
                    return existing;
                }
                CacheEntry<V> fresh = new CacheEntry<>();
                fresh.setDirtyValueIfActive(value, now);
                return fresh;
            });
            triggerEvictionIfNeeded();
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Atomically loads (if absent), updates in place under a per-entry lock, and marks {@code key} dirty.
     */
    public @Nullable V update(@NotNull K key, @NotNull Consumer<@NotNull V> updater) {
        return update(key, defaultLoader, updater);
    }

    /**
     * Atomically loads via {@code loader} (if absent), updates in place under a per-entry lock,
     * and marks {@code key} dirty so it is strongly held until flushed.
     */
    public @Nullable V update(@NotNull K key, @Nullable Function<@NotNull K, @Nullable V> loader, @NotNull Consumer<@NotNull V> updater) {
        Objects.requireNonNull(updater, "updater must not be null");
        return updateIf(key, loader, v -> {
            updater.accept(v);
            return true;
        });
    }

    /**
     * Atomically loads (if absent), runs {@code updater} under a per-entry lock, and marks {@code key}
     * dirty only when {@code updater} returns {@code true}.
     */
    public @Nullable V updateIf(@NotNull K key, @NotNull Predicate<@NotNull V> updater) {
        return updateIf(key, defaultLoader, updater);
    }

    /**
     * Atomically loads via {@code loader} (if absent), runs {@code updater} under a per-entry lock,
     * and marks {@code key} dirty only when {@code updater} returns {@code true}.
     * Never calls map operations while holding the entry monitor, preserving strict lock order.
     */
    public @Nullable V updateIf(@NotNull K key, @Nullable Function<@NotNull K, @Nullable V> loader, @NotNull Predicate<@NotNull V> updater) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(updater, "updater must not be null");
        lifecycleLock.readLock().lock();
        try {
            ensureOpen();
            for (int attempt = 0; attempt < 8; attempt++) {
                ResolvedEntry<V> resolved = getOrLoadEntry(key, loader, attempt == 0);
                if (resolved == null) {
                    return null;
                }
                CacheEntry<V> entry = resolved.entry();
                boolean retry = false;
                synchronized (entry) {
                    if (entry.isRetired()) {
                        retry = true;
                    } else {
                        long now = System.nanoTime();
                        V value = entry.getValue(now);
                        if (value == null) {
                            entry.retired = true;
                            retry = true;
                        } else {
                            boolean changed = updater.test(value);
                            if (changed) {
                                entry.markDirtyIfActive(now);
                            }
                            return value;
                        }
                    }
                }
                if (retry) {
                    map.remove(key, entry);
                }
            }
            return null;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Marks an existing cached entry as dirty, promoting it to a strong reference until flushed.
     */
    public void markDirty(@NotNull K key) {
        Objects.requireNonNull(key, "key must not be null");
        lifecycleLock.readLock().lock();
        try {
            ensureOpen();
            long now = System.nanoTime();
            for (int attempt = 0; attempt < 8; attempt++) {
                CacheEntry<V> entry = map.get(key);
                if (entry == null) {
                    return;
                }
                if (entry.markDirtyIfActive(now)) {
                    return;
                }
            }
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Removes a single entry from memory without flushing.
     */
    public void invalidate(@NotNull K key) {
        Objects.requireNonNull(key, "key must not be null");
        map.computeIfPresent(key, (_, cur) -> {
            synchronized (cur) {
                cur.retired = true;
            }
            return null;
        });
    }

    /**
     * Removes all entries from memory without flushing.
     */
    public void invalidateAll() {
        for (Map.Entry<K, CacheEntry<V>> entry : map.entrySet()) {
            map.computeIfPresent(entry.getKey(), (_, cur) -> {
                if (cur == entry.getValue()) {
                    synchronized (cur) {
                        cur.retired = true;
                    }
                    return null;
                }
                return cur;
            });
        }
    }

    public int size() {
        return map.size();
    }

    public boolean isClosed() {
        return closed;
    }

    public @NotNull CacheStats stats() {
        long dirty = 0;
        for (CacheEntry<V> entry : map.values()) {
            if (entry.isDirty()) {
                dirty++;
            }
        }
        return new CacheStats(
                hitCount.sum(),
                missCount.sum(),
                map.size(),
                dirty,
                flushCount.sum(),
                flushedEntryCount.sum(),
                memoryPressureEvictionCount.sum()
        );
    }

    /**
     * Synchronously flushes all currently dirty entries without evicting active hot objects.
     * Expired entries are also evicted after a successful flush.
     * Throws on persistence failure while retaining dirty state for retry.
     */
    public void flush() {
        flushLock.lock();
        try {
            ScanResult<K, V> scan = collectDirtyAndPrune(expireAfterAccessNanos > 0);
            flushDirtySnapshots(scan.dirtySnapshots());
            evictExpiredAfterFlush(scan.expiredDirtySnapshots());
        } finally {
            flushLock.unlock();
        }
    }

    /**
     * Alias for {@link #flush()}.
     */
    public void flushAll() {
        flush();
    }

    /**
     * Runs {@code action} while holding this cache's flush lock to serialize against background flushes.
     */
    public void withFlushLock(@NotNull Runnable action) {
        Objects.requireNonNull(action, "action must not be null");
        flushLock.lock();
        try {
            action.run();
        } finally {
            flushLock.unlock();
        }
    }

    /**
     * Runs a background maintenance pass: flushes dirty entries, evicts idle expired entries,
     * and enforces {@code maxSize} if exceeded.
     */
    void runMaintenance() {
        if (closed) {
            return;
        }
        try {
            flushDirtyAndEvictExpired();
            evictOverCapacity();
        } catch (Throwable t) {
            log.error("Maintenance failed for cache '{}'", name, t);
        }
    }

    /**
     * Runs expiry-only maintenance when {@code flushInterval} is {@code null} and {@code expireAfterAccess} is set.
     * Active (non-expired) dirty entries are not flushed by this task.
     */
    void runExpiryOnlyMaintenance() {
        if (closed) {
            return;
        }
        try {
            flushLock.lock();
            try {
                ScanResult<K, V> scan = collectDirtyAndPrune(true);
                List<FlushSnapshot<K, V>> expiredDirty = scan.expiredDirtySnapshots();
                if (!expiredDirty.isEmpty()) {
                    flushDirtySnapshots(expiredDirty);
                    evictExpiredAfterFlush(expiredDirty);
                }
            } finally {
                flushLock.unlock();
            }
            evictOverCapacity();
        } catch (Throwable t) {
            log.error("Expiry maintenance failed for cache '{}'", name, t);
        }
    }

    /**
     * Fast removal of clean entries (no disk I/O), preserving active writes via {@link #removeIfClean}.
     */
    void releaseCleanEntries() {
        long removed = 0;
        for (Map.Entry<K, CacheEntry<V>> mapEntry : map.entrySet()) {
            if (removeIfClean(mapEntry.getKey(), mapEntry.getValue())) {
                removed++;
            }
        }
        if (removed > 0) {
            memoryPressureEvictionCount.add(removed);
        }
    }

    /**
     * Warn-level memory pressure relief: drops clean entries, flushes dirty entries,
     * then removes up to {@code evictRatio} of the coldest clean entries.
     */
    void trimOnMemoryPressure(double evictRatio) {
        releaseCleanEntries();
        if (!flushLock.tryLock()) {
            return;
        }
        try {
            List<FlushSnapshot<K, V>> dirty = collectDirtyAndPrune(false).dirtySnapshots();
            if (!dirty.isEmpty()) {
                try {
                    flushDirtySnapshots(dirty);
                } catch (Throwable t) {
                    return;
                }
            }
            int currentSize = map.size();
            int targetEvict = (int) Math.ceil(currentSize * Math.max(0.0, Math.min(1.0, evictRatio)));
            if (targetEvict <= 0) {
                return;
            }
            List<Map.Entry<K, CacheEntry<V>>> cleanCandidates = new ArrayList<>();
            for (Map.Entry<K, CacheEntry<V>> e : map.entrySet()) {
                if (!e.getValue().isDirty()) {
                    cleanCandidates.add(e);
                }
            }
            cleanCandidates.sort(Comparator.comparingLong(e -> e.getValue().getLastAccessNanos()));
            long removed = 0;
            for (int i = 0; i < Math.min(targetEvict, cleanCandidates.size()); i++) {
                Map.Entry<K, CacheEntry<V>> candidate = cleanCandidates.get(i);
                if (removeIfClean(candidate.getKey(), candidate.getValue())) {
                    removed++;
                }
            }
            if (removed > 0) {
                memoryPressureEvictionCount.add(removed);
            }
        } finally {
            flushLock.unlock();
        }
    }

    /**
     * Critical-level memory pressure relief: immediately drops clean entries, attempts an emergency
     * flush of dirty entries, and removes only entries that remain clean after the flush.
     * If the flush itself throws {@link OutOfMemoryError} or any other error, force-clears the cache
     * immediately to keep the JVM alive.
     */
    void evictAllOnCriticalMemory() {
        releaseCleanEntries();
        if (!flushLock.tryLock()) {
            return;
        }
        try {
            List<FlushSnapshot<K, V>> dirty = collectDirtyAndPrune(false).dirtySnapshots();
            if (!dirty.isEmpty() && flusher != null) {
                try {
                    List<Map.Entry<K, V>> batch = new ArrayList<>(dirty.size());
                    for (FlushSnapshot<K, V> snapshot : dirty) {
                        batch.add(new AbstractMap.SimpleImmutableEntry<>(snapshot.key(), snapshot.value()));
                    }
                    flusher.accept(batch);
                    flushCount.increment();
                    flushedEntryCount.add(dirty.size());
                    for (FlushSnapshot<K, V> snapshot : dirty) {
                        snapshot.entry().markFlushed(snapshot.version(), softCleanValues);
                    }
                } catch (Throwable t) {
                    log.error("Emergency flush failed for cache '{}' under critical memory pressure; clearing cache to prevent OOM.", name, t);
                    forceClearOnOom();
                    return;
                }
            }
            long removed = 0;
            for (Map.Entry<K, CacheEntry<V>> entry : map.entrySet()) {
                if (removeIfClean(entry.getKey(), entry.getValue())) {
                    removed++;
                }
            }
            if (removed > 0) {
                memoryPressureEvictionCount.add(removed);
            }
        } finally {
            flushLock.unlock();
        }
    }

    void forceClearOnOom() {
        long remaining = map.size();
        invalidateAll();
        if (remaining > 0) {
            memoryPressureEvictionCount.add(remaining);
        }
    }

    /**
     * Waits for in-flight mutations, flushes all dirty entries, and closes the cache.
     * If the final flush fails, the exception is propagated and the cache remains open with
     * all dirty entries retained so {@code close()} or {@code flush()} can be retried.
     */
    @Override
    public void close() {
        lifecycleLock.writeLock().lock();
        try {
            if (closed) {
                return;
            }
            flushLock.lock();
            try {
                flushDirtySnapshots(collectDirtyAndPrune(false).dirtySnapshots());
                closed = true;
                ScheduledFuture<?> task = this.maintenanceTask;
                if (task != null) {
                    task.cancel(false);
                    this.maintenanceTask = null;
                }
                if (memoryGuardEnabled) {
                    PBHCacheMemoryGuard.getInstance().unregister(this);
                }
                invalidateAll();
            } finally {
                flushLock.unlock();
            }
        } finally {
            lifecycleLock.writeLock().unlock();
        }
    }

    /**
     * Reopens a previously closed cache, restoring memory-guard registration and maintenance scheduling.
     */
    public void reopen() {
        lifecycleLock.writeLock().lock();
        try {
            if (!closed) {
                return;
            }
            closed = false;
            if (memoryGuardEnabled) {
                PBHCacheMemoryGuard.getInstance().register(this);
            }
            startMaintenance();
        } finally {
            lifecycleLock.writeLock().unlock();
        }
    }

    private @Nullable ResolvedEntry<V> getOrLoadEntry(@NotNull K key, @Nullable Function<@NotNull K, @Nullable V> loader, boolean countStats) {
        long now = System.nanoTime();
        CacheEntry<V> existing = map.get(key);
        if (existing != null) {
            if (isExpired(existing, now) && removeIfClean(key, existing)) {
                existing = null;
            } else {
                V existingValue = existing.getValue(now);
                if (existingValue != null) {
                    if (countStats) {
                        hitCount.increment();
                    }
                    return new ResolvedEntry<>(existing, existingValue);
                }
                removeIfClean(key, existing);
            }
        }
        if (loader == null) {
            if (countStats) {
                missCount.increment();
            }
            return null;
        }
        boolean[] wasHit = {false};
        @SuppressWarnings("unchecked")
        V[] resolvedValue = (V[]) new Object[1];
        CacheEntry<V> result = map.compute(key, (k, cur) -> {
            long computeNow = System.nanoTime();
            if (cur != null) {
                synchronized (cur) {
                    if (!cur.isRetired()) {
                        if (isExpired(cur, computeNow) && !cur.isDirty()) {
                            cur.retired = true;
                        } else {
                            V curValue = cur.getValue(computeNow);
                            if (curValue != null) {
                                wasHit[0] = true;
                                resolvedValue[0] = curValue;
                                return cur;
                            }
                            cur.retired = true;
                        }
                    }
                }
            }
            V loaded = loader.apply(k);
            if (loaded == null) {
                return null;
            }
            resolvedValue[0] = loaded;
            CacheEntry<V> entry = new CacheEntry<>();
            entry.setCleanValue(loaded, computeNow, softCleanValues);
            return entry;
        });
        if (countStats) {
            if (wasHit[0]) {
                hitCount.increment();
            } else {
                missCount.increment();
            }
        }
        if (result == null || resolvedValue[0] == null) {
            return null;
        }
        triggerEvictionIfNeeded();
        return new ResolvedEntry<>(result, resolvedValue[0]);
    }

    private void triggerEvictionIfNeeded() {
        if (maxSize <= 0 || closed || map.size() <= maxSize) {
            return;
        }
        if (evictionScheduled.compareAndSet(false, true)) {
            try {
                scheduler.execute(() -> {
                    try {
                        if (!closed) {
                            evictOverCapacity();
                        }
                    } catch (Throwable t) {
                        log.error("Async capacity eviction failed for cache '{}'", name, t);
                    } finally {
                        evictionScheduled.set(false);
                    }
                });
            } catch (Throwable t) {
                evictionScheduled.set(false);
                log.debug("Failed to schedule async capacity eviction for cache '{}'", name, t);
            }
        }
    }

    private void flushDirtyAndEvictExpired() {
        flushLock.lock();
        try {
            ScanResult<K, V> scan = collectDirtyAndPrune(true);
            List<FlushSnapshot<K, V>> dirty = scan.dirtySnapshots();
            if (dirty.isEmpty()) {
                return;
            }
            flushDirtySnapshots(dirty);
            evictExpiredAfterFlush(scan.expiredDirtySnapshots());
        } finally {
            flushLock.unlock();
        }
    }

    private void evictExpiredAfterFlush(@NotNull List<FlushSnapshot<K, V>> expiredDirtySnapshots) {
        if (expireAfterAccessNanos <= 0 || expiredDirtySnapshots.isEmpty()) {
            return;
        }
        long afterFlushNow = System.nanoTime();
        for (FlushSnapshot<K, V> snapshot : expiredDirtySnapshots) {
            if (isExpired(snapshot.entry(), afterFlushNow)) {
                removeIfClean(snapshot.key(), snapshot.entry());
            }
        }
    }

    private void evictOverCapacity() {
        if (maxSize <= 0 || map.size() <= maxSize) {
            return;
        }
        flushLock.lock();
        try {
            int over = map.size() - maxSize;
            if (over <= 0) {
                return;
            }
            List<Map.Entry<K, CacheEntry<V>>> cleanCandidates = new ArrayList<>();
            List<Map.Entry<K, CacheEntry<V>>> dirtyCandidates = new ArrayList<>();
            for (Map.Entry<K, CacheEntry<V>> entry : map.entrySet()) {
                if (entry.getValue().isDirty()) {
                    dirtyCandidates.add(entry);
                } else {
                    cleanCandidates.add(entry);
                }
            }
            // Evict coldest clean entries first (zero I/O)
            cleanCandidates.sort(Comparator.comparingLong(e -> e.getValue().getLastAccessNanos()));
            int evicted = 0;
            for (Map.Entry<K, CacheEntry<V>> candidate : cleanCandidates) {
                if (evicted >= over) {
                    break;
                }
                if (removeIfClean(candidate.getKey(), candidate.getValue())) {
                    evicted++;
                }
            }
            int remaining = map.size() - maxSize;
            if (remaining <= 0 || dirtyCandidates.isEmpty()) {
                return;
            }
            // Flush and evict coldest dirty entries
            dirtyCandidates.sort(Comparator.comparingLong(e -> e.getValue().getLastAccessNanos()));
            List<FlushSnapshot<K, V>> toFlush = new ArrayList<>(Math.min(remaining, dirtyCandidates.size()));
            for (int i = 0; i < Math.min(remaining, dirtyCandidates.size()); i++) {
                Map.Entry<K, CacheEntry<V>> candidate = dirtyCandidates.get(i);
                FlushSnapshot<K, V> snapshot = candidate.getValue().snapshotIfDirty(candidate.getKey());
                if (snapshot != null) {
                    toFlush.add(snapshot);
                }
            }
            if (!toFlush.isEmpty()) {
                flushDirtySnapshots(toFlush);
                for (FlushSnapshot<K, V> snapshot : toFlush) {
                    removeIfClean(snapshot.key(), snapshot.entry());
                }
            }
        } finally {
            flushLock.unlock();
        }
    }

    private ScanResult<K, V> collectDirtyAndPrune(boolean evictExpiredClean) {
        long now = System.nanoTime();
        List<FlushSnapshot<K, V>> dirtySnapshots = new ArrayList<>();
        List<FlushSnapshot<K, V>> expiredDirtySnapshots = new ArrayList<>();
        for (Map.Entry<K, CacheEntry<V>> mapEntry : map.entrySet()) {
            K key = mapEntry.getKey();
            CacheEntry<V> entry = mapEntry.getValue();
            boolean dirty = entry.isDirty();
            V val = entry.peekValue();
            if (val == null) {
                removeIfClean(key, entry);
                continue;
            }
            boolean expired = evictExpiredClean && isExpired(entry, now);
            if (dirty) {
                FlushSnapshot<K, V> snapshot = entry.snapshotIfDirty(key);
                if (snapshot != null) {
                    dirtySnapshots.add(snapshot);
                    if (expired) {
                        expiredDirtySnapshots.add(snapshot);
                    }
                }
            } else if (expired) {
                removeIfClean(key, entry);
            }
        }
        return new ScanResult<>(dirtySnapshots, expiredDirtySnapshots);
    }

    private void dropFailedSnapshot(@NotNull FlushSnapshot<K, V> snapshot) {
        map.computeIfPresent(snapshot.key(), (_, cur) -> {
            if (cur != snapshot.entry()) {
                return cur;
            }
            synchronized (cur) {
                if (cur.writeVersion == snapshot.version()) {
                    cur.retired = true;
                    return null;
                }
                return cur;
            }
        });
    }

    private void flushDirtySnapshots(@NotNull List<FlushSnapshot<K, V>> snapshots) {
        if (snapshots.isEmpty()) {
            return;
        }
        if (flusher != null) {
            List<Map.Entry<K, V>> batch = new ArrayList<>(snapshots.size());
            for (FlushSnapshot<K, V> snapshot : snapshots) {
                batch.add(new AbstractMap.SimpleImmutableEntry<>(snapshot.key(), snapshot.value()));
            }
            Throwable batchError = null;
            try {
                flusher.accept(batch);
            } catch (Error err) {
                throw err;
            } catch (Throwable t) {
                batchError = t;
            }
            if (batchError != null) {
                if (snapshots.size() > 1) {
                    int succeeded = 0;
                    List<FlushSnapshot<K, V>> failedSnapshots = new ArrayList<>();
                    for (FlushSnapshot<K, V> snapshot : snapshots) {
                        try {
                            flusher.accept(List.of(new AbstractMap.SimpleImmutableEntry<>(snapshot.key(), snapshot.value())));
                            succeeded++;
                            flushedEntryCount.increment();
                            snapshot.entry().markFlushed(snapshot.version(), softCleanValues);
                        } catch (Error err) {
                            throw err;
                        } catch (Throwable itemError) {
                            failedSnapshots.add(snapshot);
                        }
                    }
                    if (succeeded > 0) {
                        flushCount.increment();
                        for (FlushSnapshot<K, V> failed : failedSnapshots) {
                            log.warn("Dropping failing cache entry for key '{}' in cache '{}' after isolated flush failure while {} healthy entries succeeded.",
                                    failed.key(), name, succeeded);
                            dropFailedSnapshot(failed);
                        }
                        return;
                    }
                }
                for (FlushSnapshot<K, V> snapshot : snapshots) {
                    int failures = snapshot.entry().incrementFlushFailures();
                    if (failures >= maxFlushFailures) {
                        log.warn("Dropping cache entry for key '{}' in cache '{}' after {} consecutive flush failures.",
                                snapshot.key(), name, failures);
                        dropFailedSnapshot(snapshot);
                    }
                }
                log.error("Failed to flush {} dirty entries for cache '{}'; retaining dirty state for retry.", snapshots.size(), name, batchError);
                if (batchError instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException("Failed to flush cache '" + name + "'", batchError);
            }
        }
        flushCount.increment();
        flushedEntryCount.add(snapshots.size());
        for (FlushSnapshot<K, V> snapshot : snapshots) {
            snapshot.entry().markFlushed(snapshot.version(), softCleanValues);
        }
    }

    public record CacheStats(
            long hits,
            long misses,
            int size,
            long dirtyCount,
            long flushCount,
            long flushedEntries,
            long memoryPressureEvictions
    ) {
    }

    private record ResolvedEntry<V>(@NotNull CacheEntry<V> entry, @NotNull V value) {
    }

    private record FlushSnapshot<K, V>(@NotNull K key, @NotNull CacheEntry<V> entry, @NotNull V value, long version) {
    }

    private record ScanResult<K, V>(
            @NotNull List<FlushSnapshot<K, V>> dirtySnapshots,
            @NotNull List<FlushSnapshot<K, V>> expiredDirtySnapshots
    ) {
    }

    private static final class SoftHolder<V> extends SoftReference<V> {
        SoftHolder(@NotNull V referent) {
            super(referent);
        }
    }

    private static final class CacheEntry<V> {
        /**
         * Holds either {@code V} directly (strong reference, used when dirty or when softClean is disabled)
         * or a {@link SoftHolder} (soft reference, used for clean entries when softClean is enabled).
         * A single volatile field guarantees atomic transitions with no transient null window on reads.
         */
        private volatile @Nullable Object ref;
        private volatile long lastAccessNanos;
        private long writeVersion;
        private long flushedVersion;
        private int consecutiveFlushFailures;
        private boolean retired;

        @Nullable V getValue(long nowNanos) {
            this.lastAccessNanos = nowNanos;
            return peekValue();
        }

        @SuppressWarnings("unchecked")
        @Nullable V peekValue() {
            Object current = this.ref;
            if (current == null) {
                return null;
            }
            if (current instanceof SoftHolder<?> holder) {
                return (V) holder.get();
            }
            return (V) current;
        }

        long getLastAccessNanos() {
            return lastAccessNanos;
        }

        synchronized boolean isRetired() {
            return retired;
        }

        synchronized boolean isDirty() {
            if (writeVersion > flushedVersion) {
                return true;
            }
            V value = peekValue();
            if (value instanceof CanDirty cd && cd.isDirty()) {
                this.ref = value;
                this.writeVersion++;
                return true;
            }
            return false;
        }

        synchronized int incrementFlushFailures() {
            return ++consecutiveFlushFailures;
        }

        synchronized boolean setDirtyValueIfActive(@NotNull V value, long nowNanos) {
            if (retired) {
                return false;
            }
            this.ref = value;
            this.writeVersion++;
            this.consecutiveFlushFailures = 0;
            this.lastAccessNanos = nowNanos;
            return true;
        }

        synchronized void setCleanValue(@NotNull V value, long nowNanos, boolean softClean) {
            this.lastAccessNanos = nowNanos;
            if (value instanceof CanDirty cd && cd.isDirty()) {
                this.ref = value;
                this.writeVersion++;
            } else if (softClean) {
                this.ref = new SoftHolder<>(value);
            } else {
                this.ref = value;
            }
        }

        synchronized boolean markDirtyIfActive(long nowNanos) {
            if (retired) {
                return false;
            }
            V value = peekValue();
            if (value != null) {
                this.ref = value;
                this.writeVersion++;
                this.consecutiveFlushFailures = 0;
                this.lastAccessNanos = nowNanos;
            }
            return true;
        }

        synchronized @Nullable <K> FlushSnapshot<K, V> snapshotIfDirty(@NotNull K key) {
            if (!isDirty()) {
                return null;
            }
            V value = peekValue();
            if (value == null) {
                return null;
            }
            return new FlushSnapshot<>(key, this, value, writeVersion);
        }

        synchronized boolean markFlushed(long snapshotVersion, boolean softClean) {
            this.flushedVersion = Math.max(this.flushedVersion, snapshotVersion);
            this.consecutiveFlushFailures = 0;
            if (writeVersion == flushedVersion) {
                V value = peekValue();
                if (value instanceof CanDirty cd) {
                    cd.setDirty(false);
                }
                if (softClean && value != null) {
                    this.ref = new SoftHolder<>(value);
                }
                return true;
            }
            return false;
        }
    }

    public static final class Builder<K, V> {
        private String name = "pbh-cache";
        private int maxSize = 1000;
        private int maxFlushFailures = DEFAULT_MAX_FLUSH_FAILURES;
        private @Nullable Duration expireAfterAccess = null;
        private @Nullable Duration flushInterval = Duration.ofSeconds(30);
        private @Nullable Function<@NotNull K, @Nullable V> loader = null;
        private @Nullable Consumer<@NotNull List<Map.@NotNull Entry<@NotNull K, @NotNull V>>> flusher = null;
        private boolean softCleanValues = true;
        private boolean memoryGuard = true;
        private @Nullable ScheduledExecutorService scheduler = null;

        public @NotNull Builder<K, V> name(@NotNull String name) {
            this.name = Objects.requireNonNull(name, "name must not be null");
            return this;
        }

        public @NotNull Builder<K, V> maxSize(int maxSize) {
            this.maxSize = maxSize;
            return this;
        }

        public @NotNull Builder<K, V> maxFlushFailures(int maxFlushFailures) {
            this.maxFlushFailures = maxFlushFailures;
            return this;
        }

        public @NotNull Builder<K, V> expireAfterAccess(@Nullable Duration expireAfterAccess) {
            this.expireAfterAccess = expireAfterAccess;
            return this;
        }

        public @NotNull Builder<K, V> flushInterval(@Nullable Duration flushInterval) {
            this.flushInterval = flushInterval;
            return this;
        }

        public @NotNull Builder<K, V> loader(@Nullable Function<@NotNull K, @Nullable V> loader) {
            this.loader = loader;
            return this;
        }

        public @NotNull Builder<K, V> flusher(@Nullable Consumer<@NotNull List<Map.@NotNull Entry<@NotNull K, @NotNull V>>> flusher) {
            this.flusher = flusher;
            return this;
        }

        public @NotNull Builder<K, V> valueFlusher(@Nullable Consumer<@NotNull List<@NotNull V>> flusher) {
            if (flusher == null) {
                this.flusher = null;
            } else {
                this.flusher = entries -> {
                    List<V> values = new ArrayList<>(entries.size());
                    for (Map.Entry<K, V> entry : entries) {
                        values.add(entry.getValue());
                    }
                    flusher.accept(values);
                };
            }
            return this;
        }

        public @NotNull Builder<K, V> softCleanValues(boolean softCleanValues) {
            this.softCleanValues = softCleanValues;
            return this;
        }

        public @NotNull Builder<K, V> memoryGuard(boolean memoryGuard) {
            this.memoryGuard = memoryGuard;
            return this;
        }

        public @NotNull Builder<K, V> scheduler(@Nullable ScheduledExecutorService scheduler) {
            this.scheduler = scheduler;
            return this;
        }

        public @NotNull PBHCache<K, V> build() {
            return new PBHCache<>(this);
        }
    }
}
