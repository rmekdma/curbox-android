---
name: formal-todo-login
description: Todo 자동 로그인(RecoveringTodoApi)을 화면, 감시, 당일 지급, 자동 정산이 함께 쓸 때, 로그인이 멀쩡한데 수동 로그인을 요구하지 않는지, 로그인을 겹쳐 하지 않는지, 늦은 로그인 결과가 새 로그인을 덮지 않는지 TLA+로 model check한다. RecoveringTodoApi의 lookup과 recover, StoredLearning의 authClaim, authClaimUntil, authFailure, authRetryAfter, authGeneration, LearningScreen의 signIn과 signOut을 바꾸거나, Todo를 조회하는 곳(TodoAwardRepository 등)을 더할 때 쓴다.
---

# formal-todo-login

Kotlin 코드를 돌리지 않는 model check다. 코드의 동작은 `LearningAutomaticLoginTest`가 지킨다.

## 실행

repo root에서 한 명령이다. 실행기는 `formal-app-rule-ready`의 것을 함께 쓴다.

```
TLA_SPEC_DIR=.claude/skills/formal-todo-login python .claude/skills/formal-app-rule-ready/run_checks.py
```

- 모든 row를 돈다(13 row, 약 2분 30초). `AutomaticLogin`의 13 row, 나머지 0 row다. 고치는 동안은 label을 인자로 준다. `fixed`와 `fixed-three`만 오래 걸리고 다른 row는 몇 초다.
- 마지막 줄이 `ALL ROWS MATCH`이고 exit code가 0이면 통과다. 기대가 `violated`인 row는 TLC가 반례를 찾아야 통과다.
- Java와 TLC jar의 자리는 `TLA_JAVA`, `TLA_JAR`로 준다. jar는 tla2tools v1.7.4이고 SHA-256은 `936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88`이다.
- 반례는 `results/AutomaticLogin-<label>.txt`에 있다. pstack의 `/statechart` skill로 읽는다.

## sync commit

| spec | sync commit | 덮는 코드 |
| --- | --- | --- |
| `AutomaticLogin.tla` | `f799ed7a` | `RecoveringTodoApi.kt` 전체, `LearningStore.kt`의 `StoredLearning` auth field, `LearningScreen.kt`의 `signIn`과 `signOut`이 store를 바꾸는 부분 |

model이 새 코드를 그대로 그리는지 확인한 뒤에만 sync commit을 옮긴다. 통과했다는 이유로 옮기지 않는다.

## property

| property | 쉬운 문장 | 깨지면 생기는 피해 | 깨뜨려 본 row |
| --- | --- | --- | --- |
| `NoFalseManualLogin` | Todo가 자동 로그인이나 다시 시도한 조회를 거부했거나 session이 바뀐 때만 수동 로그인을 요구한다([사양](../../../docs/spec/todo-plugin.md)). | 로그인은 멀쩡한데 감시, 지급, 정산이 수동 로그인까지 멈춘다. | `before-fix` |
| `OneLoginAtATime` | 유효한 claim이 있는 동안 자동 로그인은 하나만 돈다. | 여러 조회가 Todo에 로그인을 겹쳐 보낸다. | `break-wait` |
| `NewestLoginStays` | 늦게 온 로그인 결과가 새 로그인을 덮지 않는다. | 죽은 token이 남아 다음 조회가 거부된다. | `break-write` |

`before-fix`는 고치기 전 `recover`다. claim(90초)이 로그인 도중 만료되고 다른 쪽이 먼저 로그인을 시작하면, 늦은 쪽이 수동 로그인을 요구했다. 13단계 반례다.
`reach-*`는 로그인을 나눠 쓰는 길과 늦은 쪽이 성공하는 길에 model이 실제로 닿는지 본다.

## 알려진 차이: `finding-shared`

`ManualLoginIsShared`는 약속보다 센 문장이다. 수동 로그인을 요구한 조회가 있으면 저장소도 거부를 기록했다는 뜻이다. 지금 코드는 이것을 지키지 않는다(17단계).

1. 화면이 자동 로그인한 token을 Todo가 곧바로 거부한다.
2. 감시가 새 claim으로 로그인을 시작한다.
3. 화면은 수동 로그인을 요구하고 저장소에 거부를 적는다.
4. 감시의 로그인이 성공하고 거부 기록을 지운다.

새 token이 몇 초 안에 다시 거부되어야 하고, 다시 시도한 조회의 거부는 사양대로 수동 로그인을 요구하므로 고치지 않았다. 이 row가 성립하게 바뀌면 기대를 `holds`로 바꾼다.

## 범위와 가정

- 코드에서 동시에 조회할 수 있는 쪽은 다섯이다: 화면, 감시, 당일 지급의 미리 읽기와 직접 읽기, 자동 정산. 모두 `RecoveringTodoApi` 하나의 규칙을 따르므로 model은 누구인지 구별하지 않는다. 다섯을 모두 돌리지는 않았다.
- 조회 둘: token 4개, 수동 로그인 1번. 한 쪽은 조회를 몇 번이든 되풀이한다.
- 조회 셋(`*-three`): token 2개, 수동 로그인 없음. 앞의 두 property만 본다. `NewestLoginStays`는 늦은 로그인이 깨뜨리려면 token이 3개 필요해서 이 범위에서는 의미가 없다.
- 상시 row가 아닌 한 번의 실행: 조회 셋, token 3개, 수동 로그인 1번에서 세 property가 모두 성립했다(2026-12-26, 상태 2,023만 개, 8분 41초). `Actors`를 model value로 두고 `SYMMETRY Permutations(Actors)`를 썼다.
- `authTransaction` 하나가 한 step이다. session 쓰기는 마지막 transaction 안에 있어 함께 그린다. 조회와 `signIn`은 따로 떨어진 step이고, claim 만료, 대기 시간 끝, token 만료는 아무 때나 일어난다.
- 안전 성질만 본다. `Step.Wait`에서 영원히 기다리지 않는지는 보지 않는다.
- 보지 않는 것: 네트워크와 서버 오류로 끝난 조회, 저장된 암호가 없는 session, 조회 취소, `InitialMonitor`가 실패를 저장하고 재시도하는 방식.
- 로그아웃은 수동 로그인처럼 `sessionRef`가 바뀌는 일로만 그린다.
- Todo가 새 로그인 때 옛 token을 끊는지는 모른다. 끊는다면 늦은 쪽의 로그인이 먼저 저장된 token을 죽일 수 있고, 그때 다시 시도한 조회가 거부되어 수동 로그인을 요구한다.

## 결과 읽기

- `fixed`가 violated면 반례의 action 이름과 같은 주석이 가리키는 코드로 단계마다 확인한다. 코드에서 모두 일어날 수 있으면 bug다. 일어날 수 없는 단계가 있으면 model을 고친다.
- property를 약하게 바꿔 통과시키지 않는다. 약속이 바뀌었으면 사양의 근거를 적는다.
- transaction을 바꾸면 그 action을 먼저 바꾸고, 새 guard를 빼는 row가 violated인지 본다.
