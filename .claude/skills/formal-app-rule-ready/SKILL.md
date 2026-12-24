---
name: formal-app-rule-ready
description: 설정 collector의 첫 값이 연결을 ready로 만드는 흐름, owner가 collector 값을 낡은 값으로 덮어쓰지 않는지, 보호자 화면 auto-dismiss가 저장소보다 낡은 설정의 평가로 나가지 않는지 TLA+로 model check한다. AppRuleBlocker setup, 설정 collector(collectSettingsWithRetry), applyFirstSettings, publishGuardianDismissal, refresh trigger, guardian gate를 바꾸거나 R1, E1a 작업을 할 때 쓴다. 보호자 승인 뒤 보호자 화면과 서비스가 주고받는 확인(GuardianApprovalActivity의 확인, 재시도, 재등록, timer, GuardianApprovalCoordinator, service connection id, check id)을 바꿀 때도 쓴다. 재연결 때 옛 연결의 refreshLane 점유자를 기다리는 문제(SC2, C1b)는 setup이 single-use가 되어(c57d3325) 코드에서 일어날 수 없으므로 model을 폐기했다. 초기 읽기와 그 NoRegress 발견도 SC2가 지웠다(retired/).
---

# formal-app-rule-ready

app rule의 설정 적용, 보호자 auto-dismiss, 보호자 승인 뒤의 확인을 TLA+로 확인한다. 실제 Kotlin 코드를 돌리지 않는 model check다. spec은 셋이다: `GuardianConfirmation.tla`(아래 마지막 section)와 `SettingsOwner.tla`(collector의 첫 값이 연결을 ready로 만들고, main owner가 이후 값을 적용하고, 보호자 gate가 ALLOWED를 내는 흐름)와 `GuardianDismissal.tla`(auto-dismiss의 낡은 평가). 뒤의 둘은 연결 1개를 모델링하고, 그 가정은 이제 코드가 지킨다: `AppRuleBlocker.setup`은 instance당 한 번, destroy 뒤에는 받지 않는다(ARB:506-509, `c57d3325`). 별도의 초기 읽기는 SC2가 지웠다. collector 앞에서 한 번 돌던 `prepare`(compaction)는 `30f93946`이 지웠다.
`verify-app-rules`도 TLC model check다(규칙 집계와 보호자 승인 offer). commit하지 않은 local skill이라 다른 checkout에는 없다. 둘 다 형식 검증이고 범위가 다르다. 기기 test(`AppRuleReadyOnFirstSettingsTest`, `AppRuleBlockerDestroyFaultRedTest`)를 대체하지 않는다.

## 실행

repo root에서 한 명령(Git Bash 기준, 확인함):

```
/c/Users/DELL/.pixi/bin/python.exe .claude/skills/formal-app-rule-ready/run_checks.py
```

- 인자 없이 돌리면 모든 row를 돈다(89 row. 2026-12-24에 동시 작업 4개로 `GuardianConfirmation`의 33 row가 103초, 나머지 55 row가 68초였다). 고치는 동안은 filter로 관련 row만 돌리고, 끝낼 때 전체를 한 번 돌려라.
- row 4개를 동시에, 하나에 TLC worker 1개로 돌린다. worker가 1개라 state 수와 depth가 매번 같다. `TLC_JOBS`, `TLC_WORKERS`, `TLC_HEAP_MB`로 바꾼다. heap을 너무 줄이면 바로 실패하지 않고 GC만 돌며 오래 멈춰 있을 수 있다.
- filter: `run_checks.py GuardianDismissal`처럼 spec 이름이나 label의 일부를 준다(label에도 걸린다). 맞는 row가 없으면 exit code 2다.
- 마지막 줄 `ALL ROWS MATCH`와 exit code 0이면 모든 row가 기대와 같다. `violated`가 기대인 row는 TLC가 trace를 찾아야 통과다. 실패할 수 없는 check는 아무것도 증명하지 않는다.
- results 정책: filter로 돌려도 `results/<spec>.tsv`에서 돌린 row만 바꾸고 나머지는 둔다(checks-*.tsv 순서, checks에서 사라진 label은 버린다). `results/*.tsv`만 tracked이고, `results/*.txt`(TLC 전체 출력, 시각과 pid가 찍힌다)는 `.gitignore`다. 같은 코드로 연달아 두 번 돌려도 `git status`가 변하지 않는다. `cfg/`도 매번 같은 내용이라 tracked다.
- Java: `C:\Program Files\Eclipse Adoptium\jre-25.0.3.9-hotspot\bin\java.exe`. Jar: `C:\Users\DELL\.tla\tla2tools.jar`. `TLA_JAVA`, `TLA_JAR`로 바꾼다. TLC 상태 파일은 temp dir(`TLC_META`)에 쓰고 repo에 남기지 않는다.
- TLC 버전: jar가 `TLC2 Version 2.19 of 08 August 2024 (rev: 5a47802)`로 찍는다. tla2tools release 번호로는 v1.7.4다. jar의 SHA-256은 `936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88`이다.
- 세 spec 모두 INVARIANT(safety)이고 fairness를 쓰지 않는다. `run_checks.py`는 `PROPERTY`(temporal, fairness 필요) row도 돌릴 수 있지만 지금 쓰는 row는 없다.

## sync commit

| spec | sync commit | 근거 |
| --- | --- | --- |
| `GuardianConfirmation.tla` | `64111724` | 이전 `2e18b134`(step을 바꾸지 않았다. 맨 아래 2026-12-25 memo), `e00e44e9`(처음 만든 spec). 화면 process의 죽음을 지켜보는 코드(`83873104`)와 연결 id를 늘 저장하는 코드(`2e18b134`)를 model에 넣었다. 2026-12-24부터 `remap_lines.py`가 이 spec도 옮긴다. |
| `SettingsOwner.tla` | `64111724` | 이전 `2e18b134`(8ae28bae만 step에 닿는다. 맨 아래 2026-12-25 memo), `1559ad0c`(step을 바꾸지 않았다. 맨 아래 memo), `4d00357c`(step을 바꾸지 않았다. 맨 아래 memo), `0b72facf`(step을 바꾸지 않았다. 맨 아래 memo), `111a90a6`(step을 바꾸지 않았다. 맨 아래 memo), `72681d57`(step을 바꾸지 않았다. 맨 아래 memo), `7dbac63e`(step을 바꾸지 않았다. 맨 아래 2026-12-23 memo), `9f150a9a`(receiver 격리만 더했다. 맨 아래 memo), 이전 `c09fccd6`(`c09fccd6..9f150a9a`의 app code 변경은 P1이다. step을 바꾸지 않았다. 맨 아래 2026-12-22 memo), `c04ccaf6`(`c04ccaf6..c09fccd6`의 app code 변경은 lock과 permit과 drain 제거, A2, ticket 10, SC3, SC4다. 모두 이 model의 step을 바꾸지 않았다. 맨 아래 2026-12-17 memo), `e0f48565`(그 사이 변경은 c1b-b 하나다. `refreshMutex`를 `refreshLane`으로 바꿨고 `withLock` 네 자리가 1:1로 옮겨졌다. 맨 아래 c1b-b memo), `d24e307e`, `5cfa52a5`, `87850621`(그때 이름은 `SettingsOwnerInitRead.tla`), 그 전 `55047088`, `f461393e`. `d24e307e..e0f48565`의 app code 변경은 `AppRuleBlocker.kt`의 `publishGuardianDismissal`과 `guardianDismissalIntent`뿐이고(c1b-a) 이 model에는 dismissal이 없어서 step이 그대로다(맨 아래 c1b-a memo). `5cfa52a5..d24e307e`는 `AppRuleBlocker.kt`만 바뀌었고(2b, 2c, 2d, 04d, 14a) 이 model의 step은 그대로다(맨 아래 2026-12-16 memo). `87850621..5cfa52a5`의 ARB 변경은 SC2 하나다. 초기 읽기(`readInitial`과 그 post)를 지우고, setup 도입부 KDoc과 주석을 고쳤다. collector 본문과 `applyFirstSettings`의 guard는 그대로다. model에서는 `InitRead`와 그 step을 지웠다. |
| `GuardianDismissal.tla` | `64111724` | 이전 `2e18b134`(step을 바꾸지 않았다. 맨 아래 2026-12-25 memo), `1559ad0c`(step을 바꾸지 않았다. 맨 아래 memo), `4d00357c`(step을 바꾸지 않았다. 맨 아래 memo), `0b72facf`(step을 바꾸지 않았다. 맨 아래 memo), `111a90a6`(step을 바꾸지 않았다. 맨 아래 memo), `72681d57`(step을 바꾸지 않았다. 맨 아래 memo), `7dbac63e`(step을 바꾸지 않았다. 맨 아래 2026-12-23 memo), `9f150a9a`(receiver 격리만 더했다. 맨 아래 memo), 이전 `c09fccd6`(`c09fccd6..9f150a9a`의 app code 변경은 P1이다. step을 바꾸지 않았다. 맨 아래 2026-12-22 memo), `c04ccaf6`(`c04ccaf6..c09fccd6`의 app code 변경은 lock과 permit과 drain 제거, A2, ticket 10, SC3, SC4다. 모두 이 model의 step을 바꾸지 않았다. 맨 아래 2026-12-17 memo), `e0f48565`(c1b-b는 step을 바꾸지 않았다. 맨 아래 c1b-b memo). `d24e307e..e0f48565`는 c1b-a 하나다. 두 번째 확인과 `sendBroadcast`가 main 한 task가 되어 `DDecide`가 확인과 전송을 한 step으로 그리는 것이 지금 코드와 맞는다. 옛 코드 모양은 `SplitSend=TRUE`로 고른다(맨 아래 c1b-a memo). 이전 `d24e307e`, `5cfa52a5`, `87850621`, `55047088`, `22856afe`. `5cfa52a5..d24e307e`는 `DismissFreshAtCause`의 trigger 경로를 바꾸지 않았고 step은 그대로다(2b의 timeout은 main task로 옮겼고, 2c의 outcome 사슬은 `DRead`/`DDecide`의 모양과 같다. 맨 아래 memo). B(`ba355401`)는 22856afe에 이미 들어 있다. SC2는 setup과 collector 근처만 바꿨고 trigger, dismissal, gate 경로는 건드리지 않았다. model step은 그대로이고 line 번호와 `AppRuleDeps.kt`의 `readCurrent` 위치만 옮겼다. |

`SettingsOwner.tla`는 "main이 상태를 소유"하는 설계(collector 값만 설정 값이고, refresh와 보호자 refresh는 값 없는 trigger이며, identity와 revision은 owner의 apply 함수 안에서 `latest+1`로 잡는다)를 코드에서 한 줄씩 대조해 옮긴 것이다(`508928c1`~`5a68144b`가 이 설계를 코드에 넣었다). SC2 전에는 여기에 초기 읽기가 더해져 있었고(`retired/SettingsOwnerInitRead/`), 지금은 collector의 첫 값만 ready를 만든다. 그래서 이 spec의 위반은 model만 본 것이 아니라 코드의 bug 후보다(아래 결과). 같은 이름의 `SettingsOwner.tla`가 `.scratch/architecture-test-cleanup/invariants/tla/`에 있지만 git에 없고 SUPERSEDED 분기가 없는 다른 model이다(ADR-0004가 이것을 인용한다).

