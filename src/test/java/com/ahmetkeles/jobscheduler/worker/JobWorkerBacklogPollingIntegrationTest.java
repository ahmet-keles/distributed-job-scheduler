package com.ahmetkeles.jobscheduler.worker;

import com.ahmetkeles.jobscheduler.PostgreSQLIntegrationTest;
import com.ahmetkeles.jobscheduler.domain.JobStatus;
import com.ahmetkeles.jobscheduler.service.JobService;
import com.ahmetkeles.jobscheduler.worker.handler.JobHandlerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The poll interval is the idle cadence only. These tests build a worker by
 * hand (the scheduled trigger is disabled in this context) and call
 * {@code poll()} exactly once, so every claim after the first can only come
 * from the worker's own follow-up polling.
 */
class JobWorkerBacklogPollingIntegrationTest extends PostgreSQLIntegrationTest {

    @Autowired
    private JobService jobService;

    @Autowired
    private JobClaimService claimService;

    @Autowired
    private JobHandlerRegistry handlerRegistry;

    @Test
    void aBacklogIsDrainedWithoutWaitingForTheNextTimerTick() {
        List<UUID> seeded = seed(6, "sleep", "{\"millis\": 150}");
        JobWorker worker = worker(2, 2);

        try {
            assertTrue(worker.poll(),
                    "a poll that fills its claim target reports a backlog");

            int maxRunning = 0;
            long deadline = System.currentTimeMillis()
                    + Duration.ofSeconds(20).toMillis();

            while (count(seeded, JobStatus.SUCCEEDED) < seeded.size()) {
                maxRunning = Math.max(
                        maxRunning, count(seeded, JobStatus.RUNNING));

                if (System.currentTimeMillis() > deadline) {
                    fail("only " + count(seeded, JobStatus.SUCCEEDED)
                            + " of 6 jobs completed after a single poll(): "
                            + "freed handler slots were not refilled");
                }

                sleep(20);
            }

            assertTrue(maxRunning <= 2,
                    "never more claimed jobs than handler threads, saw "
                            + maxRunning);
        } finally {
            worker.shutdown();
            cancelPending(seeded);
        }
    }

    @Test
    void aFullBatchWithFreeSlotsLeftIsFollowedByAnotherClaimImmediately() {
        List<UUID> seeded = seed(5, "sleep", "{\"millis\": 1000}");
        JobWorker worker = worker(4, 2);

        try {
            worker.scheduledPoll();

            // Batch size 2 still bounds each claim transaction, but one
            // trigger keeps claiming until the four handler slots are full.
            assertEquals(4, count(seeded, JobStatus.RUNNING),
                    "one trigger must fill all four handler slots");
            assertEquals(1, count(seeded, JobStatus.PENDING),
                    "and must not claim beyond the free handler slots");
        } finally {
            awaitNoneRunningThenShutdown(worker, seeded);
        }
    }

    @Test
    void aShortPollHandsControlBackToTheIdleInterval() {
        List<UUID> seeded = seed(1, "noop", "{}");
        JobWorker worker = worker(2, 2);

        try {
            assertEquals(false, worker.poll(),
                    "a poll that claims less than its target saw the queue "
                            + "empty");
            awaitCount(seeded, JobStatus.SUCCEEDED, 1);

            // Work that arrives after the queue was seen empty waits for the
            // timer; a finished handler must not start hot-polling.
            List<UUID> late = seed(1, "noop", "{}");
            seeded.addAll(late);
            sleep(500);

            assertEquals(JobStatus.PENDING,
                    claimService.loadJob(late.get(0)).getStatus(),
                    "no claim may happen between timer ticks once the queue "
                            + "was seen empty");
        } finally {
            worker.shutdown();
            cancelPending(seeded);
        }
    }

    private JobWorker worker(int concurrency, int batchSize) {
        WorkerProperties properties = new WorkerProperties();
        properties.setConcurrency(concurrency);
        properties.setBatchSize(batchSize);

        return new JobWorker(
                claimService,
                handlerRegistry,
                new WorkerIdentity("backlog-test"),
                properties
        );
    }

    private List<UUID> seed(int count, String type, String payload) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(jobService.createJob(
                    type, payload, null, alreadyDue(), 1).getId());
        }
        return ids;
    }

    private int count(List<UUID> ids, JobStatus status) {
        return (int) ids.stream()
                .map(claimService::loadJob)
                .filter(job -> job.getStatus() == status)
                .count();
    }

    private void awaitCount(List<UUID> ids, JobStatus status, int expected) {
        long deadline = System.currentTimeMillis()
                + Duration.ofSeconds(20).toMillis();

        while (count(ids, status) < expected) {
            if (System.currentTimeMillis() > deadline) {
                fail("expected " + expected + " jobs in " + status
                        + ", saw " + count(ids, status));
            }
            sleep(20);
        }
    }

    /** Cancels what is still queued, lets claimed work finish, then stops. */
    private void awaitNoneRunningThenShutdown(JobWorker worker, List<UUID> ids) {
        try {
            cancelPending(ids);
            long deadline = System.currentTimeMillis()
                    + Duration.ofSeconds(30).toMillis();
            while (count(ids, JobStatus.RUNNING) > 0
                    && System.currentTimeMillis() < deadline) {
                sleep(50);
            }
        } finally {
            worker.shutdown();
            cancelPending(ids);
        }
    }

    /** Leaves the shared database tidy for the other test classes. */
    private void cancelPending(List<UUID> ids) {
        ids.stream()
                .map(claimService::loadJob)
                .filter(job -> job.getStatus() == JobStatus.PENDING)
                .forEach(job -> jobService.cancelJob(job.getId()));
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
