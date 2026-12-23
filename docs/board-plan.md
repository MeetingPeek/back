# 대화형 보드 정리

## POST /api/meetings/{meetingId}/board-plan

워크스페이스 활성 멤버가 양의 정수 `meetingId`와 `Authorization: Bearer <accessToken>`을 사용한다.
서버는 회의 기록과 보드를 읽고 트랜잭션을 닫은 뒤 AI에 요청한다. 초안을 저장하거나 WebSocket으로 전송하지 않는다.
성공과 오류 응답 모두 `Cache-Control: no-store`를 적용한다.

## 요청

본문을 생략하거나 `{}`를 보낼 수 있다. 본문이 있으면 `application/json` 객체를 보낸다.

| 선택 필드 | 형식 | 기본값 |
| --- | --- | --- |
| `instruction` | 최대 500자 문자열. null도 허용 | `""` |
| `currentDrafts` | 현재 초안 배열, 최대 12개 | `[]` |
| `currentArrows` | 초안 간 화살표 배열, 최대 12개 | `[]` |
| `hasRecentCommit` | 직전 반영을 되돌릴 수 있는지 나타내는 불리언 | `false` |

```json
{
  "instruction": "두 메모를 연결해줘",
  "currentDrafts": [
    {"draftId": "d1", "type": "memo", "text": "결정 사항", "keepPosition": true},
    {"draftId": "d2", "type": "memo", "text": "할 일", "keepPosition": false}
  ]
}
```

## 성공 응답 (200)

회의 기록과 초안이 모두 비어 있고 `hasRecentCommit`이 `false`이면 AI 호출 없이 다음 응답을 반환한다.

```json
{
  "action": "CLARIFY",
  "reply": "아직 보드에 정리할 회의 기록이 없어요. 대화나 보드 기록이 쌓인 뒤 다시 요청해 주세요.",
  "untilSeq": 0,
  "limited": false,
  "layout": "horizontal",
  "placement": {"mode": "empty", "targetElementId": null, "side": "right", "dx": 0, "dy": 0},
  "drafts": [],
  "arrows": [],
  "sources": []
}
```

그 외에는 요청 필드에 서버가 조회한 `meetingId`, `meetingTitle`, `events`, `members`, `canvasSnapshot`을 합쳐
`POST /internal/ai/board-plan`으로 보내고 응답 JSON을 그대로 반환한다.
클라이언트는 `action`에 따라 초안 갱신(`UPDATE_DRAFT`), 승인(`APPROVE`), 취소(`CANCEL`),
직전 반영 되돌리기(`UNDO_LAST_COMMIT`), 안내만 표시(`CLARIFY`)를 처리한다.

## 오류

| HTTP | code |
| --- | --- |
| 400 | `INVALID_REQUEST` |
| 401 | `UNAUTHORIZED` |
| 403 | `FORBIDDEN` |
| 404 | `NOT_FOUND` |
| 502 | `AI_UNAVAILABLE` |
| 504 | `AI_TIMEOUT` |