sync commit은 코드와 아래 line 표를 다시 확인한 뒤에만 옮겨라. model이 통과한다고 옮기지 마라.

line 번호는 `python .claude/skills/formal-app-rule-ready/remap_lines.py <옛 sync commit>`으로 옮긴다(HEAD가 목표, 기본은 dry run이라 old -> new와 목표 line의 글을 보여 준다). `--write`가 `*.tla`와 이 파일을 고친다. 목표는 항상 HEAD다. commit 전의 작업 트리로 맞추려면 `lines_of("HEAD", ...)`가 작업 트리 파일을 읽게 한 복사본을 쓴다. 바뀌었거나 지워진 line은 `FLAGGED`로 남고 exit code 1이며 값은 그대로다. 그 line은 코드를 다시 읽고 손으로 고쳐라. 아래 pinned 기록 section과 `` `해시` ARB: `` 꼴로 commit을 박은 참조는 건드리지 않고, `.tla` 머리 주석의 "line numbers = commit" 문구도 손으로 옮긴다.

## 폐기한 check: ReadyAcrossReconnect (2026-12-10)

`ReadyAcrossReconnect.tla`(연결 2개, 공유 lock 1개, 14 row)는 "새 service 연결이 옛 연결의 `refreshMutex` holder를 기다리지 않고 ready가 되는가"를 물었다. `c57d3325` 이후 이 질문은 코드에서 생길 수 없어서 폐기하고 `retired/ReadyAcrossReconnect/`로 옮겼다(git mv, 삭제 아님). 이 skill의 규칙 "실패할 수 없는 check는 아무것도 증명하지 않는다"를 따랐다.

근거(코드, HEAD `55047088`):
- model의 `Init`은 `lock = "old"`와 `queue = <<1>>`(옛 연결의 첫 설정 message)로 시작한다. `lock = "old"`는 "연결 둘이 lock 하나를 공유한다"는 전제다. 지금 `refreshLane`은 instance마다 하나다(`private val`, ARB:289). 옛 연결의 점유자는 옛 instance의 lane을 쥐고 새 instance의 lane은 비어 있다. `queue = <<1>>`은 main looper가 공유되니 옛 message가 새 연결 앞에 줄을 선다는 전제인데, 그 message의 task는 옛 instance의 `applyFirstSettings` 클로저다(handler와 `ownerPost`도 instance마다 있다, ARB:301). 옛 instance의 generation과 `awaitingSettingsGeneration`은 옛 instance 안에서만 비교되므로 새 instance는 ready가 되지도 막히지도 않는다. model의 generation guard(`DropGuard="noGen"`)가 막던 일은 이제 instance 경계가 막는다.
- production은 service 객체마다 `AppRuleBlocker` 하나를 만들고(`AppBlockerService.kt:60`) `setup`을 `onServiceConnected`(:256)에서만 부른다. 기기에서 service를 껐다 켜면 service와 blocker 객체가 매번 새로 생긴다(LC1 도달 가능성 조사의 `identityHashCode` 측정).
- 같은 instance의 두 번째 `setup`과 destroy 뒤 `setup`은 첫 문장 guard가 거부하고 로그만 남긴다(ARB:701-704, `c57d3325`). 거부된 호출은 동작 중인 연결을 건드리지도, 죽은 연결을 되살리지도 않는다.
- 한 instance 안에서도 ready 전에 `refreshLane`을 쓸 수 있는 것은 collector뿐이다(ARB:776). refresh receiver(2137), package receiver(3910), 보호자 refresh(3013)는 lane에 들어가기 앞에서 `isReadyForChecks`를 확인하고, receiver는 ready 뒤에 등록된다(`onAppRuleBlockerReady` -> `setupReceivers`). ready 전에는 collector의 lane을 막을 점유자가 없다.
- TLC로 확인했다. Init을 `lock = "free"`, `queue = <<>>`로 바꿔(연결마다 instance 하나) 같은 14 row를 돌리면 반례가 필요한 4 row가 반례를 잃는다: `b-42a3eebd-ready`(violated -> holds), `b-42a3eebd-dependence`(holds -> violated, 즉 ready가 옛 holder에 의존하지 않는다), `sens-tip-initread-fails`(violated -> holds), `vacuity-nogen-nostale`(violated -> holds, 옛 message가 없으니 generation guard를 빼도 위반이 없다). 나머지는 같은 결과다. 산출물: `retired/ReadyAcrossReconnect/one-instance-probe/`.
- 한 instance만 있을 때 남는 의미를 찾았지만 없다. `ReadyEventually`는 모든 구성(tip, firstUnderLock, noLock)에서 성립한다. 위반하려면 ready 전에 collector의 lock을 막는 holder가 있어야 하는데 위 항목대로 없다. 첫 설정을 결국 받는가는 `collectSettingsWithRetry`와 기기 test의 몫이다.

"약속이 의도적으로 바뀐" 경우다. 증거: `c57d3325`의 `setup` KDoc("A blocker serves one connection. Call setup once per instance, and never after onDestroy ... Build a new blocker for a new connection."), 그 근거 범위를 바로잡은 `26644060`, 그리고 기기 test `AppRuleReadyOnFirstSettingsTest.secondSetupIsRejectedAndTheFirstConnectionKeepsWorking`, `setupAfterDestroyIsRejected`, `setupOnABlockerThatWasOnlyDestroyedIsRejected`.

지금 보증이 있는 곳: instance별 `refreshLane`(ARB:289) + single-use guard(ARB:701-704) + 위 기기 test 셋. 이 guard가 틀렸다면(system이 한 service 객체를 다시 initialize한다면) 거부 log(`AppRuleSetup` tag, `logNonFatal`)가 알려 준다. guard의 근거는 Android 13 framework source를 일부만 읽은 것이다(범위는 `.scratch/architecture-test-cleanup/issues/LC1-same-instance-resetup-loses-onwake.md`의 보정 줄). 그 전제가 깨지면 이 폐기도 다시 열어야 한다: `retired/ReadyAcrossReconnect/`를 되살린다.

기록으로 남기는 것(옛 구성과 증거). 이 check가 실패할 수 있다는 증거였다:

| 구성 | Mode | 기대(폐기 전) |
| --- | --- | --- |
| a. tip (`2d8ff508`, 모양은 `f461393e`까지 같음) | `tip` | `ReadyEventually` 성립. 기기도 통과. |
| b. 첫 값을 lock 아래 post, 초기 읽기 없음 | `firstUnderLock` | `ReadyEventually` 위반. 기기도 실패(3 test). SC1 첫 시도(branch `work-sc1`, commit `42a3eebd`)에서 왔다. 그 commit으로 sync하지 마라. |
| c. SC2 목표: 초기 읽기 없음, lock 없음 | `noLock` | 성립. model만. |

옛 property: `ReadyEventually`(옛 holder가 무엇을 하든 새 연결은 결국 ready), `ReleaseImpliesReady`(대조), `NoStaleReady`(옛 연결의 첫 설정 message가 새 연결을 ready로 만들지 않는다), `ReadyNeedsOldRelease`(의존: 구성 b에서만 성립해야 함). 옛 code 위치(`f461393e` line)는 `retired/ReadyAcrossReconnect/ReadyAcrossReconnect.tla` 헤더에 있다. 옛 holder가 cancel 뒤에도 lock을 쥐던 이유(`refreshPackageScope`가 blocking이고 `NonCancellable`이 없음)는 같은 instance를 다시 setup하던 시절의 서술이다.

## 폐기한 check: SettingsOwnerInitRead (SC2)

`SettingsOwner`의 `InitRead=TRUE` row 29개(`init-*`, `broken-initnoguard-*`, `witness-init-posted`)를 `retired/SettingsOwnerInitRead/`로 옮겼다(`.tla`, cfg, checks, results). SC2가 `readInitial`과 그 post를 지워서 이 model은 없는 코드를 기술한다. line 번호는 `87850621` 기준이고 옮기지 않았다. 되살리는 법은 그 `.tla` 머리 주석에 있다.

옛 발견: `init-design-regress`에서 `NoRegress`가 위반이었다(7 step). 초기 읽기가 collector의 늦은 post보다 새 값을 먼저 적용해서 잠시 옛 규칙이 적용되는 길이었다. SC2가 그 원인을 없앴다. 지금 `design-regress`(`NoRegress`)는 성립해야 한다.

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
- 숫자는 `results/SettingsOwner.tsv`다. SC2 뒤 다시 돌린 값이 SC2 전 `orig-*` row와 verdict, state 수, depth까지 같다(초기 읽기 step만 빠졌다는 확인).

## GuardianDismissal.tla (R1: 낡은 설정의 평가로 나가는 auto-dismiss)

새 spec이다(기존 spec 미수정). 연결 1개, 정착한 상태(ready, 보호자 화면 열림, 확인 CHECKING 또는 TIMED_OUT, store = applied = worker accepted = 1)에서 시작한다. sync commit은 위 표를 따른다(이전 `c09fccd6`, `c04ccaf6`, `e0f48565`, 처음 `f461393e`, B는 `22856afe`). AppUsageTracker.kt와 GuardianApprovalCoordinator.kt는 `f461393e..d24e307e`에서 바뀌지 않았고, SDW는 `a8b06f64`가 쓰이지 않는 enum 값 하나를 지운 것뿐이다(`c04ccaf6..c09fccd6`에서는 SDW가 그대로이고 AppUsageTracker.kt는 SC3로 USend 줄이 `AppUsageTracker:442`에서 `AppUsageTracker:436`으로 옮겨졌고 GuardianApprovalCoordinator.kt는 c1b-c가 lock만 지웠다). ARB는 아래 메모의 commit들로 바뀌었고, DataStore.kt와 BootReceiver.kt는 `40912b72`가 broadcast를 지웠다.

한 model step은 한 code step이다(예외 하나는 `BPost`): StoreWrite(DS:375-381, :1044, :1272, BootReceiver:138), WriteSend(같은 함수의 sendAppRuleRefreshBroadcast, 별도 step), USend(ARB:1389, AppUsageTracker:432. 앱 설치 ARB:3485-3508도 같은 step), BPost(ARB:1763-1784: 받음 1763-1769과 게시 1775-1784을 합쳤다. 받음은 `BPost`만 읽는 값을 쓴다), Observe/CollPost(ARB:569-606), Wake(ARB:1996-1998, 2295, 3482 -> 2748-2759), GLaunch/GPost(ARB:2708-2746: `launchGuardianRuntimeRefresh` 2708-2721, trigger post 2723-2746), Timeout(IO의 delay ARB:2552-2563이 main task `timeOutGuardianConfirmationIfCurrent` 3199-3211을 post한다. 전이 자체는 GuardianApprovalCoordinator.kt:195-196), RunTask(main 한 task: ARB:974-1005 apply, revision+1 981, publication 제출 991, `enqueueGuardianDismissalCheck` 997; dismissal outcome task는 ARB:879 -> `publishGuardianDismissal` 2775-2800와 `guardianDismissalIntent` 2808-2863), WorkerStep(SDW:414-429 loop, publication 수락 1476-1483, dismissal 평가 853-893, accepted runtime을 읽음 857), DRead/DDecide(config B만: `readCurrent` ARB:2782 뒤 두 번째 `guardianDismissalIntent` 호출 2786-2791(`postToOwner("guardian dismissal")` 2785-2793 안, 확인과 send 2792이 main 한 task), 비교는 `settingsMatchRuntime` 2851. ALLOWED의 ARB:2919 읽기, 2955-3020, 3264-3307와 같은 모양). publication과 dismissal 요청은 같은 FIFO channel(SDW:357, :461, :492)을 지난다. `DSend`(`SplitSend=TRUE`만)는 `d24e307e`의 send(ARB:3020)다. 그 코드는 확인이 IO의 runtimeLock 안이고 send가 그 뒤의 다른 step이며 아무것도 다시 보지 않았다. `DDecide`가 read 뒤 아무 때나 도는 것은 실제 main 큐의 FIFO 순서를 모두 포함하는 과대 근사다(`.tla`의 `DDecide` 주석).

