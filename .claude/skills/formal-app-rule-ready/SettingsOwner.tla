---- MODULE SettingsOwner ----
\* What this model is: one AppRuleBlocker connection (one instance, single-use setup) and the
\* main looper that owns its enforcement state. Settings VALUES reach the owner only from the
\* settings collector. The FIRST value the collector delivers makes the connection ready
\* (applyFirstSettings, ARB:627-666); there is no separate initial read (removed by SC2,
\* 5cfa52a5). Not modelled: the app rule override records and the session ledger. The prepare step
\* that compacted the override records before the collector started is gone (30f93946). Compaction now happens only
\* inside the write of an approval, and the decision worker deletes old ledger rows after it stores
\* a settlement (80a638fb). Neither is a step here; the store simply starts at version 1.
\* The model describes the code since 508928c1..5a68144b, checked at 5e8642e5 (C1a 2b, 2c, 2d, 04d, c1b-a to c1b-f, A2, ticket 10, SC3 and SC4 are in), one
\* connection only. ARB = AppRuleBlocker.kt at 5e8642e5. c1b-c..e removed runtimeLock, decisionWorkerLock,
\* wakeSchedulerLock, the coordinator lock and the external effect permits; that changed no step here,
\* because each main step (Observe/CollPost, RunTask, GateDecide, Timeout task, ...) is one posted owner task and
\* the IO steps (GateRead, the Timeout delay) only read or wait and then post. checkOwner is debug only.
\* This is the only SettingsOwner.tla in git. An older, untracked draft of the same name in the
\* author's scratch notes (cited by ADR 4) is a different model.
\*
\* Messages to the owner (main looper, one task = one atomic step, FIFO):
\*   coll v  : settings value from the collector (ARB:565-602). Owner applies it, revision+1
\*             (applyAndSubmitRuntimePublication ARB:969, latestRuntimeRevision+1, ARB:976).
\*   trig    : value-less "re-evaluate with the applied settings" (refresh broadcast ARB:1756-1785,
\*             guardian refresh ARB:2701-2739 (launchGuardianRuntimeRefresh 2701-2714, trigger post 2716-2739), both -> publishTriggerPublication ARB:1018, which
\*             republishes appliedSettings ARB:1021). Owner revision+1, applied unchanged.
\*   (DropGuard "guardPostsValue" only) gval v : guardian reads the store on IO and posts the value.
\*             That is the guardian refresh before 89bb423f (removed code, kept as a vacuity variant).
\* No off-main reservation and no `<=` rejection of settings: revision is a counter the owner bumps.
\*
\* Guardian check (GuardianApprovalCoordinator): CHECKING -> ALLOWED (offered) / TIMED_OUT / FAILED.
\* Every owner task while the check is CHECKING or ALLOWED produces an outcome whose settings are
\* the owner's applied settings. Freshness gate (classifyGuardianOutcome ARB:3269-3283):
\* before ALLOWED the outcome launcher reads the store on IO (GateRead, ARB:2912) and the handler
\* compares it with the outcome's settings (GateDecide). Since C1a-2c (f4af5eea) the compare, the
\* gates after it and the offer are ONE main task (ARB:2913 post, handler 2948-3013, offer 3015-3122),
\* so GateDecide is one atomic step. Before 2c they ran on IO in several runtimeLock blocks. Since c1b-d1/e there is no lock or permit: the gate (ARB:3044) and the re-check before the offer (3070, offer 3079) are plain calls in that one task. Mismatch: no publish of the read value, no failure; the check keeps
\* waiting for the collector's value, which re-evaluates. Timeout may end the wait at any time.
\* Gate order in the code: CHECK_NOT_CURRENT, WORKER_REPLACED, SUPERSEDED, SETTINGS_DIFFER, MATCH.
\* SUPERSEDED (outcome.acceptedRuntimeRevision != latestRuntimeRevision, ARB:3280) ends the outcome
\* with no trigger and no failure (9b820411); the newer publication already queued a new outcome.
\* GateDecide models it with o.rev # rev. WORKER_REPLACED is not modeled (one worker only).
\* GateRead and GateDecide are separate steps (a read and a send are separate steps, rule 2), so
\* the store can change between them. AllowedFresh is therefore stated at the gate read.
\* AllowedFreshAtSend (store equals outcome settings at the send instant) is the stronger
\* statement; it is expected violated, which documents the unavoidable read-then-send window.
\*
\* ASSUMPTION (collector; inferred from androidx DataStore source, holds while a collector is active): the collector may skip
\* intermediate store versions but never delivers an older version after a newer one, and always
\* eventually delivers the latest store version. The first is the Observe guard (seen < v); the
\* second is the definition of Quiescent (seen = store), so no fairness is needed (rule 6).
\* Step size: Observe and CollPost are separate (the handler suspends between), so the posted
\* value may be lagging relative to the store.
\* Readiness: the first "coll" task the owner runs sets ready. The owner then applies every later
\* collector value (applyFirstSettings returns false once ready, ARB:632-635, so the same post
\* runs applyAndSubmitRuntimePublication). The retired variant with the initial read is in
\* retired/SettingsOwnerInitRead/ (line numbers there are 87850621).
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS MaxVer,     \* settings versions 1..MaxVer, init store = 1
          Bs,         \* ids of refresh broadcasts (value-less triggers)
          Gs,         \* ids of guardian refreshes (value-less triggers)
          DropGuard   \* "none"
                      \* "noGate"          drop the freshness gate
                      \* "gateFail"        mismatch fails the check instead of waiting
                      \* "guardPostsValue" guardian posts its IO-read value
                      \* "collReorder"     collector may deliver an older version after a newer one
                      \* "noEvalOnApply"   applying a collector value does not re-evaluate
                      \* "noRevGate"       drop the SUPERSEDED check (outcome of an older revision)
                      \* "acceptByReady"   the collector drops a value unless the connection is ready or
                      \*                   waiting, read one after the other (removed code, 8ae28bae)

