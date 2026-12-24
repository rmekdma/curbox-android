---- MODULE GuardianDismissal ----
\* Guardian auto-dismiss freshness (ticket R1, .scratch/architecture-test-cleanup/issues/R1-*.md).
\* One connection, steady state: the connection is ready (ARB isReadyForChecks assumed TRUE), a
\* guardian screen is OPEN (owner exists, ARB:2748-2757) and its confirmation is CHECKING or has
\* timed out. ARB and SDW line numbers = the sync commit in SKILL.md (c1b-c..e removed runtimeLock, decisionWorkerLock, wakeSchedulerLock and the coordinator lock; no step changed). DS: and BootReceiver: line numbers are f461393e: 40912b72 removed those broadcasts, so they describe only the PairBcast=TRUE rows (Current, cur-*). Config B is publishGuardianDismissal + guardianDismissalIntent (ba355401). ARB = blockers/AppRuleBlocker.kt, SDW =
\* domain/apprules/SerializedDecisionWorker.kt, DS = utils/DataStore.kt.
\*
\* Question: can the service send the auto-dismiss broadcast (ARB:2792) for an evaluation that ran
\* on settings OLDER than a stricter value already written to the store?
\*
\* Each action below is one atomic code step. The environment writes the store (StoreWrite).
\* "Version" = settings version (1..MaxVer). Every evaluation is treated as ALLOWED (worst case:
\* the old rules allowed the dismissal, the question is only which settings were evaluated).
\*
\* ASSUMPTIONS (not checked here)
\*  - The evaluation window check (GuardianApprovalEvaluationWindow, ARB:2825-2841) is treated
\*    as always current. When it is not, the code only reschedules a wake and sends nothing.
\*  - The collector never delivers an older store version after a newer one and may skip
\*    versions (same assumption as SettingsOwner). refreshLane (ARB:229) only orders
\*    posts that this model already lets interleave in every order.
\*  - The worker accepts a runtime publication when it is processed (SDW:1476-1483, revisions only
\*    grow here) and then evaluates dismissals on that accepted runtime (SDW:853-857). Both come
\*    through the same FIFO channel `requests` (SDW:357, :461 submit, :492 submitGuardianWork, loop
\*    :414), so a publication submitted before a dismissal request is accepted first.
\*  - Screen state: open until the dismissal is sent (one send per run, the first one decides).
\*  - Initial state is a settled connection: store = applied = worker accepted = 1.
\*
\* STATE REDUCTIONS (2026-12-24). They drop orders that cannot change a verdict. They are argued here
\* and compared with the model before them (SKILL.md memo), not proven.
\*  - One dismissal request is followed (`chosen`). A request that is not sent only writes `rd` and
\*    `misDropped`, a wake writes nothing but its own request, and the first send closes the
\*    screen. So a run that breaks a property still breaks it with every other request left out.
\*  - The run stops when the followed request is gone (`Pending`) or the screen closed: no ghost can
\*    change after that. With SplitSend a send that was already decided still runs after the
\*    screen closed, so there the run goes on.
\*  - Receiving a broadcast is not a step of its own. It wrote only bc[j].st, which only BPost(j) reads.
\*  - Value-less broadcasts are sent in id order. The ids are interchangeable.
\*  - `cs` is cleared where nothing reads it again (`ap`, `wacc`, a finished `bc` or `gr`).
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
\*  DismissCurrentAtSend (c1b-a): at the send instant the runtime revision the evaluation ran
\*     on equals the revision main has applied (`latestRuntimeRevision`). The promise comes from
\*     two lines that run in ONE owner task: `outcome.runtimeRevision != latestRuntimeRevision`
\*     (ARB:2818, inside guardianDismissalIntent) and the `service.sendBroadcast(dismissal)` right
\*     after it (ARB:2792), both inside `postToOwner("guardian dismissal")` (ARB:2785, e0f48565).
\*     Main is the only writer of the revision (ARB:3663 inside applySettingsSnapshot, called by
\*     applyAndSubmitRuntimePublication; ARB:981 takes latest+1 in the same task; ARB:800 is
\*     createDecisionWorker in applyFirstSettings, before ready), so no apply can run between the
\*     check and the send. Since c1b-e there is no runtimeLock; the one task is the whole guarantee. Before e0f48565 the check ran on IO and the send
\*     was a second step with no recheck (`d24e307e` ARB:3071-3077); SplitSend=TRUE draws that
\*     shape. The property is checked on the send, not the check, so it needs no model of the
\*     lock itself.
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS MaxVer,
          PairBcast,   \* TRUE: each store write is followed by a refresh broadcast
                       \*      (DS:381 updateAppRuleSnapshot, DS:1044, DS:1272, BootReceiver:138)
          Bs,          \* ids of write-paired broadcasts (one per possible write)
          Us,          \* ids of triggers with no store write: usage reset (ARB:1389, AppUsageTracker:432), app install (ARB:3485)
          Ws,          \* ids of dismissal wakes (ARB:1996, 1998, 2295, 3482)
          Gs,          \* ids of guardian refreshes (refreshRuntimeForGuardianCheck ARB:2723-2746)
          StoreCheck,  \* TRUE: config B, dismissal reads the store then compares (ARB:2782 readCurrent, 2851 settingsMatchRuntime in
                       \*       guardianDismissalIntent; the ALLOWED gate analogue is ARB:2919 read, 2955-3020 handler, 3264-3307); FALSE: the code before ba355401 (config B is HEAD)
          SplitSend,   \* TRUE: the code before e0f48565 (config B only): the second pass (`d24e307e`
                       \*       line 3071-3076, check under runtimeLock on IO) and the send (`d24e307e`
                       \*       line 3077) are two steps and the send rechecks nothing.
                       \*       FALSE: the code now, one owner task (ARB:2785-2793).
          DropGuard    \* "none"
                       \* "noRevCheck"  drop ARB:2818 (outcome.runtimeRevision == latest)

