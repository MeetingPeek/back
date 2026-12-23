# 친구 API · F-003, F-026

[이슈 #8](https://github.com/MeetingPeek/back/issues/8) · [노션 명세](https://app.notion.com/p/43922813cc45807d95d6fedab7218deb)

모든 요청에 `Authorization: Bearer <accessToken>`을 보냅니다. POST 본문은 JSON입니다. 현재 사용자 ID는 서버가 JWT에서 확인합니다.

## 신청부터 수락까지

1. 지호(5번)가 `POST /api/friend/request`에 `{"loginId":"seoyun"}`을 보냅니다. 상대방의 로그인 아이디를 정확히 입력합니다.
   - 201 응답 예시 `{"requesterUserId":5,"receiverUserId":8,"status":"PENDING"}`
2. 서윤(8번)이 `GET /api/friend/request`로 받은 대기 요청을 최신순으로 확인합니다.
   - 200 응답 예시 `[{"requesterUserId":5,"loginId":"jiho","nickname":"지호","createdAt":"2026-12-19T02:00:00Z"}]`
3. 서윤이 `POST /api/friend/request/5`에 `{"accept":true}`를 보내면 200과 `{"status":"ACCEPTED"}`가 반환됩니다. 거절할 때는 `{"accept":false}`를 보내며 응답은 `{"status":"REJECTED"}`입니다. 경로의 5는 신청자의 사용자 번호입니다.
4. `GET /api/friend`는 수락된 상대방만 닉네임, 사용자 번호 순으로 반환합니다. 지호와 서윤 양쪽 목록에 서로가 표시됩니다.
   - 지호의 200 응답 예시 `[{"userId":8,"loginId":"seoyun","nickname":"서윤","online":false,"lastSeenAt":"2026-12-23T06:30:00Z"}]`

두 목록 모두 결과가 없으면 `[]`입니다. 거절 후 재신청을 허용합니다. 거절한 요청은 목록에서 사라지고 기존과 같은 방향으로 재신청하면 해당 행을 다시 PENDING으로 바꿉니다.

## 친구 접속 상태 · F-026

`GET /api/friend`의 각 항목과 접속 상태 이벤트는 같은 기준을 사용합니다. 워크스페이스·회의 정보는 포함하지 않습니다.

| 상태 | online | lastSeenAt |
| --- | --- | --- |
| 인증된 STOMP 연결이 하나 이상 있음 | true | null |
| 오프라인이며 마지막 종료 기록이 없음 | false | null |
| 오프라인이며 마지막 종료 기록이 있음 | false | 시간대가 포함된 ISO-8601 문자열 |

첫 연결과 마지막 연결 종료 때만 상태 변경을 알립니다. 탭을 일부 닫거나 회의에 입장·퇴장해도 상태는 바뀌지 않습니다. 마지막 연결이 끊어지면 서버가 `users.last_seen_at`(TIMESTAMPTZ)에 DB의 `now()`를 저장합니다. 재접속 중에는 이전 종료 시각을 노출하지 않습니다. 온라인 판정은 현재 서버의 메모리에서 추적하는 연결을 기준으로 합니다.

## 워크스페이스 멤버에게 신청

`POST /api/friend/request/user`에 멤버 목록에서 받은 `{"userId":23}`을 보냅니다. 로그인 아이디로 보내는 기존 경로와 똑같이 처리하며 성공하면 201과 `{"requesterUserId":5,"receiverUserId":23,"status":"PENDING"}`을 반환합니다. 상대방에게 기존 `FRIEND_REQUEST_RECEIVED`가 전달됩니다.

`GET /api/friend/request/sent`는 내가 보낸 대기 요청을 최신순으로 반환합니다. 두 신청 경로 모두 포함하며 수락·거절된 요청은 제외합니다. 결과가 없으면 200과 `[]`를 반환합니다.

```json
[{"receiverUserId":23,"createdAt":"2026-12-22T03:00:00Z"}]
```

새로고침하거나 재연결할 때 멤버의 `userId`와 보낸 목록의 `receiverUserId`를 비교해 ‘요청 보냄’을 표시합니다. 수락·거절 알림을 받으면 해당 ID를 대기 목록에서 제거합니다. 이미 받은 신청은 기존 `GET /api/friend/request`의 `requesterUserId`로 구분합니다.

## 친구 삭제

`DELETE /api/friend/{friendUserId}`의 경로에는 친구 목록에서 받은 상대방의 `userId`를 넣습니다. 요청 본문은 없고 성공하면 `204 No Content`를 반환합니다. 친구 관계의 양쪽 목록에서 서로가 사라지며, 이후 다시 친구 신청을 보낼 수 있습니다.

## 오류 처리

| HTTP | code | 상황 |
|---|---|---|
| 400 | INVALID_REQUEST | 본인 신청, 빈 아이디, accept 누락, 잘못된 사용자 번호 |
| 401 | UNAUTHORIZED | 유효한 로그인 필요 |
| 404 | USER_NOT_FOUND | 입력한 아이디에 해당하는 활성 회원 없음 |
| 404 | FRIEND_REQUEST_NOT_FOUND | 현재 사용자가 받은 요청 없음 |
| 404 | FRIEND_NOT_FOUND | 현재 사용자와 대상 사이에 수락된 친구 관계 없음 |
| 409 | FRIEND_REQUEST_CONFLICT | 이미 친구이거나 어느 한쪽이 신청한 상태 |
| 409 | FRIEND_REQUEST_ALREADY_PROCESSED | 이미 수락 또는 거절한 요청 |

신청할 때는 두 회원 행을 사용자 번호 순으로 잠근 뒤 양방향 관계를 확인합니다. 수락·거절은 현재 사용자가 받은 PENDING 행에만 적용합니다. 기존 friend 테이블을 사용하며 별도 마이그레이션이 필요하지 않습니다.

## STOMP 친구 알림

`/ws` 연결 시 STOMP CONNECT 헤더에 `Authorization: Bearer <JWT>`를 넣고 `/user/queue/friend-events`를 구독합니다. 기존 REST 요청이 성공해 트랜잭션이 커밋되면 상대방의 개인 큐로 전송합니다.

| 이벤트 | 알림을 받는 사람 | 예시 |
| --- | --- | --- |
| 신청 | 신청을 받은 23번 | `{"type":"FRIEND_REQUEST_RECEIVED","requesterUserId":12,"receiverUserId":23,"loginId":"minji","nickname":"민지"}` |
| 수락 | 신청한 12번 | `{"type":"FRIEND_REQUEST_ACCEPTED","requesterUserId":12,"receiverUserId":23}` |
| 거절 | 신청한 12번 | `{"type":"FRIEND_REQUEST_REJECTED","requesterUserId":12,"receiverUserId":23}` |
| 삭제 | 삭제한 사람의 친구 23번 | `{"type":"FRIEND_REMOVED","userId":12,"friendUserId":23}` |
| 접속 | 8번과 친구 관계가 수락된 사용자 | `{"type":"FRIEND_PRESENCE_CHANGED","userId":8,"online":true,"lastSeenAt":null}` |
| 종료 | 8번과 친구 관계가 수락된 사용자 | `{"type":"FRIEND_PRESENCE_CHANGED","userId":8,"online":false,"lastSeenAt":"2026-12-23T06:30:00Z"}` |

`loginId`와 `nickname`은 신청자의 정보입니다. 재연결하면 `GET /api/friend/request`와 `GET /api/friend`로 최신 상태를 조회합니다. 친구 목록의 `userId`로 [워크스페이스 직접 초대](chatroom-invites.md)를 보낼 수 있습니다.
