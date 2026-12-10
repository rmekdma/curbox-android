---
name: formal-app-rule-ready
description: 새 service 연결의 app rule enforcement가 옛 연결의 refreshMutex holder를 기다리지 않고 ready가 되는지, 그리고 초기 설정 읽기가 더 새로운 설정을 덮어쓰지 않는지, 보호자 화면 auto-dismiss가 저장소보다 낡은 설정의 평가로 나가지 않는지 TLA+로 model check한다. AppRuleBlocker setup, 설정 collector, readInitial, refreshMutex, publishGuardianDismissal, refresh trigger를 바꾸거나 SC2, C1b, R1, E1a 작업을 할 때 쓴다.
---

# formal-app-rule-ready

재연결 때 app rule의 "ready"를 TLA+로 확인한다. 실제 Kotlin 코드를 돌리지 않는 model check다.
`.cursor/skills/verify-app-rules`도 TLC model check다(규칙 집계와 보호자 승인 offer). 이 skill은 재연결 때의 ready 인계를 다룬다. 둘 다 형식 검증이고 범위가 다르다. 기기 test(`AppRuleReadyOnFirstSettingsTest`, `AppRuleBlockerDestroyFaultRedTest`)를 대체하지 않는다.

## 실행

repo root에서 한 명령(Git Bash 기준, 확인함):

```
/c/Users/DELL/.pixi/bin/python.exe .claude/skills/formal-app-rule-ready/run_checks.py
```

- 인자 없이 돌리면 모든 row를 돈다(89 row, 약 17분, 거의 `SettingsOwnerInitRead`. `GuardianDismissal` 21 row는 약 5분). 빠른 확인은 `run_checks.py ReadyAcross`(14 row, 수 초)다. 보호자 dismissal만은 `run_checks.py GuardianDismissal`이다(주의: filter가 label에도 걸린다).
- 마지막 줄 `ALL ROWS MATCH`와 exit code 0이면 모든 row가 기대와 같다. `violated`가 기대인 row는 TLC가 trace를 찾아야 통과다. 실패할 수 없는 check는 아무것도 증명하지 않는다.
- 실행할 때마다 돌린 row만 `results/<spec>.tsv`에 다시 쓴다. 표를 읽기 전에는 filter 없이 돌려라.
- Java: `C:\Program Files\Eclipse Adoptium\jre-25.0.3.9-hotspot\bin\java.exe`. Jar: `C:\Users\DELL\.tla\tla2tools.jar`. `TLA_JAVA`, `TLA_JAR`로 바꾼다. TLC 상태 파일은 temp dir(`TLC_META`)에 쓰고 repo에 남기지 않는다.
- TLC 버전: jar가 `TLC2 Version 2.19 of 08 August 2024 (rev: 5a47802)`로 찍는다. 예전 repo 메모의 "v1.7.4"는 tla2tools release 번호로 추정한다(미확인).
- 이 spec은 weak fairness를 쓴다. repo의 "fairness 없이 수렴" 규칙(규칙 6)과 다르다. "결국 ready가 된다"는 liveness 주장이기 때문이다.

## 구성과 sync commit

| 구성 | Mode | commit | 기대 |
| --- | --- | --- | --- |
| a. tip | `tip` | sync commit `f461393e` (이 구성에만 해당. `2d8ff508` 이후 8 commit을 읽었고 이 model의 모양은 그대로, line 표만 갱신) | `ReadyEventually` 성립. 기기도 통과. |
| b. 첫 값을 lock 아래 post, 초기 읽기 없음 | `firstUnderLock` | commit을 기술하지 않는 target 구성 | `ReadyEventually` 위반. 기기도 실패(3 test). |
| c. SC2 목표: 초기 읽기 없음, lock 없음 | `noLock` | commit을 기술하지 않는 target 구성 | 성립. model만. |

구성 b는 SC1 첫 시도(branch `work-sc1`, commit `42a3eebd`)에서 왔다. 이 check가 실패할 수 있다는 증거로 남긴다. 그 commit으로 sync하지 마라.

