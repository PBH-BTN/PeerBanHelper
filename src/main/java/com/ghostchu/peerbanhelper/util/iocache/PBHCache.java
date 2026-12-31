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
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Simple, thread-safe, write-back read/write cache with:
 * <ul>
 *     <li>Lock-free hot reads and fine-grained per-entry updates backed by {@link ConcurrentHashMap}.</li>
 *     <li>Periodic batch flushing of dirty entries without evicting hot objects.</li>
 *     <li>Versioned flush-then-evict semantics so concurrent writes during flush are never lost.</li>
 *     <li>Two-layer OOM protection: dirty entries stay strongly referenced while clean entries
 *         automatically demote to {@link SoftReference}, plus active pressure relief via
 *         {@link PBHCacheMemoryGuard}.</li>
 * </ul>
 */
@Slf4j
public class PBHCache<K, V> implements AutoCloseable {
    private final String name;
    private final int maxSize;
    private final long expireAfterAccessNanos;
    private final @Nullable Duration flushInterval;
    private final @Nullable Function<@NotNull K, @Nullable V> defaultLoader;
    private final @Nullable Consumer<@NotNull List<Map.@NotNull Entry<@NotNull K, @NotNull V>>> flusher;
    private final boolean softCleanValues;
    private final boolean memoryGuardEnabled;
    private final ScheduledExecutorService scheduler;

    private final ConcurrentHashMap<K, CacheEntry<V>> map = new ConcurrentHashMap<>();
    private final ReentrantLock flushLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean evictionScheduled = new AtomicBoolean(false);
    private final @Nullable ScheduledFuture<?> maintenanceTask;

    private final LongAdder hitCount = new LongAdder();
    private final LongAdder missCount = new LongAdder();
    private final LongAdder flushCount = new LongAdder();
    private final LongAdder flushedEntryCount = new LongAdder();
    private final LongAdder memoryPressureEvictionCount = new LongAdder();

    private PBHCache(Builder<K, V> builder) {
        this.name = builder.name;
        this.maxSize = builder.maxSize;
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
        if (this.flushInterval != null) {
            long delayMillis = Math.max(1L, this.flushInterval.toMillis());
            this.maintenanceTask = this.scheduler.scheduleWithFixedDelay(
                    this::runMaintenance, delayMillis, delayMillis, TimeUnit.MILLISECONDS
            );
        } else {
            this.maintenanceTask = null;
        }
    }

    public static <K, V> @NotNull Builder<K, V> builder() {
        return new Builder<>();
    }

    public @NotNull String getName() {
        return name;
    }

    /**
     * Returns the cached value if present in memory, without invoking any loader.
     */
    public @Nullable V getIfPresent(@NotNull K key) {
        Objects.requireNonNull(key, "key must not be null");
        long now = System.nanoTime();
        CacheEntry<V> entry = map.get(key);
        if (entry == null) {
            missCount.increment();
            return null;
        }
        V value = entry.getValue(now);
        if (value == null) {
            map.remove(key, entry);
            missCount.increment();
            return null;
        }
        hitCount.increment();
        return value;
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
        CacheEntry<V> entry = getOrLoadEntry(key, loader, true);
        if (entry == null) {
            return null;
        }
        return entry.getValue(System.nanoTime());
    }

