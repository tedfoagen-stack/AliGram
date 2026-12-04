package com.radolyn.ayugram.aligram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic JVM unit tests for {@link AliGramPeriodicVerify}.
 *
 * <p>Pure-Java only: the sweep and the roaming check are fakes, the timer
 * is a fake {@link AliGramHiddenFolders.Scheduler}. Covers the interval
 * decision, first-run delay, sweep-on-fire, roaming pause (skip sweep but
 * still reschedule), idempotent start (no overlapping runs), stop, and
 * the completeness decision (in-flight / preserved-complete ⇒ skip;
 * failed / stuck / blob-missing / terminal-but-rescuable ⇒ re-drive).
 * The real sweep's per-message skip calls the tested
 * {@link AliGramPeriodicVerify#needsVerification(String, String, int, boolean, long, boolean)}
 * decision.
 */
public class AliGramPeriodicVerifyTest {

    private static final int ACC = 0;

    /** Fake scheduler: records posts/cancels, fires on demand (fake clock). */
    private static final class FakeScheduler implements AliGramHiddenFolders.Scheduler {
        private static final class Task {
            Runnable runnable;
            long delayMs;
            long fireAt;
        }

        private final List<Task> pending = new ArrayList<>();
        private final List<Long> postedDelays = new ArrayList<>();
        private int cancelCalls = 0;
        private long now = 0;

        @Override
        public void postDelayed(Runnable runnable, long delayMs) {
            Task t = new Task();
            t.runnable = runnable;
            t.delayMs = delayMs;
            t.fireAt = now + delayMs;
            pending.add(t);
            postedDelays.add(delayMs);
        }

        @Override
        public void cancel(Runnable runnable) {
            cancelCalls++;
            pending.removeIf(t -> t.runnable == runnable);
        }

        void advance(long ms) {
            now += ms;
            List<Task> due = new ArrayList<>();
            for (Task t : pending) {
                if (t.fireAt <= now) {
                    due.add(t);
                }
            }
            pending.removeAll(due);
            for (Task t : due) {
                t.runnable.run();
            }
        }

        int pendingCount() {
            return pending.size();
        }

        int cancelCalls() {
            return cancelCalls;
        }

        List<Long> postedDelays() {
            return new ArrayList<>(postedDelays);
        }
    }

    private FakeScheduler scheduler;
    private int sweepCalls;
    private boolean roaming;

    @Before
    public void setUp() {
        AliGramPeriodicVerify.resetForTest();
        scheduler = new FakeScheduler();
        AliGramPeriodicVerify.setSchedulerForTest(scheduler);
        sweepCalls = 0;
        roaming = false;
    }

    @After
    public void tearDown() {
        AliGramPeriodicVerify.resetForTest();
    }

    private void start() {
        AliGramPeriodicVerify.start(ACC,
                account -> sweepCalls++,
                account -> roaming);
    }

    // --- Interval constants ---

    @Test
    public void intervalIsSixtyMinutes() {
        assertEquals(60L * 60_000L, AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        assertEquals(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS,
                AliGramPeriodicVerify.PERIODIC_VERIFY_INITIAL_DELAY_MS);
    }

    @Test
    public void shouldRunDueWhenNeverRun() {
        assertTrue(AliGramPeriodicVerify.shouldRunDue(0, 1_000L));
        assertTrue(AliGramPeriodicVerify.shouldRunDue(-1, 1_000L));
    }

    @Test
    public void shouldRunDueOnlyAfterFullInterval() {
        long last = 10_000L;
        assertFalse(AliGramPeriodicVerify.shouldRunDue(last, last + 59L * 60_000L));
        assertFalse(AliGramPeriodicVerify.shouldRunDue(last, last + AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS - 1));
        assertTrue(AliGramPeriodicVerify.shouldRunDue(last, last + AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS));
        assertTrue(AliGramPeriodicVerify.shouldRunDue(last, last + 2 * AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS));
    }

    // --- Scheduling ---

    @Test
    public void startSchedulesFirstRunOneIntervalOut() {
        start();
        assertTrue(AliGramPeriodicVerify.isStarted(ACC));
        assertEquals(1, scheduler.pendingCount());
        assertEquals(1, scheduler.postedDelays().size());
        assertEquals(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS,
                (long) scheduler.postedDelays().get(0));
        assertEquals(0, sweepCalls);
    }

    @Test
    public void fireRunsSweepOnceAndReschedules() {
        start();
        scheduler.advance(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        assertEquals(1, sweepCalls);
        assertEquals(1, scheduler.pendingCount());
        assertEquals(2, scheduler.postedDelays().size());
        assertEquals(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS,
                (long) scheduler.postedDelays().get(1));
    }

    @Test
    public void fireRunsSweepEveryInterval() {
        start();
        scheduler.advance(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        scheduler.advance(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        scheduler.advance(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        assertEquals(3, sweepCalls);
    }

    @Test
    public void doubleStartSchedulesOnlyOnce() {
        start();
        start();
        assertEquals(1, scheduler.pendingCount());
        scheduler.advance(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        assertEquals(1, sweepCalls);
        assertEquals(1, scheduler.pendingCount());
    }

    @Test
    public void stopCancelsPendingRun() {
        start();
        AliGramPeriodicVerify.stop(ACC);
        assertFalse(AliGramPeriodicVerify.isStarted(ACC));
        assertEquals(0, scheduler.pendingCount());
        assertEquals(1, scheduler.cancelCalls());
        scheduler.advance(2 * AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        assertEquals(0, sweepCalls);
    }

    @Test
    public void stopWithoutStartIsNoop() {
        AliGramPeriodicVerify.stop(ACC);
        assertEquals(0, scheduler.cancelCalls());
    }

    // --- Roaming: pause, not fail ---

    @Test
    public void roamingSkipsSweepButStillReschedules() {
        roaming = true;
        start();
        scheduler.advance(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        assertEquals(0, sweepCalls);
        assertEquals(1, scheduler.pendingCount());
        // Next round, back on Wi-Fi: the sweep runs again.
        roaming = false;
        scheduler.advance(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        assertEquals(1, sweepCalls);
    }

    @Test
    public void roamingProbeFailurePausesButStillReschedules() {
        AliGramPeriodicVerify.start(ACC,
                account -> sweepCalls++,
                account -> {
                    throw new RuntimeException("probe failed");
                });
        scheduler.advance(AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS);
        assertEquals(0, sweepCalls);
        assertEquals(1, scheduler.pendingCount());
    }

    // --- Completeness decision (the sweep calls this per message) ---

    private static final long HOUR = 60L * 60_000L;

    /** Shorthand: needsVerification(state, lastError, attempts, blobExists, ageMs, hasLiveLoad). */
    private static boolean needs(String state, String lastError, int attempts,
                                 boolean blobExists, long ageMs, boolean hasLiveLoad) {
        return AliGramPeriodicVerify.needsVerification(state, lastError, attempts, blobExists, ageMs, hasLiveLoad);
    }

    @Test
    public void stuckAgeIsTwoIntervals() {
        assertEquals(2 * AliGramPeriodicVerify.PERIODIC_VERIFY_INTERVAL_MS,
                AliGramPeriodicVerify.STUCK_REF_AGE_MS);
    }

    @Test
    public void needsVerificationWithoutRef() {
        // No live ref: message is missing → verify (re-drive through ingest).
        assertTrue(needs(null, null, 0, false, 0, false));
    }

    @Test
    public void needsVerificationInFlightSkips() {
        // In-flight rows are never re-queued — at any age, with or without
        // a live load — except the stuck cases below.
        assertFalse(needs(AliGramEligibility.STATE_ENQUEUED, null, 0, false, 0, false));
        assertFalse(needs(AliGramEligibility.STATE_ENQUEUED, null, 0, false, HOUR, false));
        assertFalse(needs(AliGramEligibility.STATE_DOWNLOADING, null, 0, false, 0, true));
        assertFalse(needs(AliGramEligibility.STATE_DOWNLOADING, null, 0, false, 10 * HOUR, true));
        assertFalse(needs(AliGramEligibility.STATE_PINNED, null, 0, false, 10 * HOUR, false));
        assertFalse(needs(AliGramEligibility.STATE_COPYING, null, 0, false, 10 * HOUR, false));
    }

    @Test
    public void needsVerificationStuckEnqueuedIsRedriven() {
        // An ENQUEUED job older than two intervals has no live retry left
        // (the longest legitimate wait is the 1-hour backoff cap): stuck.
        assertFalse(needs(AliGramEligibility.STATE_ENQUEUED, null, 0, false,
                AliGramPeriodicVerify.STUCK_REF_AGE_MS - 1, false));
        assertTrue(needs(AliGramEligibility.STATE_ENQUEUED, null, 0, false,
                AliGramPeriodicVerify.STUCK_REF_AGE_MS, false));
        assertTrue(needs(AliGramEligibility.STATE_ENQUEUED, null, 0, false, 10 * HOUR, false));
    }

    @Test
    public void needsVerificationStuckDownloadingNeedsNoLiveLoad() {
        // DOWNLOADING with a live load is never stuck by age — a slow
        // legitimate download must not be cancelled by the sweep.
        assertFalse(needs(AliGramEligibility.STATE_DOWNLOADING, null, 0, false, 10 * HOUR, true));
        // DOWNLOADING with NO live load and old: nothing in-session will
        // ever move it (the watchdog returns early with nothing to probe,
        // the retry only handles ENQUEUED) — stuck.
        assertFalse(needs(AliGramEligibility.STATE_DOWNLOADING, null, 0, false, HOUR, false));
        assertTrue(needs(AliGramEligibility.STATE_DOWNLOADING, null, 0, false,
                AliGramPeriodicVerify.STUCK_REF_AGE_MS, false));
        assertTrue(needs(AliGramEligibility.STATE_DOWNLOADING, null, 0, false, 10 * HOUR, false));
    }

    @Test
    public void needsVerificationCopiedDependsOnBlob() {
        // COPIED with the blob on disk: preserved-complete → skip.
        assertFalse(needs(AliGramEligibility.STATE_COPIED, null, 0, true, 0, false));
        assertFalse(needs(AliGramEligibility.STATE_COPIED, null, 0, true, 10 * HOUR, false));
        // COPIED with the blob gone: the preservation is an illusion —
        // re-drive it.
        assertTrue(needs(AliGramEligibility.STATE_COPIED, null, 0, false, 0, false));
        assertTrue(needs(AliGramEligibility.STATE_COPIED, null, 0, false, 10 * HOUR, false));
    }

    @Test
    public void needsVerificationFailedDependsOnReasonAndBudget() {
        // FAILED + SIZE_MISMATCH (the Rank-1 photo trap) with budget left:
        // the sweep must include the message — this is the rescue.
        assertTrue(needs(AliGramEligibility.STATE_FAILED,
                AliGramEligibility.REASON_SIZE_MISMATCH, 3, false, 0, false));
        assertTrue(needs(AliGramEligibility.STATE_FAILED,
                AliGramEligibility.REASON_SIZE_MISMATCH, 0, false, 0, false));
        // FAILED + DOWNLOAD_FAILED with budget left: same rescue.
        assertTrue(needs(AliGramEligibility.STATE_FAILED,
                AliGramEligibility.REASON_DOWNLOAD_FAILED, 23, false, 0, false));
        // Budget spent → stays dead.
        assertFalse(needs(AliGramEligibility.STATE_FAILED,
                AliGramEligibility.REASON_SIZE_MISMATCH, 24, false, 0, false));
        assertFalse(needs(AliGramEligibility.STATE_FAILED,
                AliGramEligibility.REASON_DOWNLOAD_FAILED, 24, false, 0, false));
        // Other terminal reasons are never revived by the sweep.
        assertFalse(needs(AliGramEligibility.STATE_FAILED,
                AliGramEligibility.REASON_NO_SPACE, 1, false, 0, false));
        assertFalse(needs(AliGramEligibility.STATE_FAILED,
                AliGramEligibility.REASON_SOURCE_GONE, 1, false, 0, false));
        assertFalse(needs(AliGramEligibility.STATE_FAILED, null, 1, false, 0, false));
    }

    @Test
    public void needsVerificationTerminalButRescuableStates() {
        // UNAVAILABLE (LIVE: blob gone), GATE_OFF (gates back on),
        // CANCELLED / SWEPT (never assigned; hold no blob): none of these
        // may hide the message from the sweep.
        assertTrue(needs(AliGramEligibility.STATE_UNAVAILABLE, null, 0, false, 0, false));
        assertTrue(needs(AliGramEligibility.STATE_GATE_OFF, null, 0, false, 0, false));
        assertTrue(needs(AliGramEligibility.STATE_CANCELLED, null, 0, false, 0, false));
        assertTrue(needs(AliGramEligibility.STATE_SWEPT, null, 0, false, 0, false));
        // Unknown state: fail open toward preservation.
        assertTrue(needs("BOGUS", null, 0, false, 0, false));
    }
}
