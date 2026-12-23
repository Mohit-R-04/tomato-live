package com.tomato.infrastructure.queue;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * PostgreSQL-backed job queue for dispatch.
 *
 * <ul>
 *   <li>Enqueue is idempotent: a partial unique index allows only one non-terminal job per order.</li>
 *   <li>Claim uses {@code FOR UPDATE SKIP LOCKED}, so N workers never hand the same job to two threads.</li>
 *   <li>A claim also steals jobs whose lease expired (crashed worker), which is the crash-recovery path.</li>
 *   <li>All statements participate in the caller's Spring transaction when one is active.</li>
 * </ul>
 */
@Component
public class PostgresDispatchQueue {

    private final JdbcTemplate jdbc;

    public PostgresDispatchQueue(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void enqueue(UUID orderId) {
        jdbc.update("""
                        INSERT INTO dispatch_jobs (id, order_id, status, run_after)
                        VALUES (?, ?, 'QUEUED', now())
                        ON CONFLICT (order_id) WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_OFFER') DO NOTHING
                        """,
                UUID.randomUUID(), orderId);
    }

    public List<UUID> claim(String workerId, int limit, int lockSeconds) {
        return jdbc.queryForList("""
                        UPDATE dispatch_jobs
                           SET status = 'RUNNING',
                               locked_by = ?,
                               locked_until = now() + (? * interval '1 second'),
                               attempts = attempts + 1,
                               updated_at = now()
                         WHERE id IN (
                               SELECT id FROM dispatch_jobs
                                WHERE (status = 'QUEUED' AND run_after <= now())
                                   OR (status = 'RUNNING' AND (locked_until IS NULL OR locked_until < now()))
                                ORDER BY run_after
                                FOR UPDATE SKIP LOCKED
                                LIMIT ?
                         )
                        RETURNING id
                        """,
                UUID.class,
                workerId, lockSeconds, limit);
    }

    /** Parks the job until the current offer's expiry, so expiry (or accept) revives or closes it. */
    public void markWaitingOffer(UUID jobId, OffsetDateTime runAfter) {
        jdbc.update("""
                UPDATE dispatch_jobs
                   SET status = 'WAITING_OFFER', run_after = ?, locked_by = NULL, locked_until = NULL, updated_at = now()
                 WHERE id = ?
                """, runAfter, jobId);
    }

    public void complete(UUID jobId) {
        jdbc.update("""
                UPDATE dispatch_jobs
                   SET status = 'COMPLETED', locked_by = NULL, locked_until = NULL, updated_at = now()
                 WHERE id = ? AND status IN ('QUEUED', 'RUNNING', 'WAITING_OFFER')
                """, jobId);
    }

    public void completeByOrder(UUID orderId) {
        jdbc.update("""
                UPDATE dispatch_jobs
                   SET status = 'COMPLETED', locked_by = NULL, locked_until = NULL, updated_at = now()
                 WHERE order_id = ? AND status IN ('QUEUED', 'RUNNING', 'WAITING_OFFER')
                """, orderId);
    }

    public void requeue(UUID jobId, OffsetDateTime runAfter, String reason) {
        jdbc.update("""
                UPDATE dispatch_jobs
                   SET status = 'QUEUED', run_after = ?, last_error = ?, locked_by = NULL, locked_until = NULL, updated_at = now()
                 WHERE id = ? AND status IN ('RUNNING', 'WAITING_OFFER')
                """, runAfter, reason, jobId);
    }

    public void fail(UUID jobId, String reason) {
        jdbc.update("""
                UPDATE dispatch_jobs
                   SET status = 'FAILED', last_error = ?, locked_by = NULL, locked_until = NULL, updated_at = now()
                 WHERE id = ? AND status IN ('QUEUED', 'RUNNING', 'WAITING_OFFER')
                """, reason, jobId);
    }

    /** Jobs whose worker died too many times are failed instead of being retried forever. */
    public int failExhausted(int maxAttempts) {
        return jdbc.update("""
                UPDATE dispatch_jobs
                   SET status = 'FAILED', last_error = COALESCE(last_error, 'max attempts exhausted'),
                       locked_by = NULL, locked_until = NULL, updated_at = now()
                 WHERE attempts >= ?
                   AND (status = 'QUEUED' OR (status = 'RUNNING' AND (locked_until IS NULL OR locked_until < now())))
                """, maxAttempts);
    }
}
