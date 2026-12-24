package com.tomato.dispatch;

/**
 * Latency hint published after a transaction that queued or re-queued a dispatch job
 * commits. The worker reacts by polling immediately instead of waiting for its next tick.
 * The periodic poll remains in place as the correctness safety net (crash recovery, other
 * instances), so a missed wake-up costs at most one poll interval.
 */
public record DispatchWakeupEvent() {
}