`SettingsOwnerInitRead.tla`는 원본 `SettingsOwner.tla`("main이 상태를 소유"하는 설계)에 초기 읽기를 더한 것이다. 원래는 코드에 없던 target design이었고 sync commit이 없었다. `508928c1`~`5a68144b`가 그 설계를 코드에 넣었으므로(collector 값만 설정 값이고, refresh와 보호자 refresh는 값 없는 trigger이며, identity와 revision은 owner의 apply 함수 안에서 `latest+1`로 잡는다) 이제 이 spec은 코드를 기술한다. sync commit은 `f461393e`이고, 이 spec은 이 commit에서 처음 코드와 한 줄씩 대조했다. 그래서 이 spec의 위반은 model만 본 것이 아니라 코드의 bug 후보다(아래 결과). 원본과 달라진 곳은 gate의 SUPERSEDED 분기 하나뿐이라 `InitRead=FALSE`는 원본과 같은 state 수가 아니다.

sync commit은 코드와 아래 line 표를 다시 확인한 뒤에만 옮겨라. model이 통과한다고 옮기지 마라.

## property (쉬운 문장과 피해)

### ReadyAcrossReconnect.tla (liveness, 연결 2개, 공유 lock 1개)

| property | 쉬운 문장 | 실패하면 생기는 피해 |
| --- | --- | --- |
| `ReadyEventually` | 옛 연결의 lock holder가 무엇을 하든 새 연결은 결국 ready가 된다. | 재연결 뒤 멈춘 옛 refresh가 돌아올 때까지, 안 돌아오면 계속 app rule이 아무것도 막지 않는다. |
| `ReleaseImpliesReady` (대조) | 옛 holder가 lock을 놓으면 새 연결은 ready가 된다. | 이게 깨지면 holder 의존이 아니라 model 오류다. |
| `NoStaleReady` | 옛 연결의 첫 설정 message가 새 연결을 ready로 만들지 않는다. | 옛 값이 새 연결에 적용되거나 너무 일찍 ready가 된다. |
| `ReadyNeedsOldRelease` (의존) | ready는 옛 holder가 놓은 뒤에만 가능하다. | 구성 b에서만 성립해야 한다. 위반이면 ready가 holder에 의존하지 않는다는 뜻이다. |

### SettingsOwnerInitRead.tla (safety, 연결 1개, lock 없음)

`SettingsOwner.tla`(`.scratch/architecture-test-cleanup/invariants/tla/`, 수정 안 함)의 복사본에 초기 읽기와 gate의 SUPERSEDED 분기를 더했다. `InitRead=FALSE`의 verdict는 원본과 같지만 SUPERSEDED 때문에 state 수는 다르다(원본 115936).

| property | 쉬운 문장 | 실패하면 생기는 피해 |
| --- | --- | --- |
| `SettingsConverge` | 아무것도 진행 중이 아니면 적용된 설정이 저장된 설정과 같다. | 사용자가 저장한 규칙과 다른 규칙이 계속 집행된다. |
| `NoLostUpdate` | 적용된 값이 collector에서 받은 값 아래로 내려가지 않는다. | 설정 변경이 조용히 되돌려진다. |
| `NoRegress` | 더 새로운 값을 옛 값이 덮어쓰지 않는다. | 규칙이 잠시 옛 버전으로 돌아간다. |
| `NoRuntimeRefusalFail` | 설정이나 revision 처리 때문에 보호자 확인이 FAILED로 끝나지 않는다. | 설정만 바뀌어도 승인 흐름이 실패한다. |
| `NoAllowedThenFailed` | ALLOWED를 낸 확인이 나중에 FAILED가 되지 않는다. | 사용자에게 허용을 보여 주고 거절한다. |
| `AllowedFresh` | ALLOWED는 gate가 읽은 저장 값과 같은 설정으로만 나간다. | 오래된 설정으로 허용한다. |
| `NoStuckCheck` | 모든 refresh가 끝난 뒤 CHECKING 확인이 gate 때문에 멈춰 있지 않다(timeout까지). | 확인이 timeout까지 아무 일도 없다. |
| `AllowedCurrentRevision` | ALLOWED는 최신 runtime revision의 outcome으로만 나간다(옛 revision은 SUPERSEDED로 trigger도 실패도 없이 끝난다, 9b820411). | 이미 새 평가가 대기 중인 옛 결과로 허용한다. model의 SUPERSEDED 분기에 대한 회귀 guard다. `noRevGate`로 이 분기를 빼면 위반이지만 이 property는 그 guard를 그대로 되풀이하므로 새 property를 지켜 주는 증거로는 약하다. SUPERSEDED가 trigger 없이 끝나도 되는 근거(새 publication이 평가를 대기시킨다)는 `*-vacuity-noeval-nostuck` row가 지킨다. |

