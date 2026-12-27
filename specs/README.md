# Lease model

`JobLease.tla` describes the claim, heartbeat and reaper rules, without the Java code. The TLC tool tries every possible order of events, within small limits: 2 servers, 1 job, 3 attempts and 8 time steps. The servers' own clocks either agree or differ by more than the lease.

Run it with `bash scripts/model-check.sh`.

| Setup | One result accepted per job | Healthy worker keeps its job |
|---|---|---|
| Leases use the database clock (current design) | holds | holds |
| Leases use each server's own clock (old design) | holds | **broken** |

The second row is kept on purpose. It shows that the model can find the problem that the database clock fixes.

This checks the design, not the Java. The tests check the Java: see `LeaseClockSkewIntegrationTest`.
