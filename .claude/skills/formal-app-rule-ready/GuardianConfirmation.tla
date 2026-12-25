---- MODULE GuardianConfirmation ----
\* The confirmation exchange between the guardian screen (GuardianApprovalActivity, main process)
\* and the service (AppRuleBlocker + GuardianApprovalCoordinator, :app_blocker_service) after a
\* guardian approval was stored. Safety only. Line numbers = the sync commit in SKILL.md.
\* ARB = blockers/AppRuleBlocker.kt, GAC = domain/apprules/GuardianApprovalCoordinator.kt,
\* GAA = ui/activity/GuardianApprovalActivity.kt, WF = ui/activity/GuardianApprovalOfferLaunchWorkflow.kt.
\*
\* Question: whatever order the signals arrive in, is the app opened only by the current screen's
\* current check, and does neither side stay in "checking" without a timer?
\*
\* STEPS. One receiver handler on one main looper is one step. Work that leaves main and posts back
\* is split in two: the service timeout delay (ARB:2550-2561, 3197), the guardian runtime refresh
\* and the store read before the outcome handler (ARB:2706-2744, 2903-2940, both behind `work`),
\* and on the screen the suspending launch workflow (WF:117-189).
\*
\* CONNECTION = one AppRuleBlocker instance (ARB:504-507). Destroy drops the coordinator, the
\* timeout job and every pending post (ARB:1709-1758). Receivers are registered only when ready and
\* unregistered at destroy, so a broadcast sent to a service that is not up is simply lost.
\*
\* DELIVERY. Fifo=TRUE: broadcasts arrive in send order, per direction. Fifo=FALSE: in any order.
\* Neither duplicates a broadcast. A broadcast to a screen that no longer exists is lost; one that
\* a screen already sent is delivered after it dies.
\*
\* ENVIRONMENT CHOICES, not variables: evaluation result, evaluation window, foreground and lock
\* state, policy fingerprint, target lookup. A branch that only returns (superseded, settings
\* differ, not foreground, launch Rejected) is "that step never runs".
\*
\* STATE REDUCTIONS. Argued, not proven.
\*  - One operation per screen request, one package: the operation id and receipt follow the screen.
\*  - The refresh lane post and the store read post are one pending item (`work`). Both do nothing
\*    unless the check is still current and CHECKING, which the handler step looks at again.
\*  - The offer id is not modelled: a check has one outstanding offer (GAC:163-176).
\*  - Not drawn: a late refresh failure ending an OFFERED check (ARB:2737-2741, only when the
\*    connection is ending), an invalid receipt (ARB:2460-2474), and a second approval on the same
\*    screen after "time remaining" (one operation per screen request).
\*  - onStart's repeated OPENED (GAA:745-750) is left out. The screen is never alive and stopped
\*    except inside a recreate, because onStop finishes it (GAA:1814-1820).
\*  - A run ends at the first app launch.
\*  - `dead` is the highest screen id whose process died. An OPENED that a dead process sent is
\*    delivered late; linking to that process fails and the service closes the screen at once.
\*  - A screen that comes back with the SAME request id in a new process is not drawn (instrumented:
\*    theOldProcessDeathKeepsAScreenThatReturnedFromANewProcess).
\*  - The timeout job, its fired posts and the pending evaluations are three booleans about the
\*    CURRENT check. A post or evaluation of an earlier check does nothing when it runs: check ids
\*    are never reused and every handler compares them (GAC:224-231, ARB:3224). The same argument
\*    is why removing the generation comparison in `matches` changes nothing here: destroy drops the
\*    posts (ARB:1745, 1755), and even a surviving one carries an old check id.
\*
\* Break removes one code guard or code line (mutants). "none" is the code.
EXTENDS Naturals, Sequences, Bags