ASSUME SplitSend \in BOOLEAN /\ (SplitSend => StoreCheck)

VARIABLES store, seen, coll, wp, bc, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
          sent, badStrict, badCause, badCur, misDropped, trigOk, chosen

vars == <<store, seen, coll, wp, bc, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
          sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

Settled == [s |-> 1, rev |-> 1]
NoOut == [s |-> 0, rev |-> 0, cs |-> 0]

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
    /\ sent = FALSE /\ badStrict = FALSE /\ badCause = FALSE /\ badCur = FALSE
    /\ misDropped = FALSE /\ trigOk = FALSE /\ chosen = FALSE

\* Something can still change a property: the followed dismissal is not chosen yet or still on its way.
Pending == \/ ~chosen \/ rd # {}
           \/ \E n \in 1..Len(wq) : wq[n].k = "dis"
           \/ \E n \in 1..Len(queue) : queue[n].k = "dout"
Live == Pending /\ (scr = "open" \/ SplitSend)

\* ---- environment: stricter write to the DataStore ----
\* DS:375-381 (updateAppRuleSnapshot -> updateGated), DS:1044, DS:1272, BootReceiver:138 write,
\* then send the refresh broadcast in a SEPARATE step (WriteSend), same function.
StoreWrite ==
    /\ Live
    /\ store < MaxVer /\ store' = store + 1
    /\ wp' = IF PairBcast THEN wp + 1 ELSE wp
    /\ UNCHANGED <<seen, coll, bc, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

\* DS:381 / :1044 / :1272 / BootReceiver:138-139 sendAppRuleRefreshBroadcast.
WriteSend ==
    /\ Live
    /\ wp > 0
    /\ \E j \in Bs : /\ bc[j].st = "none"
                     /\ bc' = [bc EXCEPT ![j] = [st |-> "sent", cs |-> store]]
    /\ wp' = wp - 1
    /\ UNCHANGED <<store, seen, coll, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

\* An app install (packageReceiver ARB:3485-3508, 28d0e4ae) takes the same three steps: received,
\* packages read on refreshLane, one owner task that publishes the trigger. The code publishes only
\* when the essential apps differ from the set the worker last got; the model always may.
\* Usage reset refresh broadcast (ARB:1389 publishBroadcast, AppUsageTracker:432): Room only,
\* no store write, so it is never paired with one.
USend(j) ==
    /\ Live
    /\ bc[j].st = "none"
    /\ \A k \in Us : k < j => bc[k].st # "none"
    /\ bc' = [bc EXCEPT ![j] = [st |-> "sent", cs |-> store]]
    /\ UNCHANGED <<store, seen, coll, wp, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

