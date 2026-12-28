package com.ahmetkeles.jobscheduler.worker;

import com.ahmetkeles.jobscheduler.worker.handler.JobHandler;
import com.ahmetkeles.jobscheduler.worker.handler.JobHandlerRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The worker loop: poll, claim, execute, complete.
 *
 * <p>The poller claims at most {@code min(free handler threads, batch-size)}
 * jobs per poll (a semaphore tracks in-flight executions), so a full pool
 * never claims work it cannot start and one poll never exceeds the
 * configured batch. Execution happens on a dedicated pool, outside any transaction;
 * completion and failure are recorded by {@link JobClaimService} in their own
 * short transactions.
 *
 * <p>The poll interval is the <em>idle</em> cadence only. A poll that fills
 * its whole claim target means the queue was at least that deep, so more
 * work is likely pending: the worker then polls again as soon as a handler
 * slot is free — immediately if slots remain, otherwise the moment a handler
 * finishes — instead of sleeping out the interval. A poll that comes back
 * short has seen the queue empty and hands control back to the timer, so an
 * idle worker still issues one claim query per interval.
 *
 * <p>The heartbeat runs on the scheduler thread pool independently of the
 * handlers, so a slow handler cannot starve the lease renewal that keeps its
 * own job claimed. It renews only attempts still in {@link #runningAttempts}:
 * once an attempt ends, saved or not, its lease is left to run out.
 */
@Component
@ConditionalOnProperty(
        name = "app.worker.enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class JobWorker {

    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);
    private static final long CANCELLATION_POLL_INTERVAL_MS = 250;

    private final JobClaimService claimService;
    private final JobHandlerRegistry handlerRegistry;
    private final WorkerIdentity identity;
    private final WorkerProperties properties;
    private final ExecutorService executionPool;
    private final Semaphore freeSlots;

    /** Claimed attempts whose execution has not ended; the heartbeat's scope. */
    private final Set<ClaimedJob> runningAttempts =
            ConcurrentHashMap.newKeySet();

    private final ScheduledExecutorService timeoutScheduler;

    /** Runs the follow-up polls requested by handlers that free a slot. */
    private final ExecutorService followUpPoller;

    /** True while the last poll filled its claim target (queue not seen empty). */
    private volatile boolean backlogLikely;

    /** Collapses concurrent follow-up requests into one queued poll. */
    private final AtomicBoolean followUpQueued = new AtomicBoolean();

    private volatile boolean stopping;

    public JobWorker(
            JobClaimService claimService,
            JobHandlerRegistry handlerRegistry,
            WorkerIdentity identity,
            WorkerProperties properties
    ) {
        this.claimService = claimService;
        this.handlerRegistry = handlerRegistry;
        this.identity = identity;
        this.properties = properties;
        this.timeoutScheduler = Executors.newScheduledThreadPool(
                properties.getConcurrency(), runnable -> {
                    Thread thread = new Thread(runnable, "job-timeout-recorder");
                    thread.setDaemon(true);
                    return thread;
                });
        this.executionPool =
                Executors.newFixedThreadPool(properties.getConcurrency());
        this.freeSlots = new Semaphore(properties.getConcurrency());
        this.followUpPoller = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "job-follow-up-poller");
            thread.setDaemon(true);
            return thread;
        });

        log.info(
                "Worker {} started: handlers {}, concurrency {}",
                identity.id(),
                handlerRegistry.registeredTypes(),
                properties.getConcurrency()
        );
    }

    /**
     * Idle-cadence trigger. Also the safety net for a busy worker: whatever
     * happens to a follow-up poll, the queue is looked at again within one
     * interval.
     */
    @Scheduled(fixedDelayString = "${app.worker.poll-interval-ms:1000}")
    public void scheduledPoll() {
        pollWhileBacklogged();
    }

    /**
     * Polls until a poll comes back short (queue seen empty), every handler
     * slot is taken, or a claim fails. Each round is still one batch-bounded
     * claim transaction.
     */
    private synchronized void pollWhileBacklogged() {
        while (!stopping && poll() && freeSlots.availablePermits() > 0) {
            // Full batch claimed and handler slots left: claim again now.
        }
    }

    /**
     * One claim round.
     *
     * @return whether the round claimed its whole target, i.e. more due work
     *         is likely still pending
     */
    public synchronized boolean poll() {
        int slots = freeSlots.drainPermits();

        if (slots == 0) {
            // Nothing learned about the queue; keep the previous verdict so
            // the next freed slot still triggers a follow-up poll.
            return false;
        }

        // One poll claims at most batch-size jobs, and never more than it
        // has free handler threads for — claimed-but-queued jobs would burn
        // lease time without running.
        int claimTarget = Math.min(slots, properties.getBatchSize());

        List<ClaimedJob> claimed;
        try {
            claimed = claimService.claimDueJobs(identity.id(), claimTarget);
        } catch (RuntimeException exception) {
            // Back to the idle cadence: a failing database must not be
            // hammered by immediate follow-up polls.
            backlogLikely = false;
            freeSlots.release(slots);
            log.error("Claim poll failed; will retry next interval", exception);
            return false;
        }

        backlogLikely = claimed.size() == claimTarget;

        // Unused slots go straight back; used ones return when execution ends.
        freeSlots.release(slots - claimed.size());

        for (ClaimedJob claim : claimed) {
            runningAttempts.add(claim);
            executionPool.submit(() -> {
                try {
                    execute(claim);
                } finally {
                    runningAttempts.remove(claim);
                }
            });
        }

        return backlogLikely;
    }

    /**
     * Returns a handler slot and, while the queue is believed non-empty,
     * requests a follow-up poll so the freed slot is refilled without waiting
     * for the timer. The slot is released first, so the follow-up poll always
     * sees it.
     */
    private void releaseSlot() {
        freeSlots.release();

        if (backlogLikely && !stopping
                && followUpQueued.compareAndSet(false, true)) {
            try {
                followUpPoller.execute(() -> {
                    followUpQueued.set(false);
                    pollWhileBacklogged();
                });
            } catch (RejectedExecutionException shuttingDown) {
                followUpQueued.set(false);
            }
        }
    }

    @Scheduled(fixedDelayString = "${app.worker.heartbeat-interval-ms:10000}")
    public void heartbeat() {
        int extended = claimService.heartbeat(
                identity.id(), List.copyOf(runningAttempts));

        if (extended > 0) {
            log.debug("Extended {} lease(s) for worker {}", extended, identity.id());
        }
    }

    private void execute(ClaimedJob claim) {
        Optional<JobHandler> handler = handlerRegistry.find(claim.type());

        if (handler.isEmpty()) {
            recordFailure(claim, "no handler registered for job type '"
                    + claim.type() + "'");
            releaseSlot();
            return;
        }

        AtomicBoolean outcomeRecorded = new AtomicBoolean();
        Thread handlerThread = Thread.currentThread();
        ScheduledFuture<?> timeoutTask = claim.timeoutSeconds() == null
                ? null
                : timeoutScheduler.schedule(() -> {
                    String error = "execution timed out after "
                            + claim.timeoutSeconds() + " seconds";
                    if (outcomeRecorded.compareAndSet(false, true)) {
                        handlerThread.interrupt();
                        recordFailure(claim, error);
                    }
                }, claim.timeoutSeconds(), TimeUnit.SECONDS);
        ScheduledFuture<?> cancellationTask = timeoutScheduler.scheduleWithFixedDelay(
                () -> pollCancellation(claim, handlerThread, outcomeRecorded),
                0,
                CANCELLATION_POLL_INTERVAL_MS,
                TimeUnit.MILLISECONDS);

        try {
            if (outcomeRecorded.get()) {
                return;
            }

            try {
                handler.get().execute(claim.payload());
            } catch (InterruptedException interrupted) {
                if (outcomeRecorded.compareAndSet(false, true)) {
                    recordFailure(claim, "execution interrupted");
                }
                return;
            } catch (Exception exception) {
                log.warn(
                        "Job {} attempt {} failed",
                        claim.jobId(), claim.attemptNumber(), exception);
                if (outcomeRecorded.compareAndSet(false, true)) {
                    recordFailure(claim, errorMessage(exception));
                }
                return;
            }

            if (outcomeRecorded.compareAndSet(false, true)) {
                claimService.recordSuccess(identity.id(), claim);
            }
        } catch (RuntimeException recordingFailure) {
            // The completion transaction itself failed. The job stays RUNNING
            // until its lease expires, at which point the reaper retries or
            // fails it — at-least-once semantics absorb the lost verdict.
            log.error(
                    "Failed to record outcome of job {} attempt {}; "
                            + "the lease reaper will reclaim it",
                    claim.jobId(), claim.attemptNumber(), recordingFailure);
        } finally {
            if (timeoutTask != null) {
                timeoutTask.cancel(false);
            }
            cancellationTask.cancel(false);
            // An interrupt used to stop a cancelled or timed-out handler must
            // not leak into the next task that reuses this pool thread.
            Thread.interrupted();
            releaseSlot();
        }
    }

    private void pollCancellation(
            ClaimedJob claim,
            Thread handlerThread,
            AtomicBoolean outcomeRecorded
    ) {
        if (outcomeRecorded.get()) {
            return;
        }

        try {
            if (claimService.isCancellationRequested(claim)
                    && outcomeRecorded.compareAndSet(false, true)) {
                handlerThread.interrupt();
                claimService.recordCancellation(identity.id(), claim);
            }
        } catch (RuntimeException exception) {
            log.warn("Could not check cancellation request for job {} attempt {}",
                    claim.jobId(), claim.attemptNumber(), exception);
        }
    }

    private void recordFailure(ClaimedJob claim, String error) {
        try {
            claimService.recordFailure(identity.id(), claim, error);
        } catch (RuntimeException recordingFailure) {
            log.error("Failed to record failure of job {} attempt {}; "
                            + "the lease reaper will reclaim it",
                    claim.jobId(), claim.attemptNumber(), recordingFailure);
        }
    }

    private static String errorMessage(Exception exception) {
        String message = exception.getMessage();

        return exception.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
    }

    @PreDestroy
    void shutdown() {
        stopping = true;
        followUpPoller.shutdown();
        timeoutScheduler.shutdownNow();
        executionPool.shutdown();

        try {
            if (!executionPool.awaitTermination(10, TimeUnit.SECONDS)) {
                executionPool.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            executionPool.shutdownNow();
        }
    }
}