VARIABLES store, seen, coll, g, b, queue, rev, applied, ready, gPhase, outs,
          maxCons, regress, failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad,
          mismatched, allowedSent, allowedAfterMismatch, trigRan

vars == <<store, seen, coll, g, b, queue, rev, applied, ready, gPhase, outs,
          maxCons, regress, failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad,
          mismatched, allowedSent, allowedAfterMismatch, trigRan>>

Init ==
    /\ store = 1 /\ seen = 0
    /\ coll = [st |-> "idle", v |-> 0, take |-> TRUE]
    /\ g = [i \in Gs |-> [st |-> "none", v |-> 0]]
    /\ b = [j \in Bs |-> "none"]
    /\ queue = <<>> /\ rev = 0 /\ applied = 0 /\ ready = FALSE
    /\ gPhase = "none" /\ outs = {}
    /\ maxCons = 0 /\ regress = FALSE /\ failedByRuntime = FALSE /\ allowedThenFailed = FALSE
    /\ freshGateBad = FALSE /\ freshSendBad = FALSE /\ mismatched = FALSE
    /\ freshRevBad = FALSE
    /\ allowedSent = FALSE /\ allowedAfterMismatch = FALSE /\ trigRan = FALSE

\* Environment: DataStore written by another process or the UI.
StoreWrite ==
    /\ store < MaxVer /\ store' = store + 1
    /\ UNCHANGED <<seen, coll, g, b, queue, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* ---- collector (ARB:565-602), strictly sequential ----
Observe(v) ==
    /\ coll.st = "idle" /\ v <= store
    /\ IF DropGuard = "collReorder" THEN v # seen ELSE seen < v
    \* take: the collector's own check lets the value through (acceptsSettings). It asks only for the
    \* live connection, and this model has one, so it is TRUE except in "acceptByReady".
    /\ seen' = v
    /\ coll' = [st |-> "got", v |-> v, take |-> DropGuard # "acceptByReady" \/ ready]
    /\ UNCHANGED <<store, g, b, queue, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* postToOwner with the emitted value (not a fresh read). In "acceptByReady" the second read, whether
\* the connection still waits (~ready), happens here, so a value can fail both.
CollPost ==
    /\ coll.st = "got"
    /\ queue' = IF coll.take \/ ~ready
                THEN Append(queue, [kind |-> "coll", v |-> coll.v])
                ELSE queue
    /\ coll' = [st |-> "idle", v |-> 0, take |-> TRUE]
    /\ UNCHANGED <<store, seen, g, b, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* ---- refresh broadcast (ARB:1756-1785): posts a value-less trigger when ready ----
\* An app install takes the same step (packageReceiver ARB:3478-3501): it posts one owner task that
\* publishes the trigger (28d0e4ae). The code does so only when the essential apps differ from the set
\* the worker last got, so the model allows more triggers than the code does.
BPost(j) ==
    /\ ready /\ b[j] = "none"
    /\ b' = [b EXCEPT ![j] = "done"]
    /\ queue' = Append(queue, [kind |-> "trig", v |-> 0])
    /\ UNCHANGED <<store, seen, coll, g, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* ---- guardian check lifecycle ----