결과(f461393e 코드 기준, 기기에서는 재현하지 않았다):

- `InitRead=TRUE`에서 `SettingsConverge`, `NoLostUpdate`, `NoRuntimeRefusalFail`, `NoAllowedThenFailed`, `AllowedFresh`, `NoStuckCheck`는 성립한다.
- `NoRegress`는 위반이다(row `init-design-regress`, 7 step). 코드 말로 옮기면: (1) collector가 값 1을 받고 `refreshMutex.withLock`(ARB:808)에서 기다린다. (2) 저장소가 2가 된다. (3) `readInitial`(ARB:838)이 2를 읽고 `applyFirstSettings`가 2로 ready가 된다. (4) 기다리던 collector 작업이 돌 때 `applyFirstSettings`는 false를 돌려주고(ARB:870-873), `applyAndSubmitRuntimePublication`(ARB:1207)이 옛 값 1을 적용한다. (5) collector가 2를 내면 다시 맞는다(`SettingsConverge`는 성립). 7 step 모두 코드에서 일어날 수 있다. 같은 경로가 sync 이전 `2d8ff508` ARB:813-830에도 있었으므로(값이 ready 전이면 reservation이 null이라 apply 때 새로 잡는다) C1a-2pre commit이 만든 것이 아니다. 피해: 저장소가 2가 된 뒤 collector가 2를 낼 때까지 잠시 옛 규칙 1이 적용된다. 보호자 허용은 gate가 SETTINGS_DIFFER로 막는다. 처음에 이 row의 기대를 `holds`로 적었고 관측 뒤 `violated`로 바꾸어 `# FINDING` 주석을 달았다. model을 고치지 않았다.
- 깨진 변형 `initNoGuard`(main이 ready 뒤에도 초기 값을 적용): `SettingsConverge`, `NoRegress`, `NoLostUpdate` 모두 위반. ARB:870-873의 guard가 필요하다는 증거다.

## GuardianDismissal.tla (R1: 낡은 설정의 평가로 나가는 auto-dismiss)

새 spec이다(기존 spec 미수정). 연결 1개, 정착한 상태(ready, 보호자 화면 열림, 확인 CHECKING 또는 TIMED_OUT, store = applied = worker accepted = 1)에서 시작한다. sync commit `f461393e`. `git diff f461393e 7217aec9`에서 아래 파일(ARB, SDW, DataStore.kt, BootReceiver.kt, AppUsageTracker.kt, GuardianApprovalCoordinator.kt)은 바뀌지 않았다.

한 model step은 한 code step이다: StoreWrite(DS:375-381, :1044, :1272, BootReceiver:138), WriteSend(같은 함수의 sendAppRuleRefreshBroadcast, 별도 step), USend(ARB:1692, AppUsageTracker:442), BRecv(ARB:2189-2194), BPost(ARB:2200-2207), Observe/CollPost(ARB:796-834), Wake(ARB:2435-2437, 2706, 3868 -> 3108-3121), GLaunch/GPost(ARB:3083-3106), Timeout(GuardianApprovalCoordinator.kt:194-195), RunTask(main 한 task: ARB:1207-1235 apply, revision+1 1214, publication 제출 1224, `enqueueGuardianDismissalCheck` 1230; dismissal outcome task는 ARB:1117 -> 3125-3172), WorkerStep(SDW:400-415 loop, publication 수락 1374-1381, dismissal 평가 797-836, accepted runtime을 읽음 801), DRead/DDecide(config B만, ALLOWED의 ARB:3325, 3663-3694와 같은 모양). publication과 dismissal 요청은 같은 FIFO channel(SDW:347, :447, :478)을 지난다.

### property

