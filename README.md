# MeetingPeek

Java 21, Spring Boot, MyBatis, PostgreSQL 기반 백엔드입니다. 프로젝트에 포함된 Gradle Wrapper로 실행합니다.

구글 가입과 로그인, JWT 설정 및 프론트 콜백은 [인증 API 연동](docs/auth.md)을 참고하세요.

친구 신청과 받은 요청 조회, 수락·거절, 친구 목록 예시는 [친구 API 연동](docs/friend.md)에 정리했습니다.

회의의 현재 상태 조회와 요소별 JSON 형식은 [캔버스 API 연동](docs/canvas.md)을 참고하세요.

## 로컬 실행

Java 21과 Docker Compose가 필요합니다. 저장소를 클론한 뒤 루트 디렉터리에서 실행합니다.

1. 환경변수 파일을 만듭니다.

   ```sh
   cp .env.example .env
   ```

   Windows PowerShell에서는 `Copy-Item .env.example .env`를 사용합니다. `.env`의 `POSTGRES_PASSWORD`를 로컬 개발용 비밀번호로 바꿉니다. Spring Boot와 Docker Compose가 같은 파일을 읽으므로 따옴표 없이 영문, 숫자, `-`, `_`를 사용하세요. 실제 비밀번호와 API 키는 `.env`에 두고, `.env.example`에는 변수 이름과 예시 값만 둡니다.

2. PostgreSQL이 준비될 때까지 기다린 다음 백엔드를 실행합니다.

   ```sh
   docker compose up -d --wait postgres
   ./gradlew bootRun
   ```

   Windows PowerShell에서는 `./gradlew` 대신 `.\gradlew.bat`를 사용합니다. 백엔드는 `http://localhost:8080`에서 실행됩니다. PostgreSQL은 `127.0.0.1:5433`에서 접속할 수 있습니다. 포트가 이미 사용 중이면 `.env`의 `DB_PORT`를 바꿉니다.

   이미 실행 중인 PostgreSQL을 사용하려면 접근 가능한 데이터베이스와 계정을 준비하고 `.env`의 접속 정보를 맞춘 뒤 Gradle 명령만 실행합니다.

## AI 서버 연결

