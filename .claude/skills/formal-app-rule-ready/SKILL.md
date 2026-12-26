---
name: formal-app-rule-ready
description: 설정 collector의 첫 값이 연결을 ready로 만드는 흐름, owner가 collector 값을 낡은 값으로 덮어쓰지 않는지, 보호자 화면 auto-dismiss가 저장소보다 낡은 설정의 평가로 나가지 않는지 TLA+로 model check한다. AppRuleBlocker setup, 설정 collector(collectSettingsWithRetry), applyFirstSettings, publishGuardianDismissal, refresh trigger, guardian gate를 바꾸거나 R1, E1a 작업을 할 때 쓴다. 보호자 승인 뒤 보호자 화면과 서비스가 주고받는 확인(GuardianApprovalActivity의 확인, 재시도, 재등록, timer, GuardianApprovalCoordinator, service connection id, check id)을 바꿀 때도 쓴다. 재연결 때 옛 연결의 refreshLane 점유자를 기다리는 문제(SC2, C1b)는 setup이 single-use가 되어(c57d3325) 코드에서 일어날 수 없으므로 model을 폐기했다. 초기 읽기와 그 NoRegress 발견도 SC2가 지웠다(retired/).
---

# formal-app-rule-ready

app rule의 설정 적용, 보호자 auto-dismiss, 보호자 승인 뒤의 확인을 TLA+로 확인한다. 실제 Kotlin 코드를 돌리지 않는 model check다. spec은 셋이다: `GuardianConfirmation.tla`(아래 마지막 section)와 `SettingsOwner.tla`(collector의 첫 값이 연결을 ready로 만들고, main owner가 이후 값을 적용하고, 보호자 gate가 ALLOWED를 내는 흐름)와 `GuardianDismissal.tla`(auto-dismiss의 낡은 평가). 뒤의 둘은 연결 1개를 모델링하고, 그 가정은 이제 코드가 지킨다: `AppRuleBlocker.setup`은 instance당 한 번, destroy 뒤에는 받지 않는다(ARB:487-490, `c57d3325`).
`verify-app-rules`도 TLC model check다(규칙 집계와 보호자 승인 offer). commit하지 않은 local skill이라 다른 checkout에는 없다. 둘 다 형식 검증이고 범위가 다르다. 기기 test(`AppRuleReadyOnFirstSettingsTest`, `AppRuleBlockerDestroyFaultRedTest`)를 대체하지 않는다.

## 실행

repo root에서 한 명령(Git Bash 기준, 확인함):

```
/c/Users/DELL/.pixi/bin/python.exe .claude/skills/formal-app-rule-ready/run_checks.py
```

- `--lint`를 붙이면 TLC 없이 몇 초 안에 파일끼리 어긋난 곳만 본다: `.tla` 머리의 commit, 문서의 row 수, row 없는 `cfg/`, `results/*.tsv`와 row의 차이, jar의 SHA-256, `violated` row가 하나도 없는 property. 보통 실행도 TLC 전에 같은 검사를 하고, 걸리면 TLC를 돌리지 않는다. line 번호는 보지 않는다(아래 `remap_lines.py`).
- 인자 없이 돌리면 모든 row를 돈다(89 row. 2026-12-24에 동시 작업 4개로 `GuardianConfirmation`의 33 row가 103초, 나머지 56 row가 68초였다). 고치는 동안은 filter로 관련 row만 돌리고, 끝낼 때 전체를 한 번 돌려라.
- TLC heap(`TLC_HEAP_MB`)을 너무 줄이면 바로 실패하지 않고 GC만 돌며 오래 멈춰 있을 수 있다.
- `violated`가 기대인 row는 TLC가 trace를 찾아야 통과다. 실패할 수 없는 check는 아무것도 증명하지 않는다.
- filter, exit code, `results/`에 쓰는 규칙, Java와 jar 경로, 환경 변수는 `run_checks.py` 머리 docstring과 코드에 있다.
- TLC 버전: jar가 `TLC2 Version 2.19 of 08 August 2024 (rev: 5a47802)`로 찍는다. tla2tools release 번호로는 v1.7.4다. jar의 SHA-256은 `936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88`이다.
- 세 spec 모두 INVARIANT(safety)이고 fairness를 쓰지 않는다.

## sync commit

| spec | sync commit |
| --- | --- |
| `GuardianConfirmation.tla` | `2d3f570a` |
| `SettingsOwner.tla` | `2d3f570a` |
| `GuardianDismissal.tla` | `2d3f570a` |

`SettingsOwner.tla`는 코드에서 한 줄씩 대조해 옮긴 것이다. 그래서 이 spec의 위반은 model만 본 것이 아니라 코드의 bug 후보다(아래 결과).

sync commit은 코드와 아래 line 표를 다시 확인한 뒤에만 옮겨라. model이 통과한다고 옮기지 마라.

line 번호는 `python .claude/skills/formal-app-rule-ready/remap_lines.py <옛 sync commit>`으로 옮긴다(dry run, `--write`, `FLAGGED`, `UNKNOWN PREFIX`, pin의 뜻은 그 파일의 docstring). `.tla`, 이 파일, `checks-*.tsv`의 `#` 줄을 본다. `FLAGGED` 줄은 코드를 다시 읽고 손으로 고쳐라. 줄 번호는 `PREFIX:123` 또는 앞 prefix 뒤의 세 자리 이상 숫자로 써야 도구가 본다. 목표는 항상 HEAD다. commit 전의 작업 트리로 맞추려면 `lines_of("HEAD", ...)`가 작업 트리 파일을 읽게 한 복사본을 쓴다. `.tla` 머리 주석의 "line numbers = commit" 문구도 손으로 옮긴다.

## 폐기한 check: ReadyAcrossReconnect (2026-12-10)

`ReadyAcrossReconnect.tla`(연결 2개, 공유 lock 1개, 14 row)는 "새 service 연결이 옛 연결의 `refreshMutex` holder를 기다리지 않고 ready가 되는가"를 물었다. `c57d3325` 이후 이 질문은 코드에서 생길 수 없어서 폐기하고 `retired/ReadyAcrossReconnect/`로 옮겼다(git mv, 삭제 아님). 이 skill의 규칙 "실패할 수 없는 check는 아무것도 증명하지 않는다"를 따랐다.

