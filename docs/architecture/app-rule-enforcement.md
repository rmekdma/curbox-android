# 앱 규칙 집행 아키텍처 및 전면 증거 정책 (Enforcement Architecture & Evidence Policy)

> **문서 목적 및 위치**  
> 본 문서는 Curbox의 앱 규칙 집행(Enforcement) 서브시스템의 아키텍처 구조, 4대 모듈과 이음새(Seam), 전면 증거 분류 정책표(R1~R13) 및 핵심 엔지니어링 불변식을 정의하는 기술 설계서입니다.

---

## 1. 집행 시스템 아키텍처 개요 (Architecture Overview)

접근성 서비스 콜백의 메인 루퍼 지연을 방지하고, OEM 기기(Android 15/16 등)의 불안정한 창/루트 상태에서도 일관된 규칙 집행을 보장하기 위해 enforcement 계층은 다음과 같이 4개의 핵심 모듈/이음새로 분리되어 있습니다:

```
┌─────────────────────────────────────────────────────────────┐
│                   AppBlockerService (Host)                  │
└──────────────────────────────┬──────────────────────────────┘
                               │ AccessibilityEvent / Ticker / Reconnect
                               ▼
            ┌──────────────────────────────────────┐
            │      ForegroundObservationSource     │  ◀── [이음새: Android / Fake]
            │   (프레임워크 상태 캡처 및 Value 변환)   │
            └──────────────────┬───────────────────┘
                               │ raw ForegroundFacts
                               ▼
            ┌──────────────────────────────────────┐
            │        ForegroundEvidenceModule      │  ◀── [순수 도메인 모듈]
            │    (R1~R13 전면 증거 분류기: 깊은 모듈)  │
            └──────────────────┬───────────────────┘
                               │ ForegroundEvidenceResult
                               ▼
            ┌──────────────────────────────────────┐
            │       SerializedDecisionWorker       │  ◀── [메인 스레드 격리 비동기 작업자]
            │ 1. 세션 원장 동기화 (Room write)     │
            │ 2. 앱 규칙 평가 (AppRuleEvaluator)   │
            │ 3. 단일 이음새 발행 (OutcomeSink)    │
            └──────────────────┬───────────────────┘
                               │ 다음 재검사 예약 (Due Wall Clock)
                               ▼
            ┌──────────────────────────────────────┐
            │         AppRuleWakeScheduler         │  ◀── [시간 스케줄링 깊은 모듈]
            │ (AlarmManager + 20s 폴백 루퍼 캡슐화) │
            └──────────────────────────────────────┘
```

### 1.1 핵심 모듈 역할 및 인터페이스

1. **`ForegroundObservationSource` (이음새 Seam)**
   - **역할**: 플랫폼 접근성 API(`windows`, `rootInActiveWindow`)와 디스플레이 상태를 읽어 불변 값 객체인 `ForegroundFacts`로 변환합니다.
   - **어댑터**: 실제 서비스를 사용하는 `AndroidForegroundObservationSource`와 테스트용 `DeterministicForegroundObservationSource` 두 개의 실제 어댑터를 제공합니다.

2. **`ForegroundEvidenceModule` (깊은 모듈 Deep Module)**
   - **역할**: 안드로이드 프레임워크나 비동기 의존성 없는 순수 함수형 모듈입니다.
   - **단일 인터페이스**:
     ```kotlin
     fun classify(
         facts: ForegroundFacts,
         policy: ForegroundEvidencePolicySnapshot
     ): ForegroundEvidenceResult
     ```
   - **책임**: 13가지 전면 증거 정책(R1~R13)을 내부로 은닉하고, 각 패키지를 `Visible`, `NotVisible`, `Unknown`으로 분류합니다.

