package com.ghostchu.peerbanhelper.util.iocache;

import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.Pair;
import com.google.common.cache.*;
import com.google.common.collect.ImmutableMap;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Stream;

@Deprecated
@Slf4j
public class PBHCache<K, V> implements RemovalListener<K, V>, AutoCloseable, Cache<K, V> {
    private final Cache<@NotNull K, @NotNull V> delegate;
    private final @Nullable Consumer<Stream<Pair<@NotNull K, @NotNull V>>> removeCallback;
    private final AtomicBoolean receiveNotification = new AtomicBoolean(true);
    private final Queue<Pair<@NotNull K, @NotNull V>> pendingRemovals = new ConcurrentLinkedQueue<>();
    private final ReentrantLock flushLock = new ReentrantLock();
    private static final Object SUPPRESS_ALL_KEYS = new Object();
    private final ThreadLocal<@Nullable Object> suppressedRemovalKey = new ThreadLocal<>();
    private final ScheduledFuture<?> cleanupTask;
    private final ScheduledFuture<?> callbackTask;

    public PBHCache(@Nullable Integer maxCapacity, @Nullable Long expireWriteMillis, @Nullable Long expireAccessMillis,
                    boolean weakKey, boolean weakValue, boolean softValue,
                    @Nullable Consumer<Stream<Pair<@NotNull K, @NotNull V>>> onRemove) {
        this.removeCallback = onRemove;
        var builder = CacheBuilder.newBuilder();
        if (maxCapacity != null) {
            builder.maximumSize(maxCapacity);
        }
        if (expireWriteMillis != null) {
            builder.expireAfterWrite(Duration.ofMillis(expireWriteMillis));
        }
        if (expireAccessMillis != null) {
            builder.expireAfterAccess(Duration.ofMillis(expireAccessMillis));
        }
        if (weakKey) {
            builder.weakKeys();
        }
        if (weakValue) {
            builder.weakValues();
        }
        if (softValue) {
            builder.softValues();
        }
        builder.removalListener(this);
        this.delegate = builder.build();
        this.cleanupTask = CommonUtil.getScheduler().scheduleAtFixedRate(delegate::cleanUp, 5, 5, TimeUnit.MINUTES);
        this.callbackTask = CommonUtil.getScheduler().scheduleAtFixedRate(this::flushPendingRemovals, 1, 1, TimeUnit.SECONDS);
    }

    @Override
    public void onRemoval(@SuppressWarnings("NullableProblems") @NotNull RemovalNotification<K, V> notification) {
        if (!receiveNotification.get()) return;
        Object suppressed = suppressedRemovalKey.get();
        var key = notification.getKey();
        if (suppressed == SUPPRESS_ALL_KEYS || (suppressed != null && suppressed.equals(key))) return;
        if (notification.getCause() == RemovalCause.REPLACED) return;
        var value = notification.getValue();
        if (key == null) return;
        if (value == null) return;
        if (removeCallback == null) return;
        pendingRemovals.add(Pair.of(key, value));
    }

    private void drainPendingInto(Map<@NotNull K, @NotNull V> target) {
        Pair<@NotNull K, @NotNull V> pair;
        while ((pair = pendingRemovals.poll()) != null) {
            target.put(pair.getLeft(), pair.getRight());
        }
    }

    public void withFlushLock(@NotNull Runnable action) {
        flushLock.lock();
        try {
            action.run();
        } finally {
            flushLock.unlock();
        }
    }

    public void clear() {
        flushLock.lock();
        try {
            pendingRemovals.clear();
            suppressedRemovalKey.set(SUPPRESS_ALL_KEYS);
            try {
                delegate.invalidateAll();
            } finally {
                suppressedRemovalKey.remove();
            }
            pendingRemovals.clear();
        } finally {
            flushLock.unlock();
        }
    }

    public void flushPendingRemovals() {
        if (removeCallback == null) return;
        flushLock.lock();
        try {
            var deduped = new LinkedHashMap<@NotNull K, @NotNull V>();
            drainPendingInto(deduped);
            if (deduped.isEmpty()) return;
            try {
                removeCallback.accept(deduped.entrySet().stream()
                        .map(entry -> Pair.of(entry.getKey(), entry.getValue())));
            } catch (Exception e) {
                log.error("Failed to process batched cache removal callback", e);
            }
        } finally {
            flushLock.unlock();
        }
    }

