# 회의 통합 이벤트 로그 · F-014

[이슈 #12](https://github.com/MeetingPeek/back/issues/12) · [복기 명세](https://app.notion.com/p/e4d22813cc4582d4a87281a9b17283a2) · [재접속 명세](https://app.notion.com/p/43922813cc458099bd0ef6d446dcad1d)

회의 안에서 채팅과 확정된 캔버스 조작은 1부터 시작하는 순번을 공유한다. 워크스페이스 공용 채팅, 커서, 드래그와 펜 미리보기는 이 로그에서 제외한다. 회의가 삭제되면 기존 회의 정리 로직이 이벤트와 원본을 함께 삭제한다.

## 조회

```http
GET /api/meetings/7/events?after=0&until=3&limit=100
Authorization: Bearer <accessToken>
```

```json
{
  "items": [
    {"seq":1,"type":"ELEMENT_CREATE","who":5,"el":31,"payload":{"type":"MEMO","version":0,"data":{"x":10,"text":"가입 화면"}},"at":"2026-12-20T09:00:00Z"},
    {"seq":2,"type":"CHAT","who":8,"el":null,"payload":{"messageId":101,"content":"오른쪽으로 옮길까요?"},"at":"2026-12-20T09:01:00Z"},
    {"seq":3,"type":"ELEMENT_UPDATE","who":5,"el":31,"payload":{"data":{"x":50},"version":1,"before":{"type":"MEMO","version":0,"data":{"x":10,"text":"가입 화면"}}},"at":"2026-12-20T09:02:00Z"}
  ],
  "nextAfter":3,
  "hasMore":false
}
```

- after는 제외한다. 기본값은 0이다. until은 포함하며 생략하면 조회 시점까지 읽는다. limit은 기본 100, 허용 범위 1~100이다.
- hasMore가 참이면 nextAfter를 다음 after로 사용한다. 빈 페이지는 기존 after를 돌려준다. 특정 메시지를 복기할 때는 모든 페이지에 같은 until을 유지한다.
- 위 예시에서 2번까지 적용하면 메모의 x는 10이고, 3번까지 적용하면 50이다. CHAT도 순번에 포함하며 화면 요소는 바꾸지 않는다. 재접속 시 마지막 연속 순번 이후를 요청하고 실시간 수신분과 합쳐 회의별 seq 순으로 한 번만 적용한다.
- 잘못된 범위는 400 INVALID_REQUEST, 미인증은 401 UNAUTHORIZED, 활성 멤버가 아니면 403 FORBIDDEN, 없는 회의는 404 NOT_FOUND다.

## 회의 채팅 STOMP

`/ws`에서 `CONNECT`의 `Authorization` 헤더에 `Bearer <accessToken>`을 넣는다.

| 프레임 | 목적지 | 데이터 |
| --- | --- | --- |
| SUBSCRIBE | `/topic/meetings/{meetingId}/events` | 커밋된 회의 이벤트. 조회 API의 `items` 원소와 동일하다. |
| SUBSCRIBE | `/user/queue/meeting-chat-ack` | 보내는 세션에만 `{ meetingId, clientMessageId, event }`를 응답한다. |
| SUBSCRIBE | `/user/queue/errors` | 전송 오류의 `{ code, message }`를 응답한다. |
| SEND | `/app/meetings/{meetingId}/chat` | `content-type:application/json`과 채팅 본문을 보낸다. |

```json
{"content":"오른쪽으로 옮길까요?","clientMessageId":"6f863b7b-68aa-4cc3-8358-a0a8d5c58cd3"}
```

본문은 최대 4,000자이고 전송 ID는 최대 100자다. 회의별로 같은 발신자가 같은 ID와 내용으로 재전송하면 기존 이벤트로 응답한다. ID가 같고 내용이 다르면 `CHAT_CLIENT_MESSAGE_ID_CONFLICT`를 반환한다. 구독, 전송, 실시간 수신에는 활성 워크스페이스 멤버 권한이 필요하다.

회의 이벤트 중 `CHAT`을 채팅에 표시한다. 방송, 전송 응답, 조회 결과에 같은 이벤트가 포함될 수 있으므로 회의 ID와 `seq`로 중복을 제거한다. 재접속할 때는 회의 토픽을 다시 구독하고 마지막 연속 순번부터 조회한다.

## 채팅과 캔버스 저장을 연결하는 방법

Spring 빈 `MeetingEventLog`를 주입받는다. 아래 람다 안의 저장 함수는 각 도메인에서 구현한다. userId는 인증한 사용자 번호를 사용한다. 요청자가 seq, who, at을 보내서 정할 수 없다.

```java
// 회의 채팅. 회의 채팅 메시지 PK를 반환한다.
MeetingEvent saved = log.chat(meetingId, userId,
    () -> saveOrFindMessage(meetingId, userId, request));

// 캔버스. 생성은 새 PK를 반환한다. 변경은 지정한 행 하나만 수정한다.
log.createElement(meetingId, userId, () -> insertElement(meetingId, validated));
log.changeElement(meetingId, userId, elementId, () -> updateElement(meetingId, elementId, changes));
log.changeElement(meetingId, userId, elementId, () -> softDelete(meetingId, elementId));
```

1. 로그 서비스가 워크스페이스 공유 잠금, 활성 멤버 검사, 회의 행 잠금을 순서대로 수행한다. 같은 회의의 저장만 직렬화한다. PostgreSQL 기본 READ COMMITTED에서 잠금을 획득한 다음 별도 문장으로 회의의 마지막 순번에 1을 더한다.
2. 원본 저장과 이벤트 추가는 동일한 트랜잭션에서 실행한다. 콜백은 같은 연결에서 동기 실행하고 실패하면 예외를 던진다. 별도 트랜잭션, 소켓 전송, AI 호출을 콜백에 넣지 않는다.
3. 채팅 쪽에서 clientMessageId 재시도를 판별한다. 같은 요청이면 기존 메시지 PK를 반환하고 같은 키로 다른 내용이 오면 거절한다. 로그는 **같은 메시지 PK**에 대해 기존 이벤트를 반환하며 새 알림을 만들지 않는다. 원문은 meeting_chat_message에 두고 조회 시 결합하므로 기존 메시지는 수정하지 않는다.
4. 요소 저장 쪽에서 종류별 값과 요청 중복을 검증한다. 생성 시 기본값을 채우고 version을 0으로 둔다. 수정은 속성을 병합하고 version을 1 증가시킨다. 속성 초기화는 해당 키에 기본값을 기록한다. 삭제는 deleted_at을 설정한다. 이미 삭제된 요소의 변경은 409 ERR_ELEMENT_DELETED다.
5. 새 기록마다 Spring에 `MeetingEventLog.Appended(meetingId, event)`를 발행한다. 소켓 담당 코드는 **한 곳에서만** `@TransactionalEventListener`의 기본 AFTER_COMMIT으로 받아 해당 회의 구독자에게 전달한다. 콜백이나 반환값에서 추가 방송하면 중복된다. 회의 구독 권한과 탈퇴 후 수신 차단을 함께 적용한다. 방송 실패 시 저장된 로그를 재조회한다.

## 복기와 근거 추적

ELEMENT_CREATE는 종류와 전체 data, ELEMENT_UPDATE는 변경한 data와 변경 전 before, ELEMENT_DELETE는 삭제 전 before를 남긴다. before에는 종류, 데이터와 버전이 있다. 화면은 수정을 재생할 때 payload.data만 적용한다. 삭제 이후에도 과거 화면을 복원할 수 있다.

복원으로 생성한 요소의 `ELEMENT_CREATE`에는 `payload.restoredFrom`이 추가된다. 예를 들어 `{"elementId":12,"seq":38}`은 12번 요소의 38번 이벤트까지 이력을 이어 볼 수 있다는 뜻이다. `seq`는 서버가 확정한 원본 이벤트 순번이며 삭제 이벤트도 포함한다. 복원한 요소를 다시 복원하면 바로 앞 원본을 가리킨다. 일반 생성 이벤트에는 이 필드가 없다.

근거 링크에는 회의 ID와 seq를 함께 사용한다. 같은 순번이라도 회의가 다르면 다른 사건이다. AI가 근거를 조회할 때도 사용자별 접근 권한을 확인한다. 저장된 변경은 사실을 보여주며, 변경 이유를 판단할 때는 당시 채팅 근거를 함께 확인한다.