3. **`SerializedDecisionWorker` (직렬화 작업자)**
   - **역할**: 메인 스레드 블로킹을 방지하기 위해 단일 코루틴 큐에서 순차적으로 무거운 작업을 수행합니다.
   - **처리 순서**:
     1. 현재 사용일 전면 세션 원장 영속화 (Room commit)
     2. 세션 원장을 기반으로 앱 규칙 평가 (`AppRuleEvaluator`)
     3. 결과 단일 발행 (`DecisionOutcomeSink.publish`)
   - **순서 보장**: Settings 변경과 브로드캐스트 리프레시의 경쟁 상태(Race condition)를 방지하기 위해 `SourceOrderIdentity`와 `RuntimeRevision`을 owner(main)의 `applyAndSubmitRuntimePublication` 안에서만 잡아 항상 최신 스냅샷만 반영합니다.

4. **`AppRuleWakeScheduler` (웨이크 스케줄러)**
   - **역할**: 플랫폼 `AlarmManager`, `PendingIntent`, `Handler` 루퍼 폴백, 모노토닉 지연 변환, 토큰 무효화 메커니즘을 캡슐화한 깊은 모듈입니다.
   - **단일 인터페이스**: `schedule(key, targetWallClockMs, token)`, `cancel(key)`, `cancelAll()`

---

## 2. 전면 증거 정책표 (Foreground Evidence Policy Matrix: R1~R13)

> **승인 근거**: 2026-08-31 제품 오너 승인 완료.  
> `VISIBLE`은 전면 사용 후보로 평가 가능함을 의미하며, `NOT_VISIBLE`은 전면이 아님을 증명함을 뜻하고, `UNKNOWN`은 어느 쪽도 입증되지 않아 보류 또는 정책에 따른 제한을 가함을 의미합니다.

