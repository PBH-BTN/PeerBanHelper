package com.ghostchu.peerbanhelper.module;

import com.ghostchu.peerbanhelper.util.CommonUtil;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Delayed;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** One activation of a plugin. Queued scans retain this scope even if the same JAR is restarted. */
public final class PluginModuleScope {
    private final ReentrantReadWriteLock calls = new ReentrantReadWriteLock(true);
    private final Set<ScheduledTask> tasks = new HashSet<>();
    private volatile boolean active;
    private volatile boolean closing;

    public synchronized void activate() {
        calls.writeLock().lock();
        try {
            active = true;
            startEnabledTasks();
        } catch (RuntimeException e) {
            closing = true;
            throw e;
        } finally {
            calls.writeLock().unlock();
        }
    }

    synchronized ScheduledFuture<?> schedule(AbstractFeatureModule owner, Runnable action, long delay, long period, TimeUnit unit) {
        if (closing) throw new RejectedExecutionException("Plugin is stopping");
        if (period <= 0) throw new IllegalArgumentException("Period must be positive");
        Objects.requireNonNull(action);
        var task = new ScheduledTask(owner, action, unit.toNanos(Math.max(0, delay)), unit.toNanos(period));
        tasks.add(task);
        if (isActive() && owner.isRegister()) task.start();
        return task;
    }

    synchronized void startEnabledTasks() {
        if (!isActive()) return;
        for (var task : tasks) {
            if (task.owner.isRegister()) task.start();
        }
    }

    synchronized void cancelScheduledTasks() {
        closing = true;
        for (var task : List.copyOf(tasks)) task.cancel(false);
    }

    /** Also serves as the cancellation handle while the plugin is starting. */
    private final class ScheduledTask extends FutureTask<Void> implements ScheduledFuture<Void> {
        private final AbstractFeatureModule owner;
        private final long delayNanos;
        private final long periodNanos;
        private volatile ScheduledFuture<?> timer;

        ScheduledTask(AbstractFeatureModule owner, Runnable action, long delayNanos, long periodNanos) {
            super(() -> invoke(action), null);
            this.owner = owner;
            this.delayNanos = delayNanos;
            this.periodNanos = periodNanos;
        }

        // Caller holds the scope monitor, including while the scheduler publishes its handle.
        void start() {
            if (timer == null && !isDone()) {
                try {
                    timer = CommonUtil.getScheduler().scheduleWithFixedDelay(this::runAndReset,
                            delayNanos, periodNanos, TimeUnit.NANOSECONDS);
                } catch (RejectedExecutionException e) {
                    setException(e);
                    throw e;
                }
            }
        }

        @Override
        protected void done() {
            synchronized (PluginModuleScope.this) {
                if (timer != null) timer.cancel(false);
                tasks.remove(this);
            }
        }

        @Override
        public long getDelay(TimeUnit unit) {
            var scheduled = timer;
            return scheduled == null ? unit.convert(delayNanos, TimeUnit.NANOSECONDS) : scheduled.getDelay(unit);
        }

        @Override
        public int compareTo(Delayed other) {
            if (other == this) return 0;
            return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
        }
    }

    boolean isActive() {
        return active && !closing;
    }

    boolean isClosing() {
        return closing;
    }

    void invoke(Runnable call) {
        tryInvoke(call);
    }

    public boolean tryInvoke(Runnable call) {
        if (!isActive()) return false;
        calls.readLock().lock();
        try {
            if (!isActive()) return false;
            call.run();
            return true;
        } finally {
            calls.readLock().unlock();
        }
    }

    public boolean drain(long timeout, TimeUnit unit) throws InterruptedException {
        closing = true;
        boolean drained = false;
        try {
            drained = calls.writeLock().tryLock(timeout, unit);
        } finally {
            if (!drained) closing = false;
        }
        if (!drained) return false;
        calls.writeLock().unlock();
        return true;
    }
}