근거(코드, HEAD `55047088`):
- 한 instance 안에서도 ready 전에 `refreshLane`을 쓸 수 있는 것은 collector뿐이다(ARB:776). refresh receiver(2137), package receiver(3910), 보호자 refresh(3013)는 lane에 들어가기 앞에서 `isReadyForChecks`를 확인하고, receiver는 ready 뒤에 등록된다(`onAppRuleBlockerReady` -> `setupReceivers`). ready 전에는 collector의 lane을 막을 점유자가 없다.
- TLC로 확인했다. Init을 `lock = "free"`, `queue = <<>>`로 바꿔(연결마다 instance 하나) 같은 14 row를 돌리면 반례가 필요한 4 row가 반례를 잃는다: `b-42a3eebd-ready`(violated -> holds), `b-42a3eebd-dependence`(holds -> violated, 즉 ready가 옛 holder에 의존하지 않는다), `sens-tip-initread-fails`(violated -> holds), `vacuity-nogen-nostale`(violated -> holds, 옛 message가 없으니 generation guard를 빼도 위반이 없다). 나머지는 같은 결과다. 산출물: `retired/ReadyAcrossReconnect/one-instance-probe/`.
- 한 instance만 있을 때 남는 의미를 찾았지만 없다. `ReadyEventually`는 모든 구성(tip, firstUnderLock, noLock)에서 성립한다. 위반하려면 ready 전에 collector의 lock을 막는 holder가 있어야 하는데 위 항목대로 없다. 첫 설정을 결국 받는가는 `collectSettingsWithRetry`와 기기 test의 몫이다.

"약속이 의도적으로 바뀐" 경우다. 증거: `c57d3325`의 `setup` KDoc("A blocker serves one connection. Call setup once per instance, and never after onDestroy ... Build a new blocker for a new connection."), 그 근거 범위를 바로잡은 `26644060`, 그리고 기기 test `AppRuleReadyOnFirstSettingsTest.secondSetupIsRejectedAndTheFirstConnectionKeepsWorking`, `setupAfterDestroyIsRejected`, `setupOnABlockerThatWasOnlyDestroyedIsRejected`.

지금 보증이 있는 곳: instance별 `refreshLane` + `setup`의 single-use guard + 위 기기 test 셋. 이 guard가 틀렸다면(system이 한 service 객체를 다시 initialize한다면) 거부 log(`AppRuleSetup` tag, `logNonFatal`)가 알려 준다. guard의 근거는 Android 13 framework source를 일부만 읽은 것이다(범위는 `.scratch/architecture-test-cleanup/issues/LC1-same-instance-resetup-loses-onwake.md`의 보정 줄). 그 전제가 깨지면 이 폐기도 다시 열어야 한다: `retired/ReadyAcrossReconnect/`를 되살린다.

옛 property: `ReadyEventually`(옛 holder가 무엇을 하든 새 연결은 결국 ready), `ReleaseImpliesReady`(대조), `NoStaleReady`(옛 연결의 첫 설정 message가 새 연결을 ready로 만들지 않는다), `ReadyNeedsOldRelease`(의존: 구성 b에서만 성립해야 함). 구성의 뜻과 옛 code 위치는 `retired/ReadyAcrossReconnect/ReadyAcrossReconnect.tla` 헤더에 있다.

## 폐기한 check: SettingsOwnerInitRead (SC2)

`retired/SettingsOwnerInitRead/`에 있다. 되살리는 법은 그 `.tla` 머리 주석에 있다. 옛 발견: `init-design-regress`에서 `NoRegress`가 위반이었다(7 step). 초기 읽기가 collector의 늦은 post보다 새 값을 먼저 적용해서 잠시 옛 규칙이 적용되는 길이었다. SC2가 그 원인을 없앴다. 지금 `design-regress`(`NoRegress`)는 성립해야 한다.

## property (쉬운 문장과 피해)

### SettingsOwner.tla (safety, 연결 1개 = AppRuleBlocker instance 1개, lock 없음)

collector의 첫 값이 ready를 만들고, 그 뒤 값과 값 없는 trigger를 owner가 적용하는 model이다. gate에 SUPERSEDED 분기가 있다. 초기 읽기는 없다(SC2). 안전 property만 있다.

| property | 쉬운 문장 | 실패하면 생기는 피해 |
| --- | --- | --- |
| `SettingsConverge` | 아무것도 진행 중이 아니면 적용된 설정이 저장된 설정과 같다. | 사용자가 저장한 규칙과 다른 규칙이 계속 집행된다. |
| `NoLostUpdate` | 적용된 값이 collector에서 받은 값 아래로 내려가지 않는다. | 설정 변경이 조용히 되돌려진다. |
| `NoRegress` | 더 새로운 값을 옛 값이 덮어쓰지 않는다. | 규칙이 잠시 옛 버전으로 돌아간다. |
| `NoRuntimeRefusalFail` | 설정이나 revision 처리 때문에 보호자 확인이 FAILED로 끝나지 않는다. | 설정만 바뀌어도 승인 흐름이 실패한다. |
| `NoAllowedThenFailed` | ALLOWED를 낸 확인이 나중에 FAILED가 되지 않는다. | 사용자에게 허용을 보여 주고 거절한다. |
| `AllowedFresh` | ALLOWED는 gate가 읽은 저장 값과 같은 설정으로만 나간다. | 오래된 설정으로 허용한다. |
| `NoStuckCheck` | 모든 refresh가 끝난 뒤 CHECKING 확인이 gate 때문에 멈춰 있지 않다(timeout까지). | 확인이 timeout까지 아무 일도 없다. |
| `AllowedCurrentRevision` | ALLOWED는 최신 runtime revision의 outcome으로만 나간다(옛 revision은 SUPERSEDED로 trigger도 실패도 없이 끝난다, 9b820411). | 이미 새 평가가 대기 중인 옛 결과로 허용한다. model의 SUPERSEDED 분기에 대한 회귀 guard다. `noRevGate`로 이 분기를 빼면 위반이지만 이 property는 그 guard를 그대로 되풀이하므로 새 property를 지켜 주는 증거로는 약하다. SUPERSEDED가 trigger 없이 끝나도 되는 근거(새 publication이 평가를 대기시킨다)는 `vacuity-noeval-nostuck` row가 지킨다. |

결과(model만, 기기에서는 재현하지 않았다. 코드와 model의 대응은 `87850621`에서 한 줄씩 확인했고 SC2에서 초기 읽기 step을 지웠다):

- `design-*` row는 `design-allowedfresh-atsend`만 위반이고(읽기와 전송 사이의 창을 기록하는 row) 나머지는 성립해야 한다. `vacuity-*`와 `witness-*`는 위반이다.
- 숫자는 `results/SettingsOwner.tsv`다.

