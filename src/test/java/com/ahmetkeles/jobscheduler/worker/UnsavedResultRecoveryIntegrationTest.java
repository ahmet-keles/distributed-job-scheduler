package com.ahmetkeles.jobscheduler.worker;

import com.ahmetkeles.jobscheduler.PostgreSQLIntegrationTest;
import com.ahmetkeles.jobscheduler.domain.AttemptOutcome;
import com.ahmetkeles.jobscheduler.domain.Job;
import com.ahmetkeles.jobscheduler.domain.JobStatus;
import com.ahmetkeles.jobscheduler.repository.JobAttemptRepository;
import com.ahmetkeles.jobscheduler.service.JobService;
import com.ahmetkeles.jobscheduler.worker.handler.JobHandlerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * A handler finishes, saving its result fails once, and the worker stays
 * alive. The job must be recovered when its lease runs out, not kept RUNNING
 * by a heartbeat for work that already ended. The real worker, heartbeat,
 * reaper and database are used; only the one failed save is simulated.
 */
@TestPropertySource(properties = {
        "app.worker.lease-duration=2s",
        "app.worker.heartbeat-interval-ms=200",
        "app.worker.retry-initial-backoff=1ms"
})
class UnsavedResultRecoveryIntegrationTest extends PostgreSQLIntegrationTest {

    private static final Duration LEASE = Duration.ofSeconds(2);
    private static final Duration FOUR_LEASES = LEASE.multipliedBy(4);

    /** Claimed before anything another test class left in the database. */
    private static final int FIRST = 1000;

    @Autowired
    private JobService jobService;

    @Autowired
    private JobClaimService claimService;

    @Autowired
    private JobHandlerRegistry handlerRegistry;

    @Autowired
    private JobAttemptRepository attemptRepository;

    private JobClaimService flakyClaimService;
    private JobWorker worker;

    @BeforeEach
    void startWorker() {
        flakyClaimService =
                mock(JobClaimService.class, delegatesTo(claimService));
        WorkerProperties properties = new WorkerProperties();
        properties.setConcurrency(2);
        properties.setBatchSize(2);
        worker = new JobWorker(flakyClaimService, handlerRegistry,
                new WorkerIdentity("unsaved-result-test"), properties);
    }

    /** Recovered jobs wait at top priority; finish them for other classes. */
    @AfterEach
    void stopWorkerAndFinishRecoveredJobs() {
        worker.shutdown();
        List<ClaimedJob> waiting;
        do {
            waiting = claimService.claimDueJobs("cleanup", 100);
            waiting.forEach(claim ->
                    claimService.recordSuccess("cleanup", claim));
        } while (!waiting.isEmpty());
    }

    @Test
    void aJobWhoseSuccessCouldNotBeSavedIsRetriedAfterItsLease() {
        firstSaveFails().recordSuccess(any(), any());
        UUID jobId = createJob("noop", "{}");

        worker.poll();
        verify(flakyClaimService, timeout(10_000)).recordSuccess(any(), any());

        assertRecovered(jobId, JobStatus.PENDING, AttemptOutcome.ABANDONED);

        worker.poll();
        heartbeatAndReapUntil(
                () -> statusOf(jobId) == JobStatus.SUCCEEDED,
                "the second attempt must succeed", jobId);
        assertEquals(AttemptOutcome.SUCCEEDED, outcomeOf(jobId, 2));
        assertEquals(AttemptOutcome.ABANDONED, outcomeOf(jobId, 1));
    }

    @Test
    void aJobWhoseFailureCouldNotBeSavedIsRetriedAfterItsLease() {
        firstSaveFails().recordFailure(any(), any(), any());
        UUID jobId = createJob("always-fail", "{}");

        worker.poll();
        verify(flakyClaimService, timeout(10_000))
                .recordFailure(any(), any(), any());

        assertRecovered(jobId, JobStatus.PENDING, AttemptOutcome.ABANDONED);
    }

    /** The reaper honours a cancel request, so this one ends CANCELLED. */
    @Test
    void aJobWhoseCancellationCouldNotBeSavedIsCancelledAfterItsLease() {
        firstSaveFails().recordCancellation(any(), any());
        UUID jobId = createJob("sleep", "{\"millis\": 30000}");

        worker.poll();
        assertEquals(JobStatus.RUNNING, statusOf(jobId));
        jobService.cancelJob(jobId);
        verify(flakyClaimService, timeout(10_000))
                .recordCancellation(any(), any());

        assertRecovered(jobId, JobStatus.CANCELLED, AttemptOutcome.CANCELLED);
    }

    /** Guards the fix: it must not stop renewing work that still runs. */
    @Test
    void aJobStillRunningKeepsItsLeaseWhileAnUnsavedOneIsRecovered() {
        firstSaveFails().recordSuccess(any(), any());
        UUID unsaved = createJob("noop", "{}");
        UUID stillRunning = createJob("sleep", "{\"millis\": 6000}");

        worker.poll();

        heartbeatAndReapUntil(
                () -> statusOf(stillRunning) != JobStatus.RUNNING,
                "a job three leases long must finish", stillRunning);
        assertEquals(JobStatus.SUCCEEDED, statusOf(stillRunning),
                "a healthy long job must keep its lease");
        assertEquals(1, claimService.loadJob(stillRunning).getAttempts());

        assertRecovered(unsaved, JobStatus.PENDING, AttemptOutcome.ABANDONED);
    }

    private JobClaimService firstSaveFails() {
        return doThrow(new DataAccessResourceFailureException(
                "simulated: connection lost while saving the result"))
                .doAnswer(delegatesTo(claimService))
                .when(flakyClaimService);
    }

    private UUID createJob(String type, String payload) {
        return jobService.createJob(
                type, payload, null, alreadyDue(), 3, FIRST).getId();
    }

    private void assertRecovered(
            UUID jobId, JobStatus expected, AttemptOutcome firstAttempt) {
        heartbeatAndReapUntil(
                () -> statusOf(jobId) != JobStatus.RUNNING,
                "its handler is done and its worker is alive, but the job "
                        + "was never recovered", jobId);
        assertEquals(expected, statusOf(jobId));
        assertEquals(firstAttempt, outcomeOf(jobId, 1));
    }

    /** Stands in for the two timers, which are switched off in this context. */
    private void heartbeatAndReapUntil(
            BooleanSupplier done, String expectation, UUID jobId) {
        long start = System.nanoTime();
        Instant firstLeaseEnd = claimService.loadJob(jobId).getLeaseExpiresAt();

        while (!done.getAsBoolean()) {
            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            if (waited.compareTo(FOUR_LEASES) > 0) {
                Job job = claimService.loadJob(jobId);
                fail(expectation + ": still " + job.getStatus() + " after "
                        + waited.toMillis() + " ms with a "
                        + LEASE.toMillis() + " ms lease; lease end moved from "
                        + firstLeaseEnd + " to "
                        + job.getLeaseExpiresAt());
            }
            worker.heartbeat();
            claimService.requeueExpiredLeases();
            sleep(200);
        }
    }

    private JobStatus statusOf(UUID jobId) {
        return claimService.loadJob(jobId).getStatus();
    }

    private AttemptOutcome outcomeOf(UUID jobId, int attemptNumber) {
        return attemptRepository
                .findByJobIdAndAttemptNumber(jobId, attemptNumber)
                .orElseThrow().getOutcome();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            fail("interrupted while waiting");
        }
    }
}
