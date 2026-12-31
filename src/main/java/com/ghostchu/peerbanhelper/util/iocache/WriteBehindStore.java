package com.ghostchu.peerbanhelper.util.iocache;

import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.RemovalCause;
import com.google.common.cache.RemovalListener;
import com.google.common.cache.RemovalNotification;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

@Slf4j
public final class WriteBehindStore<K, V> implements RemovalListener<K, V>, AutoCloseable {
    private final String name;
    private final Cache<@NotNull K, @NotNull V> cache;
    private final ConcurrentHashMap<@NotNull K, PendingEntry<V>> dirtyMap = new ConcurrentHashMap<>();
    private final UnaryOperator<V> snapshotter;
    private final @Nullable Comparator<V> comparator;
    private final Consumer<List<V>> batchWriter;
    private final Consumer<V> singleWriterFallback;
    private final @Nullable Predicate<V> dirtyPredicate;
    private final @Nullable Consumer<V> clearDirty;
    private final boolean scanLiveDirtyOnPeriodicFlush;
    private final int batchThreshold;
    private final int maxRetries;
    private final long initialBackoffMillis;

    private final ExecutorService writerExecutor;
    private volatile Thread writerThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final ThreadLocal<Boolean> suppressRemoval = ThreadLocal.withInitial(() -> false);
    private final @Nullable ScheduledFuture<?> cleanupTask;
    private final @Nullable ScheduledFuture<?> periodicFlushTask;

