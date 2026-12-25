--------------------------- MODULE AutomaticLogin ---------------------------
(* The automatic login that every Todo lookup shares.                        *)
(* Code: todo-plugin/src/main/java/neth/iecal/todo/RecoveringTodoApi.kt.     *)
(* One action is one store transaction, one store read, or one network call. *)
(* Names and line numbers = the sync commit in SKILL.md.                    *)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Actors,          \* lookups that run at the same time, see SKILL.md
    MaxTok,          \* Todo issues at most this many tokens
    MaxRef,          \* sessionRef values: MaxRef - 1 manual logins happen during the run
    LostClaim,       \* "fail": the code before the fix. "retry": a lost claim reads the store again
    DropWait,        \* break: recover does not wait for a live claim
    DropWriteGuard   \* break: a login result is stored without checking the claim

None == "none"

VARIABLES
    ref, gen, tok, fail, cool, claim, lapsed,  \* StoredLearning: sessionRef, authGeneration, session token,
                                               \* authFailure, authRetryAfter > now, authClaim, authClaimUntil <= now
    issued, dead,                              \* Todo: tokens issued so far, tokens it now rejects
    pc, my, res, out,                          \* one lookup per actor
    refused, late, newest                      \* history: see the properties

store == <<ref, gen, tok, fail, cool, claim, lapsed>>
todo == <<issued, dead>>
vars == <<store, todo, pc, my, res, out, refused, late, newest>>

Init ==
    /\ ref = 1 /\ gen = 0 /\ tok = 1 /\ fail = "none" /\ cool = FALSE /\ claim = None /\ lapsed = FALSE
    /\ issued = 1 /\ dead = {}
    /\ pc = [a \in Actors |-> "idle"]
    /\ my = [a \in Actors |-> [ref |-> 1, gen |-> 0, fail |-> "none", tok |-> 1]]
    /\ res = [a \in Actors |-> 0]
    /\ out = [a \in Actors |-> "none"]
    /\ refused = {} /\ late = {} /\ newest = 1

End(a, result) == /\ pc' = [pc EXCEPT ![a] = "idle"] /\ out' = [out EXCEPT ![a] = result]
Go(a, next) == /\ pc' = [pc EXCEPT ![a] = next] /\ UNCHANGED out

(* lookup: val snapshot = store.read() *)
Start(a) ==
    /\ pc[a] = "idle"
    /\ my' = [my EXCEPT ![a] = [ref |-> ref, gen |-> gen, fail |-> fail, tok |-> 0]]
    /\ IF fail = "auth" THEN End(a, "manual")
       ELSE IF fail = "temp" /\ cool THEN End(a, "later")
       ELSE pc' = [pc EXCEPT ![a] = "read"] /\ out' = [out EXCEPT ![a] = "none"]
    /\ UNCHANGED <<store, todo, res, refused, late, newest>>

(* lookup: readSession(ref). A manual login clears the sessions of the old ref. *)
ReadSession(a) ==
    /\ pc[a] = "read"
    /\ IF ref # my[a].ref THEN End(a, "manual") /\ UNCHANGED my
       ELSE Go(a, "first") /\ my' = [my EXCEPT ![a].tok = tok]
    /\ UNCHANGED <<store, todo, res, refused, late, newest>>

(* lookup: the first operation(initial) *)
First(a) ==
    /\ pc[a] = "first"
    /\ IF my[a].tok \in dead THEN Go(a, "recover")
       ELSE IF my[a].fail = "temp" THEN Go(a, "clear")
       ELSE End(a, "ok")
    /\ UNCHANGED <<store, todo, my, res, refused, late, newest>>

(* lookup: a success clears the temporary failure it started from *)
Clear(a) ==
    /\ pc[a] = "clear"
    /\ End(a, "ok")
    /\ fail' = IF ref = my[a].ref /\ gen = my[a].gen /\ fail = "temp" /\ ~cool THEN "none" ELSE fail
    /\ UNCHANGED <<ref, gen, tok, cool, claim, lapsed, todo, my, res, refused, late, newest>>

(* recover: the first authTransaction of the loop. Step.Wait is a disabled action. *)
Recover(a) ==
    /\ pc[a] = "recover"
    /\ IF ref # my[a].ref \/ fail = "auth" THEN End(a, "manual") /\ UNCHANGED <<my, claim, lapsed, late>>
       ELSE IF gen # my[a].gen THEN Go(a, "again") /\ my' = [my EXCEPT ![a].tok = tok] /\ UNCHANGED <<claim, lapsed, late>>
       ELSE IF fail = "temp" /\ cool THEN End(a, "later") /\ UNCHANGED <<my, claim, lapsed, late>>
       ELSE /\ claim = None \/ lapsed \/ DropWait
            /\ claim' = a /\ lapsed' = FALSE /\ late' = late \ {a}
            /\ Go(a, "login") /\ UNCHANGED my
    /\ UNCHANGED <<ref, gen, tok, fail, cool, todo, res, refused, newest>>

(* recover: delegate.signIn. res is the new token, or 0 for refused, or MaxTok + 1 for a temporary failure. *)
SignIn(a) ==
    /\ pc[a] = "login"
    /\ Go(a, "store")
    /\ \/ issued < MaxTok /\ issued' = issued + 1 /\ res' = [res EXCEPT ![a] = issued + 1] /\ UNCHANGED refused
       \/ res' = [res EXCEPT ![a] = 0] /\ refused' = refused \cup {my[a].ref} /\ UNCHANGED issued
       \/ res' = [res EXCEPT ![a] = MaxTok + 1] /\ UNCHANGED <<issued, refused>>
    /\ UNCHANGED <<store, dead, my, late, newest>>