### property

| property | 정의 | 기대 |
| --- | --- | --- |
| `DismissFreshAtSend` | 보내는 순간 평가한 설정 버전 = store 버전 (`AllowedFreshAtSend`와 같은 strict 형태) | 모든 config에서 위반. collector가 아직 새 값을 안 준 창과 read-then-send 창이 있어서다. 창이 있다는 기록이다. |
| `DismissFreshAtCause` | 값 없는 원인(broadcast 보냄, usage reset broadcast, wake, guardian refresh 시작)이 생긴 순간의 store 버전 `cs`보다 평가한 버전이 작지 않다 | Current와 A는 위반, A0와 B는 성립. 아래 해석 참고 |
| `DismissCurrentAtSend` | 보내는 순간 평가가 쓴 runtime revision = main이 적용한 최신 revision. 약속은 ARB:2818(`outcome.runtimeRevision != latestRuntimeRevision`)와 바로 뒤 send 2792이 한 owner task 안에 있다는 데서 나온다. 쓰는 곳은 main뿐이다(3663, 981. 준비 전의 초기값은 800). | 지금 코드(`b`, `ab`)는 성립. `SplitSend=TRUE`(옛 코드)와 2818를 뺀 mutant는 위반 |

`DismissFreshAtCause`는 collector 값이 원인인 요청(cs = 0)을 보지 않는다. 그래서 A0(값 없는 원인이 전혀 없음)에서는 vacuous하게 성립한다. A0의 의미는 이 row가 아니라 `a0-atsend` 위반(collector 지연만으로 같은 낡은 dismissal, 10 step)에 있다. 모든 평가를 allowed로 둔다(최악). 평가 창(ARB:2825-2841)은 항상 current로 둔다. `b` row만 MaxVer=2다. MaxVer=3은 2026-12-24에 한 번 돌려 두 성립 row가 성립했다(각 5593011 state, 약 6분). 매번 돌리기엔 길어 row로 두지 않는다.

### 결과(model만, 기기 미확인)

| config | 구성 | `DismissFreshAtCause` | 가장 짧은 반례 |
| --- | --- | --- | --- |
| Current | write 뒤 broadcast, 다른 trigger 있음 | 위반 (6 step, wake) | 쓰기 -> wake가 낡은 runtime으로 평가 -> 나감 |
| Current, broadcast만(`cur-bcast`) | R1 재현 | 위반 (9 step) | 쓰기, 쓴 직후 broadcast(DS:381), 받음(ARB:1763), trigger 게시(1782), timeout, 값 없는 trigger가 옛 설정을 새 revision으로 재publish(1023)하고 dismissal 요청(997), worker가 새 publication을 수락하고 평가, outcome revision이 최신이라 2818 통과, 나감(`40912b72` 이전 코드) |
| A | write 뒤 broadcast 제거, 나머지 유지 | 위반 (6 step) | 아래 세 trigger 각각이 혼자서도 위반 |
| A, usage reset만(`a-u`) | | 위반 (9 step) | 쓰기 두 번, usage reset broadcast, 받음, 게시, 같은 모양 |
| A, wake만(`a-w`) | | 위반 (6 step) | 쓰기 두 번, wake, 낡은 accepted runtime으로 평가, 나감 |
| A, guardian refresh만(`a-g`) | | 위반 (9 step) | 쓰기 두 번, check 중 refresh 시작, trigger 게시, 옛 설정 재publish, 평가, 나감 |
| A0 | A에서 다른 trigger도 제거 | 성립 (vacuous, 위 설명) | 없음. `DismissFreshAtSend`는 위반(10 step, collector 지연) |
| B | dismissal이 store를 읽어 runtime과 비교 | 성립 | `DismissFreshAtSend`는 위반(8 step, 읽은 뒤 쓰기) |
| A+B | | 성립 | 위와 같음 |

row 이름은 `checks-GuardianDismissal.tsv`. 깨뜨림(mutant): `b-vacuity-norev-atcause`(2818 revision 검사를 빼면 B도 위반), `b-vacuity-norev-atcurrent`(같은 mutant가 `DismissCurrentAtSend`도 깬다), B에서 store 검사를 빼면 Current이므로 위반(`cur-*`). A0의 mutant는 A0에 trigger 하나를 더한 `a-u`, `a-w`, `a-g`, `cur-bcast`다. `DismissCurrentAtSend`: `b-atcurrent`와 `ab-atcurrent`(성립, 지금 코드. `ab`가 실제 config A+B이고 `b`는 MaxVer=2의 PairBcast=TRUE), `b-split-atcurrent`(`SplitSend=TRUE`, 위반 11 step, 옛 코드). 성립 row는 `PassChecks`의 2818를 되풀이하므로 증거력은 `b-split-atcurrent`와 mutant에 있다. witness: `*-witness-sent`(A0 포함 모든 config에서 dismissal이 실제로 나감), `b-witness-misdropped`(B가 불일치에서 버림), `*-witness-trigsendok`(trigger 원인이어도 새 값이면 정상 dismissal이 나감, 정당한 닫기를 B가 막지 않는다).

## 각 요소가 가리키는 code (`111a90a6`, `app/src/main/java/neth/iecal/curbox/blockers/AppRuleBlocker.kt`)

line은 `c04ccaf6` 표를 `remap_lines.py`로 옮겼고(바뀌지 않은 줄만 자동으로 옮긴다. FLAGGED 46개는 코드를 다시 읽어 손으로 고쳤다) 새 번호의 내용을 직접 열어 확인했다. 2026-12-17에 인용한 함수 이름이 코드에 있는지와 인용한 line이 글과 같은지를 한 번 대조했다(맨 아래 memo).

| spec 요소 | code |
| --- | --- |
| collector (`SettingsOwner`의 `Observe`/`CollPost`) | 569-606 (`onRefreshLane` 587, 안의 `postToOwner("settings refresh")` 588, `applyFirstSettings` 호출 590). collector의 첫 값이 연결을 ready로 만든다. 이 lane은 ready 전에는 아무도 막지 않는다(폐기 section) |
| `applyFirstSettings`와 generation guard | 631-670, guard 636-639 (ready 뒤의 collector 값은 false를 받아 `applyAndSubmitRuntimePublication`으로 간다) |
| single-use guard (연결 = instance 1개) | `setupStarted` 338, guard 506-509 (`destroyed \|\| !compareAndSet`), `rejectSetup` 4236. guard 뒤의 reconnect cleanup은 `a8b06f64`(F)가 지웠다. 상태는 field 초기값에서 시작한다 |
| ready 판정 | `isReadyForChecks()` 4198, `isReadyForChecks(connectionGeneration)` 4201 |
| 설정 owner (`SettingsOwner`): collector 값 적용, revision+1 | `applyAndSubmitRuntimePublication` 974-1005 (`latestRuntimeRevision+1` 981) |
| 값 없는 trigger (`trig`) | `publishRefreshTrigger` 1012, `publishTriggerPublication` 1023 (`appliedSettings ?: return false` 1026). 호출처: refresh receiver 1763-1792 (`onRefreshLane` 1775), package receiver 3485-3508(필수 앱이 worker에 넘긴 것과 다를 때만, 3502), 보호자 refresh 2708-2746(`launchGuardianRuntimeRefresh` 2708-2721, `refreshRuntimeForGuardianCheck` 2723-2746, `onRefreshLane` 2730) |
| 보호자 gate (`GateRead`, `GateDecide`, SUPERSEDED) | `GateRead` = IO의 `settingsInput.readCurrent()` 2919(`publishGuardianApprovalEvaluation` 2905-2942, test gate 대기 2915). `GateDecide` = main task 하나(post 2920, `handleGuardianApprovalEvaluation` 2955-3020에서 `classifyGuardianOutcome` 2974, `launchGuardianTargetIfCurrent` 3022-3129의 앞의 gate 3051, offer 앞의 재분류 3077, offer 3086). `classifyGuardianOutcome` 3276-3290 (SUPERSEDED 3287, SETTINGS_DIFFER 3288-3289) |
| auto-dismiss (`GuardianDismissal`) | `enqueueGuardianDismissalCheck` 2748-2759, `publishGuardianDismissal` 2775-2800 (첫 pass 2779, `readCurrent` 2782, 두 번째 pass는 main task 2785-2793 안의 호출 2786-2791, send 2792, `checkOwner` 2814), `guardianDismissalIntent` 2808-2863 (검사 2817-2822, window 2825-2841, phase 2847-2850, store 비교 2851) |
| package receiver / package scope 읽기 | receiver 3485-3514 근처(`onRefreshLane` 3494, trigger 3503), `refreshPackageScope` 3541, 읽기 3566 |
| destroy | `onDestroy` 1711. 상태 전환 1714-1736(`destroyed = true` 1717), queue purge `ownerPost.removeAll()` 1747, worker 정지 1748-1756, `scope.cancel()` 1757. c1b-d2가 `destroyInternal`과 drain 측정을 지워 `onDestroy` 하나만 남았다(candidate 경로도 없다). `handlerInstance`는 04d가 지웠다 |
| 설정 입력 (`AppRuleSettingsInput`) | `AppRuleDeps.kt`: `readCurrent` 선언 39, 구현 51, `collectSettingsWithRetry` 67-100 (`updates.collect` 80). 재시도는 `SettingsCollectorRetryTest`가 본다 |

## `results/*.txt` 읽는 법

- `results/<spec>-<label>.txt`는 TLC 전체 출력이다(untracked, 돌린 뒤 로컬에만 있다. 없으면 그 row를 다시 돌려라). `Error:`와 `State N:`를 찾는다.
- `results/<spec>.tsv`는 표다. `match`가 모두 `PASS`여야 한다.
- liveness(`PROPERTY`) 위반의 trace는 `State N: Stuttering` 또는 `Back to state`로 끝난다. 지금 liveness row는 없다.
- `Temporal properties were violated`는 liveness, `Invariant ... is violated`는 safety다. `error`는 TLC가 못 돈 것이다(syntax, constants). 파일 첫 줄을 읽어라.

## 실패가 bug인지 model 오류인지 가리는 법

1. trace를 pstack `/statechart` skill로 읽는다.
2. 성립해야 하는 row가 위반인데 trace에 code에 없는 step이 있으면 model 오류다. spec을 고치고 이유를 적는다.
3. trace의 모든 step이 위 표의 line에 대응하면 bug 후보다. 앱 bug라고 부르기 전에 Kotlin entry point에서 재현한다(기기 test나 JVM test에서 해당 gate를 latch에 건다). 그 전까지 `model only`다.
4. row를 통과시키려고 model이나 property를 약하게 하지 마라. row를 통과시키려고 guard를 빼거나 넣는 것도 같다.
5. code에 없는 상태나 guard를 model에 넣지 마라.