## GuardianDismissal.tla (R1: 낡은 설정의 평가로 나가는 auto-dismiss)

연결 1개, 정착한 상태(ready, 보호자 화면 열림, 확인 CHECKING 또는 TIMED_OUT, store = applied = worker accepted = 1)에서 시작한다. sync commit은 위 표를 따른다. 가정과 각 model step이 가리키는 code는 `GuardianDismissal.tla`의 머리 주석과 action 주석에 있다.

### property

| property | 정의 | 기대 |
| --- | --- | --- |
| `DismissFreshAtSend` | 보내는 순간 평가한 설정 버전 = store 버전 (`AllowedFreshAtSend`와 같은 strict 형태) | 모든 config에서 위반. collector가 아직 새 값을 안 준 창과 read-then-send 창이 있어서다. 창이 있다는 기록이다. |
| `DismissFreshAtCause` | 값 없는 원인(broadcast 보냄, usage reset broadcast, wake, guardian refresh 시작)이 생긴 순간의 store 버전 `cs`보다 평가한 버전이 작지 않다 | Current와 A는 위반, A0와 B는 성립. 아래 해석 참고 |
| `DismissCurrentAtSend` | 보내는 순간 평가가 쓴 runtime revision = main이 적용한 최신 revision. 약속은 ARB:2660(`outcome.runtimeRevision != latestRuntimeRevision`)와 바로 뒤 send 2634이 한 owner task 안에 있다는 데서 나온다. 쓰는 곳은 main뿐이다(3456, 917. 준비 전의 초기값은 758). | 지금 코드(`b`, `ab`)는 성립. `SplitSend=TRUE`(옛 코드)와 2660를 뺀 mutant는 위반 |

`DismissFreshAtCause`는 collector 값이 원인인 요청(cs = 0)을 보지 않는다. 그래서 A0(값 없는 원인이 전혀 없음)에서는 vacuous하게 성립한다. A0의 의미는 이 row가 아니라 `a0-atsend` 위반(collector 지연만으로 같은 낡은 dismissal, 10 step)에 있다. 모든 평가를 allowed로 둔다(최악). 평가 창(ARB:2666-2682)은 항상 current로 둔다. `b` row만 MaxVer=2다. MaxVer=3은 2026-12-24에 한 번 돌려 두 성립 row가 성립했다(각 5593011 state, 약 6분). 매번 돌리기엔 길어 row로 두지 않는다.

### 결과(model만, 기기 미확인)

| config | 구성 | `DismissFreshAtCause` | 가장 짧은 반례 |
| --- | --- | --- | --- |
| Current | write 뒤 broadcast, 다른 trigger 있음 | 위반 (6 step, wake) | 쓰기 -> wake가 낡은 runtime으로 평가 -> 나감 |
| Current, broadcast만(`cur-bcast`) | R1 재현 | 위반 (9 step) | 쓰기, 쓴 직후 broadcast(`f461393e` DS:381), 받음(ARB:1645), trigger 게시(1660), timeout, 값 없는 trigger가 옛 설정을 새 revision으로 재publish(954)하고 dismissal 요청(931), worker가 새 publication을 수락하고 평가, outcome revision이 최신이라 2660 통과, 나감(`40912b72` 이전 코드) |
| A | write 뒤 broadcast 제거, 나머지 유지 | 위반 (6 step) | 아래 세 trigger 각각이 혼자서도 위반 |
| A, usage reset만(`a-u`) | | 위반 (9 step) | 쓰기 두 번, usage reset broadcast, 받음, 게시, 같은 모양 |
| A, wake만(`a-w`) | | 위반 (6 step) | 쓰기 두 번, wake, 낡은 accepted runtime으로 평가, 나감 |
| A, guardian refresh만(`a-g`) | | 위반 (9 step) | 쓰기 두 번, check 중 refresh 시작, trigger 게시, 옛 설정 재publish, 평가, 나감 |
| A0 | A에서 다른 trigger도 제거 | 성립 (vacuous, 위 설명) | 없음. `DismissFreshAtSend`는 위반(10 step, collector 지연) |
| B | dismissal이 store를 읽어 runtime과 비교 | 성립 | `DismissFreshAtSend`는 위반(8 step, 읽은 뒤 쓰기) |
| A+B | | 성립 | 위와 같음 |

row 이름은 `checks-GuardianDismissal.tsv`. 깨뜨림(mutant): `b-vacuity-norev-atcause`(2660 revision 검사를 빼면 B도 위반), `b-vacuity-norev-atcurrent`(같은 mutant가 `DismissCurrentAtSend`도 깬다), B에서 store 검사를 빼면 Current이므로 위반(`cur-*`). A0의 mutant는 A0에 trigger 하나를 더한 `a-u`, `a-w`, `a-g`, `cur-bcast`다. `DismissCurrentAtSend`: `b-atcurrent`와 `ab-atcurrent`(성립, 지금 코드. `ab`가 실제 config A+B이고 `b`는 MaxVer=2의 PairBcast=TRUE), `b-split-atcurrent`(`SplitSend=TRUE`, 위반 11 step, 옛 코드). 성립 row는 `PassChecks`의 2660를 되풀이하므로 증거력은 `b-split-atcurrent`와 mutant에 있다. witness: `*-witness-sent`(A0 포함 모든 config에서 dismissal이 실제로 나감), `b-witness-misdropped`(B가 불일치에서 버림), `*-witness-trigsendok`(trigger 원인이어도 새 값이면 정상 dismissal이 나감, 정당한 닫기를 B가 막지 않는다).

## 각 요소가 가리키는 code (`app/src/main/java/neth/iecal/curbox/blockers/AppRuleBlocker.kt`)

line은 sync commit 기준이다.

