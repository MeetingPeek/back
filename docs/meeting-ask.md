# 회의 질문 답변과 요소 변경 이유 추적

## POST /api/meetings/{meetingId}/ask

워크스페이스 활성 멤버가 `Authorization: Bearer <accessToken>`과 JSON 본문을 보낸다.
질문과 답변은 저장하거나 소켓으로 방송하지 않는다. 응답에 `Cache-Control: no-store`를 적용한다.

| 용도 | JSON 요청 예시 |
| --- | --- |
| 일반 질문 | `{"question":"카카오 로그인은 왜 빠졌어?","elementId":null}` |
| 요소 변경 이유 | `{"elementId":7}` 또는 `{"elementId":7,"question":"왜 옮겼어?"}` |

- `meetingId`와 지정한 `elementId`는 양의 정수다.
- `question`은 최대 500자다. `elementId`가 없거나 null이면 공백 외 문자가 필요하다.
  요소를 지정하면 질문을 생략하거나 null 또는 빈 문자열로 보내도 된다. 이때 AI에는 빈 문자열을 보낸다.

## 성공 응답 (200)

```json
{
  "answer": "일정이 빠듯해서 이번에는 구글 로그인만 쓰기로 했어요.",
  "status": "ANSWERED",
  "untilSeq": 232,
  "limited": false,
  "sources": [
    {"seq":14,"messageId":102,"kind":"CHAT","time":"14:21","actor":"박지호","label":"박지호: 일정이 빠듯해서 카카오 로그인은 이번에 빼죠."}
  ]
}
```

| status | 의미 | sources |
| --- | --- | --- |
| ANSWERED | 기록에 근거한 답변 | 시간순 근거 1~5개 |
| HISTORY_ONLY | 이유를 설명한 대화가 없어 변경 이력만 제공 | 요소 변경 1~6개 |
| NOT_FOUND | 관련 근거가 없거나 존재하지 않는 요소 | 빈 배열 |
| EMPTY | 이벤트가 없어 AI 호출 생략 | 빈 배열 |

빈 회의는 `{"answer":"아직 기록된 대화나 보드 변경이 없어요.","status":"EMPTY","untilSeq":0,"limited":false,"sources":[]}`를 반환한다.
그 외에는 회의 요약과 같은 시점에 조회한 `meetingId`, `meetingTitle`, `events`, `members`,
`canvasSnapshot`에 `question`, `elementId`를 추가해 `POST /internal/ai/ask`로 보내고 응답을 그대로 전달한다.

## 오류

- 400 `INVALID_REQUEST` — 경로, JSON 또는 입력값 오류
- 401 `UNAUTHORIZED` — 인증 실패
- 403 `FORBIDDEN` — 워크스페이스 활성 멤버가 아님
- 404 `NOT_FOUND` — 회의 없음
- 502 `AI_UNAVAILABLE` — AI 서비스 장애
- 504 `AI_TIMEOUT` — AI 응답 시간 초과
