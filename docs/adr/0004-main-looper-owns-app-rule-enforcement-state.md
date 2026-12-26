# 앱 규칙 집행 상태는 main looper 하나가 소유한다

앱 규칙 집행 상태는 main looper만 읽고 쓴다. 결정 worker와 IO는 값을 main에 post할 뿐이고, 어느 쪽도 다른 쪽을 기다리지 않는다. 오래된 결과는 main이 효과를 실행하는 그 작업 안에서 버린다. 그래서 확인과 실행 사이에 다른 thread가 끼어들 수 없다. main을 고른 것은 event, receiver, 알람, 가림막, `onDestroy`가 이미 main에서 돌기 때문이다.

## Considered Options

- **여러 thread가 lock과 permit으로 상태를 나눠 쓴다.** 이렇게 했다가 그만뒀다. lock 순서가 뒤집혀 main이 멈출 수 있었고, 현재성을 확인한 뒤 효과를 실행하기 전에 틈이 있었다. 고칠 때마다 사람이 lock 규칙을 기억해야 했다.
- **전용 직렬 thread를 둔다.** 교착은 없지만 main에서 오는 모든 입력에 thread 이동이 하나씩 는다.

## Consequences

- AlarmManager, broadcast, 알림 같은 Binder 호출이 main에서 돈다. 규칙 평가와 session 쓰기는 worker에 남겨 main을 가볍게 둔다.
- 남은 짧은 lock은 `AppRuleOwnershipRatchetTest`가 이유와 함께 세고, 새 lock은 실패시킨다. main 밖 접근은 debug에서만 예외를 던진다. release에서 서비스를 죽이면 안 되기 때문이다. 예외는 위에서 삼키므로 기기 실행은 `AppRuleOwner` 경고 로그가 0건인지로 판정한다.
