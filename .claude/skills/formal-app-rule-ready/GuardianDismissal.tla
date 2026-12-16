---- MODULE GuardianDismissal ----
\* Guardian auto-dismiss freshness (ticket R1, .scratch/architecture-test-cleanup/issues/R1-*.md).
\* One connection, steady state: the connection is ready (ARB isReadyForChecks assumed TRUE), a
\* guardian screen is OPEN (owner exists, ARB:3037-3046) and its confirmation is CHECKING or has
\* timed out. ARB and SDW line numbers = d24e307e. DS: and BootReceiver: line numbers are f461393e: 40912b72 removed those broadcasts, so they describe only the PairBcast=TRUE rows (Current, cur-*). Config B is publishGuardianDismissal + guardianDismissalIntent (ba355401). ARB = blockers/AppRuleBlocker.kt, SDW =
\* domain/apprules/SerializedDecisionWorker.kt, DS = utils/DataStore.kt.
\*
\* Question: can the service send the auto-dismiss broadcast (ARB:3077) for an evaluation that ran
\* on settings OLDER than a stricter value already written to the store?
\*
\* Each action below is one atomic code step. The environment writes the store (StoreWrite).
\* "Version" = settings version (1..MaxVer). Every evaluation is treated as ALLOWED (worst case:
\* the old rules allowed the dismissal, the question is only which settings were evaluated).
\*
\* ASSUMPTIONS (not checked here)
\*  - The evaluation window check (GuardianApprovalEvaluationWindow, ARB:3108-3123) is treated
\*    as always current. When it is not, the code only reschedules a wake and sends nothing.
\*  - The collector never delivers an older store version after a newer one and may skip
\*    versions (same assumption as SettingsOwner). refreshMutex (ARB:282) only orders
\*    posts that this model already lets interleave in every order.
\*  - The worker accepts a runtime publication when it is processed (SDW:1373-1380, revisions only
\*    grow here) and then evaluates dismissals on that accepted runtime (SDW:796-800). Both come
\*    through the same FIFO channel `requests` (SDW:346, :446 submit, :477 submitGuardianWork, loop
\*    :399), so a publication submitted before a dismissal request is accepted first.
\*  - Screen state: open until the dismissal is sent (one send per run, the first one decides).
\*  - Initial state is a settled connection: store = applied = worker accepted = 1.
\*
\* Ghost for the cause-time property: every value-less cause records the store version at the
\* instant it originated (`cs`): broadcast sent, usage reset broadcast sent, wake fired,
\* guardian refresh launched. A request enqueued because of that cause carries `cs`. Requests
\* caused by a collector value carry cs = 0 (outside the cause-time property).
\*
\* Properties
\*  DismissFreshAtSend (strict, like AllowedFreshAtSend): at the send instant the evaluated
\*     version equals the store version. Expected violated in EVERY config because of collector
\*     lag (store written, collector has not delivered yet) and the read-then-send window.
\*  DismissFreshAtCause: when the dismissal is sent for a request whose value-less cause saw
\*     store version cs, the evaluated version is >= cs. Value-less causes are the R1 class:
\*     a trigger republishes OLD settings after the store was written. Collector-caused
\*     requests are not covered (cs = 0), so a config with no value-less triggers satisfies it
\*     vacuously. A witness row shows a send is reachable there.
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS MaxVer,
          PairBcast,   \* TRUE: each store write is followed by a refresh broadcast
                       \*      (DS:381 updateAppRuleSnapshot, DS:1044, DS:1272, BootReceiver:138)
          Bs,          \* ids of write-paired broadcasts (one per possible write)
          Us,          \* ids of usage-reset refresh broadcasts (ARB:1630, AppUsageTracker:442)
          Ws,          \* ids of dismissal wakes (ARB:2367, 2369, 2638, 3883)
          Gs,          \* ids of guardian refreshes (refreshRuntimeForGuardianCheck ARB:3012-3035)
          StoreCheck,  \* TRUE: config B, dismissal reads the store then compares (ARB:3070 readCurrent, 3134 settingsMatchRuntimeLocked in
                       \*       guardianDismissalIntent; the ALLOWED gate analogue is ARB:3199 read, 3295-3360 handler, 3678-3709); FALSE: the code before ba355401 (config B is HEAD)
          DropGuard    \* "none"
                       \* "noRevCheck"  drop ARB:3101 (outcome.runtimeRevision == latest)