CONSTANTS MaxCheck,   \* check ids 1..MaxCheck, never reused (newCheckId, a random UUID, GAA:1411)
          MaxConn,    \* 1: no reconnect. 2: one destroy and one new instance
          Retry,      \* the guardian may press "check again" (GAA:1396)
          Second,     \* a second screen request: onNewIntent, or close and open again
          Death,      \* the main process may die once, no CLOSED
          Recreate,   \* one configuration change recreate with saved state
          Fifo,       \* see DELIVERY
          Break

VARIABLES dead,    \* highest screen id whose process died (0 = none)
          svc,     \* the one live instance: connection number, up, owner screen, check, phase
          tmr,     \* the timeout job is armed for the current check (ARB:316, one job)
          posted,  \* the current check's delay fired and its task is waiting on main
          work,    \* an evaluation of the current check is on the way back to main
          scr,     \* the screen's fields (id 0 = no screen)
          att,     \* offer the launch workflow is working on
          toSvc, toScr,
          nxt,     \* next unused check id
          once,    \* one-time environment steps already taken
          g        \* ghosts

vars == <<dead, svc, tmr, posted, work, scr, att, toSvc, toScr, nxt, once, g>>

NoAtt == [s |-> 0, k |-> 0, c |-> 0]
Msg(t, s, k, c, x) == [t |-> t, s |-> s, k |-> k, c |-> c, x |-> x]

Put(q, m) == IF Fifo THEN Append(q, m) ELSE q (+) SetToBag({m})
Ready(q) == IF Fifo THEN (IF q = <<>> THEN {} ELSE {Head(q)}) ELSE DOMAIN q
Take(q, m) == IF Fifo THEN Tail(q) ELSE q (-) SetToBag({m})

\* A broadcast reaches only a receiver that is registered when it is sent.
PutSvc(q, m) == IF svc.up THEN Put(q, m) ELSE q

\* `gone`: no screen. Fields of a screen that does not exist are all cleared.
NoScr == [id |-> 0, appr |-> FALSE, ck |-> 0, chk |-> FALSE, fail |-> FALSE, req |-> 0,
          reg |-> 0, cc |-> 0, pk |-> "none", pc |-> 0, tm |-> 0, how |-> "first"]

Conn(s) == IF s.req # 0 THEN s.req ELSE s.reg      \* GAA:753, 1885

Init ==
    /\ dead = 0
    /\ svc = [conn |-> 1, up |-> TRUE, own |-> 0, lnk |-> FALSE, ck |-> 0, ph |-> "none"]
    /\ tmr = FALSE /\ posted = FALSE /\ work = FALSE
    /\ scr = [NoScr EXCEPT !.id = 1]
    /\ att = NoAtt
    /\ toSvc = Put(<<>>, Msg("opened", 1, 0, 0, "new"))   \* onCreate, GAA:556
    /\ toScr = <<>>
    /\ nxt = 1
    /\ once = {}
    /\ g = [used |-> 1, heard |-> 0, launched |-> "no", at |-> 0,
            badLaunch |-> FALSE, badDead |-> FALSE, badStale |-> FALSE, badReg |-> FALSE,
            badToken |-> FALSE, badResult |-> FALSE]

Live == g.launched = "no"

\* ===== screen =====

\* startConfirmationCheck (GAA:1414-1417). Arming replaces the previous wait (GAA:1424).
Arm(s, c) == IF Break = "scrNoRearm" /\ c > 1 THEN s ELSE [s EXCEPT !.tm = c]
\* "scrNoStartArm" deletes the arm in startConfirmationCheck (GAA:1416) and keeps the one at send.
Start(s, how) ==
    LET s2 == [s EXCEPT !.ck = nxt, !.chk = TRUE, !.fail = FALSE, !.how = how] IN
    IF Break = "scrNoStartArm" THEN s2 ELSE Arm(s2, nxt)

