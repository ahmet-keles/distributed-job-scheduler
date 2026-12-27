package com.ahmetkeles.jobscheduler.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Plays thousands of random event orders and checks rules that must always hold. */
class JobRandomSequenceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final List<String> WORKERS = List.of("worker-a", "worker-b");

    private record Snapshot(JobStatus status, int attempts, String worker,
                            Instant scheduledAt, String error, boolean cancelRequested) {
        static Snapshot of(Job job) {
            return new Snapshot(job.getStatus(), job.getAttempts(), job.getWorkerId(),
                    job.getScheduledAt(), job.getLastError(), job.isCancelRequested());
        }
    }

    @Test
    void everyEventOrderKeepsTheRules() {
        for (int seed = 0; seed < 5_000; seed++) {
            play(seed);
        }
    }

    private static void play(int seed) {
        Random random = new Random(seed);
        int maxAttempts = 1 + random.nextInt(3);
        Job job = new Job("noop", "{}", NOW, maxAttempts);
        int attemptsAtRedrive = 0;

        for (int step = 0; step < 30; step++) {
            String where = "seed " + seed + ", step " + step;
            Snapshot before = Snapshot.of(job);
            String worker = WORKERS.get(random.nextInt(2));
            int attempt = Math.max(1, job.getAttempts() - random.nextInt(2));
            boolean ownsClaim = before.status() == JobStatus.RUNNING
                    && worker.equals(before.worker()) && attempt == before.attempts();

            switch (random.nextInt(7)) {
                case 0 -> {
                    if (before.status() == JobStatus.PENDING) {
                        job.startAttempt(worker, NOW.plusSeconds(30));
                    }
                }
                case 1 -> reportIsFenced(job, before, ownsClaim,
                        job.succeed(worker, attempt), where);
                case 2 -> reportIsFenced(job, before, ownsClaim,
                        job.fail(worker, attempt, "boom", NOW.plusSeconds(5)), where);
                case 3 -> {
                    if (before.status() == JobStatus.RUNNING) {
                        job.expireLease("lease expired", NOW.plusSeconds(5));
                    }
                }
                case 4 -> {
                    if (!job.isTerminal()) {
                        job.cancel();
                    }
                }
                case 5 -> reportIsFenced(job, before,
                        ownsClaim && before.cancelRequested(),
                        job.cancelRunningAttempt(worker, attempt), where);
                default -> {
                    if (before.status() == JobStatus.FAILED) {
                        job.redrive(NOW);
                        attemptsAtRedrive = job.getAttempts();
                    } else if (job.isTerminal()) {
                        assertEquals(before, Snapshot.of(job), where);
                    }
                }
            }

            boolean running = job.getStatus() == JobStatus.RUNNING;
            assertEquals(running, job.getWorkerId() != null, where);
            assertEquals(running, job.getLeaseExpiresAt() != null, where);
            assertTrue(job.getAttempts() >= before.attempts(), where);
            assertTrue(job.getAttempts() - attemptsAtRedrive <= maxAttempts, where);
            assertEquals(job.getStatus() == JobStatus.FAILED,
                    job.getDeadLetteredAt() != null, where);
        }
    }

    private static void reportIsFenced(
            Job job, Snapshot before, boolean allowed, boolean accepted, String where) {
        assertEquals(allowed, accepted, where);
        if (!accepted) {
            assertEquals(before, Snapshot.of(job), where + ": a stale report changed the job");
        } else {
            assertFalse(job.getStatus() == JobStatus.RUNNING, where);
        }
    }
}