| property | 정의 | 기대 |
| --- | --- | --- |
| `DismissFreshAtSend` | 보내는 순간 평가한 설정 버전 = store 버전 (`AllowedFreshAtSend`와 같은 strict 형태) | 모든 config에서 위반. collector가 아직 새 값을 안 준 창과 read-then-send 창이 있어서다. 창이 있다는 기록이다. |
| `DismissFreshAtCause` | 값 없는 원인(broadcast 보냄, usage reset broadcast, wake, guardian refresh 시작)이 생긴 순간의 store 버전 `cs`보다 평가한 버전이 작지 않다 | Current와 A는 위반, A0와 B는 성립. 아래 해석 참고 |

`DismissFreshAtCause`는 collector 값이 원인인 요청(cs = 0)을 보지 않는다. 그래서 A0(값 없는 원인이 전혀 없음)에서는 vacuous하게 성립한다. A0의 의미는 이 row가 아니라 `a0-atsend` 위반(collector 지연만으로 같은 낡은 dismissal, 12 step)에 있다. 모든 평가를 allowed로 둔다(최악). 평가 창(ARB:3139-3152)은 항상 current로 둔다. `b` row만 MaxVer=2다(MaxVer=3은 2.8 GB를 넘어 중단했다, 완료하지 못함).

### 결과(model만, 기기 미확인)

| config | 구성 | `DismissFreshAtCause` | 가장 짧은 반례 |
| --- | --- | --- | --- |
| Current | write 뒤 broadcast, 다른 trigger 있음 | 위반 (7 step, wake) | 쓰기 -> wake가 낡은 runtime으로 평가 -> 나감 |
| Current, broadcast만(`cur-bcast`) | R1 재현 | 위반 (11 step) | 쓰기, 쓴 직후 broadcast(DS:381), 받음(ARB:2189), trigger 게시(2207), timeout, 값 없는 trigger가 옛 설정을 새 revision으로 재publish(1259)하고 dismissal 요청(1230), worker가 새 publication을 수락하고 평가, outcome revision이 최신이라 3131 통과, 나감 |
| A | write 뒤 broadcast 제거, 나머지 유지 | 위반 (8 step) | 아래 세 trigger 각각이 혼자서도 위반 |
| A, usage reset만(`a-u`) | | 위반 (11 step) | 쓰기 두 번, usage reset broadcast, 받음, 게시, 같은 모양 |
| A, wake만(`a-w`) | | 위반 (8 step) | 쓰기 두 번, wake, 낡은 accepted runtime으로 평가, 나감 |
| A, guardian refresh만(`a-g`) | | 위반 (10 step) | 쓰기 두 번, check 중 refresh 시작, trigger 게시, 옛 설정 재publish, 평가, 나감 |
| A0 | A에서 다른 trigger도 제거 | 성립 (vacuous, 위 설명) | 없음. `DismissFreshAtSend`는 위반(12 step, collector 지연) |
| B | dismissal이 store를 읽어 runtime과 비교 | 성립 | `DismissFreshAtSend`는 위반(9 step, 읽은 뒤 쓰기) |
| A+B | | 성립 | 위와 같음 |

row 이름은 `checks-GuardianDismissal.tsv`. 깨뜨림(mutant): `b-vacuity-norev-atcause`(3131 revision 검사를 빼면 B도 위반), B에서 store 검사를 빼면 Current이므로 위반(`cur-*`). A0의 mutant는 A0에 trigger 하나를 더한 `a-u`, `a-w`, `a-g`, `cur-bcast`다. witness: `*-witness-sent`(A0 포함 모든 config에서 dismissal이 실제로 나감), `b-witness-misdropped`(B가 불일치에서 버림), `*-witness-trigsendok`(trigger 원인이어도 새 값이면 정상 dismissal이 나감, 정당한 닫기를 B가 막지 않는다).

## 각 요소가 가리키는 code (f461393e, `app/src/main/java/neth/iecal/curbox/blockers/AppRuleBlocker.kt`)

