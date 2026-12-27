# Lease model

`JobLease.tla` describes the claim, heartbeat and reaper rules, without the Java code. The TLC tool tries every possible order of events, within small limits: 2 servers, 1 job, 3 attempts and 8 time steps.

Run it with `bash scripts/model-check.sh`.

| Setup | One result accepted per job | Healthy worker keeps its job |
|---|---|---|
| All clocks agree | holds | holds |
| One clock runs ahead by more than the lease | holds | **broken** |

The second row is a known open problem: `JobClaimService` uses each server's own `Instant.now()`. The job can then run twice at once, although only one result is accepted.

This checks the design, not the Java. The tests check the Java.