\* queueOrSendApprovalCheck (GAA:1437-1457) with sendApprovalConfirmationRequest (1459-1497).
\* Sets scr' and toSvc'.
QueueOrSend(s, act) ==
    IF s.reg = 0 \/ s.reg # s.req
    THEN /\ scr' = [s EXCEPT !.pk = act, !.pc = s.ck]
         /\ toSvc' = IF s.reg = 0
                     THEN PutSvc(toSvc, Msg("opened", s.id, Conn(s), 0, "new"))   \* GAA:1450
                     ELSE toSvc
    ELSE /\ scr' = Arm([s EXCEPT !.pk = "none", !.pc = 0, !.cc = s.reg], s.ck)   \* GAA:1466
         /\ toSvc' = PutSvc(toSvc, Msg("check", s.id, s.reg, s.ck, act))

\* The approval write finished: beginApprovalConfirmation (GAA:1377-1390).
Approve ==
    /\ UNCHANGED dead
    /\ Live /\ scr.id # 0 /\ ~scr.appr /\ nxt <= MaxCheck
    /\ nxt' = nxt + 1
    /\ QueueOrSend(Start([scr EXCEPT !.appr = TRUE], "first"), "stored")
    /\ UNCHANGED <<svc, tmr, posted, work, att, toScr, once, g>>

