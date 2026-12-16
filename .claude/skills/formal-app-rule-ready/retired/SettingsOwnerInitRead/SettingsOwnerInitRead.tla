---- MODULE SettingsOwnerInitRead ----
\* RETIRED. SC2 removed the separate initial settings read from AppRuleBlocker (readInitial,
\* postToOwner "initial settings"), so the InitRead=TRUE rows describe code that no longer exists.
\* The live model is SettingsOwner.tla one directory level up from retired/ (the InitRead=FALSE
\* rows, same verdicts). Every ARB line number below refers to commit 87850621 and is NOT
\* remapped. Run it from this directory: java -cp tla2tools.jar tlc2.TLC -workers 1
\* -config cfg/SettingsOwnerInitRead-<label>.cfg SettingsOwnerInitRead.tla (labels are in
\* checks-SettingsOwnerInitRead.tsv; results/ holds the last run).
\* Design (a): main owns app-rule enforcement state, settings VALUES reach it only from the
\* settings collector. This is the code since 508928c1..5a68144b (checked at 87850621, one
\* connection only). Before 508928c1 it was a target design; the old code reserved revisions off
\* main and the refresh paths read the store themselves. ARB = AppRuleBlocker.kt at 87850621.
\*
\* Messages to the owner (main looper, one task = one atomic step, FIFO):
\*   coll v  : settings value from the collector (ARB:770-802). Owner applies it, revision+1
\*             (applyAndSubmitRuntimePublication ARB:1179, latestRuntimeRevision+1, ARB:1186).
\*   trig    : value-less "re-evaluate with the applied settings" (refresh broadcast ARB:2158-2185,
\*             guardian refresh ARB:3052-3076, both -> publishTriggerPublication ARB:1228, which
\*             republishes appliedSettings ARB:1231). Owner revision+1, applied unchanged.
\*   (DropGuard "guardPostsValue" only) gval v : guardian reads the store on IO and posts the value.
\*             That is the guardian refresh before 89bb423f (removed code, kept as a vacuity variant).
\* No off-main reservation and no `<=` rejection of settings: revision is a counter the owner bumps.
\*
\* Guardian check (GuardianApprovalCoordinator): CHECKING -> ALLOWED (offered) / TIMED_OUT / FAILED.
\* Every owner task while the check is CHECKING or ALLOWED produces an outcome whose settings are
\* the owner's applied settings. Freshness gate (ARB:3339-3351 handler, classifyGuardianOutcomeLocked ARB:3677-3691):
\* before ALLOWED the handler reads the store on IO (GateRead) and compares with the outcome's
\* settings (GateDecide). Mismatch: no publish of the read value, no failure; the check keeps
\* waiting for the collector's value, which re-evaluates. Timeout may end the wait at any time.
\* Gate order in the code: CHECK_NOT_CURRENT, WORKER_REPLACED, SUPERSEDED, SETTINGS_DIFFER, MATCH.
\* SUPERSEDED (outcome.acceptedRuntimeRevision != latestRuntimeRevision, ARB:3688) ends the outcome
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
\* COPY of SettingsOwner.tla (the original is not changed) plus the initial read (unchanged by 2d8ff508..f461393e):
\*   InitRead  : off main, enabled only while ~ready (ARB:806 readInitial). Reads the store.
\*   InitPost  : posts the read value to main (postToOwner "initial settings", ARB:807).
\*   RunTask init: applyFirstSettings (ARB:833-873) applies it only while the connection is not
\*               ready (guard awaitingSettingsGeneration, ARB:838-841). Later it is dropped.
\* InitRead = FALSE gives the same verdicts as SettingsOwner.tla; the state count differs because GateDecide
\* also has the SUPERSEDED branch.
\* DropGuard "initNoGuard": main applies an init value even after ready (broken variant).
\* Note: the initial read may carry a NEWER value than a collector value that was observed
\* earlier and is still waiting to be posted. NoRegress can fail in the design variant for that
\* reason; it is reported as found, not fixed in the model.
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS InitRead,  \* TRUE: model the initial read (ARB:806)
          MaxVer,     \* settings versions 1..MaxVer, init store = 1
          Bs,         \* ids of refresh broadcasts (value-less triggers)
          Gs,         \* ids of guardian refreshes (value-less triggers)
          DropGuard   \* "none"
                      \* "noGate"          drop the freshness gate
                      \* "gateFail"        mismatch fails the check instead of waiting
                      \* "guardPostsValue" guardian posts its IO-read value
                      \* "collReorder"     collector may deliver an older version after a newer one
                      \* "noEvalOnApply"   applying a collector value does not re-evaluate
                      \* "noRevGate"       drop the SUPERSEDED check (outcome of an older revision)

