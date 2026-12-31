package com.ghostchu.peerbanhelper.util.iocache;

import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.RemovalCause;
import com.google.common.cache.RemovalNotification;
import com.google.common.collect.MapMaker;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

@Slf4j
public final class WriteBehindStore<K, V> implements AutoCloseable {
    private static final Object SUPPRESS_ALL_KEYS = new Object();
    private static final long CLOSE_DRAIN_DEADLINE_NANOS = TimeUnit.SECONDS.toNanos(12);
    private static final int CLOSE_RETRY_PASSES = 2;

    private final String name;
    private final Cache<@NotNull K, @NotNull V> cache;
    private final ConcurrentMap<V, Long> valueVersions = new MapMaker().weakKeys().makeMap();
    private final ConcurrentHashMap<@NotNull K, KeyState<V>> pendingState = new ConcurrentHashMap<>();
    private final AtomicLong seqGen = new AtomicLong(0);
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
    private final LongSupplier clockMillis;

    private final ExecutorService writerExecutor;
    private volatile Thread writerThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final ThreadLocal<@Nullable Object> suppressedRemovalKey = new ThreadLocal<>();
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
        this.clockMillis = builder.clockMillis;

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
        cacheBuilder.removalListener(this::handleRemoval);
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

    public boolean isClosed() {
        return closed.get();
    }

    private long getValueVersionLocked(@NotNull V value) {
        Long version = valueVersions.get(value);
        return version != null ? version : 0L;
    }

    private void setValueVersionLocked(@NotNull V value, long version) {
        valueVersions.put(value, version);
    }

    private @Nullable PendingEntry<V> latestRetained(@NotNull K key) {
        KeyState<V> state = pendingState.get(key);
        return state == null ? null : state.latest();
    }

    private Callable<V> wrapLoader(@NotNull K key, @NotNull Callable<? extends V> loader) {
        return () -> {
            PendingEntry<V> retained = latestRetained(key);
            if (retained != null) {
                V copy = snapshotter.apply(retained.snapshot());
                synchronized (copy) {
                    setValueVersionLocked(copy, retained.version());
                    if (clearDirty != null) {
                        clearDirty.accept(copy);
                    }
                }
                return copy;
            }
            return loader.call();
        };
    }

    private void handleRemoval(@SuppressWarnings("NullableProblems") @NotNull RemovalNotification<K, V> notification) {
        if (closed.get()) {
            return;
        }
        K key = notification.getKey();
        Object suppressed = suppressedRemovalKey.get();
        if (suppressed == SUPPRESS_ALL_KEYS || (suppressed != null && suppressed.equals(key))) {
            return;
        }
        if (notification.getCause() == RemovalCause.REPLACED) {
            return;
        }
        V value = notification.getValue();
        if (key == null || value == null) {
            return;
        }
        boolean triggerFlush = false;
        synchronized (value) {
            if (dirtyPredicate != null && !dirtyPredicate.test(value)) {
                return;
            }
            V snapshot = snapshotter.apply(value);
            if (clearDirty != null) {
                clearDirty.accept(value);
            }
            long version = seqGen.incrementAndGet();
            setValueVersionLocked(value, version);
            triggerFlush = enqueueSnapshotLocked(key, snapshot, version);
        }
        if (triggerFlush) {
            schedulePeriodicFlush();
        }
    }

    public @NotNull V getOrLoad(@NotNull K key, @NotNull Callable<? extends V> loader) throws ExecutionException {
        return cache.get(key, wrapLoader(key, loader));
    }

    public @Nullable V findCachedValue(@NotNull Predicate<K> keyPredicate, @NotNull Predicate<V> valuePredicate) {
        for (var entry : cache.asMap().entrySet()) {
            K key = entry.getKey();
            V value = entry.getValue();
            if (key == null || value == null) {
                continue;
            }
            if (keyPredicate.test(key)) {
                synchronized (value) {
                    if (valuePredicate.test(value)) {
                        return value;
                    }
                }
            }
        }
        return null;
    }