    private WriteBehindStore(Builder<K, V> builder) {
        this.name = builder.name;
        this.snapshotter = Objects.requireNonNull(builder.snapshotter, "snapshotter");
        this.comparator = builder.comparator;
        this.batchWriter = Objects.requireNonNull(builder.batchWriter, "batchWriter");
        this.singleWriterFallback = builder.singleWriterFallback != null
                ? builder.singleWriterFallback
                : value -> this.batchWriter.accept(List.of(value));
        this.dirtyPredicate = builder.dirtyPredicate;
        this.clearDirty = builder.clearDirty;
        this.scanLiveDirtyOnPeriodicFlush = builder.scanLiveDirtyOnPeriodicFlush;
        this.batchThreshold = builder.batchThreshold;
        this.maxRetries = builder.maxRetries;
        this.initialBackoffMillis = builder.initialBackoffMillis;

        var cacheBuilder = CacheBuilder.newBuilder();
        if (builder.maxCapacity != null) {
            cacheBuilder.maximumSize(builder.maxCapacity);
        }
        if (builder.expireAfterWriteMillis != null) {
            cacheBuilder.expireAfterWrite(Duration.ofMillis(builder.expireAfterWriteMillis));
        }
        if (builder.expireAfterAccessMillis != null) {
            cacheBuilder.expireAfterAccess(Duration.ofMillis(builder.expireAfterAccessMillis));
        }
        if (builder.softValues) {
            cacheBuilder.softValues();
        }
        cacheBuilder.removalListener(this);
        this.cache = cacheBuilder.build();

        this.writerExecutor = Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("WriteBehind-" + name + "-", 0).factory()
        );
        this.cleanupTask = CommonUtil.getScheduler().scheduleAtFixedRate(cache::cleanUp, 5, 5, TimeUnit.MINUTES);
        if (builder.flushIntervalMillis > 0) {
            this.periodicFlushTask = CommonUtil.getScheduler().scheduleAtFixedRate(
                    this::schedulePeriodicFlush,
                    builder.flushIntervalMillis,
                    builder.flushIntervalMillis,
                    TimeUnit.MILLISECONDS
            );
        } else {
            this.periodicFlushTask = null;
        }
    }

    public static <K, V> Builder<K, V> builder(@NotNull String name) {
        return new Builder<>(name);
    }

    @Override
    public void onRemoval(@SuppressWarnings("NullableProblems") @NotNull RemovalNotification<K, V> notification) {
        if (closed.get() || Boolean.TRUE.equals(suppressRemoval.get())) {
            return;
        }
        if (notification.getCause() == RemovalCause.REPLACED) {
            return;
        }
        K key = notification.getKey();
        V value = notification.getValue();
        if (key == null || value == null) {
            return;
        }
        V snapshot = snapshotIfDirty(value);
        if (snapshot == null) {
            return;
        }
        enqueueSnapshot(key, snapshot);
    }

    public @NotNull V getOrLoad(@NotNull K key, @NotNull Callable<? extends V> loader) throws ExecutionException {
        return cache.get(key, loader);
    }

    public @NotNull V update(@NotNull K key, @NotNull Callable<? extends V> loader, @NotNull Consumer<V> mutator) throws ExecutionException {
        V value = cache.get(key, loader);
        V snapshot;
        synchronized (value) {
            mutator.accept(value);
            snapshot = snapshotter.apply(value);
            if (clearDirty != null) {
                clearDirty.accept(value);
            }
        }
        enqueueSnapshot(key, snapshot);
        return value;
    }

    public void put(@NotNull K key, @NotNull V value) {
        V snapshot = snapshotIfDirty(value);
        cache.put(key, value);
        if (snapshot != null) {
            enqueueSnapshot(key, snapshot);
        }
    }

    public void flushPending() {
        runOnWriter(() -> flushInternal(false, false, false));
    }

    public void flushAll() {
        runOnWriter(() -> flushInternal(true, false, true));
    }

    public void flushAndRun(boolean invalidateFlushed, @NotNull Runnable action) {
        runOnWriter(() -> {
            flushInternal(true, invalidateFlushed, true);
            action.run();
        });
    }

    public void clearAndRun(@NotNull Runnable action) {
        runOnWriter(() -> {
            dirtyMap.clear();
            suppressRemoval.set(true);
            try {
                cache.invalidateAll();
            } finally {
                suppressRemoval.remove();
            }
            dirtyMap.clear();
            action.run();
        });
    }

    public void removeIf(@NotNull Predicate<K> predicate) {
        removeIfInternal(predicate);
    }

    public void removeIfAndRun(@NotNull Predicate<K> predicate, @NotNull Runnable action) {
        runOnWriter(() -> {
            removeIfInternal(predicate);
            action.run();
        });
    }

    public void runSerialized(@NotNull Runnable action) {
        runOnWriter(action);
    }

    public long size() {
        return cache.size();
    }

    public int pendingSize() {
        return dirtyMap.size();
    }

    private void removeIfInternal(@NotNull Predicate<K> predicate) {
        dirtyMap.keySet().removeIf(predicate);
        suppressRemoval.set(true);
        try {
            cache.asMap().entrySet().removeIf(entry -> {
                if (predicate.test(entry.getKey())) {
                    if (clearDirty != null) {
                        V val = entry.getValue();
                        synchronized (val) {
                            clearDirty.accept(val);
                        }
                    }
                    return true;
                }
                return false;
            });
        } finally {
            suppressRemoval.remove();
        }
        dirtyMap.keySet().removeIf(predicate);
    }

    private @Nullable V snapshotIfDirty(@NotNull V value) {
        synchronized (value) {
            if (dirtyPredicate != null && !dirtyPredicate.test(value)) {
                return null;
            }
            V snapshot = snapshotter.apply(value);
            if (clearDirty != null) {
                clearDirty.accept(value);
            }
            return snapshot;
        }
    }

    private void enqueueSnapshot(@NotNull K key, @NotNull V snapshot) {
        dirtyMap.put(key, new PendingEntry<>(snapshot, 0, 0L));
        if (dirtyMap.size() >= batchThreshold) {
            schedulePeriodicFlush();
        }
    }

    private void schedulePeriodicFlush() {
        if (closed.get()) {
            return;
        }
        if (!flushScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            writerExecutor.submit(() -> {
                writerThread = Thread.currentThread();
                try {
                    flushInternal(false, false, false);
                } catch (Throwable e) {
                    log.error("[WriteBehind-{}] Periodic flush failed", name, e);
                } finally {
                    flushScheduled.set(false);
                }
            });
        } catch (Throwable e) {
            flushScheduled.set(false);
            if (!closed.get()) {
                log.warn("[WriteBehind-{}] Failed to submit periodic flush", name, e);
            }
        }
    }

    private void flushInternal(boolean force, boolean invalidateFlushed, boolean rethrowOnError) {
        long now = System.currentTimeMillis();
        Map<K, PendingEntry<V>> drained = new LinkedHashMap<>();

        for (var entry : dirtyMap.entrySet()) {
            K key = entry.getKey();
            PendingEntry<V> pending = entry.getValue();
            if (force || pending.nextAttemptAtMillis() <= now) {
                if (dirtyMap.remove(key, pending)) {
                    drained.put(key, pending);
                }
            }
        }

        List<Map.Entry<K, V>> liveSnapshotRefs = new ArrayList<>();
        if (force || scanLiveDirtyOnPeriodicFlush) {
            for (var entry : cache.asMap().entrySet()) {
                K key = entry.getKey();
                V value = entry.getValue();
                if (key == null || value == null) {
                    continue;
                }
                if (force) {
                    liveSnapshotRefs.add(Map.entry(key, value));
                }
                if (!force && dirtyPredicate == null) {
                    continue;
                }
                V snapshot = snapshotIfDirty(value);
                if (snapshot != null) {
                    drained.put(key, new PendingEntry<>(snapshot, 0, 0L));
                }
            }
        }

        if (!drained.isEmpty()) {
            List<Map.Entry<K, PendingEntry<V>>> batchEntries = new ArrayList<>(drained.entrySet());
            if (comparator != null) {
                batchEntries.sort(Comparator.comparing(e -> e.getValue().snapshot(), comparator));
            }
            List<V> snapshots = new ArrayList<>(batchEntries.size());
            for (var e : batchEntries) {
                snapshots.add(e.getValue().snapshot());
            }

            try {
                batchWriter.accept(snapshots);
            } catch (RuntimeException e) {
                handleFlushFailure(batchEntries, e, rethrowOnError);
                if (rethrowOnError) {
                    throw e;
                }
                return;
            }
        }

        if (invalidateFlushed && !liveSnapshotRefs.isEmpty()) {
            var map = cache.asMap();
            suppressRemoval.set(true);
            try {
                for (var ref : liveSnapshotRefs) {
                    map.remove(ref.getKey(), ref.getValue());
                }
            } finally {
                suppressRemoval.remove();
            }
        }
    }

    private void handleFlushFailure(List<Map.Entry<K, PendingEntry<V>>> failedEntries, Exception cause, boolean rethrow) {
        long now = System.currentTimeMillis();
        log.warn("[WriteBehind-{}] Batch write of {} entries failed: {}", name, failedEntries.size(), cause.getMessage(), cause);
        for (var entry : failedEntries) {
            K key = entry.getKey();
            PendingEntry<V> pending = entry.getValue();
            int nextAttempts = pending.attempts() + 1;
            if (rethrow || nextAttempts < maxRetries) {
                long backoff = Math.min(30_000L, initialBackoffMillis << Math.min(pending.attempts(), 6));
                dirtyMap.putIfAbsent(key, new PendingEntry<>(pending.snapshot(), nextAttempts, now + backoff));
            } else {
                try {
                    singleWriterFallback.accept(pending.snapshot());
                } catch (Exception singleException) {
                    log.error("[WriteBehind-{}] Single-entry fallback write failed after {} attempts for key={}",
                            name, nextAttempts, key, singleException);
                }
            }
        }
    }

    private void runOnWriter(@NotNull Runnable action) {
        if (Thread.currentThread() == writerThread) {
            action.run();
            return;
        }
        try {
            writerExecutor.submit(() -> {
                writerThread = Thread.currentThread();
                action.run();
            }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for WriteBehind-" + name, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new RuntimeException(cause);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (cleanupTask != null && !cleanupTask.isCancelled()) {
            cleanupTask.cancel(false);
        }
        if (periodicFlushTask != null && !periodicFlushTask.isCancelled()) {
            periodicFlushTask.cancel(false);
        }
        try {
            runOnWriter(() -> {
                try {
                    flushInternal(true, false, false);
                } catch (Exception e) {
                    log.warn("[WriteBehind-{}] Final flush on close failed", name, e);
                }
            });
        } catch (Exception e) {
            log.warn("[WriteBehind-{}] Failed to run final flush on close", name, e);
        } finally {
            writerExecutor.shutdown();
            try {
                if (!writerExecutor.awaitTermination(15, TimeUnit.SECONDS)) {
                    log.warn("[WriteBehind-{}] Timed out waiting for writer thread shutdown", name);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("[WriteBehind-{}] Interrupted waiting for writer thread shutdown", name, e);
            }
        }
    }

    private record PendingEntry<V>(V snapshot, int attempts, long nextAttemptAtMillis) {
    }

    public static final class Builder<K, V> {
        private final String name;
        private @Nullable Integer maxCapacity;
        private @Nullable Long expireAfterWriteMillis;
        private @Nullable Long expireAfterAccessMillis;
        private boolean softValues;
        private long flushIntervalMillis = 1000L;
        private int batchThreshold = 256;
        private int maxRetries = 5;
        private long initialBackoffMillis = 500L;
        private @Nullable UnaryOperator<V> snapshotter;
        private @Nullable Comparator<V> comparator;
        private @Nullable Consumer<List<V>> batchWriter;
        private @Nullable Consumer<V> singleWriterFallback;
        private @Nullable Predicate<V> dirtyPredicate;
        private @Nullable Consumer<V> clearDirty;
        private boolean scanLiveDirtyOnPeriodicFlush;

        private Builder(String name) {
            this.name = name;
        }

        public Builder<K, V> maxCapacity(@Nullable Integer maxCapacity) {
            this.maxCapacity = maxCapacity;
            return this;
        }

        public Builder<K, V> expireAfterWriteMillis(@Nullable Long expireAfterWriteMillis) {
            this.expireAfterWriteMillis = expireAfterWriteMillis;
            return this;
        }

        public Builder<K, V> expireAfterAccessMillis(@Nullable Long expireAfterAccessMillis) {
            this.expireAfterAccessMillis = expireAfterAccessMillis;
            return this;
        }

        public Builder<K, V> softValues(boolean softValues) {
            this.softValues = softValues;
            return this;
        }

        public Builder<K, V> flushIntervalMillis(long flushIntervalMillis) {
            this.flushIntervalMillis = flushIntervalMillis;
            return this;
        }

        public Builder<K, V> batchThreshold(int batchThreshold) {
            this.batchThreshold = Math.max(1, batchThreshold);
            return this;
        }

        public Builder<K, V> maxRetries(int maxRetries) {
            this.maxRetries = Math.max(1, maxRetries);
            return this;
        }

        public Builder<K, V> initialBackoffMillis(long initialBackoffMillis) {
            this.initialBackoffMillis = Math.max(1L, initialBackoffMillis);
            return this;
        }

        public Builder<K, V> snapshotter(@NotNull UnaryOperator<V> snapshotter) {
            this.snapshotter = snapshotter;
            return this;
        }

        public Builder<K, V> comparator(@Nullable Comparator<V> comparator) {
            this.comparator = comparator;
            return this;
        }

        public Builder<K, V> batchWriter(@NotNull Consumer<List<V>> batchWriter) {
            this.batchWriter = batchWriter;
            return this;
        }

        public Builder<K, V> singleWriterFallback(@Nullable Consumer<V> singleWriterFallback) {
            this.singleWriterFallback = singleWriterFallback;
            return this;
        }

        public Builder<K, V> dirtyPredicate(@Nullable Predicate<V> dirtyPredicate) {
            this.dirtyPredicate = dirtyPredicate;
            return this;
        }

        public Builder<K, V> clearDirty(@Nullable Consumer<V> clearDirty) {
            this.clearDirty = clearDirty;
            return this;
        }

        public Builder<K, V> scanLiveDirtyOnPeriodicFlush(boolean scanLiveDirtyOnPeriodicFlush) {
            this.scanLiveDirtyOnPeriodicFlush = scanLiveDirtyOnPeriodicFlush;
            return this;
        }

        public WriteBehindStore<K, V> build() {
            return new WriteBehindStore<>(this);
        }
    }
}