GStart ==
    /\ ready /\ gPhase = "none" /\ gPhase' = "checking"
    /\ UNCHANGED <<store, seen, coll, g, b, queue, rev, applied, ready, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* Timeout bounds the wait: it may end a CHECKING or OFFERED check at any time.
\* Code: the delay runs on IO (ARB:2545-2556) and then posts timeOutGuardianConfirmationIfCurrent
\* (ARB:3192) to main as one task (C1a-2b, 43fe9f69): the phase change and the result broadcast are
\* atomic, and the task re-checks that the check is still current, so the model's 'any time' covers the
\* IO-to-main gap. OFFERED is included because the coordinator times it out too
\* (GuardianApprovalCoordinator.kt:215-218). Until d24e307e the model had CHECKING only, which
\* could have hidden a violation, since a model must allow every behaviour of the code.
Timeout ==
    /\ gPhase \in {"checking", "offered"} /\ gPhase' = "timedOut"
    /\ UNCHANGED <<store, seen, coll, g, b, queue, rev, applied, ready, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* Every code caller goes through launchGuardianRuntimeRefresh (ARB:2701): check start, reopen after
\* a rejected offer, WORKER_REPLACED, evaluation-window expiry (call sites in SKILL.md). Some of them now
\* run inside the main outcome task (C1a-2c). The model allows a launch at any time while checking.
GLaunch(i) ==
    /\ g[i].st = "none" /\ ready /\ gPhase \in {"checking", "offered"}
    /\ g' = [g EXCEPT ![i].st = "launched"]
    /\ UNCHANGED <<store, seen, coll, b, queue, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* Only the vacuity variant reads the store on IO (the guardian refresh before 89bb423f).
GRead(i) ==
    /\ DropGuard = "guardPostsValue" /\ g[i].st = "launched"
    /\ g' = [g EXCEPT ![i] = [st |-> "read", v |-> store]]
    /\ UNCHANGED <<store, seen, coll, b, queue, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

GPost(i) ==
    /\ IF DropGuard = "guardPostsValue" THEN g[i].st = "read" ELSE g[i].st = "launched"
    /\ queue' = Append(queue, IF DropGuard = "guardPostsValue"
                              THEN [kind |-> "gval", v |-> g[i].v] ELSE [kind |-> "trig", v |-> 0])
    /\ g' = [g EXCEPT ![i].st = "done"]
    /\ UNCHANGED <<store, seen, coll, b, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* ---- freshness gate (GateRead ARB:2912 on IO; GateDecide = main task ARB:2913-3122, classify 2967, gate 3044, re-gate 3070, offer 3079) ----
GateRead(o) ==
    /\ o \in outs /\ o.st = "new"
    /\ outs' = (outs \ {o}) \cup {[o EXCEPT !.st = "read", !.gv = store]}
    /\ UNCHANGED <<store, seen, coll, g, b, queue, rev, applied, ready, gPhase, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

GateDecide(o) ==
    /\ o \in outs /\ o.st = "read"
    /\ outs' = outs \ {o}
    /\ LET live == gPhase \in {"checking", "offered"}
           \* GuardianOutcomeGate.SUPERSEDED: same worker, older runtime revision. The outcome ends
           \* without a trigger and without a failure; the newer publication queued a new one.
           sup == DropGuard # "noRevGate" /\ o.rev # rev
           act == live /\ ~sup
           ok == DropGuard = "noGate" \/ o.s = o.gv
       IN /\ gPhase' = IF ~act THEN gPhase
                       ELSE IF ok THEN "offered"
                       ELSE IF DropGuard = "gateFail" THEN "finished" ELSE gPhase
          /\ freshGateBad' = (freshGateBad \/ (act /\ ok /\ o.s # o.gv))
          /\ freshSendBad' = (freshSendBad \/ (act /\ ok /\ o.s # store))
          /\ freshRevBad' = (freshRevBad \/ (act /\ ok /\ o.rev # rev))
          /\ mismatched' = (mismatched \/ (act /\ ~ok))
          /\ allowedSent' = (allowedSent \/ (act /\ ok))
          /\ allowedAfterMismatch' = (allowedAfterMismatch \/ (act /\ ok /\ mismatched))
          /\ failedByRuntime' = (failedByRuntime \/ (act /\ ~ok /\ DropGuard = "gateFail"))
          /\ allowedThenFailed' = (allowedThenFailed \/
                                   (act /\ ~ok /\ DropGuard = "gateFail" /\ gPhase = "offered"))
    /\ UNCHANGED <<store, seen, coll, g, b, queue, rev, applied, ready, maxCons, regress, trigRan>>

