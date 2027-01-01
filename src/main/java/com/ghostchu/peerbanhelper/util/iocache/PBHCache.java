package com.ghostchu.peerbanhelper.util.iocache;

import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.helpstatus.CanDirty;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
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
    // Admission, removal and recency changes are atomic. Never wait for an entry or I/O under this lock.
    private final LinkedHashSet<K> lru = new LinkedHashSet<>();
    private final int maximumSize;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private final long idleNanos;
    private final UnaryOperator<V> snapshot;
    private final Consumer<List<V>> writer;
    private ScheduledFuture<?> maintenance;
    private volatile boolean closed;
    private long nextSweep;
    private boolean retry;

    public PBHCache(int maximumSize, UnaryOperator<V> snapshot, Consumer<List<V>> writer) {
        this(maximumSize, Duration.ofMinutes(3), snapshot, writer);
    }

    PBHCache(int maximumSize, Duration idle, UnaryOperator<V> snapshot, Consumer<List<V>> writer) {
        if (maximumSize < 0) throw new IllegalArgumentException("Negative cache capacity");
        this.maximumSize = maximumSize;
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
        if (maximumSize > 0) return accessBounded(key, action);
        // Capacity zero keeps no resident data. A failed write remains available for retry.
        synchronized (this) {
            R result = accessBounded(key, action);
            evictOldest(key);
            return result;
        }
    }

    private <R> R accessBounded(K key, Function<Entry<V>, R> action) {
        var lock = lifecycle.readLock();
        while (true) {
            lock.lock();
            try {
                if (closed) throw new IllegalStateException("Cache closed");
                var entry = lookup(key);
                if (entry != null) {
                    synchronized (entry) {
                        if (entries.get(key) != entry) continue;
                        try {
                            return action.apply(entry);
                        } finally {
                            entry.lastAccess = System.nanoTime();
                            if (entry.value == null) remove(key, entry);
                        }
                    }
                }
            } finally {
                lock.unlock();
            }
            // close/discard take the writer monitor before the lifecycle lock.
            evictOldest(key);
        }
    }

    private Entry<V> lookup(K key) {
        synchronized (lru) {
            var entry = entries.get(key);
            if (entry == null) {
                if (lru.size() >= Math.max(1, maximumSize)) return null;
                if (heapUsage() >= STOP_ADMISSION_HEAP) {
                    throw new IllegalStateException("Insufficient heap for a new cache entry");
                }
                entry = new Entry<>();
                entries.put(key, entry);
            }
            lru.addLast(key);
            return entry;
        }
    }

    private void remove(K key, Entry<V> entry) {
        synchronized (lru) {
            if (entries.remove(key, entry)) lru.remove(key);
        }
    }

    private synchronized void evictOldest(K requested) {
        K oldest;
        Entry<V> entry;
        synchronized (lru) {
            if (lru.isEmpty() || lru.size() < maximumSize) return;
            if (maximumSize > 0 && entries.containsKey(requested)) return;
            oldest = lru.getFirst();
            entry = entries.get(oldest);
        }
        synchronized (entry) {
            if (!entry.dirty) {
                removeIfOldest(oldest, entry);
                return;
            }
        }
        // Pre-flush a bounded group of cold entries, but reclaim only the one slot needed.
        List<K> cold;
        synchronized (lru) {
            cold = lru.stream().limit(Math.max(1, Math.min(BATCH_SIZE, maximumSize / 8))).toList();
        }
        var batch = new ArrayList<Write<K, V>>();
        for (K key : cold) {
            var candidate = entries.get(key);
            if (candidate != null) collect(key, candidate, batch, Mode.FLUSH);
        }
        write(batch, Mode.FLUSH);
        synchronized (entry) {
            if (!entry.dirty) removeIfOldest(oldest, entry);
        }
    }

    private void removeIfOldest(K key, Entry<V> entry) {
        synchronized (lru) {
            if (!lru.isEmpty() && lru.getFirst().equals(key)) remove(key, entry);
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
                    if (!entry.dirty) remove(key, entry);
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
                remove(key, entry);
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
                    remove(item.key(), entry);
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
            entries.forEach((key, entry) -> {
                if (matches.test(key)) remove(key, entry);
            });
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
            lru.clear();
        } finally {
            lock.unlock();
        }
    }
}
