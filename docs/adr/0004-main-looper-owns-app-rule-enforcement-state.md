# 앱 규칙 집행 상태는 main looper 하나가 소유한다

앱 규칙 집행(`AppRuleBlocker`)은 여러 thread가 lock 여러 개(`runtimeLock`, `wakeSchedulerLock`, `decisionWorkerLock`, `refreshMutex`, 보호자 coordinator lock)와 permit/drain 회계로 같은 상태를 나눠 썼다. 그 결과 lock 순서 역전으로 main이 멈출 수 있는 경로, 현재성 확인과 효과 실행 사이의 틈, lock 안 Binder 호출이 생겼고, 고칠 때마다 규칙을 사람이 기억해야 했다. 이제 집행 상태는 main looper 하나만 읽고 쓴다. 다른 thread(결정 worker, IO 계산)는 값 message를 main에 post할 뿐 상태를 만지지 않는다. main은 Room, 파일, `runBlocking`, lock을 기다리지 않고, 다른 thread는 main의 작업 완료를 기다리지 않는다. 오래된 결과는 main이 효과를 실행하는 같은 작업 안에서 현재성(연결, worker, revision, recheck 세대)을 확인해 버리므로, 확인과 실행 사이에 다른 thread가 끼어들 수 없다. 예외는 결정 worker 생성 때 잡는 휴식 주기 저장소의 lock 하나다. 이 lock은 작은 파일 쓰기만 감싸고 다른 lock을 잡지 않으므로 교착을 만들 수 없다. 이 규칙은 핵심 파일에서 `synchronized`, `runBlocking`, `Mutex`, 대기 호출을 금지하는 소스 스캔 테스트와, 상태 접근 지점의 debug 전용 main thread 확인으로 고정한다(목표 구조. 전환 중에는 로그로 시작한다). main에 올리는 작업은 모두 실패를 격리하는 한 helper를 지나므로, 처리 하나가 실패해도 접근성 서비스는 죽지 않는다. 목표 구조에서 현재성 확인은 효과 실행이 지나는 한 곳에 둔다.

main을 고른 이유는 이벤트 캡처, receiver, wake 발화, 차단 가림막이 이미 main에서 돌고, `onDestroy`와 재연결의 동기 정리(가림막 제거)가 main에서 오기 때문이다(재연결 정리는 2026-12-16 정정 참고). 전용 직렬 thread를 두는 안도 교착 없이 성립하지만 모든 main 입력에 thread 이동이 하나씩 늘어난다. 규칙 평가와 세션 원장 쓰기는 지금처럼 결정 worker(IO)에 남으므로 main에 무거운 일이 오지 않는다. 비용은 AlarmManager, broadcast, 알림 같은 Binder 호출이 main에서 실행된다는 점이다.

첫 설정 읽기는 setup에서 기다리지 않는다. 앱 규칙은 첫 설정을 적용하는 순간에만 ready가 되고, 그 전 입력은 지금처럼 버린다. ready가 되는 순간 사용 시간 기록을 결정 worker로 넘기고 현재 화면을 한 번 다시 판정하므로, 거부된 앱이 열린 채 남지 않는다. 설정 읽기가 실패하면 ready가 되지 않고 기존 사용 시간 기록 경로가 계속 동작한다.

## 2026-12-06 추가: 설정 값의 순서

설정 값이 owner에 닿는 길은 하나다. 설정 DataStore collector가 값을 도착 순서대로 post하고, owner(main)는 마지막 값을 적용하면서 runtime revision을 main에서 직접 올린다. IO에서 revision을 미리 예약하지 않고, 낡은 revision이라고 거부하는 `<=` 비교도 두지 않는다. 다른 입력은 값을 싣지 않는 trigger만 post한다: refresh broadcast(package 범위를 다시 읽은 뒤), 보호자 refresh, 사용 시간 초기화. trigger도 owner에서 revision을 올리고 적용된 설정은 그대로 둔 채, collector 값과 같은 publication 단계(runtime 발행, 보호자 평가, 해제 확인, 정산 alarm, 보이는 앱 확인, 실시간 알림)를 돈다. revision을 올려야 진행 중인 보호자 결과가 무효가 되고 사용 시간 초기화가 새 평가를 받는다.

보호자 gate는 비교만 한다. gate가 IO에서 읽은 설정이 적용된 설정과 다르면 trigger도 FAILED도 보내지 않고 collector의 다음 값을 기다린다. 끝나는 시점은 기존 10초 확인 timeout이다. 현재성(revision, generation, evaluation window)이 맞지 않는 결과는 trigger를 post한다. 전송 시점의 비교가 어긋나도 FAILED가 아니라 trigger다. 그래서 보호자 확인은 refresh가 순서 경쟁에서 졌다는 이유만으로 FAILED가 되지 않는다(trigger 규칙은 2026-12-16 정정 참고). timeout은 fail-closed로 본다. 대상 앱은 ALLOWED 뒤에만 열린다(화면 흐름에서 추론했고 test로 확인하지 않았다).

