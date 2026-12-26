# 보호는 Device Owner에 기대지 않는다

Curbox의 보호는 접근성 서비스, 가림막, 일반 Device Admin으로 만든다. Device Owner와 Lock Task가 더 강하지만, 등록이나 해제가 잘못되면 공장 초기화가 마지막 복구 수단이 될 수 있다. 개인용 태블릿에서 그 위험은 제한이 뚫리는 것보다 크다.

## Consequences

- 안전 모드, 강제 중지, 제조사의 시스템 화면은 막는다고 약속하지 않는다. 이 길을 막지 못하는 것은 버그가 아니다.
- 서비스 보호 화면에는 Shizuku로 Device Owner를 등록하는 고급 버튼이 있다. 위험을 알고 고르는 사람을 위한 것이다. 다른 기능은 Device Owner라고 가정하지 않는다.