## 가정과 다루지 않는 것

- 다루지 않는 것: 화면을 덮는 판정(떠난 앱의 늦은 거부를 버리는 FO1 규칙, revision이 오르면 화면을 다시 보는 FO3 규칙), trigger 사슬 종료, package scope 읽기 순서(C1b의 permit과 drain은 c1b-d가 코드에서 지웠다), 연결 둘 초과, 실제 코드 실행.
- `SettingsOwner`는 연결 하나이고 lock이 없다. 코드도 `runtimeLock`, `decisionWorkerLock`, `wakeSchedulerLock`, coordinator lock이 없다(c1b-c, c1b-e). 남은 `synchronized`는 debug test gate와 `SerializedDecisionWorker`의 `stateLock`, `drainMonitor`, wake scheduler의 registrations 표 lock이고 모두 이 model의 step 밖이다. model의 "한 task = 한 step"은 main looper 하나가 지킨다(ADR-0004). release에서는 `checkOwner`가 아무것도 하지 않으므로 이 전제는 호출처 확인으로만 본다(아래 memo). 연결 하나는 곧 `AppRuleBlocker` instance 하나다(single-use guard). model에서 `refreshLane`은 "이미 직렬화된 post 순서"로 흡수했다.
- 연결 사이의 문제(재연결 ready 인계, 옛 연결의 늦은 post가 새 연결에 닿는 경로)는 single-use 이후 코드에 없어서 model이 없다. 옛 instance의 늦은 post가 instance 밖의 공유 상태(DataStore, DB, notification, alarm)에 닿는 경로는 이 skill 밖이다. alarm과 plugin job은 `.scratch/architecture-test-cleanup/invariants/tla/SettlementCatchup.tla`(`MaxSetups=1`)가 본다.
- ready의 liveness(첫 설정을 결국 받는가)는 model이 없다. 첫 값이 collector에서만 오므로 ready는 collector가 값을 주는 데 달렸다(`collectSettingsWithRetry`의 재시도, ARB:569-606). 그 첫 값도 `refreshLane` 위에서 post한다(ARB:587-588). ready 전에 이 lane을 쓸 수 있는 것은 collector뿐이라는 근거는 위 ReadyAcrossReconnect section에 있다. 이 전제는 기기 test의 몫이다.
- 지급과 건너뛰기 기록의 compaction(승인을 저장하는 transaction 안)과 결정 worker의 원장 삭제(정산 저장 뒤)는 두 model에 없다. 둘 다 JVM test(`AppRuleGuardianOverridesTest`, `SerializedDecisionWorkerCleanupTest`)가 본다.
- `SettingsOwner`가 코드보다 넓게 잡은 곳(안전 property에는 보수적이다): (1) 보호자 outcome을 ALLOWED 상태에서도 만들고 gate도 거친다. 코드는 CHECKING에서만 평가를 대기시킨다(ARB:2865-2873, 그 밖은 CHECK_NOT_CURRENT). 그래서 `NoAllowedThenFailed`는 코드가 못 가는 상태에서도 본다. (2) 보호자 refresh(`GLaunch`)를 ready이고 확인 중이면 언제든 낸다. 코드는 모두 `launchGuardianRuntimeRefresh`(ARB:2708)로 낸다: 확인 시작(ARB:2570), 거절 뒤 재개(2600), WORKER_REPLACED(2976, 3117, 3317), 평가 창 만료(3002, 3046, 3124, 3322) 때만이다. 앞의 확인 시작과 재개를 뺀 호출은 이제 main outcome task 안에서 나간다. (3) 적용한 설정은 항상 새 snapshot이다. 코드는 invalid snapshot이면 revision만 올리고 옛 snapshot을 남긴다(ARB:3645-3653, 3663).
- `SettingsOwner`가 다루지 않는 것: WORKER_REPLACED(코드에서는 일어난다. 하지만 offer도 실패도 없이 trigger 하나만 내서 outcome drop과 `GLaunch`의 합에 든다. 근거는 아래 2026-12-16 memo), trigger가 받아들여지지 않을 때 `failGuardianCheckIfCurrent`(ARB:2741-2743, 연결이 끝났을 때만 일어나므로 `NoRuntimeRefusalFail`이 이 경로를 보지 못한다), package scope write(`writePackageScope`는 d43857c6 뒤 revision 비교 없이 owner에서 쓴다), `publishGuardianDismissal`(ARB:2775-2863).
- `publishGuardianDismissal`(ARB:2775-2863)은 `GuardianDismissal.tla`가 다룬다(위 section). `SettingsOwner`에는 여전히 dismissal이 없다.

## GuardianConfirmation.tla (보호자 승인 뒤의 확인)

질문: 승인을 저장한 뒤 보호자 화면과 서비스가 주고받는 신호가 어떤 순서로 섞여도, 앱은 지금 화면의 지금 확인으로만 열리고 어느 쪽도 timer 없이 "확인 중"에 남지 않는가. safety만 본다. line 번호는 위 sync commit 기준이다.

### GuardianConfirmation property

| property | 쉬운 문장 | 실패하면 생기는 피해 | 지우면 깨지는 것 |
| --- | --- | --- | --- |
| `LaunchOnlyCurrent` | 앱은 지금 화면, 지금 확인, 화면이 마지막으로 들은 연결의 허용으로만 열린다 | 낡은 허용으로 제한 규칙이 거부하는 앱이 열린다 | 한 줄은 없다. 실행 직전의 재확인(WF:225, GAA:1673-1678, `GuardianApprovalLaunchAuthorization.kt:51`, 같은 identity를 세 곳이 본다)을 함께 지우면 위반(`mut-no-launch-recheck`). 화면의 check id 비교를 모두 지우면 위반(`mut-no-identity`) |
| `StaleSignalsIgnored` | 옛 연결이나 서비스가 이미 놓은 화면의 신호는 서비스의 owner, 확인, timeout을 바꾸지 않고, 옛 연결이나 다른 화면의 결과는 화면을 바꾸지 않는다 | 지금 화면의 확인이 사라지거나 옛 요청이 새 확인을 만든다 | ARB:2451의 연결 검사, ARB:2325-2334의 닫힘 owner 검사. 둘 다 broadcast 순서가 바뀔 때만 위반한다(`mut-svc-no-conn-unord`, `mut-close-no-owner-unord`). 화면 쪽은 GAA:1534의 연결 비교(`mut-scr-no-result-conn-unord`) |
| `NewestConnectionKept` | 늦게 온 옛 `STATE_REQUEST`나 `SCREEN_REGISTERED`가 화면을 옛 연결로 되돌리지 않는다 | 화면이 죽은 연결로 확인을 보내 실패한다 | 지키는 줄이 없다. 방향마다 순서가 지켜질 때만 성립한다(`unord-old-state-request`) |
| `ServiceTimeoutArmed` | 서비스가 확인 중이거나 허용을 보냈으면 그 확인의 timeout이 걸려 있거나 울려서 대기 중이다 | 허용이 쓰이지 않으면 확인이 끝나지 않아 다음 확인을 거절한다 | ARB:2551-2552 (`mut-svc-no-timer`) |
| `ScreenTimerArmed` | 화면이 "확인 중"이면 그 확인의 timer가 걸려 있다 | 화면이 "확인 중"에 갇힌다 | GAA:1416 (`mut-scr-no-start-arm`), 새 확인에서 다시 걸기 (`mut-scr-no-rearm`) |
| `LiveScreenRegisters` | 살아 있는 화면의 등록이 거절되지 않는다 | 그 화면의 "다시 확인"이 성공하지 못한다 | ARB:2244-2253의 교체 분기 (`mut-no-replace`). 서비스의 죽음 알림(`mut-no-death-link-register`), 늘 저장하는 연결 id(`mut-no-saved-conn`). 죽은 owner의 알림이 오는 중의 거절은 세지 않는다 |
| `DeadOwnerEnds` | process가 죽은 화면이 owner로 남으면 그 죽음의 알림이 오는 중이다 | 휴식 규칙이 사용을 세지 않고 다음 화면이 등록되지 않는다 | `linkGuardianScreenProcess`의 link (`mut-no-death-link-owner`)와 이미 죽은 process의 `OPENED`를 닫는 분기 (`mut-no-late-open`) |

"승인 offer 하나는 한 번만 쓰인다"는 넣지 않았다. offer는 매번 새 UUID이고 한 번 보내며 화면은 실행에 성공하면 `finish()`한다. 지워서 깨지는 코드 줄을 대지 못했다. WF:93의 중복 검사는 같은 broadcast가 두 번 올 때만 일한다.

### GuardianConfirmation 결과 (따로 적지 않은 것은 model만, 기기 미확인)

- mutant를 뺀 row에서 `LaunchOnlyCurrent`, `StaleSignalsIgnored`, `ServiceTimeoutArmed`, `ScreenTimerArmed`는 성립한다. `NewestConnectionKept`는 순서를 지키는 `all-*`에서 성립하고, 순서를 풀면 위반한다(GAA:371-372가 `!=`만 본다. 죽은 instance의 `STATE_REQUEST`가 새 instance의 것보다 늦게 와야 해서 실제로는 드물 것으로 추측한다). 시간 때문에 모든 선택을 한 번에 켠 row는 없다. 전부 켠 구성(check 3, 연결 2, 1,55,875 state)은 2026-12-24에 앞의 네 property(화면 쪽 ghost를 더하기 전)가 각각 한 번 성립했고, 지금 row(`all-*`)는 크기를 하나씩 줄인다. broadcast 순서를 푼 `unord-*`는 더 작다.
- 고친 발견 1 (`83873104`): 화면이 열린 뒤 main process만 죽으면 `CLOSED`가 없어 서비스의 owner가 죽은 화면으로 남았다. 다음 화면은 등록되지 않았고, 휴식 규칙은 사용을 세지 않았다. 둘 다 태블릿에서 재현했다(`device-tests/test-device-guardian-screen-death.ps1`). 지금은 화면이 `OPENED`에 process의 Binder를 넣고 서비스가 `linkToDeath`로 지켜본다. 링크를 지우면 다시 위반한다(`mut-no-death-link-*`).
- 고친 발견 2 (`2e18b134`): 확인 중이 아닌 화면이 다시 만들어지면 연결 id를 잃어, 등록 응답 전에 온 새 거부가 교체로 인정되지 않았다. 지금은 연결 id를 늘 저장하고 요청한 id로만 복원한다. 저장을 지우면 다시 위반한다(`mut-no-saved-conn`).
- 기록 (`strict-live-connection`): 허용을 보낸 서비스 연결이 사라진 뒤, 화면이 새 연결의 `STATE_REQUEST`를 듣기 전에 앱이 열릴 수 있다. 화면은 그 사이를 알 방법이 없다. 허용 판정은 옛 연결이 한 것이다.
- 지워도 위반이 없어 row가 없는 guard: ARB:2451의 연결 검사와 닫힘 owner 검사는 순서를 지키는 구성에서는 다른 검사가 막는다(새 instance에는 owner가 없다). CHECKING 중의 새 확인 거절(GAC:74-127의 guard)은 property에 영향이 없다. 지난 확인의 post와 평가는 check id가 달라 아무것도 하지 않는다. 결과를 받을 때의 check id 비교(GAA:1532)를 지우면 지난 확인의 `fail`이나 `remain`이 지금 확인을 끝낼 수 있다(state가 늘어난다). 앱 실행은 직전의 재확인이 막고, 이 효과를 보는 property는 없다. `matches`의 generation 비교(GAC:224-230)는 destroy가 post를 버리고 check id를 다시 쓰지 않아 지워도 같다.