| ID | 상태 조합 | 승인된 Evidence 분류 | 최대 허용 지연 | Fail Policy | 평가할 Package | 대기 / 재시도 (Wait/Retry) | Block / Allow 결정 | Evidence TTL 갱신 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **R1** | 최근 실제 이벤트 + 대상 active root 일치 | `VISIBLE` | 즉시 ($\le 1$초) | 직접 증거 적용 | 대상 및 식별된 모든 비필수 앱 | 없음 | 평가기 결과에 따름 | **예** (직접 증거) |
| **R2** | 최근 이벤트 + active root null + 대상 application window 존재 | `VISIBLE` | $\le 1$초 | null root가 대상 창 증거를 무효화하지 않음 | 대상 및 식별된 모든 비필수 앱 | 없음 (임시 예외 시 bounded retry) | 평가기 결과에 따름 | **예** (창에서 확인됨) |
| **R3** | 최근 이벤트 + 대상 창 없음 + 다른 비필수 root 없음 (창 stale/null 포함) | `VISIBLE` (단, 이벤트 경과 5초 이내만) | $\le 1.5$초 (5초 경과 시 R5 전환) | 최근 이벤트를 bounded fallback으로 사용 | 마지막 실제 이벤트 패키지 하나 | 최대 3회 bounded retry 후 이벤트 fallback | fallback 기간 동안 평가기 결과 적용 | **아니오** (합성 fallback) |
| **R4** | 만료된 이벤트 + 대상 application window 존재 | `VISIBLE` | 즉시 ($\le 1$초) | 직접 대상 창이 만료된 이벤트보다 우선 | 대상 및 식별된 모든 비필수 앱 | 없음 | 평가기 결과에 따름 | **예** (직접 창 증거) |
| **R5** | **만료된 이벤트 + 빈 창 목록 또는 null root** (창/root 예외 포함) | **`UNKNOWN`** | $\le 1.5$초 내 판정 | **[A안 확정] 마지막 비필수 패키지에 대해 Fail-closed 적용** | 마지막으로 알려진 비필수 패키지 하나 | 최대 3회 retry (250, 500, 750ms) 후 제한 판정 | 평가기가 명시적 Allow할 때만 Allow, 미달/거부/불능 시 **Block** | **아니오** |
| **R6** | 이전 후보와 다른 비필수 active root가 확실히 존재 | 이전 앱: `NOT_VISIBLE`<br>새 root: `VISIBLE` | $\le 1$초 | 이전 후보 모순 시 이전 앱은 종료, 새 root를 우선 채택 | 새 root 및 직접 식별된 패키지만 | 없음 | 이전 세션 닫고 새 패키지 평가 결과 적용 | 이전 앱: 아니오<br>새 앱: **예** |
| **R7** | 필수 UI (런처/SystemUI/IME/보호자화면) root + 대상 application window 존재 | 대상은 `VISIBLE` | $\le 1$초 | 필수 root는 앱 창의 직접 패키지 증거를 지우지 않음 | 대상 창 및 식별된 비필수 앱 | 없음 | 평가기 결과 적용. 거부된 앱은 차단 가림막으로 덮고, 허용된 다른 앱은 덮지 않음 (§5) | 대상 직접 창이 있으면 **예** |
| **R8** | 필수 UI root + 대상 application window 없음 | `UNKNOWN` | 신뢰 증거 또는 `USER_PRESENT`까지 보류 | stale 이전 패키지 재평가 금지, 기존 집행 상태 유지 | 없음 | 비필수 root 또는 `USER_PRESENT` 대기 | 새 결정 없음 (기존 집행 상태 유지). 가림막은 이 관측을 "앱 창 없음" 근거로 쓰며, 거부된 앱의 창이 신뢰할 수 있는 창 목록에 없을 때만 유예 뒤 걷음 (§5). 열린 사용 기록은 잠금 해제 상태의 신뢰할 수 있는 창 목록에 그 앱이 없고 active root도 마지막 실제 event도 그 앱이 아닐 때만 이 관측 시각에 끝냄 | 아니오 |
| **R9** | 부분 식별 분할 화면 (일부 창 식별, 일부 root 누락/예외) | 식별 앱: `VISIBLE`<br>누락 슬롯: `UNKNOWN` | 식별: $\le 1$초<br>누락: $\le 1.5$초 | 식별 앱 유지, 누락 슬롯을 임의 추론하지 않음 | 식별된 각 비필수 패키지 | 누락 슬롯만 최대 3회 재시도 | 식별 앱은 평가기 결과 적용, 누락 슬롯은 보류 | 식별된 앱만 **예** |
| **R10**| 서비스 재연결 / 콜드 스타트 + 알려진 application window | `VISIBLE` | $\le 1$초 | 알려진 창은 이벤트/root 부재만으로 폐기하지 않음 | 식별된 모든 비필수 앱 | 없음 | 평가기 결과에 따름 | **예** (창 증거) |
| **R11**| 서비스 재연결 / 콜드 스타트 + 빈 창 + active root null | `UNKNOWN` | 증거 발생 후 $\le 1$초 | 임의 패키지를 생성하지 않고 다음 이벤트 대기 | 없음 | 다음 실제 증거 대기 | 새 결정 없음 | 아니오 |
| **R12**| 화면 꺼짐 (`SCREEN_OFF`) | `NOT_VISIBLE` | 즉시 | 화면 꺼진 동안 전면 사용 기록 중단 | 없음 | 대기 없음 | 앱 세션 정상 종료, 평가 안 함. 가림막은 즉시 걷음 (§5) | 아니오 |
| **R13**| 잠금 화면 (`KEYGUARD`) 표시 중 | `UNKNOWN` | `USER_PRESENT` 후 $\le 300$ms 내 재확인 | 잠금화면 아래에서 새 판정 보류 | 없음 | `USER_PRESENT` 대기 | 새 결정 없음 (기존 잠금 유지). 가림막은 즉시 걷고 `USER_PRESENT` 후 재평가에서 거부되면 다시 덮음 (§5) | 아니오 |

