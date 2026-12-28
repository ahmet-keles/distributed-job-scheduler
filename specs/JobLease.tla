------------------------------ MODULE JobLease ------------------------------
(* One job, several servers whose own clocks may disagree. Claim, heartbeat  *)
(* and reap all read the database clock, as JobClaimService does. Setting    *)
(* UseDatabaseClock to FALSE gives the old design, where each server used    *)
(* its own clock.                                                            *)
EXTENDS Naturals

CONSTANTS Servers, LeaseLength, MaxTime, MaxAttempts, Skews, UseDatabaseClock

VARIABLES
  time,          \* real time, also what the database clock shows
  skew,          \* how far ahead each server's clock runs
  status, owner, attempt,
  lease,         \* deadline stored in the row
  realDeadline,  \* the same deadline in real time
  running,       \* running[s]: attempt number server s is executing, 0 if none
  commits,       \* how many completions were accepted
  tookLiveLease  \* a reaper reclaimed a lease that had not really expired

vars == <<time, skew, status, owner, attempt, lease, realDeadline, running,
          commits, tookLiveLease>>

Clock(s) == IF UseDatabaseClock THEN time ELSE time + skew[s]
None == "none"

Init ==
  /\ time = 0 /\ skew \in [Servers -> Skews]
  /\ status = "PENDING" /\ owner = None /\ attempt = 0
  /\ lease = 0 /\ realDeadline = 0
  /\ running = [s \in Servers |-> 0]
  /\ commits = 0 /\ tookLiveLease = FALSE

Tick ==
  /\ time < MaxTime /\ time' = time + 1
  /\ UNCHANGED <<skew, status, owner, attempt, lease, realDeadline, running,
                 commits, tookLiveLease>>

Claim(s) ==
  /\ status = "PENDING" /\ attempt < MaxAttempts /\ running[s] = 0
  /\ status' = "RUNNING" /\ owner' = s /\ attempt' = attempt + 1
  /\ lease' = Clock(s) + LeaseLength
  /\ realDeadline' = time + LeaseLength
  /\ running' = [running EXCEPT ![s] = attempt + 1]
  /\ UNCHANGED <<time, skew, commits, tookLiveLease>>

Heartbeat(s) ==
  /\ status = "RUNNING" /\ owner = s /\ lease > Clock(s)
  /\ lease' = Clock(s) + LeaseLength
  /\ realDeadline' = time + LeaseLength
  /\ UNCHANGED <<time, skew, status, owner, attempt, running, commits,
                 tookLiveLease>>

Reap(s) ==
  /\ status = "RUNNING" /\ lease < Clock(s)
  /\ status' = "PENDING" /\ owner' = None
  /\ tookLiveLease' = (tookLiveLease \/ time <= realDeadline)
  /\ UNCHANGED <<time, skew, attempt, lease, realDeadline, running, commits>>

Finish(s) ==
  /\ running[s] # 0
  /\ running' = [running EXCEPT ![s] = 0]
  /\ IF status = "RUNNING" /\ owner = s /\ attempt = running[s]
       THEN /\ status' = "SUCCEEDED" /\ owner' = None /\ commits' = commits + 1
       ELSE UNCHANGED <<status, owner, commits>>
  /\ UNCHANGED <<time, skew, attempt, lease, realDeadline, tookLiveLease>>

Crash(s) ==
  /\ running[s] # 0
  /\ running' = [running EXCEPT ![s] = 0]
  /\ UNCHANGED <<time, skew, status, owner, attempt, lease, realDeadline,
                 commits, tookLiveLease>>

Next == Tick \/ \E s \in Servers :
          Claim(s) \/ Heartbeat(s) \/ Reap(s) \/ Finish(s) \/ Crash(s)

Spec == Init /\ [][Next]_vars

----------------------------------------------------------------------------
\* At most one result is ever accepted for the job.
OneResult == commits <= 1

\* A healthy worker never loses its job while its lease is really still valid.
LiveLeaseIsSafe == ~tookLiveLease
=============================================================================
