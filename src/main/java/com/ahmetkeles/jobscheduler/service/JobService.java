package com.ahmetkeles.jobscheduler.service;

import com.ahmetkeles.jobscheduler.domain.Job;
import com.ahmetkeles.jobscheduler.domain.JobAttempt;
import com.ahmetkeles.jobscheduler.domain.JobNotFoundException;
import com.ahmetkeles.jobscheduler.domain.JobStatus;
import com.ahmetkeles.jobscheduler.repository.JobAttemptRepository;
import com.ahmetkeles.jobscheduler.repository.JobRepository;
import com.ahmetkeles.jobscheduler.repository.JobRepository.StatusCount;

import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.Map;

/**
 * API-facing job operations. Worker-facing transitions live in
 * {@code JobClaimService}; the two meet only at the database row locks.
 */
@Service
public class JobService {

    private static final int DEFAULT_MAX_ATTEMPTS = 3;

    private final JobRepository jobRepository;
    private final JobAttemptRepository jobAttemptRepository;

    public JobService(
            JobRepository jobRepository,
            JobAttemptRepository jobAttemptRepository
    ) {
        this.jobRepository = jobRepository;
        this.jobAttemptRepository = jobAttemptRepository;
    }

    /**
     * Creates a PENDING job. {@code delaySeconds} and {@code scheduledAt} are
     * alternative ways to defer it; both null means eligible immediately. A
     * {@code scheduledAt} in the past is accepted and simply means "due now" —
     * rejecting it would make clients race the clock.
     */
    @Transactional
    public Job createJob(
            String type,
            String payload,
            Long delaySeconds,
            Instant scheduledAt,
            Integer maxAttempts
    ) {
        return createJob(type, payload, delaySeconds, scheduledAt,
                maxAttempts, null, null);
    }

    /** As above, with a claim-order priority (higher first; null means 0). */
    @Transactional
    public Job createJob(
            String type,
            String payload,
            Long delaySeconds,
            Instant scheduledAt,
            Integer maxAttempts,
            Integer priority
    ) {
        return createJob(type, payload, delaySeconds, scheduledAt,
                maxAttempts, priority, null);
    }

    /** As above, with an optional per-attempt handler timeout in seconds. */
    @Transactional
    public Job createJob(
            String type,
            String payload,
            Long delaySeconds,
            Instant scheduledAt,
            Integer maxAttempts,
            Integer priority,
            Long timeoutSeconds
    ) {
        Instant runAt;
        if (scheduledAt != null) {
            runAt = scheduledAt;
        } else if (delaySeconds != null) {
            runAt = Instant.now().plus(Duration.ofSeconds(delaySeconds));
        } else {
            runAt = Instant.now();
        }

        Job job = new Job(
                type,
                payload,
                runAt,
                maxAttempts == null ? DEFAULT_MAX_ATTEMPTS : maxAttempts,
                priority == null ? 0 : priority,
                timeoutSeconds
        );

        return jobRepository.save(job);
    }

    @Transactional(readOnly = true)
    public Job getJob(UUID jobId) {
        return jobRepository.findById(jobId)
                .orElseThrow(() -> new JobNotFoundException(jobId));
    }

    @Transactional(readOnly = true)
    public List<JobAttempt> getAttempts(UUID jobId) {
        return jobAttemptRepository.findByJobIdOrderByAttemptNumberAsc(jobId);
    }

    @Transactional(readOnly = true)
    public List<Job> listJobs(JobStatus status, int limit) {
        PageRequest page = PageRequest.of(0, limit);

        return status == null
                ? jobRepository.findAllByOrderByCreatedAtDesc(page)
                : jobRepository.findByStatusOrderByCreatedAtDesc(status, page);
    }

    @Transactional(readOnly = true)
    public List<Job> listDeadLetterJobs(int limit) {
        return jobRepository.findByDeadLetteredAtIsNotNullOrderByDeadLetteredAtDesc(
                PageRequest.of(0, limit));
    }

    @Transactional(readOnly = true)
    public Map<JobStatus, Integer> getNumberOfJobs(){
        Map<JobStatus, Integer> counts = new HashMap<>();
        for (JobStatus s : JobStatus.values()) {
            counts.put(s, 0);
        }

        for (StatusCount row : jobRepository.findCountByStatus()) {
            counts.put(row.getStatus(), row.getCount());
        }

        return counts;
    }

    /** Redrives a dead-lettered job with a fresh retry budget. */
    @Transactional
    public Job redriveJob(UUID jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId)
                .orElseThrow(() -> new JobNotFoundException(jobId));
        job.redrive(Instant.now());
        return job;
    }

    /**
     * Cancels a PENDING job immediately or flags a RUNNING attempt for the
     * worker to stop. The row lock serializes this with claim and completion.
     */
    @Transactional
    public Job cancelJob(UUID jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId)
                .orElseThrow(() -> new JobNotFoundException(jobId));

        job.cancel();

        return job;
    }
}