active root를 읽지 못하면 최근 event의 앱과 창 목록의 앱을 모두 평가합니다. 둘은 서로를 가리지 않고, 목록에 있는 앱은 사용 기록도 이어집니다. R3의 앱은 화면을 다시 읽는 확인에서는 다시 읽기가 끝난 뒤에 평가하고, 실제 event에서는 지금 코드가 바로 평가합니다.

### 2.1 R5의 Fail-Closed A안 상세
- 장시간 보호자 추가시간 경과 후 이벤트가 발생하지 않고 플랫폼 창 상태가 불확실할 때, 무기한 제한 누락을 방지하기 위해 **A안(Fail-Closed)**이 확정되었습니다.
- 최대 3회(250ms, 500ms, 750ms) bounded retry 후에도 신뢰할 수 있는 창 증거를 얻지 못하면, 마지막으로 알려진 비필수 패키지에 대해 `EVALUATE_FAIL_CLOSED` 판정을 내립니다.
- 이 판정은 추가적인 사용량 세션을 생성하거나 TTL을 연장하지 않고, 규칙 거부 시 차단 가림막으로 안전하게 덮습니다.
- 화면이 깨어난 뒤에도 같습니다. 잠금이 풀렸는데 화면을 읽지 못하면 마지막으로 본 앱을 계속 막습니다. 깨어남만으로는 새로 평가하지 않으며, 설정 변경이나 휴식 규칙의 깨우기로 다시 평가할 때 이 규칙을 따릅니다. R11은 서비스가 막 연결되어 기억한 앱이 없을 때만 적용합니다.
- 화면이 꺼졌거나 잠겼으면 A안을 쓰지 않습니다(R12, R13). 그동안 규칙이 바뀌어도 새로 막지 않고, 잠금이 풀린 뒤 보이는 앱을 다시 평가합니다.

---

### 2.2 차단 가림막 (Block Overlay) 연동

R7, R8, R12, R13의 결정 열이 가리키는 가림막 규칙은 §5에 있습니다. 가림막은 증거 분류(`Visible`/`Unknown`)가 아니라 같은 관측의 창 사실(`ForegroundWindowView`)로 걷을지 정합니다. 런처, SystemUI, 키보드, Curbox 화면은 모두 "판정 없음"으로 분류되어 서로 구별되지 않기 때문입니다.

---

## 3. 핵심 엔지니어링 불변식 및 플랫폼 제약 (Engineering Invariants)

### 3.1 접근성 서비스 안전성 (Crash Containment)
- `AppBlockerService`는 개별 기능 실패나 접근성 창 순회 에러로 인해 절대 비정상 종료(Crash)되어서는 안 됩니다.
- 코루틴 내부에서는 `CancellationException`만 정상적으로 재전파(rethrow)하고, 그 외 non-fatal 예외는 `CrashLogger.logNonFatalError`로 기록 후 삼킵니다.
- **`onAccessibilityEvent` 내 노드 순회 금지**: 가시성 판단과 세션 처리는 가벼운 상태 캡처 후 백그라운드 워커(`SerializedDecisionWorker`)로 오프로드합니다.

### 3.2 프로세스 분리 및 Room 불변식
- 앱은 3개 프로세스(`UI Main`, `:app_blocker_service`, `:crash_handler`)로 동작합니다.
- Room DB는 멀티 인스턴스 무효화를 지원하는 `AppDatabase.getInstance()`를 통해서만 접근합니다.
- 설정은 `DataStoreManager` 싱글톤을 통해서만 접근합니다.
- **Room 스키마 무변경**: Room의 파괴적 마이그레이션(`fallbackToDestructiveMigration`) 특성상 버전 상향은 사용자 데이터를 유실시키므로, 스키마 버전을 임의로 올리지 않습니다.

