# 피크 하이브리드 입력 라우터

## POST /api/meetings/{meetingId}/peek-route

로컬에서 분류하기 어려운 입력을 AI로 분류한다. `meetingId`는 양의 정수이며
`Authorization: Bearer <accessToken>`과 워크스페이스 활성 멤버 권한이 필요하다.
회의 이벤트를 조회하지 않는다. 성공과 오류 응답 모두 `Cache-Control: no-store`를 적용한다.

## 요청 (application/json)

```json
{
  "text": "30초 회의록을 캔버스에 이해하기 쉽게 보여줄 수 있어?",
  "hasDrafts": false,
  "hasRecentCommit": false,
  "view": "ask"
}
```

| 필드 | 형식 | 생략 시 |
| --- | --- | --- |
| `text` | 앞뒤 공백을 제거한 뒤 1~500자인 문자열 | 필수 |
| `hasDrafts` | 현재 초안이 있는지 나타내는 불리언 | `false` |
| `hasRecentCommit` | 직전 반영을 되돌릴 수 있는지 나타내는 불리언 | `false` |
| `view` | 현재 화면을 나타내는 최대 32자 문자열 | `"home"` |

명시적인 `null`은 허용하지 않는다. 위 네 필드만 `POST /internal/ai/peek-route`로 전송한다.
AI 서버는 모델 호출을 최대 5초로 제한한다.

## 성공 응답 (200)

```json
{"target":"board-plan"}
```

`target`은 `board-plan`, `catch-up`, `decisions`, `minutes`, `lost-ideas`, `ask` 중 하나다.

## 오류

| HTTP | code |
| --- | --- |
| 400 | `INVALID_REQUEST` |
| 401 | `UNAUTHORIZED` |
| 403 | `FORBIDDEN` |
| 404 | `NOT_FOUND` |
| 502 | `AI_UNAVAILABLE` |
| 504 | `AI_TIMEOUT` |

분류에 실패하면 클라이언트는 기존 로컬 규칙으로 처리한다.