| spec 요소 | code |
| --- | --- |
| collector (`SettingsOwner`의 `Observe`/`CollPost`) | 550-587 (`onRefreshLane` 571, 안의 `postToOwner("settings refresh")` 572, `applyFirstSettings` 호출 574). collector의 첫 값이 연결을 ready로 만든다. 이 lane은 ready 전에는 아무도 막지 않는다(폐기 section) |
| `applyFirstSettings`와 `destroyed` guard | 604-639, guard 608 (ready 뒤의 collector 값은 false를 받아 `applyAndSubmitRuntimePublication`으로 간다) |
| single-use guard (연결 = instance 1개) | `setupStarted` 326, guard 487-490 (`destroyed \|\| !compareAndSet`), `rejectSetup` 3998. guard 뒤의 reconnect cleanup은 `a8b06f64`(F)가 지웠다. 상태는 field 초기값에서 시작한다 |
| ready 판정 | `isReadyForChecks()` 3964 |
| 설정 owner (`SettingsOwner`): collector 값 적용, revision+1 | `applyAndSubmitRuntimePublication` 913-936 (`latestRuntimeRevision+1` 917) |
| 값 없는 trigger (`trig`) | `publishRefreshTrigger` 943, `publishTriggerPublication` 954 (`appliedSettings ?: return false` 957). 호출처: refresh receiver 1645-1670 (`onRefreshLane` 1656), package receiver 3319-3340(필수 앱이 worker에 넘긴 것과 다를 때만, 3334), 보호자 refresh 2553-2590(`launchGuardianRuntimeRefresh` 2553-2566, `refreshRuntimeForGuardianCheck` 2568-2590, `onRefreshLane` 2574) |
| 보호자 gate (`GateRead`, `GateDecide`, SUPERSEDED) | `GateRead` = IO의 `settingsInput.readCurrent()` 2757(`publishGuardianApprovalEvaluation` 2743-2780, test gate 대기 2753). `GateDecide` = main task 하나(post 2758, `handleGuardianApprovalEvaluation` 2793-2858에서 `classifyGuardianOutcome` 2812, `launchGuardianTargetIfCurrent` 2860-2967의 앞의 gate 2889, offer 앞의 재분류 2915, offer 2924). `classifyGuardianOutcome` 3110-3124 (SUPERSEDED 3121, SETTINGS_DIFFER 3122-3123) |
| auto-dismiss (`GuardianDismissal`) | `enqueueGuardianDismissalCheck` 2592-2601, `publishGuardianDismissal` 2617-2642 (첫 pass 2621, `readCurrent` 2624, 두 번째 pass는 main task 2627-2635 안의 호출 2628-2633, send 2634, `checkOwner` 2656), `guardianDismissalIntent` 2650-2704 (검사 2659-2663, window 2666-2682, phase 2688-2691, store 비교 2692) |
| package receiver / package scope 읽기 | receiver 3319-3346 근처(`onRefreshLane` 3327, trigger 3335), `refreshPackageScope` 3368, 읽기 3386 |
| destroy | `onDestroy` 1601. 상태 전환 1603-1624(`destroyed = true` 1605), queue purge `ownerPost.removeAll()` 1635, worker 정지 1636-1638, `scope.cancel()` 1639. c1b-d2가 `destroyInternal`과 drain 측정을 지워 `onDestroy` 하나만 남았다(candidate 경로도 없다). `handlerInstance`는 04d가 지웠다 |
| 설정 입력 (`AppRuleSettingsInput`) | `readCurrent` 선언 `AppRuleDeps.kt:39`, 구현 `AppRuleDeps.kt:51`, `collectSettingsWithRetry` `AppRuleDeps.kt:67-100` (`updates.collect` `AppRuleDeps.kt:80`). 재시도는 `SettingsCollectorRetryTest`가 본다 |

## `results/*.txt` 읽는 법

- `results/<spec>-<label>.txt`는 TLC 전체 출력이다(untracked, 없으면 그 row를 다시 돌려라). `Error:`와 `State N:`를 찾는다.
- liveness(`PROPERTY`) 위반의 trace는 `State N: Stuttering` 또는 `Back to state`로 끝난다.
- `Temporal properties were violated`는 liveness, `Invariant ... is violated`는 safety다. `error`는 TLC가 못 돈 것이다(syntax, constants). 파일 첫 줄을 읽어라.

## 실패가 bug인지 model 오류인지 가리는 법

1. trace를 pstack `/statechart` skill로 읽는다.
2. 성립해야 하는 row가 위반인데 trace에 code에 없는 step이 있으면 model 오류다. spec을 고치고 이유를 적는다.
3. trace의 모든 step이 위 표나 `.tla` action 주석의 line에 대응하면 bug 후보다. 앱 bug라고 부르기 전에 Kotlin entry point에서 재현한다(기기 test나 JVM test에서 해당 gate를 latch에 건다). 그 전까지 `model only`다.
4. row를 통과시키려고 model이나 property를 약하게 하지 마라. row를 통과시키려고 guard를 빼거나 넣는 것도 같다.
5. code에 없는 상태나 guard를 model에 넣지 마라.

## 가정과 다루지 않는 것

