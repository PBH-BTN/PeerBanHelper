package com.ghostchu.peerbanhelper;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DuplicateBanTrackerTest {

    @Test
    void isolatesReApplyPerDownloader() {
        AtomicLong clock = new AtomicLong(1_000L);
        DuplicateBanTracker tracker = new DuplicateBanTracker(clock::get, 5);

        tracker.recordDuplicate("dl-a", "192.0.2.1");
        tracker.finishWave(List.of("dl-a", "dl-b"));

        assertTrue(tracker.shouldReApplyNow("dl-a"));
        assertFalse(tracker.shouldReApplyNow("dl-b"));
    }

    @Test
    void appliesExponentialCooldownBackoffCappedAt30Minutes() {
        AtomicLong clock = new AtomicLong(0L);
        DuplicateBanTracker tracker = new DuplicateBanTracker(clock::get, 5);
        List<String> active = List.of("dl-a");

        // 1st duplicate: immediate re-apply, next cooldown 1m
        tracker.recordDuplicate("dl-a", "192.0.2.1");
        tracker.finishWave(active);
        assertTrue(tracker.shouldReApplyNow("dl-a"));
        tracker.recordReApplySuccess("dl-a");

        // Blocked during 1m cooldown
        clock.set(30_000L);
        tracker.recordDuplicate("dl-a", "192.0.2.1");
        tracker.finishWave(active);
        assertFalse(tracker.shouldReApplyNow("dl-a"));

        // Allowed at 1m, next cooldown 5m
        clock.set(60_000L);
        assertTrue(tracker.shouldReApplyNow("dl-a"));
        tracker.recordReApplySuccess("dl-a");

        // Blocked before 6m, allowed at 6m, next cooldown 15m
        clock.set(359_999L);
        tracker.recordDuplicate("dl-a", "192.0.2.1");
        tracker.finishWave(active);
        assertFalse(tracker.shouldReApplyNow("dl-a"));
        clock.set(360_000L);
        assertTrue(tracker.shouldReApplyNow("dl-a"));
        tracker.recordReApplySuccess("dl-a");

        // Blocked before 21m, allowed at 21m, next cooldown 30m
        clock.set(1_259_999L);
        tracker.recordDuplicate("dl-a", "192.0.2.1");
        tracker.finishWave(active);
        assertFalse(tracker.shouldReApplyNow("dl-a"));
        clock.set(1_260_000L);
        assertTrue(tracker.shouldReApplyNow("dl-a"));
        tracker.recordReApplySuccess("dl-a");

        // Capped at 30m
        clock.set(3_059_999L);
        tracker.recordDuplicate("dl-a", "192.0.2.1");
        tracker.finishWave(active);
        assertFalse(tracker.shouldReApplyNow("dl-a"));
        clock.set(3_060_000L);
        assertTrue(tracker.shouldReApplyNow("dl-a"));
        tracker.recordReApplySuccess("dl-a");
    }

    @Test
    void deduplicatesMultipleHitsWithinSameWave() {
        AtomicLong clock = new AtomicLong(0L);
        DuplicateBanTracker tracker = new DuplicateBanTracker(clock::get, 3);

        var first = tracker.recordDuplicate("dl-a", "198.51.100.1");
        var second = tracker.recordDuplicate("dl-a", "198.51.100.1");

        assertEquals(1, first.consecutiveHits());
        assertTrue(first.firstHitInWave());
        assertFalse(first.shouldAlert());
        assertFalse(first.suppressErrorLog());

        assertEquals(1, second.consecutiveHits());
        assertFalse(second.firstHitInWave());
        assertFalse(second.shouldAlert());
        assertFalse(second.suppressErrorLog());
    }

    @Test
    void alertsAtThresholdAndSuppressesErrorLogAfterward() {
        AtomicLong clock = new AtomicLong(0L);
        DuplicateBanTracker tracker = new DuplicateBanTracker(clock::get, 3);
        List<String> active = List.of("dl-a");

        var wave1 = tracker.recordDuplicate("dl-a", "203.0.113.5");
        tracker.finishWave(active);
        assertEquals(1, wave1.consecutiveHits());
        assertFalse(wave1.shouldAlert());
        assertFalse(wave1.suppressErrorLog());

        var wave2 = tracker.recordDuplicate("dl-a", "203.0.113.5");
        tracker.finishWave(active);
        assertEquals(2, wave2.consecutiveHits());
        assertFalse(wave2.shouldAlert());
        assertFalse(wave2.suppressErrorLog());

        var wave3 = tracker.recordDuplicate("dl-a", "203.0.113.5");
        tracker.finishWave(active);
        assertEquals(3, wave3.consecutiveHits());
        assertTrue(wave3.shouldAlert());
        assertFalse(wave3.suppressErrorLog());

        var wave4 = tracker.recordDuplicate("dl-a", "203.0.113.5");
        tracker.finishWave(active);
        assertEquals(4, wave4.consecutiveHits());
        assertFalse(wave4.shouldAlert());
        assertTrue(wave4.suppressErrorLog());
    }

    @Test
    void resetsConsecutiveHitsAndBackoffAfterCleanWave() {
        AtomicLong clock = new AtomicLong(0L);
        DuplicateBanTracker tracker = new DuplicateBanTracker(clock::get, 3);
        List<String> active = List.of("dl-a");

        tracker.recordDuplicate("dl-a", "192.0.2.9");
        tracker.finishWave(active);
        assertTrue(tracker.shouldReApplyNow("dl-a"));
        tracker.recordReApplySuccess("dl-a");

        // Clean wave with no duplicate and no pending re-apply
        tracker.finishWave(active);

        // Next duplicate starts fresh: consecutiveHits = 1 and immediate re-apply despite clock < 60s
        clock.set(1_000L);
        var next = tracker.recordDuplicate("dl-a", "192.0.2.9");
        tracker.finishWave(active);
        assertEquals(1, next.consecutiveHits());
        assertTrue(tracker.shouldReApplyNow("dl-a"));
    }

    @Test
    void markFullReAppliedClearsPendingFlag() {
        AtomicLong clock = new AtomicLong(0L);
        DuplicateBanTracker tracker = new DuplicateBanTracker(clock::get, 5);

        tracker.recordDuplicate("dl-a", "192.0.2.1");
        tracker.markFullReApplied("dl-a");

        assertFalse(tracker.shouldReApplyNow("dl-a"));
    }

    @Test
    void failedReApplyKeepsPendingFlagAndDoesNotAdvanceBackoff() {
        AtomicLong clock = new AtomicLong(0L);
        DuplicateBanTracker tracker = new DuplicateBanTracker(clock::get, 5);
        List<String> active = List.of("dl-a");

        tracker.recordDuplicate("dl-a", "192.0.2.1");
        tracker.finishWave(active);
        assertTrue(tracker.shouldReApplyNow("dl-a"));

        // Without calling recordReApplySuccess, next wave retries immediately without cooldown
        clock.set(1_000L);
        tracker.finishWave(active);
        assertTrue(tracker.shouldReApplyNow("dl-a"));

        // After succeeding, cooldown applies normally
        tracker.recordReApplySuccess("dl-a");
        clock.set(30_000L);
        tracker.recordDuplicate("dl-a", "192.0.2.1");
        tracker.finishWave(active);
        assertFalse(tracker.shouldReApplyNow("dl-a"));
    }
}