| spec 요소 | code |
| --- | --- |
| 공유 lock `refreshMutex` | 274 |
| collector 첫 값을 lock 아래 post (`CollAcquire`, `CollPostRelease`) | 808-826 (`refreshMutex.withLock { postToOwner("settings refresh") ... applyFirstSettings`). 42a3eebd에서는 816 |
| 초기 읽기, lock 없음 (`InitRead`, `InitPost`) | 837-849 (`readInitial` 838, `postToOwner("initial settings")` 839, 실패 catch 845-848); `AppRuleDeps.kt` `readInitial` |
| `applyFirstSettings`와 generation guard | 865-905, guard 870-873 |
| 옛 holder | refresh receiver 2200 (`withLock`, 안에서 package 읽기와 trigger post. 설정 읽기는 d43857c6에서 빠졌다), package 읽기 3936 (`reader.readLaunchablePackages()`, `refreshPackageScope` 3917), package receiver 3879, 보호자 refresh 3090 (lock 안은 post 한 번) |
| 재연결이 옛 scope를 cancel하고 새 scope를 만듦 | setup 681-722 (cancel 721); `destroyInternal`(2055)의 2110, 2158 |
| ready 판정 | `isReadyForChecks(connectionGeneration)` 4870 |
| 설정 owner (`SettingsOwnerInitRead`): collector 값 적용, revision+1 | `applyAndSubmitRuntimePublication` 1207-1235 (`latestRuntimeRevision+1` 1214) |
| 값 없는 trigger (`trig`) | `publishRefreshTrigger` 1241, `publishTriggerPublication` 1259 (`appliedSettings ?: return false` 1262). 호출처: refresh receiver 2189-2216, 보호자 refresh 3083-3107 |
| 보호자 gate (`GateRead`, `GateDecide`, SUPERSEDED) | handler 3325-3337, `classifyGuardianOutcomeLocked` 3663-3677 (SUPERSEDED 3674, SETTINGS_DIFFER 3675), 재분류 3405-3472 |

옛 holder가 cancel 뒤에도 lock을 쥐는 이유(source 확인): `refreshPackageScope`(3917)는 suspend가 아닌 blocking 함수이고, `withLock` body에 그 호출이 끝나기 전 suspension point가 없으며, 파일에 `NonCancellable`이 없다. `scope.cancel()`은 요청만 보내고 blocking 호출을 끊지 못해 읽기가 끝날 때까지 lock이 남는다. 기기 test `AppRuleBlockerDestroyFaultRedTest#pendingRefreshesCannotPublishAfterDestroyAndReconnect`는 package 읽기를 latch에 걸어 이를 재현한다. 초기 읽기도 같은 `scope`에서 launch(837)되므로 destroy가 cancel 요청을 보낸다(ticket의 "취소하지 않는다"는 서술과 다르다. 확인 못 한 것: production `readInitial`의 cancel 가능 여부, 42a3eebd에서 두 test가 "the read did not return"으로 실패한 정확한 원인, 보호자 호출처 3325-3520의 scope).

## `results/*.txt` 읽는 법

- `results/<spec>-<label>.txt`는 TLC 전체 출력이다. `Error:`와 `State N:`를 찾는다.
- `results/<spec>.tsv`는 표다. `match`가 모두 `PASS`여야 한다.
- liveness 위반의 trace는 `State N: Stuttering` 또는 `Back to state`로 끝난다. `b-42a3eebd-ready`: 옛 message를 main이 버리고, collector가 첫 값을 관측하고, `lock = "old"` 때문에 더 갈 수 없다(3 step).
- `Temporal properties were violated`는 liveness, `Invariant ... is violated`는 safety다. `error`는 TLC가 못 돈 것이다(syntax, constants). 파일 첫 줄을 읽어라.

## 실패가 bug인지 model 오류인지 가리는 법

1. trace를 pstack `/statechart` skill로 읽는다.
2. 성립해야 하는 row가 위반인데 trace에 code에 없는 step이 있으면 model 오류다. spec을 고치고 이유를 적는다.
3. trace의 모든 step이 위 표의 line에 대응하면 bug 후보다. 앱 bug라고 부르기 전에 Kotlin entry point에서 재현한다(위 test처럼 옛 holder를 latch에 건다). 그 전까지 `model only`다.
4. row를 통과시키려고 fairness를 바꾸지 마라. `OldRelease`에 fairness를 주면 구성 b가 통과해 check가 무의미해진다.
5. code에 없는 상태나 guard를 model에 넣지 마라.

## 가정과 다루지 않는 것