- 다루지 않는 것: 화면을 덮는 판정(떠난 앱의 늦은 거부를 버리는 FO1 규칙, revision이 오르면 화면을 다시 보는 FO3 규칙), trigger 사슬 종료, package scope 읽기 순서(C1b의 permit과 drain은 c1b-d가 코드에서 지웠다), 연결 둘 초과, 실제 코드 실행.
- `SettingsOwner`는 연결 하나이고 lock이 없다. 코드도 `runtimeLock`, `decisionWorkerLock`, `wakeSchedulerLock`, coordinator lock이 없다(c1b-c, c1b-e). 남은 `synchronized`는 debug test gate와 `SerializedDecisionWorker`의 `stateLock`, wake scheduler의 registrations 표 lock이고 모두 이 model의 step 밖이다. model의 "한 task = 한 step"은 main looper 하나가 지킨다(ADR-0004). release에서는 `checkOwner`가 아무것도 하지 않으므로 이 전제는 호출처 확인으로만 본다(아래 memo). 연결 하나는 곧 `AppRuleBlocker` instance 하나다(single-use guard). model에서 `refreshLane`은 "이미 직렬화된 post 순서"로 흡수했다.
- 연결 사이의 문제(재연결 ready 인계, 옛 연결의 늦은 post가 새 연결에 닿는 경로)는 single-use 이후 코드에 없어서 model이 없다. 옛 instance의 늦은 post가 instance 밖의 공유 상태(DataStore, DB, notification, alarm)에 닿는 경로는 이 skill 밖이다. alarm과 plugin job은 `.scratch/architecture-test-cleanup/invariants/tla/SettlementCatchup.tla`(`MaxSetups=1`)가 본다.
- ready의 liveness(첫 설정을 결국 받는가)는 model이 없다. 첫 값이 collector에서만 오므로 ready는 collector가 값을 주는 데 달렸다(`collectSettingsWithRetry`의 재시도, ARB:550-587). 그 첫 값도 `refreshLane` 위에서 post한다(ARB:571-572). ready 전에 이 lane을 쓸 수 있는 것은 collector뿐이라는 근거는 위 ReadyAcrossReconnect section에 있다. 이 전제는 기기 test의 몫이다.
- 지급과 건너뛰기 기록의 compaction(승인을 저장하는 transaction 안)과 결정 worker의 원장 삭제(정산 저장 뒤)는 두 model에 없다. 둘 다 JVM test(`AppRuleGuardianOverridesTest`, `SerializedDecisionWorkerCleanupTest`)가 본다.
- `SettingsOwner`가 코드보다 넓게 잡은 곳(안전 property에는 보수적이다): (1) 보호자 outcome을 ALLOWED 상태에서도 만들고 gate도 거친다. 코드는 CHECKING에서만 평가를 대기시킨다(ARB:2706-2713, 그 밖은 CHECK_NOT_CURRENT). 그래서 `NoAllowedThenFailed`는 코드가 못 가는 상태에서도 본다. (2) 보호자 refresh(`GLaunch`)를 ready이고 확인 중이면 언제든 낸다. 코드는 모두 `launchGuardianRuntimeRefresh`(ARB:2553)로 낸다: 확인 시작(ARB:2419), 거절 뒤 재개(2447), WORKER_REPLACED(2814, 2955, 3151), 평가 창 만료(2840, 2884, 2962, 3156) 때만이다. 앞의 확인 시작과 재개를 뺀 호출은 이제 main outcome task 안에서 나간다. (3) 적용한 설정은 항상 새 snapshot이다. 코드는 invalid snapshot이면 revision만 올리고 옛 snapshot을 남긴다(ARB:3441-3448, 3456-3458).
- `SettingsOwner`가 다루지 않는 것: WORKER_REPLACED(코드에서는 일어난다. 하지만 offer도 실패도 없이 trigger 하나만 내서 outcome drop과 `GLaunch`의 합에 든다. 근거는 아래 2026-12-16 memo), trigger가 받아들여지지 않을 때 `failGuardianCheckIfCurrent`(ARB:2585-2587, 연결이 끝났을 때만 일어나므로 `NoRuntimeRefusalFail`이 이 경로를 보지 못한다), package scope write(`writePackageScope`는 d43857c6 뒤 revision 비교 없이 owner에서 쓴다), `publishGuardianDismissal`(ARB:2617-2704).
- `publishGuardianDismissal`(ARB:2617-2704)은 `GuardianDismissal.tla`가 다룬다(위 section). `SettingsOwner`에는 여전히 dismissal이 없다.

## GuardianConfirmation.tla (보호자 승인 뒤의 확인)

질문: 승인을 저장한 뒤 보호자 화면과 서비스가 주고받는 신호가 어떤 순서로 섞여도, 앱은 지금 화면의 지금 확인으로만 열리고 어느 쪽도 timer 없이 "확인 중"에 남지 않는가. safety만 본다. line 번호는 위 sync commit 기준이다.

### GuardianConfirmation property

| property | 쉬운 문장 | 실패하면 생기는 피해 | 지우면 깨지는 것 |
| --- | --- | --- | --- |
| `LaunchOnlyCurrent` | 앱은 지금 화면, 지금 확인, 화면이 마지막으로 들은 연결의 허용으로만 열린다 | 낡은 허용으로 제한 규칙이 거부하는 앱이 열린다 | 한 줄은 없다. 실행 직전의 재확인(WF:225, GAA:1688-1693, `GuardianApprovalLaunchAuthorization.kt:51`, 같은 identity를 세 곳이 본다)을 함께 지우면 위반(`mut-no-launch-recheck`). 화면의 check id 비교를 모두 지우면 위반(`mut-no-identity`) |
| `StaleSignalsIgnored` | 옛 연결이나 서비스가 이미 놓은 화면의 신호는 서비스의 owner, 확인, timeout을 바꾸지 않고, 옛 연결이나 다른 화면의 결과는 화면을 바꾸지 않는다 | 지금 화면의 확인이 사라지거나 옛 요청이 새 확인을 만든다 | ARB:2304의 연결 검사, ARB:2180-2187의 닫힘 owner 검사. 둘 다 broadcast 순서가 바뀔 때만 위반한다(`mut-svc-no-conn-unord`, `mut-close-no-owner-unord`). 화면 쪽은 GAA:1549의 연결 비교(`mut-scr-no-result-conn-unord`) |
| `NewestConnectionKept` | 늦게 온 옛 `STATE_REQUEST`나 `SCREEN_REGISTERED`가 화면을 옛 연결로 되돌리지 않는다 | 화면이 죽은 연결로 확인을 보내 실패한다 | 지키는 줄이 없다. 방향마다 순서가 지켜질 때만 성립한다(`unord-old-state-request`) |
| `ServiceTimeoutArmed` | 서비스가 확인 중이거나 허용을 보냈으면 그 확인의 timeout이 걸려 있거나 울려서 대기 중이다 | 허용이 쓰이지 않으면 확인이 끝나지 않아 다음 확인을 거절한다 | ARB:2400-2401 (`mut-svc-no-timer`) |
| `ScreenTimerArmed` | 화면이 "확인 중"이면 그 확인의 timer가 걸려 있다 | 화면이 "확인 중"에 갇힌다 | GAA:1431 (`mut-scr-no-start-arm`), 새 확인에서 다시 걸기 (`mut-scr-no-rearm`) |
| `LiveScreenRegisters` | 살아 있는 화면의 등록이 거절되지 않는다 | 그 화면의 "다시 확인"이 성공하지 못한다 | ARB:2101-2108의 교체 분기 (`mut-no-replace`). 서비스의 죽음 알림(`mut-no-death-link-register`), 늘 저장하는 연결 id(`mut-no-saved-conn`). 죽은 owner의 알림이 오는 중의 거절은 세지 않는다 |
| `DeadOwnerEnds` | process가 죽은 화면이 owner로 남으면 그 죽음의 알림이 오는 중이다 | 휴식 규칙이 사용을 세지 않고 다음 화면이 등록되지 않는다 | `linkGuardianScreenProcess`의 link (`mut-no-death-link-owner`)와 이미 죽은 process의 `OPENED`를 닫는 분기 (`mut-no-late-open`) |

"승인 offer 하나는 한 번만 쓰인다"는 넣지 않았다. offer는 매번 새 UUID이고 한 번 보내며 화면은 실행에 성공하면 `finish()`한다. 지워서 깨지는 코드 줄을 대지 못했다. WF:93의 중복 검사는 같은 broadcast가 두 번 올 때만 일한다.