VARIABLES store, seen, coll, wp, bc, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
          sent, badStrict, badCause, misDropped, trigOk

vars == <<store, seen, coll, wp, bc, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
          sent, badStrict, badCause, misDropped, trigOk>>

Settled == [s |-> 1, rev |-> 1, cs |-> 0]

Init ==
    /\ store = 1 /\ seen = 1
    /\ coll = [st |-> "idle", v |-> 0]
    /\ wp = 0
    /\ bc = [j \in Bs \cup Us |-> [st |-> "none", cs |-> 0]]
    /\ wk = [k \in Ws |-> "none"]
    /\ gr = [i \in Gs |-> [st |-> "none", cs |-> 0]]
    /\ phase = "checking" /\ scr = "open"
    /\ queue = <<>> /\ wq = <<>>
    /\ ap = Settled /\ wacc = Settled
    /\ rd = {}
    /\ sent = FALSE /\ badStrict = FALSE /\ badCause = FALSE
    /\ misDropped = FALSE /\ trigOk = FALSE

\* Everything except the listed variables stays.

\* ---- environment: stricter write to the DataStore ----
\* DS:375-381 (updateAppRuleSnapshot -> updateGated), DS:1044, DS:1272, BootReceiver:138 write,
\* then send the refresh broadcast in a SEPARATE step (WriteSend), same function.
StoreWrite ==
    /\ store < MaxVer /\ store' = store + 1
    /\ wp' = IF PairBcast THEN wp + 1 ELSE wp
    /\ UNCHANGED <<seen, coll, bc, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* DS:381 / :1044 / :1272 / BootReceiver:138-139 sendAppRuleRefreshBroadcast.
WriteSend ==
    /\ wp > 0
    /\ \E j \in Bs : /\ bc[j].st = "none"
                     /\ bc' = [bc EXCEPT ![j] = [st |-> "sent", cs |-> store]]
    /\ wp' = wp - 1
    /\ UNCHANGED <<store, seen, coll, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* Usage reset refresh broadcast (ARB:1630 publishBroadcast, AppUsageTracker:442): Room only,
\* no store write, so it is never paired with one.
USend(j) ==
    /\ bc[j].st = "none"
    /\ bc' = [bc EXCEPT ![j] = [st |-> "sent", cs |-> store]]
    /\ UNCHANGED <<store, seen, coll, wp, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* ARB:2121-2126 refreshReceiver.onReceive: ready check, scope.launch.
BRecv(j) ==
    /\ bc[j].st = "sent"
    /\ bc' = [bc EXCEPT ![j].st = "recv"]
    /\ UNCHANGED <<store, seen, coll, wp, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* ARB:2132-2139 refreshMutex.withLock { refreshPackageScope; postToOwner(publishRefreshTrigger) }.
BPost(j) ==
    /\ bc[j].st = "recv"
    /\ bc' = [bc EXCEPT ![j].st = "done"]
    /\ queue' = Append(queue, [k |-> "trig", v |-> 0, cs |-> bc[j].cs, o |-> Settled])
    /\ UNCHANGED <<store, seen, coll, wp, wk, gr, phase, scr, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* ---- collector (ARB:748-779; post under refreshMutex ARB:760-761), strictly sequential ----
Observe(v) ==
    /\ coll.st = "idle" /\ v <= store /\ seen < v
    /\ seen' = v /\ coll' = [st |-> "got", v |-> v]
    /\ UNCHANGED <<store, wp, bc, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

CollPost ==
    /\ coll.st = "got"
    /\ queue' = Append(queue, [k |-> "coll", v |-> coll.v, cs |-> 0, o |-> Settled])
    /\ coll' = [st |-> "idle", v |-> 0]
    /\ UNCHANGED <<store, seen, wp, bc, wk, gr, phase, scr, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* ---- dismissal wake: ARB:2367-2369 (also 2638, 3883) -> enqueueGuardianDismissalCheck
