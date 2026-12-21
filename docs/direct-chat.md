# 1:1 채팅

HTTP와 `/ws` STOMP CONNECT에 `Authorization: Bearer <JWT>`를 보냅니다. JSON 본문은 `Content-Type: application/json`을 사용합니다.

## 방 열기와 사이드바

- `POST /api/direct-chat/{friendId}`에 상대방의 사용자 번호를 넣습니다. 본문 없이 호출하면 두 친구의 기존 방을 반환하거나 새로 만듭니다. 200 응답은 `{"chatroomId":12,"userId":23,"nickname":"지호"}`입니다. 새 방을 만들 때만 양쪽에 `DIRECT_CHAT_OPENED`가 전달됩니다.
- `GET /api/direct-chat`은 내가 참여한 방을 마지막 메시지 ID 내림차순으로 반환합니다. 메시지가 없는 방은 맨 뒤에 방 번호 내림차순으로 표시됩니다. 방이 없으면 200과 `[]`를 반환합니다.

```json
[
  {"chatroomId":12,"userId":23,"nickname":"지호","lastMessage":{"messageId":345,"content":"하이","senderUserId":23,"at":"2026-12-22T03:00:00Z"},"unreadCount":2},
  {"chatroomId":14,"userId":31,"nickname":"서윤","lastMessage":null,"unreadCount":0}
]
```

`userId`와 `nickname`은 상대방 정보입니다. 마지막 메시지는 내가 보낸 것도 포함합니다. `unreadCount`는 내 읽음 위치 이후 상대방이 보낸 메시지 수입니다. 읽음 기록이 없으면 기존 수신 메시지를 모두 셉니다. 방을 열거나 내역을 조회해도 자동으로 읽음 처리되지 않습니다.

## 전송과 내역

1. `/topic/chatroom/12`를 구독합니다. `/app/chatroom/12/chat`으로 `{"content":"하이","clientMessageId":"msg-1"}`을 보냅니다. 두 필드 모두 필수이며 공백만 허용하지 않습니다. 최대 길이는 각각 4,000자와 100자입니다.
2. 저장 후 양쪽 구독자에게 아래 CHAT이 전달됩니다. 같은 사용자가 같은 방에서 동일한 전송 ID와 내용으로 재시도하면 전송한 세션의 `/user/queue/chat-ack`로만 기존 CHAT이 옵니다. 오류는 `/user/queue/errors`로 전달됩니다.
3. `GET /api/chatroom/12/chat?limit=30`은 최신순으로 `{"messages":[...],"nextBefore":null}`을 반환합니다. 배열 항목은 아래 CHAT 형식입니다. `limit`은 1~100, 기본 30입니다. 다음 페이지는 `?before={nextBefore}`로 그 ID보다 작은 메시지를 요청합니다.

```json
{"seq":null,"type":"CHAT","who":23,"el":null,"payload":{"messageId":345,"content":"하이","clientMessageId":"msg-1"},"at":"2026-12-22T03:00:00Z"}
```

## 읽음 처리

`POST /api/direct-chat/12/read`에 `{"messageId":345}`를 보내면 해당 메시지까지 읽은 것으로 저장합니다. 200 응답은 `{"chatroomId":12,"messageId":345,"unreadCount":0}`입니다. 이전 ID나 같은 ID를 다시 보내도 위치는 뒤로 가지 않으며 현재 값이 반환됩니다.

## 개인 알림

앱에서 `/user/queue/chatroom-events`를 한 번 구독합니다. 개별 방을 열지 않아도 받을 수 있습니다.

```jsonl
{"type":"DIRECT_CHAT_OPENED","chatroomId":12,"requesterUserId":5,"receiverUserId":23}
{"type":"DIRECT_MESSAGE_RECEIVED","chatroomId":12,"senderUserId":23,"messageId":345,"content":"하이","at":"2026-12-22T03:00:00Z"}
{"type":"DIRECT_CHAT_READ","chatroomId":12,"messageId":345,"unreadCount":0}
```

- 새 메시지 알림은 수신자의 모든 연결에만 전달됩니다. 방 토픽의 CHAT과 중복 표시하지 않도록 `chatroomId`와 `messageId`로 구분합니다.
- 읽음 위치가 전진하면 읽은 사용자 본인의 모든 연결로 남은 개수를 보냅니다. 상대방에게 읽음 여부를 보내지 않습니다. 재연결하거나 이벤트 순서가 불확실하면 목록을 다시 조회합니다.

## 오류

친구 관계를 삭제해도 기존 대화 조회와 읽음 처리는 가능합니다. 새로 방을 열거나 메시지를 보내려면 친구 관계가 필요합니다.

| 상황 | 코드 |
| --- | --- |
| HTTP 입력 오류, 인증 실패 | 400 BAD_REQUEST, 401 CHAT_UNAUTHORIZED |
| 자기 자신, 비친구 또는 비활성 상대와 방 열기·전송 | 403 DIRECT_CHAT_NOT_FRIEND |
| 방 접근 권한 없음 또는 1:1 방이 아닌 곳에 읽음 요청 | 403 CHAT_ACCESS_DENIED |
| 해당 방에 없는 메시지로 읽음 요청 | 404 DIRECT_MESSAGE_NOT_FOUND |
| STOMP 본문 오류, 같은 전송 ID에 다른 내용 | CHAT_MESSAGE_INVALID, CHAT_CLIENT_MESSAGE_ID_CONFLICT |
