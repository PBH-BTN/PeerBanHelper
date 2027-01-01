package com.ghostchu.peerbanhelper.util.iocache;

import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.helpstatus.CanDirty;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * One live value per key. Updates hold only that entry's monitor. Writers serialize
 * on this cache, taking the entry monitor only to snapshot and acknowledge a version.
 */
@Slf4j
public final class PBHCache<K, V> implements AutoCloseable {
    private static final int BATCH_SIZE = 256;
    private static final double RECLAIM_HEAP = 0.80;
    private static final double STOP_ADMISSION_HEAP = 0.95;

    private static final class Entry<V> {
        V value;
        long lastAccess;
        long version;
        boolean dirty;
    }

    private record Write<K, V>(K key, Entry<V> entry, long version, V value) {}

    private final ConcurrentHashMap<K, Entry<V>> entries = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private final long idleNanos;
    private final UnaryOperator<V> snapshot;
    private final Consumer<List<V>> writer;
    private ScheduledFuture<?> maintenance;
    private volatile boolean closed;
    private long nextSweep;
    private boolean retry;

    public PBHCache(UnaryOperator<V> snapshot, Consumer<List<V>> writer) {
        this(Duration.ofMinutes(3), snapshot, writer);
    }

    PBHCache(Duration idle, UnaryOperator<V> snapshot, Consumer<List<V>> writer) {
        this.idleNanos = idle.toNanos();
        this.snapshot = snapshot;
        this.writer = writer;
    }

    /** ScheduledExecutorService cancels recurring tasks if an exception escapes. */
    public static Runnable periodic(Runnable action) {
        return () -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                log.error("Cache write failed, retaining pending writes", e);
            }
        };
    }

    /** Called on module enable, including re-enable after close. */
    public synchronized void start() {
        if (maintenance != null) return;
        nextSweep = System.nanoTime();
        closed = false;
        maintenance = CommonUtil.getScheduler().scheduleWithFixedDelay(
                periodic(this::tick), 100, 100, TimeUnit.MILLISECONDS);
    }

    private synchronized void tick() {
        if (closed) return;
        boolean pressure = heapUsage() >= RECLAIM_HEAP;
        // Check heap frequently, but limit full scans and failed-write retries to every 15s normally.
        if ((!pressure || retry) && System.nanoTime() - nextSweep < 0) return;
        nextSweep = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        if (retry && !pressure) flushAll();
        maintain(pressure);
    }

    private static double heapUsage() {
        var runtime = Runtime.getRuntime();
        return (double) (runtime.totalMemory() - runtime.freeMemory()) / runtime.maxMemory();
    }

    /** Do not retain the mutable value or invoke flush/reset from inside the callback. */
    public <R> R compute(K key, Supplier<V> loader, Function<V, R> update) {
        return access(key, entry -> {
            if (entry.value == null) entry.value = Objects.requireNonNull(loader.get());
            try {
                return update.apply(entry.value);
            } finally {
                if (!(entry.value instanceof CanDirty tracked) || tracked.isDirty()) {
                    entry.dirty = true;
                    entry.version++;
                }
            }
        });
    }

    /** Transfers ownership of an observation. A new observation counts even if its fields match. */
    public void put(K key, V value) {
        access(key, entry -> {
            entry.value = Objects.requireNonNull(value);
            entry.dirty = true;
            entry.version++;
            return null;
        });
    }

    private <R> R access(K key, Function<Entry<V>, R> action) {
        var lock = lifecycle.readLock();
        lock.lock();
        try {
            if (closed) throw new IllegalStateException("Cache closed");
            while (true) {
                var entry = entries.computeIfAbsent(key, _ -> {
                    if (heapUsage() >= STOP_ADMISSION_HEAP) {
                        throw new IllegalStateException("Insufficient heap for a new cache entry");
                    }
                    return new Entry<>();
                });
                synchronized (entry) {
                    if (entries.get(key) != entry) continue; // Reclaimed while waiting.
                    try {
                        return action.apply(entry);
                    } finally {
                        entry.lastAccess = System.nanoTime();
                        if (entry.value == null) entries.remove(key, entry);
                    }
                }
            }
        } finally {
            lock.unlock();
        }
    }

    public synchronized void flushAll() {
        drain(Mode.FLUSH);
        retry = false;
    }

    public synchronized void flush(K key) {
        var entry = entries.get(key);
        if (entry == null) return;
        var batch = new ArrayList<Write<K, V>>(1);
        collect(key, entry, batch, Mode.FLUSH);
        write(batch, Mode.FLUSH);
    }

    synchronized void maintain(boolean pressure) {
        if (closed) return;
        if (pressure) {
            // Release clean entries even when the first database write fails.
            entries.forEach((key, entry) -> {
                synchronized (entry) {
                    if (!entry.dirty) entries.remove(key, entry);
                }
            });
        }
        drain(pressure ? Mode.PRESSURE : Mode.IDLE);
        if (pressure) retry = false;
    }

    private enum Mode { FLUSH, IDLE, PRESSURE }

    private void drain(Mode mode) {
        var batch = new ArrayList<Write<K, V>>();
        entries.forEach((key, entry) -> {
            collect(key, entry, batch, mode);
            if (batch.size() == BATCH_SIZE) {
                write(batch, mode);
                batch.clear();
            }
        });
        write(batch, mode);
    }

    private void collect(K key, Entry<V> entry, List<Write<K, V>> batch, Mode mode) {
        synchronized (entry) {
            if (mode == Mode.IDLE && System.nanoTime() - entry.lastAccess < idleNanos) return;
            if (entry.dirty) {
                batch.add(new Write<>(key, entry, entry.version, snapshot.apply(entry.value)));
            } else if (mode != Mode.FLUSH) {
                entries.remove(key, entry);
            }
        }
    }

    private void write(List<Write<K, V>> batch, Mode mode) {
        if (batch.isEmpty()) return;
        try {
            writer.accept(batch.stream().map(Write::value).toList());
        } catch (RuntimeException e) {
            retry = true;
            throw e;
        }
        for (var item : batch) {
            var entry = item.entry();
            synchronized (entry) {
                if (entry.version != item.version()) continue;
                entry.dirty = false;
                if (entry.value instanceof CanDirty tracked) tracked.setDirty(false);
                if (mode == Mode.PRESSURE || (mode == Mode.IDLE && System.nanoTime() - entry.lastAccess >= idleNanos)) {
                    entries.remove(item.key(), entry);
                }
            }
        }
    }

    public synchronized void withFlushLock(Runnable action) {
        action.run();
    }

    /** Delete from storage and discard matching old state without racing loads or writes. */
    public synchronized void discard(Predicate<K> matches, Runnable delete) {
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            delete.run();
            entries.keySet().removeIf(matches);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public synchronized void close() {
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            closed = true;
            if (maintenance != null) maintenance.cancel(false);
            maintenance = null;
            flushAll();
            entries.clear();
        } finally {
            lock.unlock();
        }
    }
}