    public @NotNull V update(@NotNull K key, @NotNull Callable<? extends V> loader, @NotNull Consumer<V> mutator) throws ExecutionException {
        V value = cache.get(key, wrapLoader(key, loader));
        boolean triggerFlush;
        synchronized (value) {
            mutator.accept(value);
            V snapshot = snapshotter.apply(value);
            if (clearDirty != null) {
                clearDirty.accept(value);
            }
            long version = seqGen.incrementAndGet();
            setValueVersionLocked(value, version);
            triggerFlush = enqueueSnapshotLocked(key, snapshot, version);
        }
        if (triggerFlush) {
            schedulePeriodicFlush();
        }
        return value;
    }

    public void put(@NotNull K key, @NotNull V value) {
        cache.put(key, value);
        boolean triggerFlush;
        synchronized (value) {
            if (dirtyPredicate != null && !dirtyPredicate.test(value)) {
                return;
            }
            V snapshot = snapshotter.apply(value);
            if (clearDirty != null) {
                clearDirty.accept(value);
            }
            long version = seqGen.incrementAndGet();
            setValueVersionLocked(value, version);
            triggerFlush = enqueueSnapshotLocked(key, snapshot, version);
        }
        if (triggerFlush) {
            schedulePeriodicFlush();
        }
    }

    public void flushPending() {
        runOnWriter(() -> flushInternal(false, false, false));
    }

    public void flushAll() {
        runOnWriter(() -> flushInternal(true, false, true));
    }

    public void flushKey(@NotNull K key) {
        runOnWriter(() -> {
            PendingEntry<V> candidate = null;
            V value = cache.getIfPresent(key);
            if (value != null) {
                synchronized (value) {
                    boolean shouldSnapshot = dirtyPredicate == null || dirtyPredicate.test(value);
                    if (shouldSnapshot) {
                        V snapshot = snapshotter.apply(value);
                        if (dirtyPredicate != null && clearDirty != null) {
                            clearDirty.accept(value);
                        }
                        long version = dirtyPredicate != null ? seqGen.incrementAndGet() : getValueVersionLocked(value);
                        if (dirtyPredicate != null) {
                            setValueVersionLocked(value, version);
                        }
                        candidate = new PendingEntry<>(snapshot, version, 0, 0L);
                    }
                }
            }
            PendingEntry<V> liveCandidate = candidate;
            @SuppressWarnings("unchecked")
            PendingEntry<V>[] toFlush = new PendingEntry[1];
            pendingState.compute(key, (k, state) -> {
                PendingEntry<V> queued = state == null ? null : state.queued();
                PendingEntry<V> inFlight = state == null ? null : state.inFlight();
                PendingEntry<V> merged = liveCandidate;
                if (queued != null && (merged == null || queued.version() >= merged.version())) {
                    merged = queued;
                }
                if (merged == null) {
                    return state;
                }
                toFlush[0] = merged;
                PendingEntry<V> nextInFlight = (inFlight != null && inFlight.version() >= merged.version()) ? inFlight : merged;
                return new KeyState<>(null, nextInFlight);
            });
            if (toFlush[0] == null) {
                return;
            }
            PendingEntry<V> entry = toFlush[0];
            try {
                batchWriter.accept(List.of(entry.snapshot()));
                requeueAndClearInFlight(key, entry, null);
            } catch (RuntimeException e) {
                boolean hasTransientFailure = handleFlushFailure(List.of(Map.entry(key, entry)), e, true);
                if (hasTransientFailure) {
                    throw e;
                }
            }
        });
    }

    public void flushAndRun(boolean invalidateFlushed, @NotNull Runnable action) {
        runOnWriter(() -> {
            flushInternal(true, invalidateFlushed, true);
            action.run();
        });
    }