\* ---- owner (main looper) runs one task atomically ----
\* Since 04b37c8e (FO3) applyAndSubmitRuntimePublication also posts a visible application check
\* (ARB:994). It is a later main task, and its worker request carries no publication: it changes
\* neither rev nor applied and starts no guardian evaluation, so it has no step here.
RunTask ==
    /\ queue # <<>>
    /\ LET t == Head(queue)
           val == t.kind \in {"coll", "gval"}
           newApplied == IF val THEN t.v ELSE applied
           evalNow == gPhase \in {"checking", "offered"}
                      /\ ~(t.kind = "coll" /\ DropGuard = "noEvalOnApply")
       IN /\ queue' = Tail(queue)
          /\ applied' = newApplied
          /\ rev' = rev + 1
          /\ ready' = (ready \/ val)
          /\ regress' = (regress \/ (val /\ t.v < applied))
          /\ maxCons' = IF t.kind = "coll" /\ t.v > maxCons THEN t.v ELSE maxCons
          /\ trigRan' = (trigRan \/ t.kind = "trig")
          /\ outs' = IF evalNow
                     THEN outs \cup {[s |-> newApplied, rev |-> rev + 1, st |-> "new", gv |-> 0]}
                     ELSE outs
    /\ UNCHANGED <<store, seen, coll, g, b, gPhase, failedByRuntime, allowedThenFailed,
                   freshGateBad, freshSendBad, freshRevBad, mismatched, allowedSent, allowedAfterMismatch>>

Next ==
    \/ StoreWrite
    \/ \E v \in 1..MaxVer : Observe(v)
    \/ CollPost
    \/ \E j \in Bs : BPost(j)
    \/ GStart \/ Timeout
    \/ \E i \in Gs : GLaunch(i) \/ GRead(i) \/ GPost(i)
    \/ \E o \in outs : GateRead(o) \/ GateDecide(o)
    \/ RunTask

\* ---- Properties ----
TypeOK == /\ store \in 1..MaxVer /\ applied \in 0..MaxVer
          /\ gPhase \in {"none", "checking", "offered", "finished", "timedOut"}

Quiescent ==
    /\ ready /\ queue = <<>> /\ coll.st = "idle" /\ seen = store
    /\ \A j \in Bs : b[j] \in {"none", "done"}
    /\ \A i \in Gs : g[i].st \in {"none", "done"}

\* Strict: the applied value never drops below a value the owner took from the collector.
NoLostUpdate == applied >= maxCons
\* Strict: the owner never applies an older value than the one it has applied.
NoRegress == ~regress
\* Observable: Quiescent (collector caught up, nothing in flight) means applied = store.
SettingsConverge == Quiescent => applied = store
\* Observable: a check never ends FAILED because of settings or revision handling.
NoRuntimeRefusalFail == ~failedByRuntime
NoAllowedThenFailed == ~allowedThenFailed
\* Observable: every ALLOWED was sent for an outcome whose settings equal the store value read by
\* the gate (ARB:2912 read, SETTINGS_DIFFER at ARB:3282).
AllowedFresh == ~freshGateBad
\* Stronger, expected violated: equals the store at the send instant (read-then-send window).
AllowedFreshAtSend == ~freshSendBad
\* Observable: every ALLOWED was sent for an outcome of the latest runtime revision.
AllowedCurrentRevision == ~freshRevBad
\* Observable: after all refreshes are done and nothing is in flight, a CHECKING check has
\* either been offered ALLOWED or the wait is only bounded by the timeout (never a stuck gate).
\* Stated as: no state is quiescent, with a processed trigger and no pending gate, while CHECKING.
NoStuckCheck ==
    ~(gPhase = "checking" /\ Quiescent /\ outs = {} /\ trigRan
      /\ \E i \in Gs : g[i].st = "done")

\* Reachability witnesses (expected violated).
WitnessAllowed == ~allowedSent
WitnessMismatch == ~mismatched
WitnessAllowedAfterMismatch == ~allowedAfterMismatch
WitnessTimeout == gPhase # "timedOut"
WitnessTimeoutAfterMismatch == ~(gPhase = "timedOut" /\ mismatched)
WitnessConverged == ~(Quiescent /\ applied = store /\ store = MaxVer)
====
