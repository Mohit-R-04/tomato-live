package com.tomato.dispatch;

import com.tomato.config.TomatoProperties;
import com.tomato.infrastructure.queue.PostgresDispatchQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Background dispatch loop. Every poll claims a batch of due jobs with FOR UPDATE SKIP
 * LOCKED and hands them to a bounded worker pool. The HTTP request thread never does any
 * dispatch work.
 *
 * Latency path: a committed READY (or a declined/expired offer) publishes a
 * {@link DispatchWakeupEvent}; the listener schedules an immediate poll on the executor,
 * so the offer is created within milliseconds instead of waiting for the next tick. The
 * scheduled poll stays as the safety net (multiple instances, crash recovery, lost events).
 */
@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final PostgresDispatchQueue queue;
    private final DispatchProcessor processor;
    private final TaskExecutor executor;
    private final TomatoProperties properties;
    private final String workerId;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong pollCounter = new AtomicLong();
    private final AtomicBoolean wakeupPending = new AtomicBoolean(false);

    public DispatchWorker(PostgresDispatchQueue queue, DispatchProcessor processor,
                          @Qualifier("dispatchExecutor") TaskExecutor executor, TomatoProperties properties) {
        this.queue = queue;
        this.processor = processor;
        this.executor = executor;
        this.properties = properties;
        this.workerId = shortHost() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** Wakes the worker after a job is queued. Coalesces bursts; never runs dispatch on the caller thread. */
    @EventListener
    public void onWakeup(DispatchWakeupEvent event) {
        if (!wakeupPending.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> {
                wakeupPending.set(false);
                poll();
            });
        } catch (TaskRejectedException ex) {
            wakeupPending.set(false);
            // The scheduled poll will pick the job up on its next tick.
        }
    }

    @Scheduled(fixedDelayString = "${tomato.dispatch.poll-interval-ms:100}")
    public void poll() {
        try {
            if (pollCounter.incrementAndGet() % 20 == 0) {
                int failed = queue.failExhausted(properties.dispatch().maxAttempts());
                if (failed > 0) {
                    log.warn("marked {} exhausted dispatch job(s) as FAILED", failed);
                }
            }
            int capacity = properties.dispatch().workerThreads() * 4;
            if (inFlight.get() >= capacity) {
                return; // backpressure: let the pool drain before claiming more
            }
            List<UUID> jobIds = queue.claim(workerId, properties.dispatch().batchSize(),
                    properties.dispatch().lockDurationSeconds());
            for (UUID jobId : jobIds) {
                inFlight.incrementAndGet();
                try {
                    executor.execute(() -> {
                        try {
                            processor.process(jobId);
                        } catch (Exception ex) {
                            // Job lease expires and another poll reclaims it.
                            log.warn("dispatch job {} failed in worker: {}", jobId, ex.getMessage());
                        } finally {
                            inFlight.decrementAndGet();
                        }
                    });
                } catch (TaskRejectedException ex) {
                    inFlight.decrementAndGet();
                    log.warn("dispatch executor saturated; job {} will be retried after lease expiry", jobId);
                }
            }
        } catch (Exception ex) {
            log.warn("dispatch poll failed: {}", ex.getMessage());
        }
    }

    private static String shortHost() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            return host.length() > 40 ? host.substring(0, 40) : host;
        } catch (Exception e) {
            return "worker";
        }
    }
}