### GuardianConfirmation step과 code

| spec 요소 | code |
| --- | --- |
| `Approve`, `PressRetry` | GAA: `beginApprovalConfirmation` 1377, `retryApprovalConfirmation` 1396, `startConfirmationCheck` 1414, `queueOrSend` 1437, send 1459 |
| `ScreenTimer` | GAA: `awaitConfirmationAnswer` 1423 |
| `ScreenReceive` | GAA: state request 356, registered 395, `handleConfirmationResult` 1523, `handleAllowedOffer` 1578 |
| `Launch` | WF:117-185, GAA:1612, 1693-1731 |
| `CloseScreen`, `NewIntent`, `ConfigRecreate` | GAA: `onStop` 1814-1820, `onNewIntent` 714, `onSaveInstanceState` 580, `restoreConfirmationState` 618 |
| `ProcessDeath`, `NewScreen` | main process만 죽는다. ARB: `openGuardianScreenFromOverlay` 1119-1127 |
| `OwnerProcessDied` | ARB `GuardianScreenLink.binderDied`가 post하는 `onGuardianScreenProcessDied`. 이미 죽은 process의 늦은 `OPENED`는 `SvcOpened`의 한 분기(`linkGuardianScreenProcess`의 `RemoteException`)다 |
| `SvcReceive` | ARB: `receiveGuardianScreenOpened` 2211, closed 2310, `receiveGuardianApprovalCheck` 2438, offer invalidated 2573, launch failure 2604. GAC:52-208 |
| `Handle` | ARB:2708-2746, 2905-2942, 2955-3129 (refresh lane과 저장소 읽기 뒤의 post를 한 항목 `work`로 묶었다) |
| `TimeoutFires`, `TimeoutRuns` | ARB:2552-2563, `timeOutGuardianConfirmationIfCurrent` 3199 |
| `Destroy`, `Connect` | ARB: `onDestroy` 1711, 새 instance의 `STATE_REQUEST` 781-790 |

### GuardianConfirmation 가정과 한계

- 시계가 없다. 걸린 timer는 언제든 울린다. 서비스 10초(`CONFIRMATION_TIMEOUT_MS`)와 화면 12초(`CONFIRMATION_ANSWER_LIMIT_MS`)의 관계, 평가 만료 시각은 model 밖이다.
- broadcast는 방향마다 보낸 순서로 온다(`Fifo=TRUE`). Android가 이를 보장한다는 근거를 따로 확인하지 않았다. `unord-*` row는 순서를 풀어 앞의 네 property를 작은 크기로 본다(`LiveScreenRegisters`는 보지 않는다). 중복 배달은 없다. 서비스가 올라와 있지 않을 때 보낸 broadcast는 사라진다.
- 앱 실행 한 step: `launchConfirmedTargetIfCurrent`(GAA:1612-1645)가 identity를 마지막으로 비교하고 `startActivity`를 부르기까지 suspend 지점이 없다. 그래서 `LaunchOnlyCurrent`의 화면과 check id 부분은 model에서 그 재확인과 같은 식이다. property가 새로 보는 것은 재확인을 빼면 어떻게 되는지와 연결 번호다.
- 평가 결과, 전면 여부, 잠금, 정책 fingerprint, 대상 앱 조회는 변수가 아니라 선택이다.
- 크기: 화면 요청 2, operation은 화면마다 1, check id 3, 연결 2. 첫 앱 실행에서 멈춘다. liveness(결국 열린다)는 보지 않는다. 도달 확인은 `thin-witness`와 `witness-*`다.
- 같은 요청 id로 새 process에서 돌아온 화면은 그리지 않았다. 이 경우는 instrumented test `theOldProcessDeathKeepsAScreenThatReturnedFromANewProcess`가 본다. 죽음 알림은 언제든 올 수 있고, 결국 온다는 것은 Binder의 약속이라 가정한다.
- 그리지 않은 것: offer id, `onStart`의 반복 `OPENED`, 늦은 refresh 실패(ARB:2739-2743), 잘못된 receipt(ARB:2469-2483), "남은 시간" 뒤의 두 번째 승인. state를 줄인 근거는 `.tla` 머리 주석에 있고 증명하지 않았다.

## 위치

`.claude/skills/formal-app-rule-ready/`는 git에 tracked다(2026-12-10 확인). `results/*.tsv`와 `cfg/`만 tracked이고 결정적이라 model을 바꾸지 않으면 diff가 없다. `results/*.txt`는 시각과 seed가 찍혀서 `.gitignore`다. 폐기한 check는 `retired/`에 있다.

### GuardianDismissal sync 메모 (2026-12-10)
- `40912b72`(merge 뒤 arch-test-cleanup)가 설정 쓰기 뒤의 refresh broadcast(위 WriteSend: DS:381, :1044, :1272, BootReceiver:138)를 지웠다. 그래서 지금 코드는 config `A`(PairBcast=FALSE, 다른 trigger 있음)에 해당하고, `Current`/`cur-*` row는 `40912b72` 이전 코드를 묘사한다. WriteSend가 인용하는 줄은 이제 없다.
- 기기 확인: A 뒤 남은 값 없는 trigger(harness `Inject-TestAppRules`의 refresh)로 자연 run 7/10, B1 patch 아래 3/3 같은 dismissal이 났다(`.scratch/architecture-test-cleanup/issues/R1-guardian-retry-supersede-regression.md` "수정 A"). model의 A 위반과 같은 모양.
- (2026-12-10 추가) `22856afe`(r1-b-final merge)가 B를 넣었다. 지금 코드는 config `A+B`에 해당한다. `DismissFreshAtCause` 성립, `DismissFreshAtSend`는 read-then-send 창으로 위반(E1a). 이 code 기준 sync commit: `22856afe`.
- (2026-12-10 추가) T1(`1393d1a0`, merge `9e9a70a1`)은 `postToOwner`, `checkOwner`, destroy의 제거만 주입된 `OwnerPost` port로 보낸다. production 기본값이 main looper handler라서 model이 묘사하는 동작은 그대로다. model은 다시 돌리지 않았고 sync commit(`22856afe`, 구성 a의 `f461393e`)은 옮기지 않았다. production 동작은 바뀌지 않았다.
- (2026-12-10 추가, `maintain-formal-verification-skill` 실행) `f461393e..55047088`의 ARB 변경 commit은 `ba355401`, `1393d1a0`, `c57d3325`, `26644060`이다(`40912b72`는 DataStore.kt와 BootReceiver.kt만 바꿨고 ARB는 건드리지 않았다. `0de74810`은 GuardianOwnedDialog.kt). 분류:
  - `40912b72`: 이미 위에서 반영했다(config A). 코드가 줄었고 model의 `PairBcast=FALSE` rows가 맞다.
  - `ba355401`: model이 `22856afe`에서 이미 기술한다(config B). 이번에 두 pass 구조(`guardianDismissalIntent` 첫 pass에서 wake를 arm하고 store를 읽기 전 검사, 두 번째 pass에서 store를 비교)와 `DRead`/`DDecide`의 대응을 다시 읽었다. 모든 검사가 두 번째 pass에서 반복된다는 점이 `DDecide`의 `PassChecks(r.o)`와 같다.
  - `1393d1a0`: 영향 없음. `postToOwner`는 FIFO, `removeAll`은 대기 task만 지운다(이전 `handlerInstance.removeCallbacksAndMessages`와 같은 시점).
  - `c57d3325`, `26644060`: "약속이 의도적으로 바뀜"이지만 이 model들에는 영향이 없다. 이 model들이 이미 가정하던 "연결 1개"를 코드가 보장하게 됐을 뿐이다. 바뀐 약속의 영향을 받은 check는 `ReadyAcrossReconnect`이고 폐기했다.
  - 변경 hunk가 collector(817-870), `applyFirstSettings`(886-926), owner apply(1228-1256), trigger(1262-1287), refresh receiver, guardian refresh, gate(3393-3540, 3731-3762) 어디와도 겹치지 않는다. 겹치는 구간은 `setup` 도입부(guard)와 `publishGuardianDismissal`(B, 이미 model에 있음)뿐이다.
  - 그래서 두 spec의 sync commit을 `55047088`로 옮겼다. 두 spec의 변경은 주석의 line 번호뿐이다. 75 row 전체를 다시 돌려 모두 기대와 같음을 확인했다.
- (2026-12-16 추가, 두 spec 공통) `55047088..87850621`의 app code commit은 셋이고 모두 model step을 바꾸지 않는다:
  - `0165ec66`(FO1): cover를 그리기 직전에 떠난 앱의 거부를 버린다. 두 model에 cover가 없다.
  - `04b37c8e`(FO3): publication마다 화면 확인을 post한다(ARB:1204). 보호자 refresh trigger에서도 이제 나간다. 이 확인은 별도 main task이고 worker 요청에 publication이 없어서(`acceptRuntimePublication`, SDW:1366) `appliedSettings`, `latestRuntimeRevision`, worker의 accepted runtime을 바꾸지 않는다. 보호자 평가를 넣지도 않는다. dismissal로 이어지는 길은 rest wake(ARB:2404)뿐이고 `Wake`가 이미 임의 시점에 허용한다.
  - `a8b06f64`(F): single-use setup의 reconnect cleanup을 지웠다. 지우기 전 기기의 setup이 모두 이미 초기 상태였다.
  - spec의 변경은 주석뿐이다. 보호자 refresh 호출처의 line 번호 6개는 이전 sync부터 틀려 있어 고쳤다.