(* recover: the last authTransaction, with writeSession inside it *)
Finish(a) ==
    /\ pc[a] = "store"
    /\ IF ref # my[a].ref
       THEN End(a, "manual") /\ UNCHANGED <<store, my, newest>>
       ELSE IF claim # a /\ ~DropWriteGuard
       THEN /\ IF LostClaim = "fail" THEN End(a, "manual") ELSE Go(a, "recover")
            /\ UNCHANGED <<store, my, newest>>
       ELSE /\ claim' = None /\ lapsed' = FALSE
            /\ CASE res[a] = 0 ->
                      fail' = "auth" /\ cool' = FALSE /\ End(a, "manual") /\ UNCHANGED <<gen, tok, my, newest>>
                 [] res[a] = MaxTok + 1 ->
                      fail' = "temp" /\ cool' = TRUE /\ End(a, "later") /\ UNCHANGED <<gen, tok, my, newest>>
                 [] OTHER ->
                      /\ fail' = "none" /\ cool' = FALSE /\ gen' = gen + 1 /\ tok' = res[a]
                      /\ my' = [my EXCEPT ![a].tok = res[a]]
                      /\ newest' = IF res[a] > newest THEN res[a] ELSE newest
                      /\ Go(a, "again")
            /\ UNCHANGED ref
    /\ UNCHANGED <<todo, res, refused, late>>

(* lookup: operation(recovered) *)
Again(a) ==
    /\ pc[a] = "again"
    /\ IF my[a].tok \in dead THEN Go(a, "reject") /\ refused' = refused \cup {my[a].ref}
       ELSE End(a, "ok") /\ UNCHANGED refused
    /\ UNCHANGED <<store, todo, my, res, late, newest>>

(* lookup: the repeated lookup was refused. The store learns it only for the session it still holds. *)
Reject(a) ==
    /\ pc[a] = "reject"
    /\ End(a, "manual")
    /\ IF ref = my[a].ref /\ tok = my[a].tok THEN fail' = "auth" /\ cool' = FALSE ELSE UNCHANGED <<fail, cool>>
    /\ UNCHANGED <<ref, gen, tok, claim, lapsed, todo, my, res, refused, late, newest>>

(* The clock: authClaimUntil passes, authRetryAfter passes *)
Lapse == /\ claim # None /\ ~lapsed /\ lapsed' = TRUE /\ late' = late \cup {claim}
         /\ UNCHANGED <<ref, gen, tok, fail, cool, claim, todo, pc, my, res, out, refused, newest>>
CoolDown == /\ cool /\ cool' = FALSE
            /\ UNCHANGED <<ref, gen, tok, fail, claim, lapsed, todo, pc, my, res, out, refused, late, newest>>
(* Todo rejects an issued token from now on *)
Expire == /\ \E t \in 1..issued : t \notin dead /\ dead' = dead \cup {t}
          /\ UNCHANGED <<store, issued, pc, my, res, out, refused, late, newest>>
(* LearningScreen.signIn: a manual login. signOut has the same effect on a running lookup. *)
ManualLogin ==
    /\ ref < MaxRef /\ issued < MaxTok
    /\ ref' = ref + 1 /\ issued' = issued + 1 /\ tok' = issued + 1 /\ newest' = issued + 1
    /\ fail' = "none" /\ cool' = FALSE /\ claim' = None /\ lapsed' = FALSE
    /\ late' = Actors
    /\ UNCHANGED <<gen, dead, pc, my, res, out, refused>>

Next == \/ \E a \in Actors : \/ Start(a) \/ ReadSession(a) \/ First(a) \/ Clear(a) \/ Recover(a)
                             \/ SignIn(a) \/ Finish(a) \/ Again(a) \/ Reject(a)
        \/ Lapse \/ CoolDown \/ Expire \/ ManualLogin

(* 1. A lookup asks for a manual login only if Todo refused a login or a repeated lookup of this session, *)
(*    or the session was replaced.                                                                       *)
NoFalseManualLogin == \A a \in Actors : out[a] = "manual" /\ my[a].ref = ref => ref \in refused
(* 2. Two automatic logins do not run at once while both claims are still valid. *)
OneLoginAtATime == Cardinality({a \in Actors : pc[a] \in {"login", "store"} /\ a \notin late}) <= 1
(* 3. A late login result does not replace a newer login. *)
NewestLoginStays == tok = newest

(* Stricter than the promise: the lookup and the shared state agree. See SKILL.md. *)
ManualLoginIsShared == \A a \in Actors : out[a] = "manual" /\ my[a].ref = ref => fail = "auth"
(* Must be violated: the interesting paths are reachable. *)
NeverShares == ~ \E a \in Actors : pc[a] = "again" /\ res[a] = 0 /\ my[a].ref = ref /\ gen > 0
NeverAllSignIn == ~ \A a \in Actors : pc[a] = "store" /\ my[a].ref = ref
NeverLateThenOk == ~ \E a \in Actors : a \in late /\ res[a] \in 1..MaxTok /\ out[a] = "ok" /\ ref = 1
=============================================================================