    public void flushAll() {
        if (removeCallback == null) return;
        flushLock.lock();
        try {
            var deduped = new LinkedHashMap<@NotNull K, @NotNull V>();
            drainPendingInto(deduped);
            for (Map.Entry<@NotNull K, @NotNull V> entry : delegate.asMap().entrySet()) {
                var key = entry.getKey();
                var value = entry.getValue();
                if (key != null && value != null) {
                    deduped.put(key, value);
                }
            }
            if (deduped.isEmpty()) return;
            removeCallback.accept(deduped.entrySet().stream()
                    .map(entry -> Pair.of(entry.getKey(), entry.getValue())));
        } finally {
            flushLock.unlock();
        }
    }

    public void flushAndInvalidateAll() {
        if (removeCallback == null) return;
        flushLock.lock();
        try {
            var deduped = new LinkedHashMap<@NotNull K, @NotNull V>();
            drainPendingInto(deduped);
            List<Map.Entry<@NotNull K, @NotNull V>> liveSnapshot = new ArrayList<>();
            for (Map.Entry<@NotNull K, @NotNull V> entry : delegate.asMap().entrySet()) {
                var key = entry.getKey();
                var value = entry.getValue();
                if (key != null && value != null) {
                    liveSnapshot.add(Map.entry(key, value));
                    deduped.put(key, value);
                }
            }
            if (!deduped.isEmpty()) {
                removeCallback.accept(deduped.entrySet().stream()
                        .map(entry -> Pair.of(entry.getKey(), entry.getValue())));
            }
            if (!liveSnapshot.isEmpty()) {
                var map = delegate.asMap();
                for (Map.Entry<@NotNull K, @NotNull V> entry : liveSnapshot) {
                    suppressedRemovalKey.set(entry.getKey());
                    try {
                        map.remove(entry.getKey(), entry.getValue());
                    } finally {
                        suppressedRemovalKey.remove();
                    }
                }
            }
        } finally {
            flushLock.unlock();
        }
    }

    @Override
    public void close() throws Exception {
        flushLock.lock();
        try {
            receiveNotification.set(false);
            if (cleanupTask != null) {
                if (!cleanupTask.isCancelled()) {
                    cleanupTask.cancel(false);
                }
            }
            if (callbackTask != null) {
                if (!callbackTask.isCancelled()) {
                    callbackTask.cancel(false);
                }
            }
            if (removeCallback == null) return;
            var deduped = new LinkedHashMap<@NotNull K, @NotNull V>();
            drainPendingInto(deduped);
            for (Map.Entry<@NotNull K, @NotNull V> entry : delegate.asMap().entrySet()) {
                var key = entry.getKey();
                var value = entry.getValue();
                if (key != null && value != null) {
                    deduped.put(key, value);
                }
            }
            if (deduped.isEmpty()) return;
            removeCallback.accept(deduped.entrySet().stream()
                    .map(entry -> Pair.of(entry.getKey(), entry.getValue())));
        } finally {
            flushLock.unlock();
        }
    }

    @Override
    public @Nullable V getIfPresent(Object key) {
        return delegate.getIfPresent(key);
    }

    @Override
    public V get(K key, Callable<? extends V> loader) throws ExecutionException {
        return delegate.get(key, loader);
    }

    @Override
    public ImmutableMap<K, V> getAllPresent(Iterable<?> keys) {
        return delegate.getAllPresent(keys);
    }

    @Override
    public void put(K key, V value) {
        delegate.put(key, value);
    }

    @Override
    public void putAll(Map<? extends K, ? extends V> m) {
        delegate.putAll(m);
    }

    @Override
    public void invalidate(Object key) {
        delegate.invalidate(key);
    }

    @Override
    public void invalidateAll(Iterable<?> keys) {
        delegate.invalidateAll(keys);
    }

    @Override
    public void invalidateAll() {
        delegate.invalidateAll();
    }

    @Override
    public long size() {
        return delegate.size();
    }

    @Override
    public CacheStats stats() {
        return delegate.stats();
    }

    @Override
    public ConcurrentMap<K, V> asMap() {
        return delegate.asMap();
    }

    @Override
    public void cleanUp() {
        delegate.cleanUp();
    }
}