- (SC2, 두 spec 공통) `87850621..5cfa52a5`: app code 변경은 SC2 하나다. `readInitial`과 `postToOwner("initial settings")`를 지워 collector의 첫 값만 연결을 ready로 만든다. `AppRuleSettingsInput.prepare`(compaction)가 `collectSettingsWithRetry`에서 collector 앞에 한 번 돈다(두 model에 없음). `GuardianDismissal`의 step은 바뀌지 않았다. 바뀐 것은 line 번호와 `AppRuleDeps.kt`의 `readCurrent` 위치(35,49 -> 38,54)다. `SettingsOwner`는 `InitRead` 변형을 `retired/SettingsOwnerInitRead/`로 보냈다. 남은 row는 이전 `orig-*` row와 verdict, state 수, depth가 같아야 한다.
- (2026-12-16 추가, 두 spec 공통, `maintain-formal-verification-skill` 실행) `5cfa52a5..d24e307e`의 app code 변경은 `AppRuleBlocker.kt` 한 파일이다(commit: `ab173ad3`, `a763c2cb`(14a, test hook과 쓰이지 않는 함수 삭제), `43fe9f69`(2b), `ac84c537`(2d), `f4af5eea`(2c), `f7766737`(04d)). model step은 바꾸지 않았고 line 번호, 코드 대응 설명, 주석만 고쳤다:
  - `43fe9f69`(C1a-2b): 확인 timeout의 IO delay 뒤 `postToOwner("guardian timeout")`(ARB:2843)이 `timeOutGuardianConfirmationIfCurrent`(3584)를 main에서 돌린다. 전이와 결과 broadcast가 한 task이고, task가 check의 현재성(`isReadyForChecks`와 `timeOutConfirmation`의 identity 일치)을 다시 본다. 두 model의 `Timeout`은 "CHECKING이면 아무 때나"라서 IO에서 post까지의 틈을 이미 덮는다. coordinator는 OFFERED도 timeout시키는데(GuardianApprovalCoordinator.kt:215-218) `SettingsOwner`의 `Timeout`은 CHECKING만 다뤘다. 코드에 있는 동작이 model에 없으면 위반을 놓칠 수 있어 `Timeout`을 CHECKING과 OFFERED로 넓혔다. 2b가 만든 차이가 아니라 전부터 있던 빈틈이다.
  - `f4af5eea`(C1a-2c): 보호자 outcome handler 사슬을 main 한 task로 옮겼다. IO에는 test gate 대기(3198)와 `settingsInput.readCurrent()`(3199)만 남고(`GateRead`), `handleGuardianApprovalEvaluation`(3295-3360)의 gate 분류, `launchGuardianTargetIfCurrent`(3362-3510)의 재분류와 offer가 `postToOwner("guardian outcome")`(3200) 안의 한 task다(`GateDecide`). 읽은 `latestSettings`는 재분류에도 그대로 쓰고 다시 읽지 않는다(3393, 3415, 3431, 3455). 이 모양이 model의 `GateRead`/`GateDecide`와 같다. 2c 전에는 같은 사슬이 IO에서 여러 runtimeLock block으로 돌았다. `refreshRuntimeForGuardianCheck` 호출은 모두 `launchGuardianRuntimeRefresh`(2997)로 모였다. 이 함수가 IO coroutine을 띄우고 `refreshMutex` 아래에서 값 없는 trigger를 post하므로(3012-3035) `GLaunch`/`GPost`와 같다. handler에서 나가는 호출(WORKER_REPLACED, 평가 창 만료)은 main task 안에서 launch하고 post는 IO가 한다. 사슬 중 예외는 `failGuardianCheckIfCurrent`로 닫는다(3212, 3219).
  - `ac84c537`(2d): live notification 게시를 main 한 task(`publishLiveNotificationOnOwner`)로 옮겼다. 두 model에 notification이 없다.
  - `f7766737`(04d): `getHandler()`/`handlerInstance`를 `OwnerPost`로 옮기고 `postDelayed`와 `remove`를 interface에 더했다. 앞 memo의 T1(`1393d1a0`)과 같은 종류로 production 동작은 같다(main looper handler). destroy의 `handlerInstance?.removeCallbacksAndMessages(null)`은 사라졌고 `ownerPost.removeAll()`만 남았다(2040, 2073).
  - `ab173ad3`, `a763c2cb`: 호출처 없는 test hook과 함수, `observeForegroundOutcome`을 지웠다. model에 대응이 없다.
  - 코드로 model을 반박해 보았다. `WORKER_REPLACED`는 코드에서 일어날 수 있다(`ensureDecisionWorker` 1085-1100이 준비 안 된 worker를 REPLACEMENT로 멈추고 새로 설치한다. 1715-1730의 `onRepeatedRejection`도 같다). 그래도 model 밖에 둬도 된다. 옛 worker의 outcome은 `classifyGuardianOutcomeLocked`에서 revision 비교 전에 WORKER_REPLACED가 되어(3688) offer도 실패도 없이 trigger 하나만 낸다(3316). 그 효과는 "outcome이 버려진다(SUPERSEDED와 같다)"와 free한 `GLaunch`의 합이다. 새 worker는 설치할 때 현재 revision의 runtime을 받는다(1085-1100의 `acceptedRuntime`).
  - sync commit을 `d24e307e`로 옮겼다. TLC 전체 row는 main thread가 돌린다.
- (2026-12-17 추가, 두 spec 공통, `maintain-formal-verification-skill` 실행) `d24e307e..e0f48565`의 app code 변경은 `e0f48565`(c1b-a) 하나이고 `AppRuleBlocker.kt`의 `publishGuardianDismissal`, `guardianDismissalIntent`만 바꿨다:
  - 바뀐 것: 고치기 전에는 IO coroutine이 `readCurrent`, `guardianDismissalIntent`(runtimeLock 안의 확인), `service.sendBroadcast`를 차례로 했다. 확인과 send가 서로 다른 step이라 그 틈에 main이 새 규칙을 적용할 수 있었다. 지금은 IO에 읽기와 snapshot 정규화만 남고, 두 번째 pass와 send가 `postToOwner("guardian dismissal")`(ARB:3076-3084) 한 task다. `guardianDismissalIntent`에 `checkOwner`(3105)가 붙었다(debug 로그뿐).
  - `GuardianDismissal.tla`: `DDecide`가 확인과 send를 한 step으로 그린 것이 지금 코드와 맞는다. 고치기 전 코드와는 맞지 않았다. 그 틈을 model이 본 적이 없었으므로 새 property `DismissCurrentAtSend`(send 순간 평가의 revision = main의 최신 revision)와 옛 모양을 고르는 상수 `SplitSend`를 더했다. `SplitSend=TRUE`는 `DDecide`가 intent만 만들고(`st = "decided"`) 별도 step `DSend`가 아무것도 다시 보지 않고 send한다. 기존 row는 `SplitSend=FALSE`를 constants에 얻었고 verdict, state 수, depth가 이전 `results/GuardianDismissal.tsv`와 모두 같다(21 row 비교). ghost `badCur` 하나가 `DoSend`에 더해졌다.
  - 새 row 4개: `b-atcurrent`(성립, 809755 state, depth 40), `ab-atcurrent`(성립, 3143398, 40), `b-split-atcurrent`(위반, 16036, 11), `b-vacuity-norev-atcurrent`(위반, 9450, 10). `b-split-atcurrent` trace(코드 말): wake와 guardian refresh 시작, timeout, worker가 rev 1로 평가, trigger 게시, main이 outcome task에서 첫 pass 통과, IO가 store를 읽음, 확인(runtimeLock 안)이 통과해 intent를 만듦, 그 뒤 main이 trigger를 새 revision 2로 적용, IO가 intent를 그대로 send(평가는 rev 1). `DismissFreshAtSend`의 `b`, `ab` row는 그대로 위반이다(읽은 뒤 store 쓰기가 남는다).
  - 과대 근사 판단: `DDecide`는 read 뒤 아무 때나 돌아 실제 FIFO(post된 시점에 큐에 있던 task가 먼저 돈다) 순서를 모두 포함한다. 큐 앞선 task보다 먼저 도는 순서까지 허용하므로 과대 근사이고 성립 row에는 안전하다. 위반 row(`b-atsend`, `ab-atsend`)는 trace를 읽어 DDecide 시점에 큐가 비어 있음을 확인했다. 모양은 바꾸지 않았다.
  - `SettingsOwner.tla`: dismissal이 없고 변경은 `publishGuardianDismissal`뿐이라 step 영향이 없다. 머리 주석의 commit만 옮겼다. `AppRuleBlocker.kt`의 변경은 3057 이후라 그 앞 줄 번호는 그대로이고 3057 이후 줄은 +3에서 +8 옮겼다(`remap_lines.py`).
  - sync commit을 두 spec 모두 `e0f48565`로 옮겼다. `GuardianDismissal`은 25 row 모두 기대와 같다. 전체 50 row는 main thread가 돈다.
- (2026-12-17 추가, `c1b-b` `c04ccaf6`) `AppRuleBlocker`의 `refreshMutex`를 instance 필드 `refreshLane`(`Dispatchers.IO.limitedParallelism(1)`)으로 바꿨다. `withLock` 네 자리(collector, refresh broadcast, 보호자 runtime refresh, package receiver)가 `onRefreshLane { }`으로 1:1 옮겨졌다. 본문은 non suspend이고 읽기와 `postToOwner`가 한 덩어리로 같은 순서에 들어간다. model에서 `refreshMutex`는 "이미 직렬화된 post 순서"로 흡수되어 있었고 lane도 같은 순서를 만들므로 step은 바뀌지 않는다. 바뀐 것은 line 번호와 문구뿐이다(`remap_lines.py`, 흔적이 남은 refreshMutex 자리는 손으로 고쳤다. 폐기 section의 옛 narrative와 `f4af5eea` 기록의 refreshMutex는 당시 사실이라 그대로 뒀다). 단 한 가지 차이가 있다. 취소 중에도 lane은 앞선 읽기가 끝나야 풀린다. `Mutex`의 대기는 취소 즉시 끝났다. destroy는 `scope.cancel()`만 부르고 자식을 기다리지 않아 model의 step에는 나타나지 않는다. TLC 전체 row는 돌리지 않았다. main thread가 돈다.