- 구성 a는 `readInitial`이 성공한다고 가정한다(`InitFail=FALSE`). row `sens-tip-initread-fails`가 위반이다: 초기 읽기가 실패하면 tip도 lock을 기다린다. tip의 readiness는 그 읽기의 성공에 기댄다.
- 옛 holder는 model이 원하는 만큼 멈춰 있을 수 있다. 실제 PackageManager 호출이 얼마나 걸리는지는 모델에 없다.
- 다루지 않는 것: trigger 사슬 종료, C1b의 permit drain, package scope 읽기 순서, 연결 둘 초과, 실제 코드 실행.
- `SettingsOwnerInitRead`는 연결 하나이고 lock이 없다.
- `SettingsOwnerInitRead`가 코드보다 넓게 잡은 곳(안전 property에는 보수적이다): (1) 보호자 outcome을 ALLOWED 상태에서도 만들고 gate도 거친다. 코드는 CHECKING에서만 평가를 대기시킨다(ARB:3174-3182, 그 밖은 CHECK_NOT_CURRENT). 그래서 `NoAllowedThenFailed`는 코드가 못 가는 상태에서도 본다. (2) 보호자 refresh(`GLaunch`)를 ready이고 확인 중이면 언제든 낸다. 코드는 확인 시작(ARB:2930), 거절 뒤 재개(2972), WORKER_REPLACED(3328, 3506), 평가 창 만료(3354, 3400, 3513) 때만 낸다. (3) 적용한 설정은 항상 새 snapshot이다. 코드는 invalid snapshot이면 revision만 올리고 옛 snapshot을 남긴다(ARB:4007-4015, 4026).
- `SettingsOwnerInitRead`가 다루지 않는 것: WORKER_REPLACED(worker 하나만 있다), trigger가 받아들여지지 않을 때 `failGuardianCheckIfCurrent`(ARB:3101-3103, 연결이 끝났을 때만 일어나므로 `NoRuntimeRefusalFail`이 이 경로를 보지 못한다), package scope write(`writePackageScope`는 d43857c6 뒤 revision 비교 없이 owner에서 쓴다), `publishGuardianDismissal`(ARB:3125-3170).
- `publishGuardianDismissal`(ARB:3125-3172)은 `GuardianDismissal.tla`가 다룬다(위 section). `SettingsOwnerInitRead`에는 여전히 dismissal이 없다.

## 위치

`.claude/skills/formal-app-rule-ready/`는 git에 untracked다(`.cursor/`, `verification/`도 같다). commit할지는 사용자가 정한다.

### GuardianDismissal sync 메모 (2026-12-10)
- `40912b72`(merge 뒤 arch-test-cleanup)가 설정 쓰기 뒤의 refresh broadcast(위 WriteSend: DS:381, :1044, :1272, BootReceiver:138)를 지웠다. 그래서 지금 코드는 config `A`(PairBcast=FALSE, 다른 trigger 있음)에 해당하고, `Current`/`cur-*` row는 `40912b72` 이전 코드를 묘사한다. WriteSend가 인용하는 줄은 이제 없다.
- 기기 확인: A 뒤 남은 값 없는 trigger(harness `Inject-TestAppRules`의 refresh)로 자연 run 7/10, B1 patch 아래 3/3 같은 dismissal이 났다(`.scratch/architecture-test-cleanup/issues/R1-guardian-retry-supersede-regression.md` "수정 A"). model의 A 위반과 같은 모양.
- (2026-12-10 추가) `22856afe`(r1-b-final merge)가 B를 넣었다. 지금 코드는 config `A+B`에 해당한다. `DismissFreshAtCause` 성립, `DismissFreshAtSend`는 read-then-send 창으로 위반(E1a). 이 code 기준 sync commit: `22856afe`.
- (2026-12-10 추가) T1(`1393d1a0`, merge `9e9a70a1`)은 `postToOwner`, `checkOwner`, destroy의 제거만 주입된 `OwnerPost` port로 보낸다. production 기본값이 main looper handler라서 model이 묘사하는 동작은 그대로다. model은 다시 돌리지 않았고 sync commit(`22856afe`, 구성 a의 `f461393e`)은 옮기지 않았다. production 동작은 바뀌지 않았다.