    public void clearAndRun(@NotNull Runnable action) {
        runOnWriter(() -> {
            pendingState.clear();
            suppressedRemovalKey.set(SUPPRESS_ALL_KEYS);
            try {
                cache.invalidateAll();
            } finally {
                suppressedRemovalKey.remove();
            }
            pendingState.clear();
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
        int count = 0;
        for (KeyState<V> state : pendingState.values()) {
            if (state.queued() != null) {
                count++;
            }
        }
        return count;
    }

    private boolean hasQueued() {
        for (KeyState<V> state : pendingState.values()) {
            if (state.queued() != null) {
                return true;
            }
        }
        return false;
    }

    private void removeQueuedIf(@NotNull Predicate<K> predicate) {
        for (K key : pendingState.keySet()) {
            if (predicate.test(key)) {
                pendingState.computeIfPresent(key, (k, state) ->
                        state.inFlight() == null ? null : new KeyState<>(null, state.inFlight()));
            }
        }
    }

    private void removeIfInternal(@NotNull Predicate<K> predicate) {
        removeQueuedIf(predicate);
        var map = cache.asMap();
        for (var entry : map.entrySet()) {
            K key = entry.getKey();
            V value = entry.getValue();
            if (key == null || value == null || !predicate.test(key)) {
                continue;
            }
            synchronized (value) {
                if (clearDirty != null) {
                    clearDirty.accept(value);
                }
                suppressedRemovalKey.set(key);
                try {
                    map.remove(key, value);
                } finally {
                    suppressedRemovalKey.remove();
                }
            }
        }
        removeQueuedIf(predicate);
    }

    private boolean enqueueSnapshotLocked(@NotNull K key, @NotNull V snapshot, long version) {
        pendingState.compute(key, (k, state) -> {
            PendingEntry<V> existingQueued = state == null ? null : state.queued();
            PendingEntry<V> inFlight = state == null ? null : state.inFlight();
            if (existingQueued != null && existingQueued.version() > version) {
                return state;
            }
            return new KeyState<>(new PendingEntry<>(snapshot, version, 0, 0L), inFlight);
        });
        return pendingState.size() >= batchThreshold;
    }

    private void requeueAndClearInFlight(@NotNull K key, @NotNull PendingEntry<V> failed, @Nullable PendingEntry<V> retryEntry) {
        pendingState.compute(key, (k, state) -> {
            PendingEntry<V> queued = state == null ? null : state.queued();
            PendingEntry<V> inFlight = state == null ? null : state.inFlight();
            PendingEntry<V> nextInFlight = (inFlight != null && inFlight.version() <= failed.version()) ? null : inFlight;
            PendingEntry<V> nextQueued;
            if (retryEntry == null) {
                nextQueued = queued;
            } else if (queued != null && queued.version() >= retryEntry.version()) {
                nextQueued = queued;
            } else {
                nextQueued = retryEntry;
            }
            if (nextQueued == null && nextInFlight == null) {
                return null;
            }
            return new KeyState<>(nextQueued, nextInFlight);
        });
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
        long now = clockMillis.getAsLong();
        Map<K, PendingEntry<V>> drained = new LinkedHashMap<>();

        // Phase 1: Snapshot live entries first so Phase 2 also consumes any queued snapshot
        // representing the same or an older version. Skip clean live entries when dirtyPredicate
        // is configured so flushAll() does not rewrite unchanged rows.
        if (force || scanLiveDirtyOnPeriodicFlush) {
            for (var entry : cache.asMap().entrySet()) {
                K key = entry.getKey();
                V value = entry.getValue();
                if (key == null || value == null) {
                    continue;
                }
                PendingEntry<V> livePending = null;
                synchronized (value) {
                    boolean shouldSnapshot = dirtyPredicate != null ? dirtyPredicate.test(value) : force;
                    if (shouldSnapshot) {
                        V snapshot = snapshotter.apply(value);
                        if (dirtyPredicate != null && clearDirty != null) {
                            clearDirty.accept(value);
                        }
                        long version = dirtyPredicate != null ? seqGen.incrementAndGet() : getValueVersionLocked(value);
                        if (dirtyPredicate != null) {
                            setValueVersionLocked(value, version);
                        }
                        livePending = new PendingEntry<>(snapshot, version, 0, 0L);
                    }
                }
                if (livePending != null) {
                    PendingEntry<V> candidate = livePending;
                    pendingState.compute(key, (k, state) -> {
                        PendingEntry<V> queued = state == null ? null : state.queued();
                        PendingEntry<V> inFlight = state == null ? null : state.inFlight();
                        PendingEntry<V> nextInFlight = (inFlight != null && inFlight.version() >= candidate.version()) ? inFlight : candidate;
                        return new KeyState<>(queued, nextInFlight);
                    });
                    drained.merge(key, candidate, (a, b) -> b.version() >= a.version() ? b : a);
                }
            }
        }

        // Phase 2: Atomically move queued snapshots into inFlight after the live scan so no
        // consumed snapshot stays behind and cache-miss loaders never observe a handoff gap.
        for (K key : pendingState.keySet()) {
            @SuppressWarnings("unchecked")
            PendingEntry<V>[] moved = new PendingEntry[1];
            pendingState.computeIfPresent(key, (k, state) -> {
                PendingEntry<V> queued = state.queued();
                if (queued == null || (!force && queued.nextAttemptAtMillis() > now)) {
                    return state;
                }
                moved[0] = queued;
                PendingEntry<V> inFlight = state.inFlight();
                PendingEntry<V> nextInFlight = (inFlight != null && inFlight.version() >= queued.version()) ? inFlight : queued;
                return new KeyState<>(null, nextInFlight);
            });
            if (moved[0] != null) {
                PendingEntry<V> drainedQueued = moved[0];
                drained.merge(key, drainedQueued, (a, b) -> b.version() >= a.version() ? b : a);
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
                boolean hasTransientFailure = handleFlushFailure(batchEntries, e, rethrowOnError);
                if (rethrowOnError && hasTransientFailure) {
                    throw e;
                }
                if (hasTransientFailure) {
                    return;
                }
                // Otherwise all non-transient poison-pill rows were isolated/discarded
                // and healthy rows succeeded, so proceed normally (including invalidateFlushed).
            }
            for (var e : batchEntries) {
                requeueAndClearInFlight(e.getKey(), e.getValue(), null);
            }
        }

        if (invalidateFlushed && !drained.isEmpty()) {
            var map = cache.asMap();
            for (var entry : drained.entrySet()) {
                K key = entry.getKey();
                long flushedVersion = entry.getValue().version();
                V currentValue = map.get(key);
                if (currentValue == null) {
                    continue;
                }
                synchronized (currentValue) {
                    if (getValueVersionLocked(currentValue) <= flushedVersion) {
                        suppressedRemovalKey.set(key);
                        try {
                            map.remove(key, currentValue);
                        } finally {
                            suppressedRemovalKey.remove();
                        }
                    }
                }
            }
        }
    }

    private static boolean isNonTransientDataError(@Nullable Throwable throwable) {
        Throwable cur = throwable;
        int depth = 0;
        while (cur != null && depth++ < 16) {
            if (cur instanceof SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                if (state != null && state.startsWith("22")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private void discardPoisonEntry(@NotNull K key, @NotNull PendingEntry<V> pending) {
        requeueAndClearInFlight(key, pending, null);
        var map = cache.asMap();
        V currentValue = map.get(key);
        if (currentValue != null) {
            synchronized (currentValue) {
                if (getValueVersionLocked(currentValue) <= pending.version()) {
                    suppressedRemovalKey.set(key);
                    try {
                        map.remove(key, currentValue);
                    } finally {
                        suppressedRemovalKey.remove();
                    }
                }
            }
        }
    }

    private boolean handleFlushFailure(List<Map.Entry<K, PendingEntry<V>>> failedEntries, Exception cause, boolean rethrow) {
        long now = clockMillis.getAsLong();
        boolean isolateNow = isNonTransientDataError(cause);
        int maxTotalAttempts = maxRetries + 3;
        boolean hasTransientFailure = false;
        log.warn("[WriteBehind-{}] Batch write of {} entries failed: {}", name, failedEntries.size(), cause.getMessage(), cause);
        for (var entry : failedEntries) {
            K key = entry.getKey();
            PendingEntry<V> pending = entry.getValue();
            int nextAttempts = pending.attempts() + 1;
            if (!isolateNow && (rethrow || nextAttempts < maxRetries)) {
                long backoff = Math.min(30_000L, initialBackoffMillis << Math.min(pending.attempts(), 6));
                requeueAndClearInFlight(key, pending, new PendingEntry<>(pending.snapshot(), pending.version(), nextAttempts, now + backoff));
                hasTransientFailure = true;
            } else {
                try {
                    singleWriterFallback.accept(pending.snapshot());
                    requeueAndClearInFlight(key, pending, null);
                } catch (Exception singleException) {
                    if (isNonTransientDataError(singleException) || nextAttempts >= maxTotalAttempts) {
                        log.error("[WriteBehind-{}] Discarding permanently rejected entry after {} attempts for key={} to avoid blocking subsequent flushes",
                                name, nextAttempts, key, singleException);
                        discardPoisonEntry(key, pending);
                    } else {
                        log.error("[WriteBehind-{}] Single-entry fallback write failed after {} attempts for key={}",
                                name, nextAttempts, key, singleException);
                        requeueAndClearInFlight(key, pending, new PendingEntry<>(pending.snapshot(), pending.version(), nextAttempts, now + 30_000L));
                        hasTransientFailure = true;
                    }
                }
            }
        }
        return hasTransientFailure;
    }

    private void closeDrain() {
        long deadlineNanos = System.nanoTime() + CLOSE_DRAIN_DEADLINE_NANOS;
        try {
            flushInternal(true, false, false);
        } catch (Exception e) {
            log.warn("[WriteBehind-{}] Final flush on close failed", name, e);
        }
        for (int attempt = 0; attempt < CLOSE_RETRY_PASSES && hasQueued() && System.nanoTime() < deadlineNanos; attempt++) {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (System.nanoTime() >= deadlineNanos) {
                break;
            }
            try {
                flushInternal(true, false, false);
            } catch (Exception e) {
                log.warn("[WriteBehind-{}] Close retry pass {} failed", name, attempt + 1, e);
            }
        }
        if (hasQueued()) {
            for (K key : pendingState.keySet()) {
                if (System.nanoTime() >= deadlineNanos) {
                    log.warn("[WriteBehind-{}] Close drain deadline reached with {} pending entries remaining", name, pendingSize());
                    break;
                }
                @SuppressWarnings("unchecked")
                PendingEntry<V>[] moved = new PendingEntry[1];
                pendingState.computeIfPresent(key, (k, state) -> {
                    PendingEntry<V> queued = state.queued();
                    if (queued == null) {
                        return state;
                    }
                    moved[0] = queued;
                    PendingEntry<V> inFlight = state.inFlight();
                    PendingEntry<V> nextInFlight = (inFlight != null && inFlight.version() >= queued.version()) ? inFlight : queued;
                    return new KeyState<>(null, nextInFlight);
                });
                if (moved[0] != null) {
                    PendingEntry<V> pending = moved[0];
                    try {
                        singleWriterFallback.accept(pending.snapshot());
                    } catch (Exception e) {
                        log.error("[WriteBehind-{}] Final single-entry fallback failed during close for key={}", name, key, e);
                    } finally {
                        requeueAndClearInFlight(key, pending, null);
                    }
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
            if (Thread.currentThread() == writerThread) {
                closeDrain();
            } else {
                Future<?> drainFuture = writerExecutor.submit(() -> {
                    writerThread = Thread.currentThread();
                    closeDrain();
                });
                try {
                    drainFuture.get(15, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    drainFuture.cancel(true);
                    log.warn("[WriteBehind-{}] Timed out waiting for final close drain", name);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    drainFuture.cancel(true);
                    log.warn("[WriteBehind-{}] Interrupted waiting for final close drain", name);
                } catch (ExecutionException e) {
                    log.warn("[WriteBehind-{}] Failed to run final flush on close", name, e.getCause());
                }
            }
        } catch (Exception e) {
            log.warn("[WriteBehind-{}] Failed to submit final flush on close", name, e);
        } finally {
            writerExecutor.shutdown();
            try {
                if (!writerExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("[WriteBehind-{}] Timed out waiting for writer thread shutdown, forcing shutdown", name);
                    writerExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                writerExecutor.shutdownNow();
                log.warn("[WriteBehind-{}] Interrupted waiting for writer thread shutdown", name, e);
            }
        }
    }

    private record KeyState<V>(@Nullable PendingEntry<V> queued, @Nullable PendingEntry<V> inFlight) {
        @Nullable PendingEntry<V> latest() {
            if (queued == null) {
                return inFlight;
            }
            if (inFlight == null) {
                return queued;
            }
            return queued.version() >= inFlight.version() ? queued : inFlight;
        }
    }

    private record PendingEntry<V>(V snapshot, long version, int attempts, long nextAttemptAtMillis) {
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
        private LongSupplier clockMillis = System::currentTimeMillis;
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

        public Builder<K, V> clockMillis(@NotNull LongSupplier clockMillis) {
            this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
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