    /**
     * Inserts or replaces the value for {@code key} and marks it dirty.
     * Overwriting an existing entry coalesces writes and does not trigger an immediate flush.
     */
    public void put(@NotNull K key, @NotNull V value) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(value, "value must not be null");
        long now = System.nanoTime();
        map.compute(key, (_, existing) -> {
            CacheEntry<V> entry = existing != null ? existing : new CacheEntry<>();
            entry.setDirtyValue(value, now);
            return entry;
        });
        triggerEvictionIfNeeded();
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
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(updater, "updater must not be null");
        CacheEntry<V> entry = getOrLoadEntry(key, loader, true);
        if (entry == null) {
            return null;
        }
        synchronized (entry) {
            V value = entry.getValue(System.nanoTime());
            if (value == null) {
                // SoftReference was cleared right before acquiring entry lock; remove and reload once.
                map.remove(key, entry);
                CacheEntry<V> reloaded = getOrLoadEntry(key, loader, false);
                if (reloaded == null) {
                    return null;
                }
                synchronized (reloaded) {
                    V reloadedValue = reloaded.getValue(System.nanoTime());
                    if (reloadedValue == null) {
                        return null;
                    }
                    updater.accept(reloadedValue);
                    reloaded.markDirty(System.nanoTime());
                    return reloadedValue;
                }
            }
            updater.accept(value);
            entry.markDirty(System.nanoTime());
            return value;
        }
    }

    /**
     * Marks an existing cached entry as dirty, promoting it to a strong reference until flushed.
     */
    public void markDirty(@NotNull K key) {
        Objects.requireNonNull(key, "key must not be null");
        CacheEntry<V> entry = map.get(key);
        if (entry != null) {
            entry.markDirty(System.nanoTime());
        }
    }

    /**
     * Removes a single entry from memory without flushing.
     */
    public void invalidate(@NotNull K key) {
        Objects.requireNonNull(key, "key must not be null");
        map.remove(key);
    }

    /**
     * Removes all entries from memory without flushing.
     */
    public void invalidateAll() {
        map.clear();
    }

    public int size() {
        return map.size();
    }

    public boolean isClosed() {
        return closed.get();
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
     * Synchronously flushes all currently dirty entries without evicting hot objects.
     */
    public void flush() {
        flushLock.lock();
        try {
            flushDirtySnapshots(collectDirtyAndPrune(false).dirtySnapshots());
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
        if (closed.get()) {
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
     * Fast, lock-free removal of clean entries (no disk I/O).
     */
    void releaseCleanEntries() {
        long removed = 0;
        for (Map.Entry<K, CacheEntry<V>> mapEntry : map.entrySet()) {
            CacheEntry<V> entry = mapEntry.getValue();
            if (!entry.isDirty()) {
                if (map.remove(mapEntry.getKey(), entry)) {
                    removed++;
                }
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
                if (!flushDirtySnapshots(dirty)) {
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
                if (!candidate.getValue().isDirty() && map.remove(candidate.getKey(), candidate.getValue())) {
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
     * flush of dirty entries, and clears the cache. If the flush itself throws {@link OutOfMemoryError}
     * or any other error, the cache is still cleared immediately to keep the JVM alive.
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
                }
            }
            long remaining = map.size();
            map.clear();
            if (remaining > 0) {
                memoryPressureEvictionCount.add(remaining);
            }
        } finally {
            flushLock.unlock();
        }
    }

    void forceClearOnOom() {
        long remaining = map.size();
        map.clear();
        if (remaining > 0) {
            memoryPressureEvictionCount.add(remaining);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (maintenanceTask != null) {
            maintenanceTask.cancel(false);
        }
        if (memoryGuardEnabled) {
            PBHCacheMemoryGuard.getInstance().unregister(this);
        }
        flushLock.lock();
        try {
            flushDirtySnapshots(collectDirtyAndPrune(false).dirtySnapshots());
            map.clear();
        } finally {
            flushLock.unlock();
        }
    }

    private @Nullable CacheEntry<V> getOrLoadEntry(@NotNull K key, @Nullable Function<@NotNull K, @Nullable V> loader, boolean countStats) {
        long now = System.nanoTime();
        CacheEntry<V> existing = map.get(key);
        if (existing != null) {
            if (existing.getValue(now) != null) {
                if (countStats) {
                    hitCount.increment();
                }
                return existing;
            }
            map.remove(key, existing);
        }
        if (loader == null) {
            if (countStats) {
                missCount.increment();
            }
            return null;
        }
        boolean[] wasHit = {false};
        CacheEntry<V> result = map.compute(key, (k, cur) -> {
            long computeNow = System.nanoTime();
            if (cur != null && cur.getValue(computeNow) != null) {
                wasHit[0] = true;
                return cur;
            }
            V loaded = loader.apply(k);
            if (loaded == null) {
                return null;
            }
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
        if (result != null) {
            triggerEvictionIfNeeded();
        }
        return result;
    }

    private void triggerEvictionIfNeeded() {
        if (maxSize <= 0 || closed.get() || map.size() <= maxSize) {
            return;
        }
        if (evictionScheduled.compareAndSet(false, true)) {
            try {
                scheduler.execute(() -> {
                    try {
                        if (!closed.get()) {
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
            long scanNow = System.nanoTime();
            ScanResult<K, V> scan = collectDirtyAndPrune(true);
            List<FlushSnapshot<K, V>> dirty = scan.dirtySnapshots();
            if (dirty.isEmpty()) {
                return;
            }
            if (!flushDirtySnapshots(dirty)) {
                return;
            }
            if (expireAfterAccessNanos <= 0) {
                return;
            }
            long afterFlushNow = System.nanoTime();
            for (FlushSnapshot<K, V> snapshot : scan.expiredDirtySnapshots()) {
                if (!snapshot.entry().isDirty() && (afterFlushNow - snapshot.entry().getLastAccessNanos()) > expireAfterAccessNanos) {
                    map.remove(snapshot.key(), snapshot.entry());
                }
            }
            // Ensure no stale references remain if clock moved minimally
            if (afterFlushNow < scanNow) {
                for (FlushSnapshot<K, V> snapshot : scan.expiredDirtySnapshots()) {
                    if (!snapshot.entry().isDirty()) {
                        map.remove(snapshot.key(), snapshot.entry());
                    }
                }
            }
        } finally {
            flushLock.unlock();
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
                if (!candidate.getValue().isDirty() && map.remove(candidate.getKey(), candidate.getValue())) {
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
            if (!toFlush.isEmpty() && flushDirtySnapshots(toFlush)) {
                for (FlushSnapshot<K, V> snapshot : toFlush) {
                    if (!snapshot.entry().isDirty()) {
                        map.remove(snapshot.key(), snapshot.entry());
                    }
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
                map.remove(key, entry);
                continue;
            }
            boolean expired = evictExpiredClean && expireAfterAccessNanos > 0
                    && (now - entry.getLastAccessNanos()) > expireAfterAccessNanos;
            if (dirty) {
                FlushSnapshot<K, V> snapshot = entry.snapshotIfDirty(key);
                if (snapshot != null) {
                    dirtySnapshots.add(snapshot);
                    if (expired) {
                        expiredDirtySnapshots.add(snapshot);
                    }
                }
            } else if (expired) {
                map.remove(key, entry);
            }
        }
        return new ScanResult<>(dirtySnapshots, expiredDirtySnapshots);
    }

    private boolean flushDirtySnapshots(@NotNull List<FlushSnapshot<K, V>> snapshots) {
        if (snapshots.isEmpty()) {
            return true;
        }
        if (flusher != null) {
            List<Map.Entry<K, V>> batch = new ArrayList<>(snapshots.size());
            for (FlushSnapshot<K, V> snapshot : snapshots) {
                batch.add(new AbstractMap.SimpleImmutableEntry<>(snapshot.key(), snapshot.value()));
            }
            try {
                flusher.accept(batch);
            } catch (Throwable t) {
                log.error("Failed to flush {} dirty entries for cache '{}'; retaining dirty state for retry.", snapshots.size(), name, t);
                return false;
            }
        }
        flushCount.increment();
        flushedEntryCount.add(snapshots.size());
        for (FlushSnapshot<K, V> snapshot : snapshots) {
            snapshot.entry().markFlushed(snapshot.version(), softCleanValues);
        }
        return true;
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

        synchronized void setDirtyValue(@NotNull V value, long nowNanos) {
            this.ref = value;
            this.writeVersion++;
            this.lastAccessNanos = nowNanos;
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

        synchronized void markDirty(long nowNanos) {
            V value = peekValue();
            if (value != null) {
                this.ref = value;
                this.writeVersion++;
                this.lastAccessNanos = nowNanos;
            }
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
