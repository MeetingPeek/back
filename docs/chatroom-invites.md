# 워크스페이스 초대

REST 요청과 `/ws`의 STOMP CONNECT 프레임에 `Authorization: Bearer <JWT>`를 보냅니다. JSON 요청은 `Content-Type: application/json`을 사용합니다.

## 초대 생성과 조회

| 요청 | 동작 | 성공 |
| --- | --- | --- |
| `POST /api/chatroom/{chatroomId}/invite/user` | 방 멤버가 `{"userId":23}`으로 수락된 친구를 지정 | 201 |
| `POST /api/chatroom/{chatroomId}/invite` | 기존 1회용 링크 발급, 본문 없음 | 201 |
| `GET /api/chatroom/invites/received` | 내 미만료 PENDING 직접 초대만 최신순으로 조회 | 200 배열 |
| `GET /api/chatroom/{chatroomId}/invites/pending` | 방 멤버가 해당 방의 미만료 PENDING 직접 초대를 최신순으로 조회 | 200 배열 |
| `GET /api/chatroom/invite/{inviteToken}` | 초대 미리보기 | 200 `{room, expiresAt, status}` |
| `POST /api/chatroom/invite/{inviteToken}` | `{"decision":"ACCEPT"}` 또는 `{"decision":"REJECT"}` | 200 `{chatroomId, decision, member}` |

두 생성 API의 응답 형식은 같습니다. 기본 유효 기간은 24시간이며 `CHAT_INVITE_TTL`로 조정합니다.

```json
{"chatroomId":7,"inviteToken":"user-42","expiresAt":"2026-12-22T03:00:00Z"}
```

받은 목록 예시입니다. `nickname`은 초대한 사람의 닉네임입니다.

```json
[{"chatroomId":7,"name":"회의실","requesterUserId":12,"nickname":"민지","inviteToken":"user-42","expiresAt":"2026-12-22T03:00:00Z"}]
```

`inviteToken`은 가공하지 않고 미리보기와 응답 경로에 그대로 넣습니다. 직접 초대 식별자는 공유용 링크로 사용할 수 없습니다. 초대한 사람을 포함해 지정된 수신자 외에는 미리보기와 응답이 모두 404입니다. 링크 초대는 기존처럼 응답 전까지 수신자가 정해지지 않습니다.

## 방별 대기 초대

`GET /api/chatroom/7/invites/pending`은 방장과 일반 멤버 모두 조회할 수 있습니다. 링크 초대, 만료된 초대, 이미 응답한 초대는 제외합니다. 대기 중인 직접 초대가 없으면 200과 함께 `[]`를 반환합니다.

```json
[{"receiverUserId":23,"requesterUserId":12,"expiresAt":"2026-12-22T03:00:00Z"}]
```

`receiverUserId`는 초대받은 친구, `requesterUserId`는 초대한 멤버입니다. 방이 없으면 404 `CHATROOM_NOT_FOUND`, 방 멤버가 아니면 403 `CHAT_ACCESS_DENIED`를 반환합니다.

## 개인 알림

`/user/queue/chatroom-events`를 구독합니다. 직접 초대가 커밋되면 수신자에게만 다음 이벤트를 보냅니다. 재접속 시 받은 목록을 다시 조회합니다.

```json
{"type":"INVITE_RECEIVED","chatroomId":7,"requesterUserId":12,"receiverUserId":23,"inviteToken":"user-42","expiresAt":"2026-12-22T03:00:00Z"}
```

어느 경로로든 새 멤버가 입장하면 본인을 포함한 방 멤버에게 `{"type":"MEMBER_JOINED","chatroomId":7,"userId":23}`을 한 번 보냅니다. 링크로 먼저 입장하면 같은 방의 유효한 직접 초대도 수락 처리합니다. 거절 시 `member`는 null이며 입장 알림은 없습니다.

직접 초대 거절이 커밋되면 해당 방 멤버 전원에게 같은 큐로 다음 이벤트를 한 번 보냅니다. 링크 초대 거절이나 동일한 거절 요청의 재시도에는 보내지 않습니다. 수락 시에는 기존 `MEMBER_JOINED`만 보냅니다.

```json
{"type":"INVITE_REJECTED","chatroomId":7,"requesterUserId":12,"receiverUserId":23}
```

## 오류

| HTTP | 코드 | 조건 |
| --- | --- | --- |
| 400 | BAD_REQUEST | 양수가 아닌 userId 등 잘못된 입력 |
| 401 | CHAT_UNAUTHORIZED | 로그인 필요 |
| 403 | CHAT_ACCESS_DENIED | 초대 생성 또는 방별 대기 조회 요청자가 방 멤버가 아님 |
| 403 | INVITE_NOT_FRIEND | 대상이 활성 친구가 아님 |
| 404 | CHATROOM_NOT_FOUND | 초대 생성 또는 방별 대기 조회 대상 방이 없음 |
| 404 | INVITE_NOT_FOUND | 없는 초대 또는 다른 사용자의 초대 |
| 409 | CHATROOM_ALREADY_MEMBER / INVITE_PENDING | 이미 멤버이거나 같은 방의 직접 초대 대기 중 |
| 409 | CHATROOM_FULL / INVITE_ALREADY_USED | 수락 시 정원 10명 초과 또는 기존 응답과 충돌 |
| 410 | INVITE_EXPIRED | 초대 만료 |