\* ARB:1763-1769 refreshReceiver.onReceive: ready check, scope.launch.
\* ARB:1775-1784 onRefreshLane { refreshPackageScope; postToOwner(publishRefreshTrigger) }.
BPost(j) ==
    /\ Live
    /\ bc[j].st = "sent"
    /\ bc' = [bc EXCEPT ![j] = [st |-> "done", cs |-> 0]]
    /\ queue' = Append(queue, [k |-> "trig", v |-> 0, cs |-> bc[j].cs, o |-> NoOut])
    /\ UNCHANGED <<store, seen, coll, wp, wk, gr, phase, scr, wq, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

\* ---- collector (ARB:569-606; post on refreshLane ARB:587-588), strictly sequential ----
Observe(v) ==
    /\ Live
    /\ coll.st = "idle" /\ v <= store /\ seen < v
    /\ seen' = v /\ coll' = [st |-> "got", v |-> v]
    /\ UNCHANGED <<store, wp, bc, wk, gr, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

CollPost ==
    /\ Live
    /\ coll.st = "got"
    /\ queue' = Append(queue, [k |-> "coll", v |-> coll.v, cs |-> 0, o |-> NoOut])
    /\ coll' = [st |-> "idle", v |-> 0]
    /\ UNCHANGED <<store, seen, wp, bc, wk, gr, phase, scr, wq, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

\* ---- dismissal wake: ARB:1996-1998 (also 2295, 3482) -> enqueueGuardianDismissalCheck
\* (ARB:2748-2759): needs an owner, no new runtime revision, worker request carries the cause.
Wake(k) ==
    /\ Live
    /\ wk[k] = "none" /\ scr = "open" /\ ~chosen /\ chosen' = TRUE
    /\ wk' = [wk EXCEPT ![k] = "done"]
    /\ wq' = Append(wq, [k |-> "dis", r |-> Settled, cs |-> store])
    /\ UNCHANGED <<store, seen, coll, wp, bc, gr, phase, scr, queue, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk>>

\* ---- guardian refresh (ARB:2723-2746): launched while the check is CHECKING, then posts a
\* value-less trigger on refreshLane (ARB:2730-2733), possibly after the timeout.
GLaunch(i) ==
    /\ Live
    /\ gr[i].st = "none" /\ phase = "checking"
    /\ gr' = [gr EXCEPT ![i] = [st |-> "launched", cs |-> store]]
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, phase, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

GPost(i) ==
    /\ Live
    /\ gr[i].st = "launched"
    /\ gr' = [gr EXCEPT ![i] = [st |-> "done", cs |-> 0]]
    /\ queue' = Append(queue, [k |-> "trig", v |-> 0, cs |-> gr[i].cs, o |-> NoOut])
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, phase, scr, wq, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

\* GuardianApprovalCoordinator.timeOutConfirmation (GuardianApprovalCoordinator.kt:195-196), run as the
\* main task timeOutGuardianConfirmationIfCurrent (ARB:3199) that the IO delay posts (ARB:2561, C1a-2b).
Timeout ==
    /\ Live
    /\ phase = "checking" /\ phase' = "timedOut"
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, scr, queue, wq, ap, wacc, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

\* Checks that ARB:2817-2822 and 2847-2850 do at send time (guardianDismissalIntent), in one owner task
\* (before c1b-e also one runtimeLock block). The evaluation window (2825-2841) is assumed current.
PassChecks(o) ==
    /\ (DropGuard = "noRevCheck" \/ o.rev = ap.rev)        \* ARB:2818
    /\ scr = "open"                                         \* ARB:2819-2821 owner match
    /\ phase # "checking"                                   \* ARB:2847-2850 (null phase passes; the code also refuses OFFERED, a phase this model never enters)