\* retryApprovalConfirmation (GAA:1396-1410). The button shows only in the failed state.
PressRetry ==
    /\ UNCHANGED dead
    /\ Live /\ Retry /\ scr.id # 0 /\ scr.fail /\ ~scr.chk /\ scr.appr /\ nxt <= MaxCheck
    /\ nxt' = nxt + 1
    /\ QueueOrSend(Start(scr, "retry"), IF scr.cc # scr.reg THEN "recover" ELSE "retry")
    /\ UNCHANGED <<svc, tmr, posted, work, att, toScr, once, g>>

\* awaitConfirmationAnswer wakes up (GAA:1425-1434). No clock: any time while armed.
ScreenTimer ==
    /\ UNCHANGED dead
    /\ Live /\ scr.id # 0 /\ scr.tm # 0
    /\ scr' = IF scr.chk /\ scr.ck = scr.tm
              THEN [scr EXCEPT !.tm = 0, !.chk = FALSE, !.fail = TRUE]
              ELSE [scr EXCEPT !.tm = 0]
    /\ UNCHANGED <<svc, tmr, posted, work, att, toSvc, toScr, nxt, once, g>>

\* guardianStateRequestReceiver (GAA:356-393).
OnStateRequest(m) ==
    /\ g' = [g EXCEPT !.heard = IF m.k > @ THEN m.k ELSE @,
                      !.badToken = @ \/ (m.k < g.heard /\ m.k # scr.req /\ m.k # scr.reg)]
    /\ IF m.k # scr.req /\ m.k # scr.reg                                   \* GAA:371-372
       THEN LET s == [scr EXCEPT !.req = m.k, !.pk = "none", !.pc = 0] IN
            IF s.chk /\ s.appr
            THEN /\ nxt <= MaxCheck /\ nxt' = nxt + 1
                 /\ LET s2 == Start(s, "recover") IN
                    scr' = [s2 EXCEPT !.pk = "recover", !.pc = s2.ck]
            ELSE scr' = s /\ nxt' = nxt
       ELSE scr' = scr /\ nxt' = nxt
    /\ toSvc' = PutSvc(toSvc, Msg("opened", scr.id, m.k, 0, "new"))       \* GAA:391

\* guardianScreenRegisteredReceiver (GAA:395-440).
OnRegistered(m) ==
    /\ UNCHANGED nxt
    /\ IF m.s = scr.id /\ (scr.req = 0 \/ scr.req = m.k)
       THEN /\ g' = [g EXCEPT !.heard = IF m.k > @ THEN m.k ELSE @,
                              !.badToken = @ \/ m.k < g.heard]
            /\ LET s == [scr EXCEPT !.req = m.k, !.reg = m.k] IN
               IF s.pk # "none" /\ s.chk /\ s.ck = s.pc
               THEN \* GAA:434-438 sends without setting askedConnectionId.
                    /\ scr' = Arm([s EXCEPT !.pk = "none", !.pc = 0], s.ck)
                    /\ toSvc' = PutSvc(toSvc, Msg("check", s.id, m.k, s.ck, s.pk))
               ELSE scr' = s /\ toSvc' = toSvc
       ELSE UNCHANGED <<g, scr, toSvc>>

\* The identity the launch path compares (WF:225, GAA:1647-1659, 1673-1678,
\* GuardianApprovalLaunchAuthorization.kt:51) and requested == registered (GAA:1657).
SameCheck(c) == Break = "noIdentity" \/ c = scr.ck
Current(o) == o.s = scr.id /\ SameCheck(o.c) /\ o.k = scr.reg /\ scr.req = scr.reg

\* handleConfirmationResult (GAA:1523-1576) and handleAllowedOffer (1578-1609, WF:87-89).
OnResult(m) ==
    /\ UNCHANGED <<nxt, toSvc>>
    /\ IF /\ m.s = scr.id /\ scr.appr
          /\ (Break = "noResultCheckId" \/ SameCheck(m.c))               \* GAA:1532
          /\ (Break = "noResultConn" \/ m.k = scr.reg) /\ scr.req = scr.reg   \* GAA:1533-1534
       THEN CASE m.x = "fail"   -> scr' = [scr EXCEPT !.chk = FALSE, !.fail = TRUE] /\ att' = att
              [] m.x = "remain" -> scr' = [scr EXCEPT !.chk = FALSE, !.fail = FALSE] /\ att' = att
              [] m.x = "allow"  ->
                    /\ scr' = scr
                    /\ att' = IF scr.chk /\ Current(m) THEN [s |-> m.s, k |-> m.k, c |-> m.c] ELSE att
       ELSE UNCHANGED <<scr, att>>
    /\ g' = [g EXCEPT !.badResult = @ \/ (<<scr', att'>> # <<scr, att>>
                                          /\ (m.k < g.heard \/ m.s # scr.id))]

ScreenReceive ==
    /\ UNCHANGED dead
    /\ Live /\ scr.id # 0
    /\ \E m \in Ready(toScr) :
         /\ toScr' = Take(toScr, m)
         /\ CASE m.t = "stateReq"   -> OnStateRequest(m) /\ att' = att
              [] m.t = "registered" -> OnRegistered(m) /\ att' = att
              [] m.t = "result"     -> OnResult(m)
    /\ UNCHANGED <<svc, tmr, posted, work, once>>

\* The workflow resumes after its suspend points and launches or gives up (WF:117-189,
\* GAA:1612-1645, 1693-1731). Cleared scope: a gone screen never resumes (att is reset).
Launch ==
    /\ UNCHANGED dead
    /\ Live /\ scr.id # 0 /\ att # NoAtt
    /\ att' = NoAtt
    /\ UNCHANGED <<svc, tmr, posted, work, nxt, once, toScr>>
    /\ IF Break # "noLaunchRecheck" /\ ~(scr.chk /\ Current(att))
       THEN UNCHANGED <<scr, toSvc, g>>
       ELSE \/ \* LaunchStarted: finish() and, through onStop, CLOSED.
               /\ g' = [g EXCEPT !.launched = scr.how, !.at = att.k,
                        !.badLaunch = att.s # scr.id \/ att.c # scr.ck \/ att.k # g.heard,
                        !.badDead = ~svc.up \/ att.k # svc.conn]
               /\ scr' = NoScr
               /\ toSvc' = PutSvc(toSvc, Msg("closed", att.s, Conn(scr), 0, "confirmed"))
            \/ \* OfferInvalidated (GAA:1708-1710)
               /\ toSvc' = PutSvc(toSvc, Msg("invalid", att.s, att.k, att.c, ""))
               /\ UNCHANGED <<scr, g>>
            \/ \* LookupFailed, LaunchFailed: the screen stays in checking (GAA:1699, 1726-1729)
               /\ toSvc' = PutSvc(toSvc, Msg("launchFail", att.s, att.k, att.c, ""))
               /\ UNCHANGED <<scr, g>>
            \/ \* SettingsReadFailed (GAA:1702-1707)
               /\ scr' = [scr EXCEPT !.chk = FALSE, !.fail = TRUE]
               /\ toSvc' = PutSvc(toSvc, Msg("launchFail", att.s, att.k, att.c, ""))
               /\ UNCHANGED g

\* Back or leaving the screen: onStop sends CLOSED and finishes (GAA:1814-1820, 1872-1891).
CloseScreen ==
    /\ UNCHANGED dead
    /\ Live /\ Second /\ scr.id # 0 /\ g.used = 1 /\ "close" \notin once
    /\ once' = once \cup {"close"}
    /\ toSvc' = PutSvc(toSvc, Msg("closed", scr.id, Conn(scr), 0, "left"))
    /\ scr' = NoScr /\ att' = NoAtt /\ toScr' = <<>>
    /\ UNCHANGED <<svc, tmr, posted, work, nxt, g>>

ProcessDeath ==
    /\ Live /\ Death /\ scr.id # 0 /\ "death" \notin once
    /\ once' = once \cup {"death"}
    /\ dead' = scr.id
    /\ scr' = NoScr /\ att' = NoAtt /\ toScr' = <<>>
    /\ UNCHANGED <<svc, tmr, posted, work, toSvc, nxt, g>>

\* The service reopens the screen for the next denial (ARB:1117-1125) with a new request id.
NewScreen ==
    /\ UNCHANGED dead
    /\ Live /\ scr.id = 0 /\ g.used = 1
    /\ scr' = [NoScr EXCEPT !.id = 2]
    /\ g' = [g EXCEPT !.used = 2]
    /\ toSvc' = PutSvc(toSvc, Msg("opened", 2, 0, 0, "new"))
    /\ UNCHANGED <<svc, tmr, posted, work, att, toScr, nxt, once>>

\* onNewIntent (GAA:714-742): same Activity, new request id. requested, registered and the running
\* wait are kept. A pending launch attempt keeps the old identity.
NewIntent ==
    /\ UNCHANGED dead
    /\ Live /\ Second /\ scr.id = 1 /\ g.used = 1
    /\ LET s == [scr EXCEPT !.id = 2, !.appr = FALSE, !.ck = 0, !.chk = FALSE, !.fail = FALSE,
                           !.pk = "none", !.pc = 0, !.cc = 0, !.how = "first"] IN
       /\ scr' = s
       /\ toSvc' = PutSvc(toSvc, Msg("opened", 2, Conn(s), 0, "replace"))
    /\ g' = [g EXCEPT !.used = 2]
    /\ UNCHANGED <<svc, tmr, posted, work, att, toScr, nxt, once>>

\* onSaveInstanceState (GAA:580-603) and restoreConfirmationState (618-657). The old instance's
\* receivers are gone, so what was on the way to it is lost.
ConfigRecreate ==
    /\ UNCHANGED dead
    /\ Live /\ Recreate /\ scr.id # 0 /\ "recreate" \notin once
    /\ once' = once \cup {"recreate"}
    /\ LET saved == scr.chk \/ scr.fail
           base == IF saved THEN [scr EXCEPT !.reg = 0, !.tm = 0]
                   ELSE [NoScr EXCEPT !.id = scr.id, !.req = IF Break = "noSaveConn" THEN 0 ELSE Conn(scr)]
       IN
       IF scr.chk
       THEN /\ nxt <= MaxCheck /\ nxt' = nxt + 1
            /\ LET s2 == Start(base, "recover") IN
               /\ scr' = [s2 EXCEPT !.pk = "recover", !.pc = s2.ck]
               /\ toSvc' = PutSvc(toSvc, Msg("opened", s2.id, Conn(s2), 0, "new"))
       ELSE /\ nxt' = nxt /\ scr' = base
            /\ toSvc' = PutSvc(toSvc, Msg("opened", base.id, Conn(base), 0, "new"))
    /\ att' = NoAtt /\ toScr' = <<>>
    /\ UNCHANGED <<svc, tmr, posted, work, g>>

\* ===== service =====

ToScr(m) == IF scr.id # 0 THEN Put(toScr, m) ELSE toScr
Result(s, c, x) == ToScr(Msg("result", s, svc.conn, c, x))

\* A check that ends or is replaced takes its timeout, post and evaluation with it.
Drop == tmr' = FALSE /\ posted' = FALSE /\ work' = FALSE

\* receiveGuardianScreenOpened (ARB:2209-2294).
AsksConnection(m) ==                                                              \* ARB:2221, 2229
    (m.k # 0 /\ m.k # svc.conn) \/ (svc.own = 0 /\ m.k # svc.conn)
Replaces(m) == Break # "noReplace" /\ m.k = svc.conn /\ m.x = "replace" /\ svc.own = 1  \* ARB:2242-2251
Rejected(m) ==                                                                    \* ARB:2252
    ~AsksConnection(m) /\ svc.own # 0 /\ svc.own # m.s /\ ~Replaces(m)

SvcOpened(m) ==
    IF AsksConnection(m)
       THEN /\ toScr' = ToScr(Msg("stateReq", 0, svc.conn, 0, ""))
            /\ UNCHANGED <<svc, tmr, posted, work>>
       ELSE IF Rejected(m)
       THEN UNCHANGED <<svc, tmr, posted, work, toScr>>
       ELSE IF svc.own # m.s /\ m.s <= dead /\ Break # "noLateOpen"
       THEN /\ svc' = [svc EXCEPT !.own = 0, !.lnk = FALSE, !.ck = 0, !.ph = "none"] /\ Drop
            /\ UNCHANGED toScr
       ELSE /\ svc' = IF svc.own = m.s THEN svc
                      ELSE [svc EXCEPT !.own = m.s, !.lnk = Break # "noDeathLink" /\ m.s > dead, !.ck = 0, !.ph = "none"]
            /\ IF svc.own # 0 /\ svc.own # m.s THEN Drop                         \* ARB:2256
               ELSE UNCHANGED <<tmr, posted, work>>
            /\ toScr' = ToScr(Msg("registered", m.s, svc.conn, 0, ""))

\* receiveGuardianScreenClosed (ARB:2308-2346).
SvcClosed(m) ==
    /\ UNCHANGED toScr
    /\ IF (m.k = 0 \/ m.k = svc.conn) /\ svc.own = m.s
       THEN /\ svc' = [svc EXCEPT !.own = 0, !.lnk = FALSE, !.ck = 0, !.ph = "none"] /\ Drop
       ELSE IF Break = "noCloseOwner" /\ (m.k = 0 \/ m.k = svc.conn)
       \* Without the guard (ARB:2323-2332) closeScreen still refuses (GAC:203), but the job is
       \* cancelled (ARB:2342).
       THEN tmr' = FALSE /\ UNCHANGED <<svc, posted, work>>
       ELSE UNCHANGED <<svc, tmr, posted, work>>

\* The coordinator rules: begin (GAC:74-103), retry (105-127), rebind (130-160).
Accepts(m) ==
    CASE m.x = "stored"  -> svc.ck = 0 \/ ((Break = "noBusy" \/ svc.ph # "checking") /\ m.c # svc.ck)
      [] m.x = "retry"   -> svc.ck # 0 /\ (Break = "noBusy" \/ svc.ph # "checking") /\ m.c # svc.ck
      [] m.x = "recover" -> svc.ck = 0 \/ m.c # svc.ck

\* receiveGuardianApprovalCheck (ARB:2436-2569).
SvcCheck(m) ==
    /\ UNCHANGED toScr
    /\ IF /\ (Break = "noSvcConn" \/ m.k = svc.conn)                             \* ARB:2449
          /\ svc.own = m.s                                                        \* ARB:2494-2508
          /\ Accepts(m)
       THEN /\ svc' = [svc EXCEPT !.ck = m.c, !.ph = "checking"]
            /\ tmr' = (Break # "svcNoTimer")                                     \* ARB:2549-2550
            /\ posted' = FALSE
            /\ work' = TRUE                                                        \* ARB:2568
       ELSE UNCHANGED <<svc, tmr, posted, work>>

\* receiveGuardianOfferInvalidated (ARB:2571-2600).
SvcInvalid(m) ==
    /\ UNCHANGED <<tmr, posted, toScr>>
    /\ IF m.k = svc.conn /\ svc.own = m.s /\ svc.ck = m.c /\ svc.ph = "offered"
       THEN svc' = [svc EXCEPT !.ph = "checking"] /\ work' = TRUE
       ELSE UNCHANGED <<svc, work>>

\* failGuardianCheckIfCurrent (ARB:3171-3190) for the current check.
Finish(x) ==
    /\ svc' = [svc EXCEPT !.ph = "finished"] /\ Drop
    /\ toScr' = Result(svc.own, svc.ck, x)

\* receiveGuardianLaunchFailure (ARB:2602-2630).
SvcLaunchFail(m) ==
    IF m.k = svc.conn /\ svc.own = m.s /\ svc.ck = m.c /\ svc.ph \in {"checking", "offered"}
    THEN Finish("fail")
    ELSE UNCHANGED <<svc, tmr, posted, work, toScr>>

\* Ghost for "old or closed signals change nothing": the sender's connection is old, or it is not
\* the screen the service owns. OPENED is how a screen becomes the owner, so only its connection
\* counts there.
Outdated(m) == (m.k # 0 /\ m.k # svc.conn) \/ (m.t # "opened" /\ m.s # svc.own)

SvcReceive ==
    /\ UNCHANGED dead
    /\ Live /\ svc.up
    /\ \E m \in Ready(toSvc) :
         /\ toSvc' = Take(toSvc, m)
         /\ CASE m.t = "opened"     -> SvcOpened(m)
              [] m.t = "closed"     -> SvcClosed(m)
              [] m.t = "check"      -> SvcCheck(m)
              [] m.t = "invalid"    -> SvcInvalid(m)
              [] m.t = "launchFail" -> SvcLaunchFail(m)
         /\ g' = [g EXCEPT
              !.badStale = @ \/ (Outdated(m) /\ <<svc', tmr'>> # <<svc, tmr>>),
              !.badReg = @ \/ (m.t = "opened" /\ m.s = scr.id /\ Rejected(m)
                               /\ ~(svc.lnk /\ svc.own <= dead))]
    /\ UNCHANGED <<scr, att, nxt, once>>

\* The evaluation comes back: handleGuardianApprovalEvaluation (ARB:2953-3018, 3020-3127).
Handle ==
    /\ UNCHANGED dead
    /\ Live /\ svc.up /\ work
    /\ IF svc.ph = "checking"                                                    \* ARB:3211-3226
       THEN \/ /\ svc' = [svc EXCEPT !.ph = "offered"]                            \* ARB:3084
               /\ toScr' = Result(svc.own, svc.ck, "allow")
               /\ work' = FALSE /\ UNCHANGED <<tmr, posted>>
            \/ Finish("remain")
            \/ Finish("fail")
       ELSE work' = FALSE /\ UNCHANGED <<svc, tmr, posted, toScr>>
    /\ UNCHANGED <<scr, att, toSvc, nxt, once, g>>

TimeoutFires ==
    /\ UNCHANGED dead
    /\ Live /\ tmr
    /\ posted' = TRUE /\ tmr' = FALSE
    /\ UNCHANGED <<svc, work, scr, att, toSvc, toScr, nxt, once, g>>

\* timeOutGuardianConfirmationIfCurrent (ARB:3197-3209, GAC:210-222).
TimeoutRuns ==
    /\ UNCHANGED dead
    /\ Live /\ svc.up /\ posted
    /\ posted' = FALSE
    /\ IF svc.ph \in {"checking", "offered"}
       THEN /\ svc' = [svc EXCEPT !.ph = "timedOut"] /\ toScr' = Result(svc.own, svc.ck, "fail")
            /\ work' = FALSE
       ELSE UNCHANGED <<svc, toScr, work>>
    /\ UNCHANGED <<tmr, scr, att, toSvc, nxt, once, g>>

\* The death notice of the owner's process (binderDied posts to main, onGuardianScreenProcessDied).
\* It treats the death as a close. `lnk`: the service watches the owner's process.
OwnerProcessDied ==
    /\ Live /\ svc.up /\ svc.lnk /\ svc.own <= dead
    /\ svc' = [svc EXCEPT !.own = 0, !.lnk = FALSE, !.ck = 0, !.ph = "none"] /\ Drop
    /\ UNCHANGED <<dead, scr, att, toSvc, toScr, nxt, once, g>>

\* onDestroy (ARB:1709-1758).
Destroy ==
    /\ UNCHANGED dead
    /\ Live /\ svc.up /\ svc.conn < MaxConn
    /\ svc' = [svc EXCEPT !.up = FALSE, !.own = 0, !.lnk = FALSE, !.ck = 0, !.ph = "none"]
    /\ Drop
    /\ toSvc' = <<>>
    /\ UNCHANGED <<scr, att, toScr, nxt, once, g>>

\* The next instance is ready and asks for the screen (ARB:779-787, one instance per connection).
Connect ==
    /\ UNCHANGED dead
    /\ Live /\ ~svc.up
    /\ svc' = [svc EXCEPT !.up = TRUE, !.conn = @ + 1]
    /\ toScr' = ToScr(Msg("stateReq", 0, svc.conn + 1, 0, ""))
    /\ UNCHANGED <<tmr, posted, work, scr, att, toSvc, nxt, once, g>>

Next ==
    \/ Approve \/ PressRetry \/ ScreenTimer \/ ScreenReceive \/ Launch
    \/ CloseScreen \/ ProcessDeath \/ NewScreen \/ NewIntent \/ ConfigRecreate
    \/ SvcReceive \/ OwnerProcessDied \/ Handle \/ TimeoutFires \/ TimeoutRuns \/ Destroy \/ Connect

Spec == Init /\ [][Next]_vars

\* ===== properties =====
\* A dead owner always has a notice on its way, so it does not stay the owner.
DeadOwnerEnds == (svc.own # 0 /\ svc.own <= dead) => svc.lnk
LaunchOnlyCurrent == ~g.badLaunch
\* The service ghost is in SvcReceive. The screen ghosts: a result from a connection older than the
\* newest heard, or for another screen, changes nothing (OnResult); an older STATE_REQUEST or
\* REGISTERED does not take the screen back to an old connection (NewestConnectionKept).
StaleSignalsIgnored == ~g.badStale /\ ~g.badResult
NewestConnectionKept == ~g.badToken
ServiceTimeoutArmed ==
    (svc.up /\ svc.ph \in {"checking", "offered"}) => (tmr \/ posted)
ScreenTimerArmed == (scr.id # 0 /\ scr.chk) => scr.tm = scr.ck
\* A rejection while the notice of the dead owner is on its way is not counted: the notice frees the
\* owner, and the screen reports itself again with its first check (queueOrSend).
LiveScreenRegisters == ~g.badReg
\* Stricter than LaunchOnlyCurrent: the offering instance is still the live one.
LaunchFromLiveConnection == ~g.badDead

\* Witnesses: violated means the state is reachable.
NoLaunch == g.launched = "no"
NoLaunchAfterReconnect == ~(g.launched = "recover" /\ g.at = 2)
NoLaunchAfterRetry == g.launched # "retry"
NoLaunchOnSecondScreen == ~(g.launched # "no" /\ g.used = 2)
====