### GuardianConfirmation 결과 (따로 적지 않은 것은 model만, 기기 미확인)

- mutant를 뺀 row에서 `LaunchOnlyCurrent`, `StaleSignalsIgnored`, `ServiceTimeoutArmed`, `ScreenTimerArmed`는 성립한다. `NewestConnectionKept`는 순서를 지키는 `all-*`에서 성립하고, 순서를 풀면 위반한다(GAA:373-374가 `!=`만 본다. 죽은 instance의 `STATE_REQUEST`가 새 instance의 것보다 늦게 와야 해서 실제로는 드물 것으로 추측한다). 시간 때문에 모든 선택을 한 번에 켠 row는 없다. 전부 켠 구성(check 3, 연결 2, 1,054,887 state)은 2026-12-24에 앞의 네 property(화면 쪽 ghost를 더하기 전)가 각각 한 번 성립했고, 지금 row(`all-*`)는 크기를 하나씩 줄인다. broadcast 순서를 푼 `unord-*`는 더 작다.
- 고친 발견 1 (`83873104`): 화면이 열린 뒤 main process만 죽으면 `CLOSED`가 없어 서비스의 owner가 죽은 화면으로 남았다. 다음 화면은 등록되지 않았고, 휴식 규칙은 사용을 세지 않았다. 둘 다 태블릿에서 재현했다(`device-tests/test-device-guardian-screen-death.ps1`). 지금은 화면이 `OPENED`에 process의 Binder를 넣고 서비스가 `linkToDeath`로 지켜본다. 링크를 지우면 다시 위반한다(`mut-no-death-link-*`).
- 고친 발견 2 (`2e18b134`): 확인 중이 아닌 화면이 다시 만들어지면 연결 id를 잃어, 등록 응답 전에 온 새 거부가 교체로 인정되지 않았다. 지금은 연결 id를 늘 저장하고 요청한 id로만 복원한다. 저장을 지우면 다시 위반한다(`mut-no-saved-conn`).
- 기록 (`strict-live-connection`): 허용을 보낸 서비스 연결이 사라진 뒤, 화면이 새 연결의 `STATE_REQUEST`를 듣기 전에 앱이 열릴 수 있다. 화면은 그 사이를 알 방법이 없다. 허용 판정은 옛 연결이 한 것이다.
- 지워도 위반이 없어 row가 없는 guard: ARB:2304의 연결 검사와 닫힘 owner 검사는 순서를 지키는 구성에서는 다른 검사가 막는다(새 instance에는 owner가 없다). CHECKING 중의 새 확인 거절(GAC:69-122의 guard)은 property에 영향이 없다. 지난 확인의 post와 평가는 check id가 달라 아무것도 하지 않는다. 결과를 받을 때의 check id 비교(GAA:1547)를 지우면 지난 확인의 `fail`이나 `remain`이 지금 확인을 끝낼 수 있다(state가 늘어난다). 앱 실행은 직전의 재확인이 막고, 이 효과를 보는 property는 없다. `matches`의 연결 generation 비교는 GEN1(`ddb7f4a0`)이 지웠다. destroy가 post를 버리고 check id를 다시 쓰지 않아 model의 step은 그대로다.

### GuardianConfirmation step과 code

| spec 요소 | code |
| --- | --- |
| `Approve`, `PressRetry` | GAA: `beginApprovalConfirmation` 1392, `retryApprovalConfirmation` 1411, `startConfirmationCheck` 1429, `queueOrSend` 1452, send 1474 |
| `ScreenTimer` | GAA: `awaitConfirmationAnswer` 1438 |
| `ScreenReceive` | GAA: state request 358, registered 397, `handleConfirmationResult` 1538, `handleAllowedOffer` 1593 |
| `Launch` | WF:117-189, GAA:1627, 1708-1746 |
| `CloseScreen`, `NewIntent`, `ConfigRecreate` | GAA: `onStop` 1829-1835, `onNewIntent` 716, `onSaveInstanceState` 582, `restoreConfirmationState` 620 |
| `ProcessDeath`, `NewScreen` | main process만 죽는다. ARB: `openGuardianScreenFromOverlay` 1048-1056 |
| `OwnerProcessDied` | ARB `GuardianScreenLink.binderDied`가 post하는 `onGuardianScreenProcessDied`. 이미 죽은 process의 늦은 `OPENED`는 `SvcOpened`의 한 분기(`linkGuardianScreenProcess`의 `RemoteException`)다 |
| `SvcReceive` | ARB: `receiveGuardianScreenOpened` 2070, closed 2165, `receiveGuardianApprovalCheck` 2291, offer invalidated 2422, launch failure 2451. GAC:50-201 |
| `Handle` | ARB:2553-2590, 2743-2780, 2793-2967 (refresh lane과 저장소 읽기 뒤의 post를 한 항목 `work`로 묶었다) |
| `TimeoutFires`, `TimeoutRuns` | ARB:2401-2412, `timeOutGuardianConfirmationIfCurrent` 3036 |
| `Destroy`, `Connect` | ARB: `onDestroy` 1601, 새 instance의 `STATE_REQUEST` 739-747 |

### GuardianConfirmation 가정과 한계

- 시계가 없다. 걸린 timer는 언제든 울린다. 서비스 10초(`CONFIRMATION_TIMEOUT_MS`)와 화면 12초(`CONFIRMATION_ANSWER_LIMIT_MS`)의 관계, 평가 만료 시각은 model 밖이다.
- broadcast는 방향마다 보낸 순서로 온다(`Fifo=TRUE`). Android가 이를 보장한다는 근거를 따로 확인하지 않았다. `unord-*` row는 순서를 풀어 앞의 네 property를 작은 크기로 본다(`LiveScreenRegisters`는 보지 않는다). 중복 배달은 없다. 서비스가 올라와 있지 않을 때 보낸 broadcast는 사라진다.
- 앱 실행 한 step: `launchConfirmedTargetIfCurrent`(GAA:1627-1660)가 identity를 마지막으로 비교하고 `startActivity`를 부르기까지 suspend 지점이 없다. 그래서 `LaunchOnlyCurrent`의 화면과 check id 부분은 model에서 그 재확인과 같은 식이다. property가 새로 보는 것은 재확인을 빼면 어떻게 되는지와 연결 번호다.
- 평가 결과, 전면 여부, 잠금, 정책 fingerprint, 대상 앱 조회는 변수가 아니라 선택이다.
- 크기: 화면 요청 2, operation은 화면마다 1, check id 3, 연결 2. 첫 앱 실행에서 멈춘다. liveness(결국 열린다)는 보지 않는다. 도달 확인은 `thin-witness`와 `witness-*`다.
- 같은 요청 id로 새 process에서 돌아온 화면은 그리지 않았다. 이 경우는 instrumented test `theOldProcessDeathKeepsAScreenThatReturnedFromANewProcess`가 본다. 죽음 알림은 언제든 올 수 있고, 결국 온다는 것은 Binder의 약속이라 가정한다.
- 그리지 않은 것: offer id, `onStart`의 반복 `OPENED`, 늦은 refresh 실패(ARB:2583-2587), 잘못된 receipt(ARB:2315-2329), "남은 시간" 뒤의 두 번째 승인. state를 줄인 근거는 `.tla` 머리 주석에 있고 증명하지 않았다.