### 3.3 Deep Sleep 및 Doze 대처 (AR 005)
- 안드로이드 기기가 Doze나 Deep Sleep에 들어가면 `Handler.postDelayed()` 같은 Uptime 기반 타이머는 수면 중 만료되지 않습니다.
- 이를 보완하기 위해:
  1. `AlarmManager.setExactAndAllowWhileIdle`을 통한 스케줄링.
  2. 20초 최대 주기 캡핑 루퍼 폴백.
  3. `SCREEN_ON` 및 `USER_PRESENT` 브로드캐스트 수신 시 깨어난 즉시 가시성 및 규칙 재확인(Reconciliation) 수행.

### 3.4 접근성 기반 보호의 한계 (AR 006 / ADR 0003)
- Curbox는 개인 기기의 완전 벽돌화/복구 불가 위험을 피하기 위해 **Device Owner나 키오스크 모드를 사용하지 않습니다**.
- 접근성 서비스, 오버레이 창, 일반 기기 관리자(Device Admin)를 조합한 **최선형 보호(Best-effort)**를 제공합니다.
- 안전 모드(Safe Mode) 부팅, 앱 강제 종료(Force Stop), 시스템 설정 내에서의 직접 조작을 완전 차단하는 것은 제품 설계 범위 밖(Out of Scope)으로 수용되었습니다.

### 3.5 서비스 종료 및 드레인 정책 (AR 008 / Ticket 28)
- 서비스 종료(`onDestroy`) 시점에 무리한 수치적 타임아웃 드레인을 도입하지 않고 **recovery-only stop**(`SerializedDecisionWorker.stop()`) 정책을 유지합니다.
- 종료 시에는 플래그를 세워 후속 외부 효과(알림, 경고화면 등)를 차단하고, 아직 완료되지 않은 영속 세션은 서비스 재연결 시 `AppUsageTracker.recoverOpenSessions()`를 통해 안전하게 복구합니다.

## 4. 보호자 승인 확인 경계

직접 지급, 누적 승인, 규칙 건너뛰기는 저장한 효과의 종류와 영수증을 같은 승인 확인 요청에 담아 `GuardianApprovalCoordinator`에 전달합니다. 화면 요청, 작업, 확인 및 서비스 세대 identity가 현재 소유권을 정하므로 오래된 완료 통지는 새 요청을 닫거나 앱을 실행할 수 없습니다. 허용 판정은 곧바로 실행 권한이 되지 않습니다. 조정자는 확인을 원자적으로 `OFFERED`로 옮기고, 제한된 기한과 설정 지문, 런타임 revision, 사용한 시간대 ID 및 판정 시각을 담은 일회성 제안을 보호자 Activity에 보냅니다. 워커의 기존 재확인 계획에서 다음 허용량, 건너뛰기, 일정 또는 사용일 경계를 계산해 제안의 유효 시각으로 사용합니다. 시간대 ID가 바뀌거나 시간 초과가 먼저 소유권을 얻으면 같은 확인은 더 이상 허용 제안을 만들 수 없습니다.

`AppRuleBlocker`는 현재 설정을 발행한 뒤 `SerializedDecisionWorker`에서 승인 대상만 평가합니다. 이 평가는 대상 앱의 가시성 증거나 새 사용량 세션 또는 전면 관측 TTL을 만들지 않습니다. 남은 거부가 있으면 최신 거부 사유로 현재 보호자 화면을 갱신합니다. 허용 제안을 받은 `GuardianApprovalActivity`는 현재 요청과 확인 identity, 대기 중 상태, 재개 및 포커스된 창, 잠금 해제, 제한 기한, 판정 유효 시각 및 현재 시간대 ID를 확인하고 DataStore에서 현재 설정을 다시 읽어 제안의 설정 지문과 비교한 뒤 대상 앱을 실행합니다. 설정이나 시간대가 바뀌거나 다음 판정 경계가 지나면 Activity는 제안을 거절하고 서비스가 저장된 영수증을 다시 쓰지 않고 최신 설정으로 읽기 전용 재평가를 수행합니다. 설정을 읽지 못한 경우에는 앱 실행을 거부하고 현재 확인을 재시도 상태로 바꿉니다. Activity가 제안을 받지 못하거나 전면 소유권이 없으면 제한된 확인 시간 초과 및 기존 재시도 경로를 유지합니다.