VARIABLES store, seen, coll, g, b, queue, rev, applied, ready, gPhase, outs,
          maxCons, regress, failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad,
          mismatched, allowedSent, allowedAfterMismatch, trigRan, ir, irv

vars == <<store, seen, coll, g, b, queue, rev, applied, ready, gPhase, outs,
          maxCons, regress, failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad,
          mismatched, allowedSent, allowedAfterMismatch, trigRan, ir, irv>>

Init ==
    /\ store = 1 /\ seen = 0
    /\ coll = [st |-> "idle", v |-> 0]
    /\ g = [i \in Gs |-> [st |-> "none", v |-> 0]]
    /\ b = [j \in Bs |-> "none"]
    /\ queue = <<>> /\ rev = 0 /\ applied = 0 /\ ready = FALSE
    /\ gPhase = "none" /\ outs = {}
    /\ maxCons = 0 /\ regress = FALSE /\ failedByRuntime = FALSE /\ allowedThenFailed = FALSE
    /\ freshGateBad = FALSE /\ freshSendBad = FALSE /\ mismatched = FALSE
    /\ freshRevBad = FALSE
    /\ allowedSent = FALSE /\ allowedAfterMismatch = FALSE /\ trigRan = FALSE
    /\ ir = "none" /\ irv = 0

\* Environment: DataStore written by another process or the UI.
StoreWrite ==
    /\ store < MaxVer /\ store' = store + 1
    /\ UNCHANGED <<ir, irv, seen, coll, g, b, queue, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* ---- collector (ARB:770-802), strictly sequential ----
Observe(v) ==
    /\ coll.st = "idle" /\ v <= store
    /\ IF DropGuard = "collReorder" THEN v # seen ELSE seen < v
    /\ seen' = v /\ coll' = [st |-> "got", v |-> v]
    /\ UNCHANGED <<ir, irv, store, g, b, queue, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* postToOwner with the emitted value (not a fresh read).
CollPost ==
    /\ coll.st = "got"
    /\ queue' = Append(queue, [kind |-> "coll", v |-> coll.v])
    /\ coll' = [st |-> "idle", v |-> 0]
    /\ UNCHANGED <<ir, irv, store, seen, g, b, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* ---- refresh broadcast (ARB:2158-2185): posts a value-less trigger when ready ----
BPost(j) ==
    /\ ready /\ b[j] = "none"
    /\ b' = [b EXCEPT ![j] = "done"]
    /\ queue' = Append(queue, [kind |-> "trig", v |-> 0])
    /\ UNCHANGED <<ir, irv, store, seen, coll, g, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* ---- guardian check lifecycle ----
GStart ==
    /\ ready /\ gPhase = "none" /\ gPhase' = "checking"
    /\ UNCHANGED <<ir, irv, store, seen, coll, g, b, queue, rev, applied, ready, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* Timeout bounds the wait: it may end a CHECKING check at any time (not after ALLOWED).
Timeout ==
    /\ gPhase = "checking" /\ gPhase' = "timedOut"
    /\ UNCHANGED <<ir, irv, store, seen, coll, g, b, queue, rev, applied, ready, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

GLaunch(i) ==
    /\ g[i].st = "none" /\ ready /\ gPhase \in {"checking", "offered"}
    /\ g' = [g EXCEPT ![i].st = "launched"]
    /\ UNCHANGED <<ir, irv, store, seen, coll, b, queue, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* Only the vacuity variant reads the store on IO (the guardian refresh before 89bb423f).
GRead(i) ==
    /\ DropGuard = "guardPostsValue" /\ g[i].st = "launched"
    /\ g' = [g EXCEPT ![i] = [st |-> "read", v |-> store]]
    /\ UNCHANGED <<ir, irv, store, seen, coll, b, queue, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

GPost(i) ==
    /\ IF DropGuard = "guardPostsValue" THEN g[i].st = "read" ELSE g[i].st = "launched"
    /\ queue' = Append(queue, IF DropGuard = "guardPostsValue"
                              THEN [kind |-> "gval", v |-> g[i].v] ELSE [kind |-> "trig", v |-> 0])
    /\ g' = [g EXCEPT ![i].st = "done"]
    /\ UNCHANGED <<ir, irv, store, seen, coll, b, rev, applied, ready, gPhase, outs, maxCons, regress,
                   failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad, mismatched,
                   allowedSent, allowedAfterMismatch, trigRan>>

