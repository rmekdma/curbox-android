---- MODULE ReadyAcrossReconnect ----
\* PROBE (2026-12-10), not a live check. Same text as ../ReadyAcrossReconnect.tla except Init:
\* lock = "free" and queue = <<>> (one AppRuleBlocker per connection after c57d3325: the old
\* connection's refreshMutex and queued message belong to another instance). Copy to
\* ReadyAcrossReconnect.tla in a scratch dir to run it. Result: 4 rows lose their counterexample
\* (b-42a3eebd-ready, b-42a3eebd-dependence, sens-tip-initread-fails, vacuity-nogen-nostale).
\* See ../results/ for the original rows and ReadyAcrossReconnect.tsv here for the probe rows.
\* Question: does a NEW service connection become ready without waiting for an OLD connection's
\* holder of the shared refreshMutex? Two connections only (old = 1, new = 2), one shared lock.
\*
\* Fixed start state = the instant after reconnect (setup, ARB:681-722, checked at f461393e; ARB = AppRuleBlocker.kt):
\*   - the old connection's coroutine holds refreshMutex inside a blocking package read
\*     (ARB:2200 withLock -> refreshPackageScope ARB:3917 -> reader.readLaunchablePackages
\*     ARB:3936). scope.cancel() (ARB:721) cannot interrupt a blocking call, and the body has no
\*     suspension point before it returns, so the lock stays held (no NonCancellable in the file).
\*   - one first-settings post of the OLD connection may still sit in the main queue.
\*
\* Modes (Mode), what the new connection does to become ready:
\*   "tip"             tip (2d8ff508, same shape at f461393e). Initial read (ARB:837-849 readInitial 838, then
\*                     postToOwner 839 "initial settings", NO lock) AND the collector's first value
\*                     posted under refreshMutex (ARB:808-809).
\*   "firstUnderLock"  commit 42a3eebd (target-like, NOT a commit to sync). No initial read. The
\*                     collector's first value is posted under refreshMutex (42a3eebd ARB:816; f461393e: 808-809).
\*   "noLock"          SC2 target. No initial read, first value posted without refreshMutex.
\*                     Not in code. Describes no commit.
\*
\* Main looper: FIFO, one task = one atomic step. applyFirstSettings (ARB:865-905) checks the
\* connection generation (ARB:870-873) at apply time: a message of the old connection never makes
\* the new connection ready. DropGuard = "noGen" removes that check.
\*
\* Fairness (the point of the check): weak fairness only on the NEW connection's steps and on the
\* main looper. No fairness on OldRelease. The old holder may stay stuck forever. If OldRelease
\* had fairness, "firstUnderLock" would pass and the check would mean nothing.
\* This spec uses fairness, unlike the repo TLA+ rule 6 (convergence without fairness), because
\* "eventually ready" is a liveness claim. InitFail = TRUE lets readInitial fail (ARB:845-848 catch).
EXTENDS Naturals, Sequences

CONSTANTS Mode,       \* "tip" | "firstUnderLock" | "noLock"
          InitFail,   \* TRUE: the initial read may fail instead of returning a value (tip only)
          DropGuard   \* "none" | "noGen"

VARIABLES lock, oldReleased, queue, newReady, staleReady, ir, coll

vars == <<lock, oldReleased, queue, newReady, staleReady, ir, coll>>

Init ==
    /\ lock = "free" /\ oldReleased = FALSE
    /\ queue = <<>>
    /\ newReady = FALSE /\ staleReady = FALSE
    /\ ir = "none" /\ coll = "idle"

\* The stuck holder finishes its blocking read. Deliberately has no fairness (see header).
OldRelease ==
    /\ lock = "old" /\ lock' = "free" /\ oldReleased' = TRUE
    /\ UNCHANGED <<queue, newReady, staleReady, ir, coll>>

\* ---- initial read (tip only): off main, no lock ----
InitRead ==
    /\ Mode = "tip" /\ ir = "none"
    /\ \/ ir' = "read"
       \/ InitFail /\ ir' = "failed"
    /\ UNCHANGED <<lock, oldReleased, queue, newReady, staleReady, coll>>

InitPost ==
    /\ ir = "read"
    /\ queue' = Append(queue, 2) /\ ir' = "posted"
    /\ UNCHANGED <<lock, oldReleased, newReady, staleReady, coll>>

\* ---- collector (ARB:796-834): first emission of the new connection ----
CollObserve ==
    /\ coll = "idle" /\ coll' = "got"
    /\ UNCHANGED <<lock, oldReleased, queue, newReady, staleReady, ir>>

\* refreshMutex.withLock entry (ARB:808). Waits while any other holder has it.
CollAcquire ==
    /\ Mode # "noLock" /\ coll = "got" /\ lock = "free"
    /\ lock' = "new" /\ coll' = "held"
    /\ UNCHANGED <<oldReleased, queue, newReady, staleReady, ir>>

\* postToOwner inside the lock, then the lock is released when withLock returns.
CollPostRelease ==
    /\ Mode # "noLock" /\ coll = "held"
    /\ queue' = Append(queue, 2) /\ lock' = "free" /\ coll' = "posted"
    /\ UNCHANGED <<oldReleased, newReady, staleReady, ir>>

CollPost ==
    /\ Mode = "noLock" /\ coll = "got"
    /\ queue' = Append(queue, 2) /\ coll' = "posted"
    /\ UNCHANGED <<lock, oldReleased, newReady, staleReady, ir>>

\* ---- main looper task: applyFirstSettings (ARB:865-905) ----
RunTask ==
    /\ queue # <<>>
    /\ LET t == Head(queue) IN
         /\ queue' = Tail(queue)
         /\ IF t = 2 THEN /\ newReady' = TRUE /\ staleReady' = staleReady
            ELSE IF DropGuard = "noGen" THEN /\ newReady' = TRUE /\ staleReady' = TRUE
            ELSE /\ newReady' = newReady /\ staleReady' = staleReady
    /\ UNCHANGED <<lock, oldReleased, ir, coll>>

Next ==
    \/ OldRelease \/ InitRead \/ InitPost \/ CollObserve \/ CollAcquire
    \/ CollPostRelease \/ CollPost \/ RunTask

Spec == Init /\ [][Next]_vars
        /\ WF_vars(InitRead) /\ WF_vars(InitPost) /\ WF_vars(CollObserve)
        /\ WF_vars(CollAcquire) /\ WF_vars(CollPostRelease) /\ WF_vars(CollPost)
        /\ WF_vars(RunTask)

\* ---- Properties ----
\* Liveness: the new connection becomes ready, whatever the old holder does.
ReadyEventually == <>newReady
\* Control: the only way the check can fail is dependence on the old holder. If it did release,
\* the new connection is ready.
ReleaseImpliesReady == <>oldReleased => <>newReady
\* Safety: a message of the old connection never makes the new connection ready.
NoStaleReady == ~staleReady
\* Dependence, safety form: ready is only reachable after the old holder released.
ReadyNeedsOldRelease == newReady => oldReleased
\* Reachability witness (expected violated).
WitnessReady == ~newReady
====