- (2026-12-17 추가, 두 spec 공통, `maintain-formal-verification-skill` 실행) `c04ccaf6..c09fccd6`의 app code commit 19개(merge 둘은 `git show --cc`로 ARB 변경이 없음을 확인)를 model의 step에 대고 읽었다. 결론은 모두 "step에는 영향 없음"이고 바뀐 것은 line 번호와 lock 문구다:

  | commit | 하는 일 | 분류 |
  | --- | --- | --- |
  | `6c57857c` c1b-c | `decisionWorkerLock`, `wakeSchedulerLock`, `GuardianApprovalCoordinator.lock` 제거. 진입점에 `checkOwner` | 영향 없음 |
  | `a452cf7c` | 주석 한 줄("handoff lock" -> "handoff") | 영향 없음. 코드 변경 없음 |
  | `f297ff9a` c1b-d1 | external effect permit 다섯 곳 제거 | 영향 없음. `GateDecide`는 permit 전에도 main 한 task였다. permit의 시작 때 재분류가 빠져 gate와 offer 앞 재분류 둘만 남았고 둘 다 같은 task 안이다 |
  | `cdaebe7a` | 전면 관측 증거 기록(`recordForegroundEvidence` 근처, 1363-1380) 뒤 observer 호출 앞의 `isCurrentWorkerRequest` 재확인 한 줄을 지우고 주석으로 바꿈 | 영향 없음. 같은 main task에서 바로 앞 확인이 이미 있고 이 경로는 settings, revision, gate, dismissal 어느 step도 아니다 |
  | `c7005e7c` c1b-d2 | visible check permit과 destroy drain 기구 삭제, `onDestroy`에 `checkOwner`와 정리 순서 | 영향 없음. destroy는 model 밖이다. visible check는 `postVisibleApplicationAttempt`(3897 근처)의 callback이 `ownerPost.postDelayed`로 올라간 별도 main task이고 `runVisibleApplicationCheck`(3988)는 ready와 generation을 보고 `checkCurrentlyVisibleApplications`만 부른다. `applyAndSubmitRuntimePublication`을 부르는 곳은 collector(712)와 trigger(1122)뿐이라 publication을 싣지 않는다(두 `.tla`의 RunTask 주석 그대로) |
  | `150d6778` | 시험용 observer 필드 넷과 호출 삭제(`foregroundEvidenceBeforeRecordObserver`, `usageResetCompletionPostObserver`, `usageResetBeforeFrameworkCallObserver`) | 영향 없음. 시험용 seam이고 production 경로는 null이었다 |
  | `70f065bc` | doc 한 줄(`[destroyInternal]` -> `[onDestroy]`) | 영향 없음 |
  | `bc3aa482` c1b-e | `runtimeLock` 제거 | 영향 없음. 아래 확인 |
  | `e46f65f0` | `Locked` 접미 함수를 같은 몸체의 이름으로(`classifyGuardianOutcome`, `settingsMatchRuntime`, `workerInstanceMatches`, `isCurrentWorkerRecheckBase` 등) | 영향 없음. 읽은 diff에서 Locked를 뺀 +/- 줄은 이름과 인자 정리뿐이고 조건은 같다 |
  | `0099bbaf` | `doAppRuleCheck`, `screenReceiver`, `runVisibleApplicationCheck`에 `checkOwner` | 영향 없음. debug만 |
  | `07cc29c1` | `checkOwner`가 debug에서 로그에 더해 `IllegalStateException`을 던짐. release는 바로 return | 영향 없음. release 동작이 같다 |
  | `01ff0b7a`, `898bcc36` (A2) | notification 실패를 기억하지 않고 다음 갱신에서 다시 올림 | 영향 없음. notification은 model 밖이고 `updateForegroundNotification`은 던지지 않으므로 `applyFirstSettings`의 ready 전이 뒤 줄이 ready를 바꾸지 못한다 |
  | `0f57702d`, `107b8ec5` (SC3) | 기능마다 `featureScope`. AppUsageTracker, ReelBlocker 등 | 영향 없음. `AppRuleBlocker.kt`와 collector(`AppRuleDeps.kt`)를 건드리지 않았다. USend의 `AppUsageTracker` 줄만 436으로 옮겨졌다 |
  | `4239e0fc` (10) | legacy 전면 관측 경로 삭제. 관측 source가 없으면 `captureForegroundObservation`이 null | 영향 없음. source는 setup이 ready 전에 정하므로 ready 뒤 gate의 `isCurboxRootForeground`(3191)는 같다 |
  | `c09fccd6` (SC4) | `ReelsCountTracker.kt`의 overlay 정리 | 영향 없음 |

  - 확인 방법: 위 표의 diff는 모두 `git show <hash> -- AppRuleBlocker.kt`로 읽었다(c1b-c, c1b-d1, c1b-e의 큰 diff는 `Locked` 이름을 뺀 +/- 줄만 읽었다). 그리고 큰 영역을 대조했다. c04ccaf6와 HEAD의 `AppRuleBlocker.kt`를 `diff -w`로 collector와 `applyFirstSettings`(setup 700-860), `applySettingsSnapshot`, 보호자 check 시작과 timeout 무장(2571-2912), 보호자 refresh와 dismissal(3005-3180), gate(3205-3545) 영역에서 대조했다. 다른 줄은 `synchronized(runtimeLock)`의 제거와 `Locked` 이름뿐이다.
  - 쪼개지거나 합쳐졌는가: 아니다. `GateRead`(IO의 `readCurrent` 2916)와 `GateDecide`(main task 2917 -> 3012-3186), `DRead`(2782)와 `DDecide`(main task 2785-2793), `GLaunch`(2708)와 `GPost`(`onRefreshLane` 2730 안의 `postToOwner` 2731), `applyFirstSettings`의 ready 경로(main task 한 개, 707-718), `refreshLane`(280)의 읽기와 post 한 덩어리 모두 전과 같은 모양이다. 이 step들은 lock 때문에 한 step이었던 것이 아니라 main task 하나라서 한 step이었다. IO에서 lock 아래 돌던 자리는 c1b-a(dismissal)와 2c(gate)가 이미 main으로 옮겼다.
  - lock 없이 안전한가(main 밖에서 model 상태를 쓰는 곳이 없는가): release의 `checkOwner`는 아무것도 하지 않으므로 호출처로 확인했다. model 상태의 쓰기(`latestRuntimeRevision` 911, 3700, `appliedSettings` 768, 1084, `setupReady`, coordinator owner와 phase, `decisionWorker`와 token)는 모두 main task다: `doAppRuleCheck`는 `AppBlockerService.onAccessibilityEvent`가 직접 부르고(serviceScope의 Default worker는 ARB를 부르지 않는다), receiver는 기본 handler(main)에 등록되고, wake는 `AndroidAppRuleWakeScheduler`의 receiver가 부르고, IO coroutine(collector, refresh receiver, 보호자 refresh, dismissal 읽기, gate 읽기, package receiver, notification 계산)은 읽기와 `postToOwner`만 한다. `AndroidAppRuleWakeScheduler`는 `Handler(Looper.getMainLooper())`와 main에 등록된 receiver로 `handleWake`를 부르고(`AppRuleDeps.kt:190`에서 만든다) 자기 `synchronized(lock)`은 registrations 표만 지킨다. `scope.launch`는 `triggerSettlementCatchup`(2122)과 `startPluginSettlement`(2157)에도 있다. 앞의 것은 `reconcileSettlement` 뒤 `postToOwner("settlement catchup")`로만 돌아오고, 뒤의 것은 plugin 정산(`settleEnded`)만 돌려 model 상태를 쓰지 않는다. `GuardianApprovalEvaluationTestGates`(`blockers/GuardianEvaluationTestGate.kt`)의 `synchronized` 넷은 debug test gate의 것이고 `SerializedDecisionWorker`의 `stateLock`과 `drainMonitor`는 c1b 이전부터 있으며 둘 다 model step 밖이다. 사용 reset은 `AppUsageTracker`가 `mainHandler.post`로 부른다.
  - 코드가 바뀌어서 문구가 틀린 곳: `.tla`와 이 문서의 `runtimeLock`, `classifyGuardianOutcomeLocked`, `settingsMatchRuntimeLocked`, `destroyInternal`, candidate 경로, permit과 drain을 가리키는 현재형 서술. 고쳤다. `d24e307e` 같은 해시를 박은 옛 줄(SplitSend 설명, 맨 위 memo들)은 그 시점의 사실이라 그대로 뒀다.
  - remap이 잘못 옮긴 것: `SplitSend`의 `d24e307e` 줄과 위 `DSend` 서술은 해시 앞줄에 걸려 옮겨졌다. 처음에는 3087-3092, 3093으로 되돌렸으나 이것도 틀렸고(`d24e307e`에서 3087은 `guardianDismissalIntent` 앞 doc), `git show d24e307e:...AppRuleBlocker.kt`로 확인해 두 번째 pass 3071-3076, send 3077로 맞췄다. `BPost`의 `ARB:2132-2139`는 c04ccaf6에서 이미 틀려 `.tla`의 1874-1883으로 고쳤다. `AppUsageTracker:442`는 도구가 보지 못해 손으로 `AppUsageTracker:436`으로 고쳤다. `GuardianApprovalCoordinator.kt:195-196`, `215-218`은 그대로 맞다(확인함).
  - 위 "폐기한 check" section의 `AppBlockerService.kt:60`, `:256`은 그 시점의 줄이다. 지금은 58, 255다(내용은 같다: `AppRuleBlocker()` 한 번, `setup`은 `onServiceConnected`에서만).
  - 바뀐 약속은 없다. property는 하나도 바꾸지 않았고 새 row도 없다. 바뀐 step이 없어 "깨뜨려서 여전히 실패하는가"를 보일 새 부분이 없다. 기존 mutant row(`b-vacuity-norev-atcurrent`, `vacuity-*`, `b-split-atcurrent`)가 그 역할을 한다.
  - 돌린 것: `SettingsOwner.tla`와 `GuardianDismissal.tla`의 SANY parse와 `b-vacuity-norev-atcurrent`(위반, 9450 state, depth 10, tsv 변화 없음), `vacuity-noeval-nostuck` 두 row뿐이다. 나머지 48 row는 돌리지 않았다. main thread가 돈다.
  - sync commit을 두 spec 모두 `c09fccd6`(확인한 마지막 app code commit)으로 옮겼다. 위 name과 line 대조를 통과한 뒤다.
- (2026-12-22 추가, 두 spec 공통, P1) `c09fccd6..9f150a9a`의 app code commit 6개를 읽었다. step에는 영향 없음이고 line 번호만 옮겼다(299 moved, 0 flagged).
  - `2e7d31da`: collector가 읽기 실패 때 owner task 하나를 post한다. 이 task는 `awaitingSettingsGeneration`을 읽고 알림만 띄운다. model의 상태를 쓰지 않는다. `applyFirstSettings`는 guard를 지난 뒤 알림을 지우고, 실패는 `runCatching`이 삼키므로 ready 전이는 그대로다.
  - `9f150a9a`: 읽을 수 없는 파일은 이제 기본값을 emit하지 않고 던진다. model의 store에는 읽을 수 있는 값만 있으므로 emission step은 그대로다. **읽기 실패는 여전히 model 밖이다.** `SettingsCollectorRetryTest`와 기기 실행이 본다.
  - 나머지(`91ced80c`, `73cb6ff1`, `a204a3a2`, `c069cacb`)는 main process의 화면, job, NFC, sync다. 두 spec이 가리키는 code가 아니다.
  - 바뀐 step과 property가 없어 새 mutant row도 없다.
- (2026-12-22 추가, 두 spec 공통, review 수정) `9f150a9a..7dbac63e`의 `AppRuleBlocker.kt` 변경은 `onReceive` 본문을 `containFeatureStep`으로 감싼 것과 `handleScreenOff`의 깨우기 정리 두 호출을 따로 감싼 것이다. 정상 경로의 step과 순서는 그대로다. 받은 broadcast의 처리가 던지는 경우는 전에도 지금도 model 밖이다. 들여쓰기만 바뀐 5줄은 내용으로 맞춰 손으로 옮겼다.
- (2026-12-22 추가, 두 spec 공통) `4ce35269`에서 다시 확인했다. `7dbac63e..4ce35269`에는 app과 todo-plugin의 main source 변경이 없고 test만 바뀌었다. 줄 번호 237개가 그대로이고 50 row가 모두 기대와 일치했다. 그래서 sync commit은 `7dbac63e` 그대로다.
- (2026-12-23 추가, 두 spec 공통) `7dbac63e..72681d57`의 app code 변경은 두 commit이다(`todo-plugin`과 `plugin-contract`의 main source는 그대로다). merge `72681d57`은 `git show --cc`로 손으로 푼 hunk가 없음을 확인했다. model의 step에는 영향이 없다. `72681d57` 뒤의 app code 변경은 `FeatureScope.kt`의 주석 한 줄이다.
  - `30f93946`: `AppRuleSettingsInput.prepare`와 `compactAppRuleOverrides`를 지웠다. collector는 앞선 정리 없이 시작한다. 두 model은 `prepare`를 step으로 그린 적이 없다(`SettingsOwner.tla` 머리 주석의 "Not modelled", `Init`의 store = 1). `AppRuleGuardianOverrides.compact`와 `DataStore.kt`의 승인 저장 세 곳은 지급과 건너뛰기 기록만 다르게 남긴다. model에서는 그대로 `StoreWrite`다.
  - `80a638fb`: 결정 worker의 `processSettlement`가 정산 앞에서 열린 session을 새 사용일로 옮기고, 저장 뒤에 지난 원장을 지운다. `AppUsageTracker`의 정리를 지웠고 `currentAcceptedRuntime`에 `@Volatile`을 붙였다. 설정 적용, revision, publication 수락, dismissal 평가는 바뀌지 않았다. 정산 처리가 길어지는 것은 model의 임의 interleaving 안이다.
  - line: `remap_lines.py 7dbac63e --write`가 SDW의 publication 수락 줄(1373-1380 -> 1412-1419)만 옮겼다(237 references, 0 flagged). `AppRuleBlocker.kt`는 그대로다. 도구가 보지 않는 `AppUsageTracker`(436 -> 426)와 `AppRuleDeps.kt`(38,54 -> 39,51)는 직접 열어 손으로 고쳤다. `.tla` 변경은 주석뿐이고 property와 row는 그대로다. TLC와 SANY는 이 작업에서 돌리지 않았다. main thread가 돈다.