\* ---- freshness gate (ARB:3339-3351, 3477-3486) ----
GateRead(o) ==
    /\ o \in outs /\ o.st = "new"
    /\ outs' = (outs \ {o}) \cup {[o EXCEPT !.st = "read", !.gv = store]}
    /\ UNCHANGED <<ir, irv, store, seen, coll, g, b, queue, rev, applied, ready, gPhase, maxCons, regress,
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
    /\ UNCHANGED <<ir, irv, store, seen, coll, g, b, queue, rev, applied, ready, maxCons, regress, trigRan>>

\* ---- owner (main looper) runs one task atomically ----
\* Since 04b37c8e (FO3) applyAndSubmitRuntimePublication also posts a visible application check
\* (ARB:1204). It is a later main task, and its worker request carries no publication: it changes
\* neither rev nor applied and starts no guardian evaluation, so it has no step here.
RunTask ==
    /\ queue # <<>>
    /\ LET t == Head(queue)
           dropped == t.kind = "init" /\ ready /\ DropGuard # "initNoGuard"
           val == t.kind \in {"coll", "gval", "init"} /\ ~dropped
           newApplied == IF val THEN t.v ELSE applied
           evalNow == ~dropped /\ gPhase \in {"checking", "offered"}
                      /\ ~(t.kind = "coll" /\ DropGuard = "noEvalOnApply")
       IN /\ queue' = Tail(queue)
          /\ applied' = newApplied
          /\ rev' = IF dropped THEN rev ELSE rev + 1
          /\ ready' = (ready \/ val)
          /\ regress' = (regress \/ (val /\ t.v < applied))
          /\ maxCons' = IF t.kind = "coll" /\ t.v > maxCons THEN t.v ELSE maxCons
          /\ trigRan' = (trigRan \/ t.kind = "trig")
          /\ outs' = IF evalNow
                     THEN outs \cup {[s |-> newApplied, rev |-> rev + 1, st |-> "new", gv |-> 0]}
                     ELSE outs
    /\ UNCHANGED <<store, seen, coll, g, b, gPhase, failedByRuntime, allowedThenFailed,
                   freshGateBad, freshSendBad, freshRevBad, mismatched, allowedSent, allowedAfterMismatch,
                   ir, irv>>

\* ---- initial read (ARB:806), only before ready ----
IRead ==
    /\ InitRead /\ ~ready /\ ir = "none"
    /\ ir' = "read" /\ irv' = store
    /\ UNCHANGED <<store, seen, coll, g, b, queue, rev, applied, ready, gPhase, outs, maxCons,
                   regress, failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad,
                   mismatched, allowedSent, allowedAfterMismatch, trigRan>>

IPost ==
    /\ ir = "read"
    /\ queue' = Append(queue, [kind |-> "init", v |-> irv]) /\ ir' = "posted"
    /\ UNCHANGED <<store, seen, coll, g, b, rev, applied, ready, gPhase, outs, maxCons,
                   regress, failedByRuntime, allowedThenFailed, freshGateBad, freshSendBad, freshRevBad,
                   mismatched, allowedSent, allowedAfterMismatch, trigRan, irv>>

Next ==
    \/ StoreWrite
    \/ \E v \in 1..MaxVer : Observe(v)
    \/ CollPost
    \/ \E j \in Bs : BPost(j)
    \/ GStart \/ Timeout
    \/ \E i \in Gs : GLaunch(i) \/ GRead(i) \/ GPost(i)
    \/ \E o \in outs : GateRead(o) \/ GateDecide(o)
    \/ RunTask
    \/ IRead \/ IPost

\* ---- Properties ----
TypeOK == /\ store \in 1..MaxVer /\ applied \in 0..MaxVer
          /\ gPhase \in {"none", "checking", "offered", "finished", "timedOut"}

Quiescent ==
    /\ ready /\ queue = <<>> /\ coll.st = "idle" /\ seen = store
    /\ ir # "read"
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
\* the gate (ARB:3339 read, SETTINGS_DIFFER at ARB:3689).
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
WitnessInitPosted == ir # "posted"
WitnessConverged == ~(Quiescent /\ applied = store /\ store = MaxVer)
====
