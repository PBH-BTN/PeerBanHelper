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
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

@Slf4j
public class PBHCache<K, V> implements RemovalListener<K, V>, AutoCloseable, Cache<K, V> {
    private final Cache<@NotNull K, @NotNull V> delegate;
    private final @Nullable Consumer<Stream<Pair<@NotNull K, @NotNull V>>> removeCallback;
    private final AtomicBoolean receiveNotification = new AtomicBoolean(true);
    private final Object flushLock = new Object();
    private final Queue<Pair<@NotNull K, @NotNull V>> pendingRemovals = new ConcurrentLinkedQueue<>();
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
        this.cleanupTask = CommonUtil.getScheduler().scheduleAtFixedRate(this::cleanupLocked, 5, 5, TimeUnit.MINUTES);
        this.callbackTask = CommonUtil.getScheduler().scheduleAtFixedRate(this::flushPendingRemovals, 15, 15, TimeUnit.SECONDS);
    }

    @Override
    public void onRemoval(@SuppressWarnings("NullableProblems") @NotNull RemovalNotification<K, V> notification) {
        if (!receiveNotification.get()) return;
        if (notification.getCause() == RemovalCause.REPLACED) return;
        var key = notification.getKey();
        var value = notification.getValue();
        if (key == null) return;
        if (value == null) return;
        if (removeCallback == null) return;
        pendingRemovals.add(Pair.of(key, value));
    }

    private void cleanupLocked() {
        synchronized (flushLock) {
            delegate.cleanUp();
        }
    }

    public void flushPendingRemovals() {
        if (removeCallback == null || pendingRemovals.isEmpty()) return;
        synchronized (flushLock) {
            try {
                flushPendingRemovalsLocked();
            } catch (Throwable t) {
                log.error("Failed to process batched cache removal callback", t);
            }
        }
    }

    public void discardIf(@NotNull Predicate<K> keyPredicate) {
        synchronized (flushLock) {
            delegate.asMap().keySet().removeIf(keyPredicate);
            pendingRemovals.removeIf(pair -> keyPredicate.test(pair.getLeft()));
        }
    }

    private void flushPendingRemovalsLocked() {
        var batched = new ArrayList<Pair<@NotNull K, @NotNull V>>();
        Pair<@NotNull K, @NotNull V> pair;
        while ((pair = pendingRemovals.poll()) != null) {
            batched.add(pair);
        }
        if (batched.isEmpty()) return;
        try {
            removeCallback.accept(batched.stream());
        } catch (Throwable t) {
            pendingRemovals.addAll(batched);
            throw t;
        }
    }

    public void flushAll() {
        if (removeCallback == null) return;
        synchronized (flushLock) {
            flushPendingRemovalsLocked();
            flushCurrentLocked();
        }
    }

    public void withFlushLock(@NotNull Runnable action) {
        synchronized (flushLock) {
            action.run();
        }
    }

    @Override
    public void close() throws Exception {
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
        synchronized (flushLock) {
            try {
                flushPendingRemovalsLocked();
            } catch (Throwable pendingFailure) {
                try {
                    flushCurrentLocked();
                } catch (Throwable currentFailure) {
                    if (currentFailure != pendingFailure) pendingFailure.addSuppressed(currentFailure);
                }
                throw pendingFailure;
            }
            flushCurrentLocked();
        }
    }

    private void flushCurrentLocked() {
        removeCallback.accept(delegate.asMap().entrySet().stream()
                .filter(entry -> entry.getKey() != null && entry.getValue() != null)
                .map(entry -> Pair.of(entry.getKey(), entry.getValue())));
    }

    @Override
    public @Nullable V getIfPresent(Object key) {
        return delegate.getIfPresent(key);
    }

    @Override
    public V get(K key, Callable<? extends V> loader) throws ExecutionException {
        if (removeCallback != null && !pendingRemovals.isEmpty() && delegate.getIfPresent(key) == null) {
            flushPendingRemovals();
        }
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
