# 인증 API 연동 · WBS 3.1

[이슈 #6](https://github.com/MeetingPeek/back/issues/6) · [노션 API 초안](https://app.notion.com/p/43922813cc4581a598b1c636e7765e2e)

## 로컬 설정

Java 21과 PostgreSQL을 준비하고 back/.env에 .env.example의 설정을 반영합니다. 비밀값은 서버에서만 사용합니다.

- Google Cloud의 웹 애플리케이션 OAuth 클라이언트에 리디렉션 URI `http://localhost:8080/api/user/login/google/callback`을 등록합니다. GOOGLE_REDIRECT_URI가 정확히 일치해야 합니다. GOOGLE_CLIENT_ID와 GOOGLE_CLIENT_SECRET을 설정합니다.
- AUTH_FRONTEND_ORIGIN 기본값은 `http://localhost:5173`입니다. 경로나 마지막 슬래시 없이 설정합니다. 개발 중 브라우저에서는 프론트와 서버 모두 localhost를 사용합니다.
- CHAT_JWT_SECRET_BASE64는 인증과 채팅에서 함께 사용합니다. 로컬에서 새 키가 필요하면 `openssl rand -base64 32` 결과를 .env에 저장합니다. 키가 없으면 토큰을 발급하지 않습니다.
- 서버를 back에서 `./gradlew bootRun`으로 실행합니다. 실제 Google 로그인을 확인할 때는 등록된 테스트 계정을 사용합니다. [Google 웹 서버 OAuth 안내](https://developers.google.com/identity/protocols/oauth2/web-server)

## 가입 방식 선택

아이디 가입은 Google 인증 없이 `POST /api/user/signup/local`을 호출합니다. 즉시 ACTIVE 계정과 토큰이 생성됩니다. Google 가입 세션이 만료되면 Google 인증부터 다시 시작합니다. 자동으로 아이디 가입을 시도하지 않습니다.

## Google 연동 순서

1. 로그인 버튼에서 브라우저를 `http://localhost:8080/api/user/login/google`로 이동합니다. fetch로 시작하지 않습니다.
2. 서버가 콜백의 state를 확인하고 인증 코드를 Google 토큰으로 교환한 뒤 UserInfo에서 sub와 인증된 이메일을 읽습니다. 취소나 교환 실패 시 프론트 `/login?error=google`로 이동합니다. state 불일치는 400입니다.
3. 신규 또는 가입 미완료 사용자는 프론트 `/signup`으로 이동합니다. 새 계정은 POST /api/user/signup으로 가입하고, 기존 아이디가 있으면 POST /api/user/login/google/link에 아이디와 비밀번호를 보냅니다. 연결 성공 시 기존 회원의 ID와 데이터를 유지하고 가입 세션을 폐기합니다. 기존 회원은 `/auth/callback`에서 POST /api/user/login/google/exchange를 한 번 호출합니다. 가입·연결·교환 요청에 `credentials: 'include'`를 설정합니다. HttpOnly 쿠키 signupSession은 브라우저가 관리합니다. 가입은 10분, 교환은 60초의 세션 유휴 제한을 적용합니다. 서버 재시작 시 다시 인증합니다.
4. 성공 응답의 accessToken을 `Authorization: Bearer <accessToken>`으로 보내 GET /api/user/me로 사용자를 확인하고 워크스페이스로 이동합니다. 새로고침 시에도 유효한 토큰으로 조회하고 401이면 로그인 화면으로 돌아갑니다. 토큰을 URL에 넣지 않습니다.
5. 로그아웃하면 클라이언트도 소켓을 닫고 토큰과 로그인 상태를 지웁니다. 자동 재발급은 없습니다.

| 요청 | JSON 본문 또는 인증 | 성공 |
| --- | --- | --- |
| GET /api/user/login/google | 없음 | 302 Google 인증 |
| GET /api/user/login/google/callback | Google이 code, state 전달 | 302 프론트 이동 |
| POST /api/user/signup/local | `{"loginId":"jiho","password":"<비밀번호>","nickname":"지호"}` | 201 토큰 |
| POST /api/user/signup | 가입 세션과 `{"loginId":"jiho","nickname":"지호"}`, password 선택 | 201 토큰 |
| POST /api/user/login/google/link | 가입 세션과 `{"loginId":"jiho","password":"<비밀번호>"}` | 200 토큰 |
| POST /api/user/login | `{"loginId":"jiho","password":"<비밀번호>"}` | 200 토큰 |
| POST /api/user/login/google/exchange | 기존 회원의 콜백 세션 | 200 토큰 |
| GET /api/user/me | Bearer | 200 `{"userId":5,"loginId":"jiho","nickname":"지호","hasPassword":true}` |
| PATCH /api/user/me | Bearer와 `{"nickname":" 새닉네임 "}` | 200 `{"userId":5,"loginId":"jiho","nickname":"새닉네임","hasPassword":true}` |
| PATCH /api/user/me/password | Bearer와 `{"currentPassword":"old-pass1","newPassword":"new-pass2"}` | 204 빈 응답 |
| POST /api/user/logout | Bearer | 204 빈 응답 |
| DELETE /api/user/me | Bearer | 204 빈 응답 |

토큰 응답의 기본 예시는 `{"accessToken":"<JWT>","tokenType":"Bearer","expiresIn":43200}`입니다.
서버 설정 `meetingpeek.auth.access-token-ttl-seconds` 또는 환경 변수 `AUTH_ACCESS_TOKEN_TTL_SECONDS`에 양의 정수(초)를 지정합니다. 기본값은 12시간입니다.
새로 발급하는 JWT의 `exp - iat`와 응답의 `expiresIn`에 같은 값을 적용합니다. 기존 토큰의 만료 시각은 그대로이며 로그아웃한 토큰은 `revoked_access_token`을 통해 즉시 차단합니다.

두 가입 경로에서 아이디는 4~20자, 비밀번호는 8~72자이며 공백 없는 ASCII 0x21~0x7E만 허용합니다. 아이디는 소문자로 저장합니다. Google 가입에서만 password 생략 또는 null을 허용합니다. 이 경우 hasPassword는 false이며 아이디 로그인은 401 INVALID_CREDENTIALS, 비밀번호 변경은 400 INVALID_CURRENT_PASSWORD입니다. 로그인과 연결에서는 기존 한글 아이디와 기존 비밀번호를 계속 사용할 수 있습니다.

연결 대상에 이미 Google 계정이 있으면 비밀번호가 맞을 때만 409 GOOGLE_ALREADY_LINKED를 반환합니다. 연결 실패 시 가입 세션을 유지합니다.

### 시도 제한

- 로그인과 Google 연결에서 같은 아이디로 10회 연속 실패하면 다음 요청부터 10분간 차단합니다. 없는 아이디에도 적용합니다. 비밀번호 확인 성공 또는 Google 로그인 시 초기화하며 기존 JWT는 유지합니다. 10회 미만의 실패 기록은 첫 실패 후 24시간이 지나면 만료됩니다.
- 아이디 가입은 직접 접속 IP별 첫 요청부터 1시간에 20회까지입니다. 한도 초과 시 두 제한 모두 429 TOO_MANY_ATTEMPTS와 “시도가 너무 많아요. 잠시 후 다시 시도해 주세요.”를 반환합니다.
- 배포 전 Lightsail의 Nginx가 방문자 IP를 어떻게 전달하는지와 백엔드가 보는 프록시 주소를 확인합니다. 기본적으로 요청의 전달 헤더를 직접 읽지 않습니다. Spring에서 접속 주소가 Nginx로 보이면 모든 사용자가 가입 한도를 공유합니다. 신뢰할 프록시와 헤더 덮어쓰기 설정을 확인한 뒤에만 전달 주소를 사용합니다.
- `schema.sql`은 기존 users.google_sub의 NOT NULL만 제거하고 UNIQUE를 유지하며 auth_attempt를 추가합니다. 백엔드를 먼저 배포합니다.

실패는 `{"code":"...","message":"..."}` 형식입니다. 400 INVALID_REQUEST, 401 SIGNUP_SESSION_INVALID 또는 INVALID_CREDENTIALS 또는 UNAUTHORIZED, 409 LOGIN_ID_ALREADY_EXISTS 또는 WORKSPACE_OWNER, 503 GOOGLE_AUTH_UNAVAILABLE 또는 AUTH_UNAVAILABLE을 처리합니다. 가입 아이디가 중복되면 같은 세션에서 수정 후 다시 제출합니다.

## 내 정보 수정 · S6-2

두 PATCH 요청은 `Authorization: Bearer <accessToken>`과 `Content-Type: application/json`을 사용합니다. 수정 대상은 토큰의 사용자입니다.

- 닉네임은 양끝 공백을 `strip()`으로 제거한 뒤 1~100자여야 합니다. 성공하면 `GET /api/user/me`와 같은 형식으로 저장된 프로필을 반환합니다.
- 현재 비밀번호는 공백을 제거하지 않고 저장된 BCrypt 해시와 대조합니다. 새 비밀번호는 8~72자이며 ASCII `!`부터 `~`까지(0x21~0x7E)만 허용합니다. 한글, 공백, 제어 문자는 허용하지 않습니다. 새 비밀번호는 BCrypt 해시로 저장하며 기존 JWT는 유지합니다.

| HTTP | code | 처리 |
| --- | --- | --- |
| 400 | INVALID_REQUEST | 필수 값 누락, 공백뿐인 닉네임, 길이 또는 새 비밀번호 문자 규칙 위반 등 입력값을 확인합니다. |
| 400 | INVALID_CURRENT_PASSWORD | 현재 비밀번호가 일치하지 않습니다. 로그인 상태를 유지하고 다시 입력받습니다. |
| 401 | UNAUTHORIZED | 인증이 없거나 유효하지 않습니다. 다시 로그인합니다. |

오류 예시 `{"code":"INVALID_CURRENT_PASSWORD","message":"현재 비밀번호를 확인해 주세요."}`

## 이번 구현에서 정한 정책과 통합할 부분

- Google 콜백과 일회용 교환 경로, 세션 제한 시간, 방장 탈퇴 정책은 노션의 미정 항목에 대한 구현안입니다.
- Google 가입은 PENDING → ACTIVE → WITHDRAWN, 아이디 가입은 ACTIVE → WITHDRAWN입니다. 방장은 위임 또는 방 삭제 후 탈퇴합니다. 탈퇴하면 개인 정보를 비우고 구글 연결을 해제하며 친구, 멤버십, 발급한 미사용 초대, 읽기 위치를 정리합니다. 작성 기록은 유지합니다. 탈퇴한 계정은 작성자 표시 시 별도로 처리해야 합니다.
- JWT는 HS256, 문자열 sub(사용자 ID), iat, exp, jti를 사용합니다. 로그아웃하면 해당 jti를 revoked_access_token에 기록해 해당 토큰만 거부하고 이후 로그아웃 시 만료된 행을 정리합니다.
- 채팅 HTTP와 STOMP CONNECT는 AccessTokens.verify를 사용합니다. 기존 소켓은 사용자 ID, jti, 만료 시각으로 구독·전송·수신 시점에 계정과 토큰 상태를 확인합니다. 폐기된 세션에는 메시지를 전달하지 않습니다. 로그아웃 시 프론트에서도 해당 소켓을 닫아 주세요.
- AuthTests는 구글 응답을 모의 처리합니다. ChatLoginTests는 테스트 회원으로 실제 HTTP 로그인과 WebSocket 연결, 로그아웃 후 송수신 차단을 검증합니다. 실제 Google 인증과 브라우저 쿠키는 별도로 확인합니다.
