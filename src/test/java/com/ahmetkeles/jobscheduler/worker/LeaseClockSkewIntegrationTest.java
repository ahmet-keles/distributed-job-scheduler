package com.ahmetkeles.jobscheduler.worker;

import com.ahmetkeles.jobscheduler.PostgreSQLIntegrationTest;
import com.ahmetkeles.jobscheduler.domain.Job;
import com.ahmetkeles.jobscheduler.domain.JobStatus;
import com.ahmetkeles.jobscheduler.service.JobService;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/**
 * Two servers share one database but not one clock. A clock that is wrong by
 * more than the 30-second lease must not cost a healthy worker its job.
 */
class LeaseClockSkewIntegrationTest extends PostgreSQLIntegrationTest {

    private static final String HEALTHY_WORKER = "healthy-worker";
    private static final Duration FAST = Duration.ofSeconds(40);
    private static final Duration SLOW = Duration.ofSeconds(-40);

    @Autowired
    private JobService jobService;

    @Autowired
    private JobClaimService claimService;

    @Test
    void aServerWithAFastClockDoesNotTakeAHealthyWorkersJob() {
        UUID jobId = createJobDueFiveMinutesAgo();
        List<ClaimedJob> claims = claimAndHeartbeat();

        onServerWithClockOffBy(FAST, claimService::requeueExpiredLeases);

        assertWorkerStillOwnsAndFinishes(jobId, claims);
    }

    /** Fails unless claim and heartbeat, not only the reaper, use one clock. */
    @Test
    void aHealthyWorkerWithASlowClockKeepsItsJob() {
        UUID jobId = createJobDueFiveMinutesAgo();
        List<ClaimedJob> claims =
                onServerWithClockOffBy(SLOW, this::claimAndHeartbeat);

        claimService.requeueExpiredLeases();

        assertWorkerStillOwnsAndFinishes(jobId, claims);
    }

    /** Due long enough ago to be claimable on the slow clock too. */
    private UUID createJobDueFiveMinutesAgo() {
        return jobService.createJob("noop", "{}", null,
                Instant.now().minus(Duration.ofMinutes(5)), 3).getId();
    }

    private List<ClaimedJob> claimAndHeartbeat() {
        List<ClaimedJob> claims =
                claimService.claimDueJobs(HEALTHY_WORKER, 100);
        assertTrue(claimService.heartbeat(HEALTHY_WORKER, claims) >= 1,
                "the worker is healthy: it has just renewed its lease");
        return claims;
    }

    private void assertWorkerStillOwnsAndFinishes(
            UUID jobId, List<ClaimedJob> claims) {
        Job job = claimService.loadJob(jobId);
        assertEquals(JobStatus.RUNNING, job.getStatus(),
                "a healthy worker lost its job; last error: "
                        + job.getLastError());
        assertEquals(HEALTHY_WORKER, job.getWorkerId());

        claims.forEach(claim ->
                claimService.recordSuccess(HEALTHY_WORKER, claim));
        Job finished = claimService.loadJob(jobId);
        assertEquals(JobStatus.SUCCEEDED, finished.getStatus());
        assertEquals(1, finished.getAttempts(), "the job must run only once");
    }

    /** Moves {@code Instant.now()} for this thread only, as on another server. */
    private static <T> T onServerWithClockOffBy(
            Duration skew, Supplier<T> work) {
        Clock wrongClock = Clock.offset(Clock.systemUTC(), skew);
        Instant realTime = Instant.now();

        try (MockedStatic<Instant> clock =
                     mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            clock.when(Instant::now).thenAnswer(call -> wrongClock.instant());
            Duration simulated = Duration.between(realTime, Instant.now());
            assertTrue(simulated.minus(skew).abs()
                            .compareTo(Duration.ofSeconds(5)) < 0,
                    "the simulated clock must really be off by " + skew);
            return work.get();
        }
    }
}
