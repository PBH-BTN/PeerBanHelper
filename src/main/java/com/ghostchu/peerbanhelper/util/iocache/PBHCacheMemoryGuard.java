package com.ghostchu.peerbanhelper.util.iocache;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.sun.management.GarbageCollectionNotificationInfo;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;

import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Coordinates memory pressure relief across all active {@link PBHCache} instances.
 * <p>
 * Listens to GC notifications via {@link GarbageCollectorMXBean} without modifying
 * {@link java.lang.management.MemoryPoolMXBean#setCollectionUsageThreshold(long)},
 * so it does not conflict with the application's global {@code MemoryMonitor}.
 */
@Slf4j
public final class PBHCacheMemoryGuard {
    private static final PBHCacheMemoryGuard INSTANCE = new PBHCacheMemoryGuard();

    private static final long WARN_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long CRITICAL_COOLDOWN_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    private final CopyOnWriteArrayList<WeakReference<PBHCache<?, ?>>> caches = new CopyOnWriteArrayList<>();
    private final AtomicBoolean listenerRegistered = new AtomicBoolean(false);
    private final AtomicLong lastWarnTrimNanos = new AtomicLong(0);
    private final AtomicLong lastCriticalEvictNanos = new AtomicLong(0);
    private final double warnRatio;
    private final double criticalRatio;

    private PBHCacheMemoryGuard() {
        double configuredWarn = ExternalSwitch.parseDouble("pbh.cache.memory.warn-ratio", 0.80);
        this.warnRatio = clamp(configuredWarn, 0.50, 0.95);
        double configuredCritical = ExternalSwitch.parseDouble("pbh.cache.memory.critical-ratio", 0.90);
        this.criticalRatio = clamp(configuredCritical, this.warnRatio, 0.99);
    }

    public static @NotNull PBHCacheMemoryGuard getInstance() {
        return INSTANCE;
    }

    public void register(@NotNull PBHCache<?, ?> cache) {
        ensureListenerRegistered();
        pruneCleared();
        caches.add(new WeakReference<>(cache));
    }

    public void unregister(@NotNull PBHCache<?, ?> cache) {
        caches.removeIf(ref -> {
            PBHCache<?, ?> referent = ref.get();
            return referent == null || referent == cache;
        });
    }

    private void ensureListenerRegistered() {
        if (!listenerRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            NotificationListener listener = (Notification notification, Object _) -> {
                if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) {
                    return;
                }
                double usedRatio = currentHeapUsedRatio();
                if (usedRatio >= 0) {
                    onMemoryPressure(usedRatio);
                }
            };
            List<GarbageCollectorMXBean> gcBeans = ManagementFactory.getGarbageCollectorMXBeans();
            for (GarbageCollectorMXBean gcBean : gcBeans) {
                if (gcBean instanceof NotificationEmitter emitter) {
                    emitter.addNotificationListener(listener, null, null);
                }
            }
        } catch (Throwable t) {
            log.warn("Failed to register GC notification listener for PBHCacheMemoryGuard; relying on SoftReference fallback.", t);
        }
    }

    /**
     * Evaluates heap usage ratio and triggers warn-level trimming or critical-level eviction.
     * Package-private so unit tests can invoke it deterministically.
     */
    void onMemoryPressure(double usedRatio) {
        if (caches.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        if (usedRatio >= criticalRatio) {
            long last = lastCriticalEvictNanos.get();
            if (last != 0 && now - last < CRITICAL_COOLDOWN_NANOS) {
                return;
            }
            if (!lastCriticalEvictNanos.compareAndSet(last, now)) {
                return;
            }
            handleCriticalPressure(usedRatio);
        } else if (usedRatio >= warnRatio) {
            long last = lastWarnTrimNanos.get();
            if (last != 0 && now - last < WARN_COOLDOWN_NANOS) {
                return;
            }
            if (!lastWarnTrimNanos.compareAndSet(last, now)) {
                return;
            }
            handleWarnPressure(usedRatio);
        }
    }

    private void handleWarnPressure(double usedRatio) {
        log.debug("PBHCacheMemoryGuard warn threshold reached (heap used ~{}%), trimming caches.", Math.round(usedRatio * 100));
        try {
            CommonUtil.getScheduler().execute(() -> {
                pruneCleared();
                for (WeakReference<PBHCache<?, ?>> ref : caches) {
                    PBHCache<?, ?> cache = ref.get();
                    if (cache != null && !cache.isClosed()) {
                        try {
                            cache.trimOnMemoryPressure(0.5);
                        } catch (Throwable t) {
                            log.error("Failed to trim cache '{}' under memory pressure", cache.getName(), t);
                        }
                    }
                }
            });
        } catch (OutOfMemoryError oom) {
            forceClearAllOnOom();
        } catch (Throwable t) {
            log.warn("Failed to schedule cache trim under memory pressure", t);
        }
    }

    private void handleCriticalPressure(double usedRatio) {
        log.warn("PBHCacheMemoryGuard critical threshold reached (heap used ~{}%), releasing caches immediately.", Math.round(usedRatio * 100));
        // Release clean entries immediately (fast, lock-free, zero I/O)
        for (WeakReference<PBHCache<?, ?>> ref : caches) {
            PBHCache<?, ?> cache = ref.get();
            if (cache != null && !cache.isClosed()) {
                try {
                    cache.releaseCleanEntries();
                } catch (Throwable ignored) {
                }
            }
        }
        // Flush & clear dirty entries asynchronously so we never block the GC notification thread
        try {
            CommonUtil.getScheduler().execute(() -> {
                pruneCleared();
                for (WeakReference<PBHCache<?, ?>> ref : caches) {
                    PBHCache<?, ?> cache = ref.get();
                    if (cache != null && !cache.isClosed()) {
                        try {
                            cache.evictAllOnCriticalMemory();
                        } catch (OutOfMemoryError oom) {
                            cache.forceClearOnOom();
                        } catch (Throwable t) {
                            log.error("Failed to evict cache '{}' under critical memory pressure; force clearing.", cache.getName(), t);
                            cache.forceClearOnOom();
                        }
                    }
                }
            });
        } catch (OutOfMemoryError oom) {
            forceClearAllOnOom();
        } catch (Throwable t) {
            log.warn("Failed to schedule critical cache eviction; force clearing caches.", t);
            forceClearAllOnOom();
        }
    }

    private void forceClearAllOnOom() {
        for (WeakReference<PBHCache<?, ?>> ref : caches) {
            PBHCache<?, ?> cache = ref.get();
            if (cache != null) {
                try {
                    cache.forceClearOnOom();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void pruneCleared() {
        caches.removeIf(ref -> {
            PBHCache<?, ?> cache = ref.get();
            return cache == null || cache.isClosed();
        });
    }

    private static double currentHeapUsedRatio() {
        try {
            MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            long max = heap.getMax() > 0 ? heap.getMax() : Runtime.getRuntime().maxMemory();
            if (max <= 0) {
                return -1;
            }
            return (double) heap.getUsed() / (double) max;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static double clamp(double value, double min, double max) {
        if (Double.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    double getWarnRatio() {
        return warnRatio;
    }

    double getCriticalRatio() {
        return criticalRatio;
    }

    void resetCooldowns() {
        lastWarnTrimNanos.set(0);
        lastCriticalEvictNanos.set(0);
    }

    int registeredCount() {
        pruneCleared();
        return caches.size();
    }
}