앱 규칙 거부는 Home과 차단 가림막(§5)으로 막고, 보호자 화면은 아래처럼 Home 뒤 자동으로 엽니다. `GuardianApprovalCoordinator`가 아는 화면은 Activity가 `OPENED`를 보낸 화면뿐이며, 보낸 시점에 소유자가 됩니다. 실행 대기나 확인 기한 같은 "열리는 중" 상태는 없습니다. 소유자가 없으면 `OPENED`가 새 소유자를 만듭니다(서비스 연결 id가 현재 연결과 같을 때). 소유자가 있으면 같은 요청의 `OPENED`만 받아들이고, 다른 요청은 현재 소유자를 이전 요청으로 밝히고 현재 연결에서 온 경우에만 소유자를 교체합니다. 이전 요청의 `CLOSED`는 새 소유자를 닫지 못합니다.

앱 규칙이 앱을 거부하면 아이의 탭 없이 보호자 화면이 열립니다(`BlockOverlayCoordinator`가 거부 판정으로 앱을 덮을 때 시작). 먼저 Home으로 거부된 앱을 보내 background로 내리고(앱 소리가 멈춥니다), 그 뒤에 보호자 화면을 엽니다. 덮인 앱 위에 바로 열면 앱이 pause되었다가 약 0.5초 뒤 스스로 다시 떠서(`BAL_ALLOW_GRACE_PERIOD`) 보호자 화면을 밀어냈습니다. Home 직후에 바로 열면 보호자 화면의 START가 HOME보다 먼저 기록되어 launcher가 화면을 덮었습니다. 그래서 열기는 Home 뒤 고정된 `OPEN_DELAY_MS`(300ms)에 일어나고, 어떤 창 읽기도 이 기다림을 줄이지 않습니다(기기에서 50~300ms가 통과했고 300ms를 골랐습니다). 대기 중인 열기는 하나뿐입니다. 화면을 시작한 뒤에는 가림막이 걷힐 때까지 같은 앱의 거부 판정이 Home을 다시 보내지 않습니다(Home 전에 읽은 결과가 늦게 도착해도 두 번째 Home이 화면을 밀어내지 않습니다). 그래서 한 번의 거부에 화면은 하나만 뜨고, Home이 앱을 내리지 못하면 앱은 덮인 채 남습니다. `clear()`, 화면 꺼짐, 잠금 화면, 그 앱의 허용 판정, 서비스 destroy가 대기를 취소합니다. Home이 먹혀 가림막이 걷히는 것은 취소 사유가 아닙니다(그것이 기대한 결과입니다). 보호자 화면에서 Back을 누르면 launcher로 가고 앱으로의 복귀는 승인 흐름의 몫입니다. 열기는 보내고 잊는 방식입니다. 가림막은 `OPENED`를 기다리지 않으므로 화면이 한 번도 열리지 않아도 앱은 계속 덮입니다. 보호자 화면이 앞으로 와서 앱 창이 창 목록에서 사라지면 기존 유예 규칙(§5)으로 걷히고, 가림막이 걷힌 뒤 아이가 앱을 다시 열어 거부되면 다시 Home과 보호자 화면이 옵니다. 아이가 아무것도 하지 않으면 다시 열기 loop가 생기지 않습니다. Home 뒤에는 Android가 앱이 스스로 다시 뜨는 시도를 막는다고 보지만(`BAL_BLOCK`, 05 기록) 자동 실행 loop가 없다는 것은 기기에서 확인해야 합니다. 보호자 화면은 task `${applicationId}.guardian_approval`(Activity의 taskAffinity)에 `NEW_TASK | SINGLE_TOP`으로 엽니다.