\* (ARB:3037-3050): needs an owner, no new runtime revision, worker request carries the cause.
Wake(k) ==
    /\ wk[k] = "none" /\ scr = "open"
    /\ wk' = [wk EXCEPT ![k] = "done"]
    /\ wq' = Append(wq, [k |-> "dis", r |-> Settled, cs |-> store])
    /\ UNCHANGED <<store, seen, coll, wp, bc, gr, phase, scr, queue, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* ---- guardian refresh (ARB:3012-3035): launched while the check is CHECKING, then posts a
\* value-less trigger under refreshMutex (ARB:3019-3022), possibly after the timeout.
GLaunch(i) ==
    /\ gr[i].st = "none" /\ phase = "checking"
    /\ gr' = [gr EXCEPT ![i] = [st |-> "launched", cs |-> store]]
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

GPost(i) ==
    /\ gr[i].st = "launched"
    /\ gr' = [gr EXCEPT ![i].st = "done"]
    /\ queue' = Append(queue, [k |-> "trig", v |-> 0, cs |-> gr[i].cs, o |-> Settled])
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, phase, scr, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* GuardianApprovalCoordinator.timeOutConfirmation (GuardianApprovalCoordinator.kt:195-196), run as the
\* main task timeOutGuardianConfirmationIfCurrent (ARB:3584) that the IO delay posts (ARB:2843, C1a-2b).
Timeout ==
    /\ phase = "checking" /\ phase' = "timedOut"
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* Checks that ARB:3100-3104 and 3130-3133 do at send time (guardianDismissalIntent) (all inside one runtimeLock block).
\* The evaluation window (3108-3123) is assumed current.
PassChecks(o) ==
    /\ (DropGuard = "noRevCheck" \/ o.rev = ap.rev)        \* ARB:3101
    /\ scr = "open"                                         \* ARB:3102-3104 owner match
    /\ phase # "checking"                                   \* ARB:3130-3133 (null phase passes)

\* The send itself (ARB:3077 service.sendBroadcast). Records the ghost verdicts.
DoSend(o) ==
    /\ sent' = TRUE /\ scr' = "closed"
    /\ badStrict' = (badStrict \/ o.s # store)
    /\ badCause' = (badCause \/ o.s < o.cs)
    /\ trigOk' = (trigOk \/ (o.cs > 0 /\ o.s >= o.cs))

\* ---- owner (main looper): one posted task = one atomic step, FIFO (ARB:1015 postToOwner) ----
\* Since 04b37c8e (FO3) applyAndSubmitRuntimePublication also posts a visible application check
\* (ARB:1166) as a later main task. Its worker request carries no publication, so it changes
\* neither ap nor wacc. It can only lead to a dismissal through the rest wake (ARB:2367) = Wake.
RunTask ==
    /\ queue # <<>>
    /\ LET t == Head(queue) IN
       /\ queue' = Tail(queue)
       /\ IF t.k \in {"coll", "trig"}
          THEN \* applyAndSubmitRuntimePublication ARB:1141-1173 (trigger: publishTriggerPublication
               \* ARB:1190-1197 republishes appliedSettings). Revision+1 ARB:1148, submit ARB:1158,
               \* enqueueGuardianDismissalCheck ARB:1164.
               LET r == [s |-> IF t.k = "coll" THEN t.v ELSE ap.s, rev |-> ap.rev + 1, cs |-> t.cs]
               IN /\ ap' = r
                  /\ wq' = IF scr = "open"
                           THEN wq \o <<[k |-> "pub", r |-> r, cs |-> 0],
                                        [k |-> "dis", r |-> Settled, cs |-> t.cs]>>
                           ELSE Append(wq, [k |-> "pub", r |-> r, cs |-> 0])
                  /\ UNCHANGED <<rd, sent, badStrict, badCause, trigOk, scr>>
          ELSE \* t.k = "dout": publishGuardianDismissal ARB:3063-3146 (called at ARB:1047).
               /\ UNCHANGED <<ap, wq>>
               /\ IF StoreCheck
                  THEN \* Config B: pre-checks, then read the store off main (ARB:3067 first pass, readCurrent ARB:3070; like the ARB:3199 read of the ALLOWED gate).
                       /\ IF PassChecks(t.o)
                          THEN rd' = rd \cup {[o |-> t.o, st |-> "new", gv |-> 0]}
                          ELSE rd' = rd
                       /\ UNCHANGED <<sent, badStrict, badCause, trigOk, scr>>
                  ELSE \* Code before ba355401: checks then send in the same task.
                       /\ rd' = rd
                       /\ IF PassChecks(t.o)
                          THEN DoSend(t.o)
                          ELSE UNCHANGED <<sent, badStrict, badCause, trigOk, scr>>
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, phase, wacc, misDropped>>

