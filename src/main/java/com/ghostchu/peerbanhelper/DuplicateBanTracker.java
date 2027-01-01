package com.ghostchu.peerbanhelper;

import org.jetbrains.annotations.NotNull;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Tracks cross-wave duplicate ban hits per downloader to isolate full banlist re-syncs,
 * apply exponential cooldown backoff, and trigger alerts on persistent failures.
 */
final class DuplicateBanTracker {
    private static final long[] COOLDOWN_AFTER_REAPPLY_MS = {
            60_000L,
            300_000L,
            900_000L,
            1_800_000L
    };

    private final LongSupplier clockMs;
    private final int alertThreshold;
    private final ConcurrentHashMap<String, DownloaderState> states = new ConcurrentHashMap<>();

    DuplicateBanTracker() {
        this(System::currentTimeMillis, ExternalSwitch.parseInt("pbh.duplicateBan.alertThreshold", 5));
    }

    DuplicateBanTracker(@NotNull LongSupplier clockMs, int alertThreshold) {
        this.clockMs = clockMs;
        this.alertThreshold = Math.max(1, alertThreshold);
    }

    @NotNull
    DuplicateRecordResult recordDuplicate(@NotNull String downloaderId, @NotNull String ipKey) {
        AtomicReference<DuplicateRecordResult> resultRef = new AtomicReference<>();
        states.compute(downloaderId, (id, existing) -> {
            DownloaderState state = existing != null ? existing : new DownloaderState();
            boolean firstHitInWave = state.waveDuplicateIps.add(ipKey);
            int consecutiveHits = firstHitInWave
                    ? state.consecutiveIpHits.merge(ipKey, 1, Integer::sum)
                    : state.consecutiveIpHits.getOrDefault(ipKey, 0);
            state.pendingReApply = true;
            boolean shouldAlert = firstHitInWave && consecutiveHits == alertThreshold;
            boolean suppressErrorLog = consecutiveHits > alertThreshold;
            resultRef.set(new DuplicateRecordResult(consecutiveHits, firstHitInWave, shouldAlert, suppressErrorLog));
            return state;
        });
        return resultRef.get();
    }

    void finishWave(@NotNull Collection<String> activeDownloaderIds) {
        Set<String> activeSet = new HashSet<>(activeDownloaderIds);
        for (String downloaderId : new ArrayList<>(states.keySet())) {
            states.computeIfPresent(downloaderId, (id, state) -> {
                if (!activeSet.contains(id)) {
                    return null;
                }
                state.consecutiveIpHits.keySet().retainAll(state.waveDuplicateIps);
                if (state.waveDuplicateIps.isEmpty() && !state.pendingReApply) {
                    state.backoffStep = 0;
                    state.nextAllowedReApplyAtMs = 0L;
                }
                state.waveDuplicateIps.clear();
                if (state.consecutiveIpHits.isEmpty() && !state.pendingReApply && state.backoffStep == 0) {
                    return null;
                }
                return state;
            });
        }
    }

    boolean shouldReApplyNow(@NotNull String downloaderId) {
        DownloaderState state = states.get(downloaderId);
        if (state == null) {
            return false;
        }
        boolean[] allowed = {false};
        states.computeIfPresent(downloaderId, (id, current) -> {
            allowed[0] = current.pendingReApply && clockMs.getAsLong() >= current.nextAllowedReApplyAtMs;
            return current;
        });
        return allowed[0];
    }

    void recordReApplySuccess(@NotNull String downloaderId) {
        states.computeIfPresent(downloaderId, (id, state) -> {
            long now = clockMs.getAsLong();
            state.pendingReApply = false;
            long delay = COOLDOWN_AFTER_REAPPLY_MS[Math.min(state.backoffStep, COOLDOWN_AFTER_REAPPLY_MS.length - 1)];
            state.nextAllowedReApplyAtMs = now + delay;
            state.backoffStep = Math.min(state.backoffStep + 1, COOLDOWN_AFTER_REAPPLY_MS.length - 1);
            return state;
        });
    }

    void markFullReApplied(@NotNull String downloaderId) {
        states.computeIfPresent(downloaderId, (id, state) -> {
            state.pendingReApply = false;
            return state;
        });
    }

    record DuplicateRecordResult(
            int consecutiveHits,
            boolean firstHitInWave,
            boolean shouldAlert,
            boolean suppressErrorLog
    ) {
    }

    private static final class DownloaderState {
        final Map<String, Integer> consecutiveIpHits = new HashMap<>();
        final Set<String> waveDuplicateIps = new HashSet<>();
        boolean pendingReApply;
        int backoffStep;
        long nextAllowedReApplyAtMs;
    }
}