## 5. 차단 가림막 (Block Overlay)

앱 규칙이 전면 앱을 거부하면 `BlockOverlayCoordinator`가 그 앱의 창 위에 `TYPE_ACCESSIBILITY_OVERLAY` 창(차단 가림막)을 그리고, 같은 판정에서 Home을 보낸 뒤 고정 지연 뒤에 보호자 화면을 엽니다(§4). 가림막은 task가 없으므로 OEM 창 관리자가 다시 전면으로 올릴 대상이 없습니다. 가림막은 Home이 듣기 전 짧은 틈 동안 앱을 덮습니다. 버튼은 없으며 아이가 탭할 필요가 없습니다. 판정이 거부로 남아 있고 Home이 먹히지 않은 경우에는 가림막이 앱을 계속 덮습니다.

**입력**: `DecisionOutcome.EnforcementOutcome`의 패키지별 허용 여부(`overlayVerdicts()`)와 `windowView`. `windowView`는 같은 관측의 표시 상태, 응용 창 패키지 집합, 창 읽기 신뢰 여부입니다. 신뢰는 `AVAILABLE`, `FRESH`, 알 수 없는 슬롯 0, stale 패키지 0일 때만 참입니다. 가림막은 `PublicationStatus.DEFERRED` 결과도 받습니다. 홈이나 Curbox로 갈 때의 관측이 바로 `DEFERRED`이기 때문입니다.

**규칙** (순수 로직은 `BlockOverlayCoordinator`, Android 창은 `BlockOverlayWindowManager`):

| 상황 | 가림막 |
| :--- | :--- |
| 앱이 거부됨 | 즉시 덮음. 이미 덮여 있으면 영역만 갱신 |
| 덮인 앱 자신이 허용됨 | 즉시 걷음 |
| 덮인 앱의 창이 신뢰할 수 있는 창 목록에 없음 (홈, 다른 앱, Curbox 화면 등) | `LIFT_GRACE_MS`(500ms) 동안 계속 없을 때만 걷음. 그 안에 앱이 다시 판정되면 취소 |
| 덮인 동안 화면이 아무 신호도 보내지 않음 | `REREAD_MS`(1초)마다 화면을 다시 읽음. 앱이 없으면 위 규칙대로 걷음 |
| 창 읽기가 신뢰할 수 없음, 앱 창이 목록에 남아 있음 (키보드나 알림창이 active root일 때 등) | 덮인 채 유지. 시작된 걷기 대기는 취소 |
| 규칙 변경 (창을 읽지 않음) | 걷기 대기를 시작하지도 취소하지도 않음 |
| 화면 꺼짐, `KEYGUARD` | 즉시 걷음. 잠금 해제 후 재평가가 거부하면 다시 덮음 |
| 분할 화면 | 거부된 앱마다 그 앱 창의 영역만 덮음. 허용된 앱은 덮지 않음. 영역을 읽지 못하면 전체 화면 |
| 거부된 앱이 PiP로 떠 있음 | 거부 판정마다 그 PiP 창을 닫음. Home으로는 닫히지 않고, 그 위의 가림막이 보호자 화면의 키보드 focus를 빼앗기 때문. 닫기를 거절하는 앱이나 기기에서는 가림막이 focus를 계속 잡아 보호자 화면에 입력할 수 없음. Android 13의 Chrome에서만 닫히는 것을 확인함 |
| 서비스 종료 (`onDestroy`) | 모든 가림막을 동기적으로 제거. 새 서비스 연결은 새 `AppRuleBlocker`로 시작하므로 옛 가림막을 이어받지 않음 |