서비스 process는 오래 사는 collector 하나를 두고, 읽기 실패(`IOException`, `PluginMigrationException`)는 상한이 있는 backoff로 재시도하며 `CrashLogger.logNonFatal`로 남긴다. 같은 실패가 이어지면 한 번만 남긴다. `CancellationException`은 다시 던진다.

ready는 collector의 첫 emission에서만 만든다. 별도의 초기 읽기는 없다(2026-12-16 SC2). `compactAppRuleOverrides()`는 collector가 시작되기 전에 한 번 돌고(`AppRuleSettingsInput.prepare()`), 재시도 때는 다시 돌지 않는다. 그래서 첫 값은 compaction이 끝나기를 기다리고, compaction이 실패하면 기록만 하고 collector는 그대로 시작해 ready를 막지 않는다. ready 전후 모두 collector만 값을 준다. collector는 첫 값을 `refreshMutex` 안에서 post하지만, 이 lock은 `AppRuleBlocker` 객체마다 따로 있고 객체는 setup을 한 번만 받는다(2026-12-10 single-use). 그래서 새 연결의 첫 값이 옛 연결의 lock 보유자를 기다리는 일은 없다. 2026-12-08 기기 실험에서 본 이 지연은 같은 객체를 다시 setup한 test에서만 생겼다. 같은 연결 안의 다른 lock 보유자는 ready 뒤에만 lock을 잡으므로 첫 값보다 앞서지 않는다.

설정 파일 parse 실패는 기본값 `Settings()`로 대체하지 않는다. serializer가 예외를 던지고, owner는 같은 process 안에서 마지막으로 적용한 설정을 유지하며, collector는 위 규칙대로 재시도한다. 서비스가 다시 시작되면 유지할 값이 없으므로, 파일이 고쳐질 때까지 앱 규칙은 아무것도 집행하지 않는다. 손상된 파일의 복구, 그리고 설정 쓰기, UI process, 서비스 process의 다른 설정 reader(차단기, tracker)가 이 예외를 어떻게 다룰지는 따로 정한다. 서비스 process의 reader가 예외를 놓치면 서비스가 죽을 수 있으므로, serializer를 바꾸기 전에 그것부터 막는다. 현재 코드는 parse 실패를 빈 규칙으로 읽어 아무것도 막지 않는다(fail-open). 이 결정이 그것을 바꾼다. 첫 값이 오기 전에는 지금처럼 앱 규칙이 아무것도 집행하지 않는다(`AppBlockerService`가 `isReady`로 `doAppRuleCheck`를 막는다). 이 구간은 첫 설정 값 전의 의도된 동작이다.

근거: 저장소 밖 작업 노트의 TLA+ model `SettingsOwner`, `GuardianOwnerA`(한 연결, model 검증만이며 Kotlin 코드를 증명하지 않는다). 전제는 collector가 새 값 뒤에 낡은 값을 주지 않고 활성인 동안 결국 최신 값을 준다는 것이며, androidx source에서 추론했을 뿐 문서로 약속된 것이 아니다. 남는 위험은 gate 읽기와 ALLOWED 전송 사이에 저장소가 바뀔 수 있는 틈(process 사이 읽기로는 닫을 수 없다)과, gate가 package 범위를 비교하지 않는 점이다.

## 2026-12-16 정정: 재연결과 보호자 gate

- 재연결 정리는 없다. `AppRuleBlocker`는 한 연결만 맡는다(`setup`은 객체마다 한 번, `onDestroy` 뒤에는 거부한다). 서비스 연결이 새로 생기면 서비스 객체가 새 `AppRuleBlocker`와 새 가림막을 만들고, 옛 객체는 `onDestroy`에서 가림막을 제거한다. 위 "재연결의 동기 정리"는 `onDestroy`의 정리를 뜻한다.
- gate가 쓸 수 없는 결과는 이유별로 끝난다. gate, permit, 전송 직전이 같은 분류(`classifyGuardianOutcomeLocked`)를 쓰고, 전송 시점에 어긋나도 마찬가지다. trigger를 post하는 것은 worker가 교체된 경우와 평가 window가 만료된 경우뿐이다(`refreshAfterUnusableGuardianOutcome`과 전송 뒤 `finally`). 확인이 이미 현재가 아닌 경우는 끝낼 확인이 없다. 결과의 runtime revision이 최신보다 낡은 경우(SUPERSEDED)는 새 revision의 publication이 이미 자기 평가를 보냈기 때문에 조용히 끝난다. 설정이 적용된 설정과 다른 경우(SETTINGS_DIFFER)는 collector의 다음 값을 기다리며 조용히 끝난다. 둘 다 확인 timeout이 아직 걸려 있다. 일치(MATCH)한 뒤의 실패와 예외는 FAILED다. 위 gate 문단의 "맞지 않는 결과는 trigger를 post한다"와 "전송 시점의 비교가 어긋나도 trigger다"는 이 규칙으로 대체한다.
