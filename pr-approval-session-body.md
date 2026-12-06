## 무엇이 문제였나 (변경 전 main `2d3799f` 코드 사실)

`LocalAgentServer.selectedTool(name, args, valid, completion)`은 턴이 넘긴 `valid`(= `DshRelay`의 `{ allowed() && owner() }`)를 `submitTool`의 `ownerAllowed`로 그대로 넘겨 **업무 자체의 권한**으로 사용했습니다. 그 `owner()`는 턴의 `toolPermission`입니다.

- 안경 음성 질문: `BridgeService` L3738대 `toolPermission = { !acceptedVoiceRoute.get() && token == nativeChatGeneration && current() && remainingForSpeech(...) > 0 }` — wake 세대, 캡처 중인 기록, `LinkPhase.FULL`, 마지막 발화 **60초** 창, `nativeActive`.
- 폰 질문: `MobileAgent` `toolPermission = { session == generation && running }`.

그래서 사용자가 이미 승인했거나 실행 중인 호출도 그 턴이 끝나면 다음 세 경로로 죽었습니다.

1. `expire()`: `!task.ownerAllowed() || age >= taskMs || (phase == "awaiting_approval" && age >= reviewMs)` → `end(task, "요청 시간 만료 또는 취소")`.
2. `executeTask()`의 `allowed`: `!task.cancelled && task.ownerAllowed() && age < taskMs` — 도구 executor에 넘기는 권한이자 `finish()`의 판정.
3. `selectedTool`이 반환한 취소 클로저: `cancelled.set(true)` + `end(task, "선택 모델 업무 중지")`. 이 클로저는 `DirectModelInference.runTask`의 `finally { if (latch.count != 0L) cancel() }`에서 **턴이 결과를 못 받으면** 호출됩니다(세션 만료·새 wake·HUD yield·폰 질문 종료 포함).

`end()`는 실행 중이던 작업을 "결과 미확인 · 재조회하세요 · 재실행 금지"로 남기므로, 이미 승인된 변경이 실제로는 진행됐는데도 AI 작업 기록에는 영구히 결과 미확인으로 남았습니다. `review()`가 먼저 `expire(task)`를 부르기 때문에, 승인 카드가 떠 있는 사이 턴이 끝나면 사용자가 승인을 눌러도 "이미 처리되었거나 만료된 요청입니다"가 됐습니다.

## 경계 (신규 순수 `SelectedWorkAuthority`)

턴의 게이트는 **턴이 답을 받을 수 있는지**의 권한이고, 업무의 권한이 아닙니다. 그래서 턴은 호출이 아직 제안(`awaiting_approval`)일 때만 권합니다.

- `proposedByTurn(phase)` — 리뷰 답 전에만 참.
- `withdrawnWithTurn(phase, ownerHolds)` — 제안이고 턴이 없으면 철회(실행 안 함).
- `keepsRunning(phase, ownerHolds, stopped, ageMs, taskMs)` — 자기 중지·자기 마감은 항상, 턴은 제안일 때만.

적용점: `expire()`, `executeTask()`의 executor 권한/`finish()`, 반환 클로저(제안만 철회), `review()`·`reviews`·`taskJSON`의 phase 상수.

승인 뒤(또는 발화 자체의 좁은 승인)에는 **그 작업의 중지**(AI 탭 실행 취소 `cancelReviewExecution`, `/v1/tasks/{id}/cancel`)·`taskMs` 120초·`cancelDeviceBound`(링크 의존)·`stop()`/`cancelOutstanding`만 끝냅니다.

유지한 계약: 미승인 리뷰 대기 작업은 턴이 끝나면 실행되지 않음(기존 가드), `end()`의 안전 취소, `TaskReceiptBook`·`ToolTaskIdentity`, 제출 시 `check(ownerAllowed())`("업무 요청 취소").

## 검증

- 독립 JVM(kotlinc 2.0.21 / JDK 17 / JUnit 4.13.2, `work/approval-session-20261206/harness`): `SelectedWorkAuthorityTest` **8/8**.
- 검출력(`.../probe`, 같은 테스트 파일 + 변경 전 규칙 객체): **5건 실패**, 가드 3건 통과.
- 시나리오 대조: 승인된 호출 + 턴 종료 = 변경 전 `결과 미확인` → 변경 후 `COMPLETED`; 미승인 제안 + 턴 종료 = 양쪽 `취소·미실행`.

## 미검증

실기 — 안경 wake 종료 뒤 승인된 내비 시작·리뷰 승인 쓰기가 완주하는지, AI 작업 기록 문구, 음성 세션 유지 중 동작 회귀. JVM만.
