# 워크스페이스 접속 상태

REST와 `/ws`의 STOMP CONNECT에 `Authorization: Bearer <JWT>`를 보냅니다. 예시는 3번 워크스페이스입니다.

## 초기 조회

`GET /api/chatroom/3/presence`는 방 멤버 전원을 반환합니다. `GET /api/chatroom/3/member`의 닉네임·방장 정보와 `userId`로 합칩니다.

```json
[
  {"userId":12,"online":true,"meetingId":null},
  {"userId":23,"online":true,"meetingId":7},
  {"userId":31,"online":false,"meetingId":null}
]
```

- 앱 STOMP 연결이 하나라도 있으면 모든 소속 방에서 온라인입니다. 해당 방 화면을 열 필요는 없습니다.
- `meetingId`는 이 방에서 [회의 preview](canvas.md)를 구독 중인 회의 번호입니다. 해당 회의가 없으면 null입니다. 회의명은 `GET /api/chatroom/3/meeting`에서 찾습니다.
- 같은 방에서 서로 다른 회의를 열면 가장 최근에 입장한 회의를 표시합니다. 그 회의를 나가면 아직 구독 중인 이전 회의로 돌아갑니다. 같은 회의의 중복 구독은 한 번만 집계합니다.
- 인증 실패는 401 `CHAT_UNAUTHORIZED`, 비멤버는 403 `CHAT_ACCESS_DENIED`, 없는 방은 404 `CHATROOM_NOT_FOUND`입니다.

## 실시간 갱신

`/topic/chatroom/3/presence`를 구독합니다. 해당 방 멤버만 수신할 수 있습니다. 상태가 바뀐 사용자 한 명의 값을 교체합니다. `meetingId:null`도 반영해야 합니다.

```json
{"type":"PRESENCE_CHANGED","chatroomId":3,"userId":23,"online":true,"meetingId":7}
```

첫 연결과 마지막 연결 종료에만 온라인 여부가 바뀝니다. 비정상 종료는 서버가 소켓 종료를 감지하면 반영됩니다. 네트워크 단절도 감지하도록 클라이언트의 STOMP 하트비트 송수신을 각각 10,000ms로 설정하세요. 감지까지 시간이 걸릴 수 있습니다.

구독 후 초기 목록을 조회하고 조회 중 받은 이벤트를 순서대로 반영합니다. 재연결하거나 기존 `MEMBER_JOINED`, `MEMBER_LEFT`를 받으면 목록을 다시 조회합니다. 접속 상태는 현재 서버 한 대의 메모리에서 관리합니다.