[MeetingPeek AI](https://github.com/MeetingPeek/ai)의 README에 따라 FastAPI를 실행합니다. Spring의 `AI_SERVER_URL` 기본값은 `http://127.0.0.1:8000`입니다. 배포할 때는 Spring이 접근할 수 있는 내부 주소를 지정하고, Spring의 `AI_INTERNAL_TOKEN`과 FastAPI의 `INTERNAL_API_TOKEN`에 같은 값을 설정합니다.

Spring에서 `AiClient`를 주입받아 FastAPI의 기능별 경로를 전달합니다. 일반 요청에는 `postJson(path, body, responseType)`을, SSE 응답에는 `stream(path, body)`을 사용합니다. `stream`이 반환한 `SseEmitter`를 컨트롤러에서 반환하면 FastAPI의 이벤트를 프론트에 전달합니다.

맞춤법·띄어쓰기 교정은 로그인 토큰과 함께 `POST /api/ai/proofread`에 `{"text":"회의를 시작 할게요."}`를 보냅니다. Spring은 FastAPI의 `POST /internal/ai/proofread`를 호출해 `{"correctedText":"회의를 시작할게요."}` 형식으로 반환합니다. 교정 요청은 작성 중인 텍스트만 전달하며, 채팅 전송이나 보드 저장은 기존 API에서 처리합니다.

`AI_CONNECT_TIMEOUT`의 기본값은 2초, `AI_RESPONSE_TIMEOUT`의 기본값은 20초입니다. AI 서버 오류는 공통 JSON 형식의 `502` 또는 `504`로 반환합니다. SSE 전송이 시작된 뒤에는 같은 형식의 본문을 `error` 이벤트로 전달합니다.

## pgvector

Compose는 PostgreSQL 18에 pgvector가 포함된 이미지를 사용합니다. 새 볼륨에서는 `docker/postgres/01-vector.sql`이 처음 시작할 때 앱 DB에 `vector` 확장을 활성화합니다.

**기존 볼륨**은 초기화 스크립트를 다시 실행하지 않습니다. 데이터를 보존한 채 위의 Compose 실행 명령으로 이미지를 교체한 후 아래 명령을 한 번 실행합니다. 이미 활성화되어 있어도 안전합니다.

```sh
docker compose exec -T postgres sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -f /docker-entrypoint-initdb.d/01-vector.sql'
```

다음 명령으로 설치된 버전을 확인합니다. 결과에 `vector`가 표시되어야 합니다.

```sh
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "\dx vector"'
```

외부 PostgreSQL을 사용한다면 해당 서버에 맞는 [pgvector](https://github.com/pgvector/pgvector)를 설치하고 앱이 접속하는 DB에서 같은 SQL 파일을 실행합니다.

## 워크스페이스 채팅

클라이언트는 WebSocket 연결 하나로 채팅을 주고받습니다. STOMP의 `SEND`는 메시지를 보낼 주소를, `SUBSCRIBE`는 받아볼 주소를 지정합니다. 이전 메시지는 HTTP GET으로 조회합니다.

| 동작 | 주소 |
| --- | --- |
| WebSocket 연결 | `ws://localhost:8080/ws` |
| STOMP 전송 | `/app/chatroom/{chatroomId}/chat` |
| STOMP 구독 | `/topic/chatroom/{chatroomId}` |
| 전송 오류 구독 | `/user/queue/errors` |
| 동일 메시지 재전송 확인 구독 | `/user/queue/chat-ack` |
| 이전 기록 조회 | `GET /api/chatroom/{chatroomId}/chat?limit=30&before={messageId}` |

STOMP `CONNECT`와 채팅 HTTP 요청에 로그인 응답의 `Authorization: Bearer <accessToken>`을 보냅니다. 인증과 채팅은 HS256 서명, 사용자 ID(`sub`), 만료 시각(`exp`), 토큰 ID(`jti`)를 함께 검증합니다. `.env`의 `CHAT_JWT_SECRET_BASE64`에는 최소 32바이트의 키를 Base64로 인코딩해 설정합니다. 프론트의 주소가 `http://localhost:5173`과 다르면 `CHAT_ALLOWED_ORIGIN`을 그 주소로 설정합니다.

전송 본문은 `{"content":"안녕하세요","clientMessageId":"550e8400-e29b-41d4-a716-446655440000"}` 형태입니다. 새 메시지마다 전송 ID를 만들고 같은 메시지를 재시도할 때는 그 ID를 다시 사용합니다. 성공하면 서버가 DB에 저장한 메시지를 `CHAT` 이벤트로 방송합니다. `who`는 JWT에서 확인한 사용자 ID, `at`은 저장 시각, `payload.messageId`는 DB 메시지 ID입니다. 워크스페이스 채팅에서 `seq`와 `el`은 `null`입니다.

기록 응답은 최신순 `messages`와 다음 조회에 사용할 `nextBefore`를 반환합니다. 첫 조회에서는 `before`를 생략합니다. 구독과 기록 조회에서 같은 메시지가 들어올 수 있으므로 화면에서는 `payload.messageId`로 중복을 제거합니다.

### 채팅방과 초대

채팅방을 만들면 같은 ID의 워크스페이스가 생성되고, 요청한 사용자가 방장이 됩니다. 멤버 정원은 방장을 포함해 10명입니다.

| 동작 | 요청 | 본문 |
| --- | --- | --- |
| 방 만들기 | `POST /api/chatroom` | `{"name":"우리 팀"}` |
| 내 방 목록 | `GET /api/chatroom` | |
| 방과 하위 기록 삭제 | `DELETE /api/chatroom/{chatroomId}` | |
| 멤버 및 방장 여부 조회 | `GET /api/chatroom/{chatroomId}/member` | |
| 방 나가기 | `DELETE /api/chatroom/{chatroomId}/member/me` | |
| 방장 넘기기 | `PATCH /api/chatroom/{chatroomId}/owner` | `{"userId":7}` |
| 초대 토큰 발급 | `POST /api/chatroom/{chatroomId}/invite` | |
| 초대 정보 조회 | `GET /api/chatroom/invite/{inviteToken}` | |
| 초대에 응답 | `POST /api/chatroom/invite/{inviteToken}` | `{"decision":"ACCEPT"}` 또는 `{"decision":"REJECT"}` |

초대 발급 응답의 `inviteToken`을 프론트의 초대 페이지 링크에 넣습니다. 초대는 기본 24시간 동안 유효하며, 한 사람이 입장하거나 거절하면 사용이 끝납니다. 이미 방에 속한 사람이 새 초대를 수락하면 기존 멤버 정보를 반환합니다. 다른 사람을 더 초대할 때는 새 토큰을 발급합니다. 유효 기간은 `CHAT_INVITE_TTL`에 ISO 8601 기간을 지정해 바꿀 수 있습니다. 방장은 방장 권한을 위임한 뒤 나갈 수 있습니다. 나간 사용자가 이미 작성한 메시지는 유지됩니다.

프론트는 `/user/queue/chatroom-events`에서 `{type, chatroomId, userId}` 알림을 받아 방 목록이나 멤버 목록을 새로 조회할 수 있습니다. 알림 유형은 `MEMBER_JOINED`, `MEMBER_LEFT`, `OWNER_CHANGED`, `ROOM_DELETED`입니다.

## 워크스페이스 회의

채팅방을 만들 때 같은 `chatroomId`의 워크스페이스가 함께 생성됩니다. 회의 경로에는 이 ID를 사용하고, 요청에 로그인 토큰을 담은 `Authorization: Bearer <accessToken>`을 보냅니다.

| 동작 | 요청 | 본문 | 성공 상태 |
| --- | --- | --- | --- |
| 회의 만들기 | `POST /api/chatroom/{chatroomId}/meeting` | `{"title":"주간 회의"}` | 201 |
| 회의 목록 | `GET /api/chatroom/{chatroomId}/meeting` | | 200 |
| 회의 상세 | `GET /api/chatroom/{chatroomId}/meeting/{meetingId}` | | 200 |
| 제목 수정 | `PATCH /api/chatroom/{chatroomId}/meeting/{meetingId}` | `{"title":"수정한 제목"}` | 200 |
| 회의 삭제 | `DELETE /api/chatroom/{chatroomId}/meeting/{meetingId}` | | 204 |

멤버는 회의를 만들고 조회할 수 있습니다. 워크스페이스 방장과 현재 워크스페이스 멤버인 회의 작성자는 제목을 수정하고 회의를 삭제할 수 있습니다. 제목은 최대 150자입니다. 목록은 최근 수정순이며 각 회의는 `meetingId`, `chatroomId`, `title`, `creatorId`, `creatorNickname`, `createdAt`, `updatedAt`, `meetingChatId`를 반환합니다. 생성 응답에는 같은 정보와 초기 `canvas` 객체 `{"elements":[],"seq":0}`가 포함됩니다.

## 테스트와 종료

회의 채팅과 캔버스의 순번 발급, 복기·재접속 조회, 저장 콜백과 커밋 후 알림은 [회의 이벤트 로그](docs/meeting-events.md)를 참고하세요.

```sh
./gradlew test
docker compose down
```

`docker compose down`으로 종료한 뒤에도 PostgreSQL 데이터는 볼륨에 남습니다. `.env`의 계정과 비밀번호는 빈 볼륨을 처음 초기화할 때 적용되므로, 기존 볼륨을 사용 중이라면 PostgreSQL 안에서 계정 정보를 변경한 후 `.env`를 맞춥니다.