- (2026-12-24 추가, 두 spec 공통, `maintain-formal-verification-skill` 실행) `72681d57..111a90a6`의 app code 변경을 step에 대고 읽었다. 바뀐 step과 property는 없다.
  - `28d0e4ae`: 앱을 설치하면 `packageReceiver`(ARB:3632-3655)가 package를 다시 읽고, 필수 앱이 worker에 넘긴 집합과 다를 때 값 없는 trigger를 publish한다. 새 원인이지만 모양은 사용량 초기화 broadcast와 같다(받음, `refreshLane`에서 읽음, owner task 하나). 그래서 `USend -> BRecv -> BPost`가 이미 덮는다. 코드는 조건이 맞을 때만 publish하고 model은 늘 할 수 있다.
  - `a27e31ca`, `ef2bcb27`, `e2ad0497`, `b0d0146b`, `30a5b285`, `c5b4e5d7`, `e0091c60`, `46dff533`, `c44059b1`, `7bd3facc`, `8a74b242`, `caa4e1d9`: 사용 기록, 보호자 추가시간, 알람, 정산, 화면 쪽 변경이다. 설정 적용, revision, publication 수락, gate, dismissal의 step을 바꾸지 않는다. `9fb568cd`(확인 화면의 12초 제한)는 Activity만 바꿨고 화면 쪽은 두 model 밖이다.
  - line: `remap_lines.py 72681d57 --write`가 337개를 옮겼다. `SplitSend`의 `d24e307e` 줄 두 개를 또 잘못 옮겨서(앞 memo와 같은 실수) 손으로 되돌리고 `ARB:`를 `line`으로 바꿨다. 도구는 `ARB:` 꼴만 본다. **옛 commit의 줄은 `ARB:`로 쓰지 않는다.**
  - 범위 확인: `SettingsOwner`의 성립 row 8개를 `Bs={1,2}`로 넓혀도 모두 성립했다(각 72초에서 105초, tsv에는 넣지 않았다).
- (2026-12-24 추가, `GuardianDismissal.tla`) model을 줄였다. 약속과 코드 대응은 그대로다. 판정과 상관없는 순서만 뺐다. 줄인 것과 이유는 spec 머리의 `STATE REDUCTIONS`에 있다.
  - 계기: 값 없는 broadcast를 둘로 늘린 설정이 25분 안에 끝나지 않았다. 시간을 더 주는 대신 model을 의심했다. **한 검사가 한 시간 이상 걸릴 것 같으면 먼저 model이 필요 없이 복잡한지 본다.** 볼 곳: 아무도 다시 읽지 않는 값, 앞이나 뒤 step과 합쳐도 되는 step, 서로 바꿔도 되는 id, 결론이 난 뒤에도 이어지는 실행, 하나만 따라가도 되는 여러 요청.
  - 크기: `ab` 성립 row가 3143398 state에서 101591로, `b`가 809755에서 46566으로 줄었다. 25분에 안 끝나던 설정은 `ab-u2-*` row가 됐다(808825 state).
  - 비교: 설정 12개와 invariant 6개(property 3, witness 3)의 72칸 가운데 64칸을 옛 model로도 돌렸고 판정이 모두 같다. 나머지 8칸은 비교하지 못했다. `ab-u2` 6칸은 옛 model이 끝나지 않아서, `cur`의 `DismissCurrentAtSend`와 `WitnessMisDropped` 두 칸은 옛 model을 중간에 멈춰서다. **같다는 것은 논증하고 비교한 것이지 증명한 것이 아니다.**
  - 실패할 수 있는가: `ab-u2-nostorecheck-atcause`(store 검사 제거), `ab-u2-norev-atcurrent`(revision 검사 제거)가 위반이고 `ab-u2-witness-sent`로 실제 send에 닿는다.
  - `b-atsend`와 `ab-atsend`의 가장 짧은 trace가 바뀌어 다시 읽었다. `DDecide`가 돌 때 `queue`는 여전히 비어 있다.
  - 위 memo들의 state 수와 step 수는 줄이기 전 값이다.
- (2026-12-24 추가, 세 spec 공통) `111a90a6..0b72facf`의 app code 변경은 `4d87cbf8` 하나다. Home으로 나가면 직전 앱의 사용 기록을 그때 끝낸다. `SerializedDecisionWorker.kt`의 관찰 처리와 `BlockOverlayCoordinator.kt`만 바뀌었다. publication 수락, dismissal 평가, 작업 queue의 순서는 그대로다. 다른 앱이 없는 관찰에서 저장이 하나 늘지만 worker의 한 step 안이고, 저장이 실패해도 전처럼 결과를 내보낸다. line은 `remap_lines.py 111a90a6 --write`로 SDW 24개를 옮겼다(0 flagged). `AppRuleBlocker.kt`는 그대로다.
- (2026-12-24 추가) `0b72facf..4d00357c`의 app code 변경은 `37000cad` 하나다. 앞 worker를 이어받은 worker가 첫 일에서, `reconcile`을 거치지 않는 일이어도, 앞 worker가 열어 둔 사용 기록을 먼저 닫는다. `processGuardianDismissal`에 저장소 쓰기가 하나 늘었지만 accepted runtime을 값으로 잡은 뒤이고 worker의 한 step 안이라 `WorkerStep`은 그대로다. line은 `remap_lines.py 0b72facf --write`로 SDW 15개를 옮겼다(0 flagged). `GuardianConfirmation`이 가리키는 파일은 바뀌지 않았다.
- (2026-12-24 추가, `SettingsOwner`와 `GuardianDismissal`) `4d00357c..1559ad0c`에서 `AppRuleBlocker.kt`와 `SerializedDecisionWorker.kt`는 바뀌지 않았다. line 번호는 그대로다(`remap_lines.py` 243개 중 0개 이동).
  - `81f77919`(DataStore.kt): `updateGated`가 그룹 변경의 적용 시점을 비교보다 먼저 넣는다. 같은 `updateData` 안의 순서만 바뀌어 `StoreWrite`는 한 step 그대로다. 미뤄지는 저장이 늘 뿐이다.
  - DataStore 1.2.1 -> 1.3.0(`1559ad0c`): `SettingsOwner.tla`의 collector 가정을 다시 봤다. 1.3.0의 `DataStoreInMemoryCache.tryUpdate`는 새 `Data`의 version이 더 클 때만 값을 바꾼다(bytecode). 구독 순간에 마지막 값을 놓치던 결함(b/431787506)은 1.3.0에서 고쳐졌다. 태블릿 probe는 3724번 중 0번 놓쳤다(1.2.1은 23번 중 10번). 읽기가 실패한(`ReadException`) 뒤에 더 낮은 version이 들어올 길은 소스에서 추론만 했고 재현하지 않았다. model은 이 경우를 다루지 않는다. process 사이 알림의 구현은 읽지 않았다.
  - `GuardianConfirmation`이 가리키는 파일은 `e00e44e9..1559ad0c`에서 바뀌지 않아 그대로다. 세 spec의 모든 row를 다시 돌려 기대와 같음을 확인했다.
- (2026-12-24 추가, `SettingsOwner`와 `GuardianDismissal`) `1559ad0c..2e18b134`의 app code를 읽었다. `d2b2322c`까지는 `AppRuleBlocker.kt`, `SerializedDecisionWorker.kt`, `DataStore.kt`가 바뀌지 않았다. `83873104`는 `receiveGuardianScreenClosed`의 뒷부분을 `closeGuardianScreen`으로 옮기고, 화면 process가 죽었을 때도 main의 한 task에서 그것을 부른다. `GuardianDismissal`에서 화면이 닫히면 run이 끝나므로 닫히는 이유가 하나 늘어도 새 step은 없다. line은 `remap_lines.py 1559ad0c --write`로 옮겼다(382개 참조, 0 flagged).
- (2026-12-25 추가, 세 spec 공통) `2e18b134..64111724`의 app code를 읽었다.
  - `8ae28bae`: `acceptsSettings`(ARB:621)가 연결만 비교한다. 전에는 IO에서 `setupReady`를 읽고 이어서 "기다리는 중"을 읽었다. main이 그 사이에 연결을 ready로 만들면 둘 다 거짓이 되어 설정 값 하나가 버려지고, 다음 설정 변경까지 옛 규칙이 남았다. `993e8327`에서 생겼고 배포된 v4.3.4에는 없다.
  - **전의 통과는 이 코드의 증명이 아니었다.** `CollPost`는 받은 값을 늘 게시했다. 코드보다 낙관적인 model이라 `SettingsConverge`가 성립했다. 지금은 코드가 model과 같다. 옛 조건은 `DropGuard="acceptByReady"`로 넣었고 `vacuity-acceptbyready-converge`가 위반을 7 step으로 찾는다. **값을 버리는 조건문은 통과한다고 가정하지 말고 step으로 그린다.**
  - `b77cef35`: 화면의 확인 상태가 `GuardianScreenConfirmation` 값 하나가 됐다. `scr`의 `chk`, `fail`, `ck`, `cc`가 그 값의 `phase`, `checkId`, `askedConnectionId`다. step과 property는 그대로다.
  - `ab356dae`: debug test gate가 `GuardianEvaluationTestGate.kt`로 나갔다. `SettingsChangeGate.kt`는 `updateGated`의 판단을 옮긴 것이고 같은 `updateData` 안이라 `StoreWrite`는 한 step 그대로다. 저장된 지연 시간을 `MAX_DELAY_MINUTES`로 자르는 것만 새롭고 model은 시간을 그리지 않는다.
  - 나머지 commit은 step에 닿지 않는다: `b65476ea`와 `3bdf9b0b`(보호자 화면과 승인 저장의 겹친 코드 정리. 저장은 같은 `updateData` 한 번이다), `eaf95551`(안 쓰는 import와 겹치는 parameter 제거), `settings-change-gate`의 6개(저장할 값을 정하는 판단을 옮겼다).
  - line: `remap_lines.py c29201d3 --write`로 옮기고 17곳을 코드를 다시 읽어 손으로 고쳤다. `GuardianDismissal.tla`의 `DS:`와 `BootReceiver:`는 지워진 broadcast를 `f461393e` 기준으로 가리키므로 옮기지 않는다.