## 위치

폐기한 check는 `retired/`에 있다.

### GuardianDismissal sync 메모 (2026-12-10)
- 아래는 지금도 쓰는 항목만 남긴 것이다. commit마다의 sync 기록은 `git show 9444155d:.claude/skills/formal-app-rule-ready/SKILL.md`에 있다. 여기의 line 번호는 옮기지 않으며 항목을 쓴 때의 것이다.
- 기기 확인: A 뒤 남은 값 없는 trigger(harness `Inject-TestAppRules`의 refresh)로 자연 run 7/10, B1 patch 아래 3/3 같은 dismissal이 났다(`.scratch/architecture-test-cleanup/issues/R1-guardian-retry-supersede-regression.md` "수정 A"). model의 A 위반과 같은 모양.
- (2026-12-16) 코드로 model을 반박해 보았다. `WORKER_REPLACED`는 코드에서 일어날 수 있다(`ensureDecisionWorker` 1085-1100이 준비 안 된 worker를 REPLACEMENT로 멈추고 새로 설치한다. 1715-1730의 `onRepeatedRejection`도 같다). 그래도 model 밖에 둬도 된다. 옛 worker의 outcome은 `classifyGuardianOutcomeLocked`에서 revision 비교 전에 WORKER_REPLACED가 되어(3688) offer도 실패도 없이 trigger 하나만 낸다(3316). 그 효과는 "outcome이 버려진다(SUPERSEDED와 같다)"와 free한 `GLaunch`의 합이다. 새 worker는 설치할 때 현재 revision의 runtime을 받는다(1085-1100의 `acceptedRuntime`).
- (2026-12-17, `c04ccaf6`) `refreshLane`(`Dispatchers.IO.limitedParallelism(1)`)은 `Mutex`와 한 가지가 다르다. 취소 중에도 lane은 앞선 읽기가 끝나야 풀린다. `Mutex`의 대기는 취소 즉시 끝났다. destroy는 `scope.cancel()`만 부르고 자식을 기다리지 않아 model의 step에는 나타나지 않는다.
- (2026-12-17) lock 없이 안전한가(main 밖에서 model 상태를 쓰는 곳이 없는가): release의 `checkOwner`는 아무것도 하지 않으므로 호출처로 확인했다. model 상태의 쓰기(`latestRuntimeRevision` 911, 3700, `appliedSettings` 768, 1084, `setupReady`, coordinator owner와 phase, `decisionWorker`와 token)는 모두 main task다: `doAppRuleCheck`는 `AppBlockerService.onAccessibilityEvent`가 직접 부르고(serviceScope의 Default worker는 ARB를 부르지 않는다), receiver는 기본 handler(main)에 등록되고, wake는 `AndroidAppRuleWakeScheduler`의 receiver가 부르고, IO coroutine(collector, refresh receiver, 보호자 refresh, dismissal 읽기, gate 읽기, package receiver, notification 계산)은 읽기와 `postToOwner`만 한다. `AndroidAppRuleWakeScheduler`는 `Handler(Looper.getMainLooper())`와 main에 등록된 receiver로 `handleWake`를 부르고(`AppRuleDeps.kt:190`에서 만든다) 자기 `synchronized(lock)`은 registrations 표만 지킨다. `scope.launch`는 `triggerSettlementCatchup`(2122)과 `startPluginSettlement`(2157)에도 있다. 앞의 것은 `reconcileSettlement` 뒤 `postToOwner("settlement catchup")`로만 돌아오고, 뒤의 것은 plugin 정산(`settleEnded`)만 돌려 model 상태를 쓰지 않는다. `GuardianApprovalEvaluationTestGates`(`blockers/GuardianEvaluationTestGate.kt`)의 `synchronized` 넷은 debug test gate의 것이고 `SerializedDecisionWorker`의 `stateLock`과 `drainMonitor`는 c1b 이전부터 있으며 둘 다 model step 밖이다. 사용 reset은 `AppUsageTracker`가 `mainHandler.post`로 부른다.
- (2026-12-22) **읽기 실패는 여전히 model 밖이다.** `SettingsCollectorRetryTest`와 기기 실행이 본다.
- (2026-12-22) 받은 broadcast의 처리가 던지는 경우는 전에도 지금도 model 밖이다.
- (2026-12-24) **옛 commit의 줄은 `ARB:`로 쓰지 않는다.**
- (2026-12-24, 범위 확인) `SettingsOwner`의 성립 row 8개를 `Bs={1,2}`로 넓혀도 모두 성립했다(각 72초에서 105초, tsv에는 넣지 않았다).
- (2026-12-24) **한 검사가 한 시간 이상 걸릴 것 같으면 먼저 model이 필요 없이 복잡한지 본다.** 볼 곳: 아무도 다시 읽지 않는 값, 앞이나 뒤 step과 합쳐도 되는 step, 서로 바꿔도 되는 id, 결론이 난 뒤에도 이어지는 실행, 하나만 따라가도 되는 여러 요청.
- (2026-12-24, `GuardianDismissal.tla`의 `STATE REDUCTIONS` 비교) 설정 12개와 invariant 6개(property 3, witness 3)의 72칸 가운데 64칸을 옛 model로도 돌렸고 판정이 모두 같다. 나머지 8칸은 비교하지 못했다. `ab-u2` 6칸은 옛 model이 끝나지 않아서, `cur`의 `DismissCurrentAtSend`와 `WitnessMisDropped` 두 칸은 옛 model을 중간에 멈춰서다. **같다는 것은 논증하고 비교한 것이지 증명한 것이 아니다.**
- (2026-12-24) DataStore 1.2.1 -> 1.3.0(`1559ad0c`): `SettingsOwner.tla`의 collector 가정을 다시 봤다. 1.3.0의 `DataStoreInMemoryCache.tryUpdate`는 새 `Data`의 version이 더 클 때만 값을 바꾼다(bytecode). 구독 순간에 마지막 값을 놓치던 결함(b/431787506)은 1.3.0에서 고쳐졌다. 태블릿 probe는 3724번 중 0번 놓쳤다(1.2.1은 23번 중 10번). 읽기가 실패한(`ReadException`) 뒤에 더 낮은 version이 들어올 길은 소스에서 추론만 했고 재현하지 않았다. model은 이 경우를 다루지 않는다. process 사이 알림의 구현은 읽지 않았다.
- (2026-12-25) `b77cef35`: 화면의 확인 상태가 `GuardianScreenConfirmation` 값 하나가 됐다. `scr`의 `chk`, `fail`, `ck`, `cc`가 그 값의 `phase`, `checkId`, `askedConnectionId`다. step과 property는 그대로다.
- (2026-12-25, `8ae28bae`) **그 고침 전의 통과는 이 코드의 증명이 아니었다.** `CollPost`는 받은 값을 늘 게시했다. 코드보다 낙관적인 model이라 `SettingsConverge`가 성립했다. 지금은 코드가 model과 같다. 옛 조건은 `DropGuard="acceptByReady"`로 넣었고 `vacuity-acceptbyready-converge`가 위반을 7 step으로 찾는다. **값을 버리는 조건문은 통과한다고 가정하지 말고 step으로 그린다.**
- (2026-12-25, `d43f3ba9` -> `b17f12bf`) 덮는 코드의 변경 셋을 읽었고 step과 property에 영향이 없다. (1) `b17f12bf`: 화면이 꺼졌거나 잠겼으면 runtime 발행이 앱 평가 없이 끝난다. worker는 새 runtime을 분류보다 먼저 받고(`process` 첫 줄 `acceptRuntimePublication`), 보호자 평가와 자동 닫기 확인은 `applyAndSubmitRuntimePublication`이 발행과 따로 줄에 넣는다. 그래서 "검사 중의 owner task는 outcome을 낸다"는 가정은 그대로다. (2) 같은 commit이 `legacyDisplayState`를 둘로 나눴다. 잠금은 model에서 변수가 아니라 선택이고, 세 호출처의 `UNLOCKED` 판정은 바뀌지 않는다. (3) `789b4fe2`: `stop()`의 인자와 결과를 지웠다. 읽는 곳이 없었다. 이 판단은 코드 읽기이고 model을 다시 돌리지는 않았다(식이 그대로다).
- (2026-12-25, `b17f12bf` -> `2f6281cd`) 덮는 코드의 변경 넷을 읽었고 step과 property에 영향이 없다. (1) `e2aac188`: 가림막 확인을 다시 예약한다. (2) `86554f4a`: 규칙 변경 결과는 가림막의 걷기 대기를 건드리지 않고, `checkCurrentlyVisibleApplications`가 읽은 화면이 그 대기를 바꾼다. (3) `41adf4f8`: 그 호출의 예외를 안에서 잡아 뒤의 앱 확인이 이어진다. (4) `2f6281cd`: 그 호출을 분류 뒤로 옮겨 앞에 보인다고 판정된 앱을 더한다. 가림막은 model 밖이고, 네 변경은 revision, 설정, 보호자 확인을 읽거나 쓰지 않는다. 이 판단은 코드 읽기이고 model을 다시 돌리지는 않았다(식이 그대로다).
- (2026-12-26, `2f6281cd` -> `94347e91`) 덮는 코드의 변경을 읽었고 step과 property에 영향이 없다. 가림막에 넘기는 인자 하나, 접근성 event의 시각을 옮기는 계산, 보호자 화면이 Todo 제안을 읽는 자리(`timeAnswerFor`, `offerFor`)다. 셋 다 revision, 설정 적용, 보호자 확인을 읽거나 쓰지 않는다. `ForegroundEvidenceModule`의 분기를 합친 것은 model 밖이다. `DataStore.kt`의 변경은 model에서 환경(저장소에 쓰는 쪽)이다. 식은 그대로이고 89 row를 다시 돌렸다.
- (2026-12-26, `94347e91` -> `c38fc01c`) 변경 하나를 읽었고 step과 property에 영향이 없다. `checkCurrentlyVisibleApplications`가 최근 event만 있는 앱을 바로 확인하지 않고 이미 있는 재시도 뒤에 확인한다. 이 model은 앱 확인을 그리지 않는다. 89 row를 다시 돌렸다.
- (2026-12-26, `c38fc01c` -> `6a76c66b`) 덮는 코드의 변경 하나를 읽었고 step과 property에 영향이 없다. `applyBlockOverlay`가 거부 판정을 가림막에 넘긴 뒤 `effects.closePictureInPicture`를 부른다. 기다리지 않고 돌아오며 revision, 설정, 보호자 확인을 읽거나 쓰지 않는다. 가림막은 model 밖이다. 식은 그대로이고 89 row를 다시 돌렸다.
- (2026-12-26, `6a76c66b` -> `e87a3071`) 덮는 코드의 변경 둘을 읽었고 step과 property에 영향이 없다. `AppRuleDeps.kt`는 PiP 닫기의 이름만 바뀌었다. 가림막이 있는 동안 1초마다 `postVisibleApplicationCheck(REFRESH)`를 부른다. 이미 있는 화면 확인과 같은 길이고, 설정 trigger가 아니므로 revision을 올리거나 설정을 적용하지 않는다. 앱 확인과 가림막은 model 밖이다. 앞 sync가 `SettingsOwner.tla` 머리글의 commit을 옮기지 않은 것도 바로잡았다.
- (2026-12-27, `e87a3071` -> `2d3f570a`) 덮는 코드의 변경을 읽었고 step과 property에 영향이 없다. `AppRuleBlocker.kt`에서 아무도 부르지 않던 관찰 hook, 재확인 receiver, `scheduleRecheck`를 지웠다. 알람은 그대로 `onWakeFromScheduler`로 온다. `DataStore.kt`의 누적 추가시간 저장은 규칙 판정을 하나 더 하지만 transaction 하나로 끝나고, 거절하면 받은 값을 그대로 돌려주는 것도 같다. 규칙을 다시 읽는 순서는 그대로다.