\* ---- worker (SDW:399-414 loop, one work item per step) ----
WorkerStep ==
    /\ wq # <<>>
    /\ LET w == Head(wq) IN
       /\ wq' = Tail(wq)
       /\ IF w.k = "pub"
          THEN \* acceptRuntimePublication SDW:1373-1380
               /\ wacc' = IF w.r.rev > wacc.rev THEN w.r ELSE wacc
               /\ UNCHANGED queue
          ELSE \* processGuardianDismissal SDW:796-835: evaluates on currentAcceptedRuntime (SDW:800),
               \* publishes GuardianDismissalReady with accepted.runtimeRevision (SDW:834).
               /\ queue' = Append(queue, [k |-> "dout", v |-> 0, cs |-> w.cs,
                                          o |-> [s |-> wacc.s, rev |-> wacc.rev, cs |-> w.cs]])
               /\ UNCHANGED wacc
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, phase, scr, ap, rd,
                   sent, badStrict, badCause, misDropped, trigOk>>

\* ---- Config B only: read the store on IO, then decide under runtimeLock ----
\* ARB:3070 (readCurrent, suspend, AppRuleDeps.kt:38,54) then the second guardianDismissalIntent pass
\* (ARB:3071-3076, compare at 3134, analogue of classify ARB:3678-3709) compares the read settings with the runtime. Two separate steps: the store can change in between.
DRead(r) ==
    /\ r \in rd /\ r.st = "new"
    /\ rd' = (rd \ {r}) \cup {[r EXCEPT !.st = "read", !.gv = store]}
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, phase, scr, queue, wq, ap, wacc,
                   sent, badStrict, badCause, misDropped, trigOk>>

DDecide(r) ==
    /\ r \in rd /\ r.st = "read"
    /\ rd' = rd \ {r}
    /\ IF PassChecks(r.o) /\ r.gv = ap.s       \* settingsMatchRuntimeLocked ARB:3134 (def 3695-3709)
       THEN DoSend(r.o) /\ UNCHANGED misDropped
       ELSE /\ misDropped' = (misDropped \/ (PassChecks(r.o) /\ r.gv # ap.s))
            /\ UNCHANGED <<sent, badStrict, badCause, trigOk, scr>>
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, phase, queue, wq, ap, wacc>>

Next ==
    \/ StoreWrite \/ WriteSend
    \/ \E j \in Us : USend(j)
    \/ \E j \in Bs \cup Us : BRecv(j) \/ BPost(j)
    \/ \E v \in 1..MaxVer : Observe(v)
    \/ CollPost
    \/ \E k \in Ws : Wake(k)
    \/ \E i \in Gs : GLaunch(i) \/ GPost(i)
    \/ Timeout
    \/ RunTask \/ WorkerStep
    \/ \E r \in rd : DRead(r) \/ DDecide(r)

\* ---- Properties ----
TypeOK == /\ store \in 1..MaxVer /\ ap.s \in 1..MaxVer /\ wacc.s \in 1..MaxVer

DismissFreshAtSend == ~badStrict
DismissFreshAtCause == ~badCause

\* Reachability witnesses (expected violated: the event is reachable).
WitnessSent == ~sent
WitnessMisDropped == ~misDropped      \* B: the store check dropped a dismissal on mismatch
WitnessTrigSendOk == ~trigOk          \* a dismissal for a trigger cause still sends when fresh
====
