# 캐치업 요약 (F-020)

모든 요청에 `Authorization: Bearer <accessToken>`이 필요하다. 회의 API의 기준 경로는
`/api/meetings/{meetingId}`다. 인증 실패는 401 UNAUTHORIZED, 워크스페이스 활성 멤버가
아니면 403 FORBIDDEN, 회의가 없으면 404 NOT_FOUND, 잘못된 입력은 400 INVALID_REQUEST다.

## 읽음 위치

| 메서드와 경로 | JSON 요청 | 성공 응답 |
| --- | --- | --- |
| GET /last-read | 없음 | 200 `{"seq":42}` |
| PUT /last-read | `{"seq":90}` | 204 본문 없음 |
| GET /read-state | 없음 | 200 아래 상태 |
| PUT /read-state | `{"lastReadSeq":6}` | 200 갱신 후 상태 |

```json
{"lastReadSeq":6,"latestSeq":14,"unreadCount":8,"unreadChatCount":3,"unreadCanvasCount":5}
```

두 경로는 같은 사용자별 회의 읽음 위치를 공유한다. 기록이 없으면 0이다.
PUT은 해당 회의에 존재하는 1 이상의 이벤트 순번만 받는다. 같거나 작은 유효 순번은 무시한다.
`latestSeq`는 회의의 최대 순번이며 이벤트가 없으면 0이다.
읽음 위치 이후 본인이 작성한 이벤트를 제외하고 CHAT과 나머지 캔버스 이벤트를 센다.
`GET /api/chatroom/{roomId}/meeting`과 `GET /api/chatrooms/{roomId}/meetings`의
각 회의 및 회의 상세 응답에도 같은 `unreadCount`를 포함한다.

## POST /catch-up

JSON 본문은 생략하거나 `{}`로 보낼 수 있다. 응답은 `text/event-stream`이다.
입장 시 GET /last-read로 읽은 42를 보관했다면 PUT 이후에도 `{"afterSeq":42}`로 요청한다.
요약 자체는 읽음 위치를 변경하지 않는다.

- `afterSeq`가 있으면 mode와 저장값보다 우선한다. 0 이상의 순번을 제외한 이후 이벤트를 본인 작성분까지 모두 전달한다. 0이면 처음부터다.
- `afterSeq`가 없거나 null이면 `mode`는 기본 UNREAD(저장된 순번 이후) 또는 ALL(처음부터)이다. 범위 내 최신 1,000건을 오름차순으로 보낸다. UNREAD에서 본인 이벤트만 남으면 AI 호출을 생략한다.
- `maxItems`는 요약 카드 수로 기본 6, 허용 범위 1~12다.

AI에는 회의 ID와 제목, 이벤트 조회와 같은 형식의 events, 사용자 번호별 닉네임 members,
현재 캔버스 요소 canvasSnapshot 및 maxItems를 보낸다. SSE 프레임 예시는 다음과 같다.

```text
event: headline
data: {"headline":"배포 일정 확정"}

event: item
data: {"category":"DISCUSSION","summary":"금요일 배포를 논의했습니다.","sources":[]}

event: done
data: {"untilSeq":90,"empty":false}

```

done에는 처리 통계가 추가될 수 있다. 범위가 비면 AI 호출 없이 done 한 건만 보낸다.
이때 `empty`는 true, `strategy`는 empty, `untilSeq`는 마지막 조회 순번 또는 요청 기준값이다.
시작 전 오류는 JSON `{code, message}`로 응답하며 시작 후 오류는 다음처럼 전달한다.

```text
event: error
data: {"code":"AI_TIMEOUT","message":"AI 응답 시간이 초과되었습니다."}

```
