package com.ahmetkeles.jobscheduler.repository;

import com.ahmetkeles.jobscheduler.domain.Job;
import com.ahmetkeles.jobscheduler.domain.JobStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface JobRepository extends JpaRepository<Job, UUID> {

    /**
     * PostgreSQL's {@code now()}: the one clock every server shares. Leases
     * are set, renewed and checked against it, so a server whose own clock is
     * wrong cannot misjudge another server's lease. The value is fixed for
     * the whole transaction, which is why one must be open.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = "SELECT now()", nativeQuery = true)
    Instant databaseTime();

    /**
     * Locks the row for a state transition (cancel). Serializes against the
     * worker's claim: a job a claimer currently holds locked blocks here until
     * the claim commits, after which the new status decides the outcome; a
     * job this transaction holds locked is skipped by claimers via
     * {@code SKIP LOCKED}.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT j FROM Job j WHERE j.id = :id")
    Optional<Job> findByIdForUpdate(@Param("id") UUID id);

    /**
     * Claims up to {@code batchSize} due PENDING jobs, highest priority
     * first, oldest schedule time within a priority. {@code FOR UPDATE SKIP
     * LOCKED} is the multi-worker guarantee: rows another claimer holds
     * locked are skipped rather than waited on, so concurrent workers claim
     * disjoint sets and never block each other. The row locks live for the
     * calling transaction, so a transaction is mandatory; the claimer flips
     * each row to RUNNING before committing, which is what makes the claim
     * durable once the locks release.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
            value = """
                    SELECT *
                    FROM jobs
                    WHERE status = 'PENDING'
                      AND scheduled_at <= :now
                    ORDER BY priority DESC, scheduled_at ASC, id ASC
                    LIMIT :batchSize
                    FOR UPDATE SKIP LOCKED
                    """,
            nativeQuery = true
    )
    List<Job> lockClaimableJobs(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize
    );

    /**
     * Locks RUNNING jobs whose lease deadline has passed, for the reaper.
     * {@code SKIP LOCKED} keeps concurrent reapers (one per node) on disjoint
     * rows and skips any row a worker's own completion transaction currently
     * holds — that completion, committing first, removes the row from this
     * result set on the next run.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
            value = """
                    SELECT *
                    FROM jobs
                    WHERE status = 'RUNNING'
                      AND lease_expires_at < :now
                    ORDER BY lease_expires_at ASC, id ASC
                    LIMIT :batchSize
                    FOR UPDATE SKIP LOCKED
                    """,
            nativeQuery = true
    )
    List<Job> lockExpiredLeases(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize
    );

    /**
     * Heartbeat: extends the lease of one attempt the worker is still
     * running, <em>if that lease is still live</em>. The
     * {@code lease_expires_at > now} predicate is load-bearing: a lease that
     * has already expired belongs to the reaper, and a late heartbeat must
     * not resurrect it — otherwise a worker that paused past its deadline
     * could yank a job back from crash recovery. Matching the worker id and
     * attempt number, the same fence results pass, keeps an old attempt from
     * renewing the lease of a newer one.
     *
     * @return 1 if the lease was extended, 0 if the attempt no longer holds it
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Modifying
    @Query("""
            UPDATE Job j
            SET j.leaseExpiresAt = :newDeadline, j.updatedAt = :now
            WHERE j.id = :jobId
              AND j.attempts = :attemptNumber
              AND j.workerId = :workerId
              AND j.status = com.ahmetkeles.jobscheduler.domain.JobStatus.RUNNING
              AND j.leaseExpiresAt > :now
            """)
    int extendLease(
            @Param("jobId") UUID jobId,
            @Param("attemptNumber") int attemptNumber,
            @Param("workerId") String workerId,
            @Param("newDeadline") Instant newDeadline,
            @Param("now") Instant now
    );

    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
            value = """
                    SELECT status, COUNT(*) AS count
                    FROM jobs
                    GROUP BY status
                    """,
            nativeQuery = true
    )
    List<StatusCount> findCountByStatus();

    interface StatusCount{
        JobStatus getStatus();
        Integer getCount();
    }



    List<Job> findByStatusOrderByCreatedAtDesc(JobStatus status, Pageable pageable);

    List<Job> findByDeadLetteredAtIsNotNullOrderByDeadLetteredAtDesc(
            Pageable pageable);

    boolean existsByIdAndStatusAndAttemptsAndCancelRequestedTrue(
            UUID id, JobStatus status, int attempts);

    List<Job> findByScheduleIdOrderByCreatedAtDesc(UUID scheduleId, Pageable pageable);

    List<Job> findAllByOrderByCreatedAtDesc(Pageable pageable);
}