\* The send itself (ARB:2792 service.sendBroadcast). Records the ghost verdicts.
DoSend(o) ==
    /\ sent' = TRUE /\ scr' = "closed"
    /\ badStrict' = (badStrict \/ o.s # store)
    /\ badCause' = (badCause \/ o.s < o.cs)
    /\ badCur' = (badCur \/ o.rev # ap.rev)
    /\ trigOk' = (trigOk \/ (o.cs > 0 /\ o.s >= o.cs))

\* ---- owner (main looper): one posted task = one atomic step, FIFO (ARB:849 postToOwner("decision outcome")) ----
\* Since 04b37c8e (FO3) applyAndSubmitRuntimePublication also posts a visible application check
\* (ARB:999) as a later main task. Its worker request carries no publication, so it changes
\* neither ap nor wacc. It can only lead to a dismissal through the rest wake (ARB:1996) = Wake.
RunTask ==
    /\ Live
    /\ queue # <<>>
    /\ LET t == Head(queue) IN
       /\ queue' = Tail(queue)
       /\ IF t.k \in {"coll", "trig"}
          THEN \* applyAndSubmitRuntimePublication ARB:974-1005 (trigger: publishTriggerPublication
               \* ARB:1023-1031 republishes appliedSettings). Revision+1 ARB:981, submit ARB:991,
               \* enqueueGuardianDismissalCheck ARB:997.
               LET r == [s |-> IF t.k = "coll" THEN t.v ELSE ap.s, rev |-> ap.rev + 1]
               IN /\ ap' = r
                  /\ \E pick \in (IF scr = "open" /\ ~chosen THEN BOOLEAN ELSE {FALSE}) :
                       /\ chosen' = (chosen \/ pick)
                       /\ wq' = IF pick
                                THEN wq \o <<[k |-> "pub", r |-> r, cs |-> 0],
                                             [k |-> "dis", r |-> Settled, cs |-> t.cs]>>
                                ELSE Append(wq, [k |-> "pub", r |-> r, cs |-> 0])
                  /\ UNCHANGED <<rd, sent, badStrict, badCause, badCur, trigOk, scr>>
          ELSE \* t.k = "dout": publishGuardianDismissal ARB:2775-2863 (called at ARB:879).
               /\ UNCHANGED <<ap, wq, chosen>>
               /\ IF StoreCheck
                  THEN \* Config B: pre-checks, then read the store off main (ARB:2779 first pass, readCurrent ARB:2782; like the ARB:2919 read of the ALLOWED gate).
                       /\ IF PassChecks(t.o)
                          THEN rd' = rd \cup {[o |-> t.o, st |-> "new", gv |-> 0]}
                          ELSE rd' = rd
                       /\ UNCHANGED <<sent, badStrict, badCause, badCur, trigOk, scr>>
                  ELSE \* Code before ba355401: checks then send in the same task.
                       /\ rd' = rd
                       /\ IF PassChecks(t.o)
                          THEN DoSend(t.o)
                          ELSE UNCHANGED <<sent, badStrict, badCause, badCur, trigOk, scr>>
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, phase, wacc, misDropped>>

\* ---- worker (SDW:414-429 loop, one work item per step) ----
WorkerStep ==
    /\ Live
    /\ wq # <<>>
    /\ LET w == Head(wq) IN
       /\ wq' = Tail(wq)
       /\ IF w.k = "pub"
          THEN \* acceptRuntimePublication SDW:1476-1483
               /\ wacc' = IF w.r.rev > wacc.rev THEN w.r ELSE wacc
               /\ UNCHANGED queue
          ELSE \* processGuardianDismissal SDW:853-893: evaluates on currentAcceptedRuntime (SDW:857),
               \* publishes GuardianDismissalReady with accepted.runtimeRevision (SDW:892).
               /\ queue' = Append(queue, [k |-> "dout", v |-> 0, cs |-> w.cs,
                                          o |-> [s |-> wacc.s, rev |-> wacc.rev, cs |-> w.cs]])
               /\ UNCHANGED wacc
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, phase, scr, ap, rd,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