**늦은 거부 판정**: 결정 worker의 거부 판정이 main에 도착했을 때, main이 이미 그 앱이 화면을 떠난 것을 봤다면 그 거부는 버립니다(`dropDeniedVerdictsForGonePackages`). 창 읽기가 신뢰할 수 있고 잠금 상태가 아니며 앱이 창 목록, active root, 마지막 실제 이벤트 어디에도 없을 때만 버리고, 증거가 부재를 증명하지 못하면 거부를 그대로 적용합니다. 규칙 변경의 거부는 창을 읽지 않고 마지막 실제 이벤트의 앱을 판정한 것이므로, 창 목록에 있는 다른 앱이 active root이고 목록에 그 앱이 없으면 마지막 실제 이벤트가 그 앱이어도 버립니다. 닫히는 앱의 이벤트가 늦게 올 수 있기 때문입니다. 그래서 사용자가 떠난 뒤 늦게 온 결과가 새 앱을 덮거나 Home을 보내거나 보호자 화면을 열지 않습니다.

**revision과 현재 화면 확인**: runtime revision이 오르는 모든 발행(`applyAndSubmitRuntimePublication`)은 현재 화면 확인(`REFRESH`)도 함께 post합니다. revision만 올리던 보호자 refresh 같은 경로도 앞에 있는 거부 대상 앱을 다음 이벤트나 분 단위 재확인까지 기다리지 않고 다시 판정합니다. 다시 읽은 화면은 가림막의 걷기 대기에도 바로 반영합니다(`onScreenRead`). 홈만 보이면 판정할 앱이 없어 worker 결과가 오지 않기 때문입니다. 창 목록에 없어도 앞에 보인다고 판정된 앱은 떠난 것으로 보지 않습니다.

**짧은 창 처리**: 콜드 스타트 중 `com.google.android.gms` 같은 다른 패키지의 창이 잠깐 전면으로 관측될 수 있습니다. 그 관측의 허용 판정은 덮인 앱에 대한 것이 아니므로 가림막을 걷지 않고, 걷기 유예만 시작합니다. 유예 안에 거부된 앱이 다시 관측되면 가림막은 한 번도 사라지지 않습니다.

**키**: 가림막은 입력 focus를 가집니다. 그렇지 않으면 Back이 거부된 앱에 전달됩니다. Back은 삼키고 볼륨 키는 시스템에 맡깁니다(focus가 가림막에 있으므로 앱에는 전달되지 않고 볼륨은 시스템이 조절). `FLAG_NOT_TOUCH_MODAL`로 가림막 밖의 터치는 분할 화면의 다른 앱이 받습니다.

**오류 격리**: 창 추가, 갱신, 제거 실패는 `CrashLogger.logNonFatalError`로 기록하고 삼킵니다. 실패한 덮기는 다음 거부 판정이 다시 시도합니다.

**승인 뒤 복귀**: 보호자가 추가 시간이나 제한 건너뛰기를 승인하면 보호자 화면이 원래 앱을 다시 실행합니다(거부 때 앱을 Home으로 보냈으므로 새로 실행해야 합니다). 보호자 화면은 서비스가 최신 설정과 일치하는 runtime(`classifyGuardianOutcome`이 MATCH를 돌려줄 때)으로 대상 앱을 평가해 허용이라고 답한 뒤에만 앱을 실행합니다(그 뒤 보호자 화면이 정책 지문도 다시 확인합니다). 그래서 다시 실행된 앱의 관측은 새 runtime 판정을 받습니다. 이전 runtime revision의 거부 판정은 `isCurrentWorkerOutcome`이 버립니다. 허용이면 덮을 가림막이 없거나 같은 관측에서 걷히므로 앱은 가려지지 않습니다. 다른 앱 규칙이 아직 거부하면 확인 단계가 `REMAINING`을 돌려주고 앱은 실행되지 않습니다. 보호자 화면이 남은 거부 사유로 갱신됩니다. 그 앱이 다른 경로로 전면에 오면 같은 관측의 거부 판정이 다시 덮습니다. 보호자 추가시간(직접, 누적)과 제한 건너뛰기는 같은 확인 경로를 지나므로 같은 방식으로 복귀합니다.