\* ---- Config B only: read the store on IO, then decide in one main task ----
\* ARB:2782 (readCurrent, suspend, AppRuleDeps.kt:39,51) then the second guardianDismissalIntent pass
\* (ARB:2786-2791, compare at 2851, analogue of classify ARB:3264-3307) compares the read settings with the runtime. Two separate steps: the store can change in between.
DRead(r) ==
    /\ Live
    /\ r \in rd /\ r.st = "new"
    /\ rd' = (rd \ {r}) \cup {[r EXCEPT !.st = "read", !.gv = store]}
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, phase, scr, queue, wq, ap, wacc,
                   sent, badStrict, badCause, badCur, misDropped, trigOk, chosen>>

\* Since e0f48565 the second pass and the send are ONE owner task (ARB:2785-2793): the IO
\* coroutine reads the store and normalizes (DRead), then posts that task at the tail of the main
\* queue, and the task runs checks + sendBroadcast with nothing in between. DDecide is that task.
\* Over-approximation, judged on purpose: DDecide is enabled by `r.st = "read"` alone, so it may
\* run at any later point. Every real order is covered, because the task reads only `ap`, `scr`
\* and `phase` (written by main tasks, the timeout included) and `r.gv` (fixed at the read). What
\* the real FIFO forbids and the model allows is DDecide running AHEAD of a task that was already
\* in `queue` when the IO coroutine posted. That only adds behaviors, so the HOLDS rows
\* (DismissFreshAtCause, DismissCurrentAtSend) stay sound. The violated rows with DDecide
\* (b-atsend, ab-atsend) were read: `queue` is empty when DDecide runs, so their traces are real
\* orders. Destroy is not modelled (a destroy that runs first only drops the send). The shape is
\* kept: a model that stamped the queue position would add state and no verdict.
DDecide(r) ==
    /\ Live
    /\ r \in rd /\ r.st = "read"
    /\ IF PassChecks(r.o) /\ r.gv = ap.s       \* settingsMatchRuntime ARB:2851 (def 3293-3307)
       THEN IF SplitSend
            THEN \* code before e0f48565: the intent is returned, the send is a later step (DSend).
                 /\ rd' = (rd \ {r}) \cup {[r EXCEPT !.st = "decided"]}
                 /\ UNCHANGED <<sent, badStrict, badCause, badCur, trigOk, scr, misDropped>>
            ELSE /\ rd' = rd \ {r}
                 /\ DoSend(r.o) /\ UNCHANGED misDropped
       ELSE /\ rd' = rd \ {r}
            /\ misDropped' = (misDropped \/ (PassChecks(r.o) /\ r.gv # ap.s))
            /\ UNCHANGED <<sent, badStrict, badCause, badCur, trigOk, scr>>
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, phase, queue, wq, ap, wacc, chosen>>

\* SplitSend only: `d24e307e` line 3077 service.sendBroadcast(dismissal). It runs on IO after the
\* intent was built and checks nothing again, so main can apply a new revision, close the screen,
\* or move the phase before it.
DSend(r) ==
    /\ Live
    /\ r \in rd /\ r.st = "decided"
    /\ rd' = rd \ {r}
    /\ DoSend(r.o)
    /\ UNCHANGED <<store, seen, coll, wp, bc, wk, gr, phase, queue, wq, ap, wacc, misDropped, chosen>>

Next ==
    \/ StoreWrite \/ WriteSend
    \/ \E j \in Us : USend(j)
    \/ \E j \in Bs \cup Us : BPost(j)
    \/ \E v \in 1..MaxVer : Observe(v)
    \/ CollPost
    \/ \E k \in Ws : Wake(k)
    \/ \E i \in Gs : GLaunch(i) \/ GPost(i)
    \/ Timeout
    \/ RunTask
    \/ WorkerStep
    \/ \E x \in rd : DRead(x) \/ DDecide(x) \/ DSend(x)

\* ---- Properties ----
TypeOK == /\ store \in 1..MaxVer /\ ap.s \in 1..MaxVer /\ wacc.s \in 1..MaxVer

DismissFreshAtSend == ~badStrict
DismissFreshAtCause == ~badCause
DismissCurrentAtSend == ~badCur

\* Reachability witnesses (expected violated: the event is reachable).
WitnessSent == ~sent
WitnessMisDropped == ~misDropped      \* B: the store check dropped a dismissal on mismatch
WitnessTrigSendOk == ~trigOk          \* a dismissal for a trigger cause still sends when fresh
====
