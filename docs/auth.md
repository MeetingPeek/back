# 인증 API 연동 · WBS 3.1

[이슈 #6](https://github.com/MeetingPeek/back/issues/6) · [노션 API 초안](https://app.notion.com/p/43922813cc4581a598b1c636e7765e2e)

## 로컬 설정

Java 21과 PostgreSQL을 준비하고 back/.env에 .env.example의 설정을 반영합니다. 비밀값은 서버에서만 사용합니다.

- Google Cloud의 웹 애플리케이션 OAuth 클라이언트에 리디렉션 URI `http://localhost:8080/api/user/login/google/callback`을 등록합니다. GOOGLE_REDIRECT_URI가 정확히 일치해야 합니다. GOOGLE_CLIENT_ID와 GOOGLE_CLIENT_SECRET을 설정합니다.
- AUTH_FRONTEND_ORIGIN 기본값은 `http://localhost:5173`입니다. 경로나 마지막 슬래시 없이 설정합니다. 개발 중 브라우저에서는 프론트와 서버 모두 localhost를 사용합니다.
- CHAT_JWT_SECRET_BASE64는 인증과 채팅에서 함께 사용합니다. 로컬에서 새 키가 필요하면 `openssl rand -base64 32` 결과를 .env에 저장합니다. 키가 없으면 토큰을 발급하지 않습니다.
- 서버를 back에서 `./gradlew bootRun`으로 실행합니다. 실제 Google 로그인을 확인할 때는 등록된 테스트 계정을 사용합니다. [Google 웹 서버 OAuth 안내](https://developers.google.com/identity/protocols/oauth2/web-server)

## 프론트 연동 순서

1. 로그인 버튼에서 브라우저를 `http://localhost:8080/api/user/login/google`로 이동합니다. fetch로 시작하지 않습니다.
2. 서버가 콜백의 state를 확인하고 인증 코드를 Google 토큰으로 교환한 뒤 UserInfo에서 sub와 인증된 이메일을 읽습니다. 취소나 교환 실패 시 프론트 `/login?error=google`로 이동합니다. state 불일치는 400입니다.
3. 신규 또는 가입 미완료 사용자는 프론트 `/signup`으로 이동합니다. 가입 폼을 POST /api/user/signup으로 제출합니다. 기존 회원은 `/auth/callback`에서 POST /api/user/login/google/exchange를 한 번 호출합니다. 두 요청에 `credentials: 'include'`를 설정합니다. HttpOnly 쿠키 signupSession은 브라우저가 관리합니다. 가입은 10분, 교환은 60초의 세션 유휴 제한을 적용합니다. 서버 재시작 시 다시 인증합니다.
4. 성공 응답의 accessToken을 `Authorization: Bearer <accessToken>`으로 보내 GET /api/user/me로 사용자를 확인하고 워크스페이스로 이동합니다. 새로고침 시에도 유효한 토큰으로 조회하고 401이면 로그인 화면으로 돌아갑니다. 토큰을 URL에 넣지 않습니다.
5. 로그아웃하면 클라이언트도 소켓을 닫고 토큰과 로그인 상태를 지웁니다. 자동 재발급은 없습니다.

| 요청 | JSON 본문 또는 인증 | 성공 |
| --- | --- | --- |
| GET /api/user/login/google | 없음 | 302 Google 인증 |
| GET /api/user/login/google/callback | Google이 code, state 전달 | 302 프론트 이동 |
| POST /api/user/signup | 가입 세션과 `{"loginId":"jiho","password":"<비밀번호>","nickname":"지호"}` | 201 토큰 |
| POST /api/user/login | `{"loginId":"jiho","password":"<비밀번호>"}` | 200 토큰 |
| POST /api/user/login/google/exchange | 기존 회원의 콜백 세션 | 200 토큰 |
| GET /api/user/me | Bearer | 200 `{"userId":5,"loginId":"jiho","nickname":"지호"}` |
| POST /api/user/logout | Bearer | 204 빈 응답 |
| DELETE /api/user/me | Bearer | 204 빈 응답 |

토큰 응답의 기본 예시는 `{"accessToken":"<JWT>","tokenType":"Bearer","expiresIn":43200}`입니다.
서버 설정 `meetingpeek.auth.access-token-ttl-seconds` 또는 환경 변수 `AUTH_ACCESS_TOKEN_TTL_SECONDS`에 양의 정수(초)를 지정합니다. 기본값은 12시간입니다.
새로 발급하는 JWT의 `exp - iat`와 응답의 `expiresIn`에 같은 값을 적용합니다. 기존 토큰의 만료 시각은 그대로이며 로그아웃한 토큰은 `revoked_access_token`을 통해 즉시 차단합니다.

## 가입과 비밀번호 로그인

- 신규 가입 시 아이디는 4~20자, 비밀번호는 8~72자입니다. 둘 다 공백을 제외한 출력 가능 ASCII 문자(`!`부터 `~`까지)만 허용합니다. 위반 시 400 `INVALID_REQUEST`입니다. 아이디는 소문자로 저장하며 대소문자만 다른 중복 가입도 거절합니다. 닉네임은 한글을 포함해 최대 100자이고 공백만 입력할 수 없습니다.
- 로그인은 기존 한글 및 짧은 아이디와 비밀번호를 지원합니다. 아이디는 최대 64자이며 앞뒤 공백을 제거합니다. 신규 규격 아이디는 기존 대소문자가 정확히 일치하는 계정을 먼저 찾고 없으면 소문자로 조회합니다. 비밀번호는 변경 없이 BCrypt로 확인합니다(UTF-8 최대 72바이트).
- 같은 아이디로 1~9회 연속 실패하면 401 `INVALID_CREDENTIALS`, 10번째부터는 맞는 비밀번호에도 429 `{"code":"GOOGLE_LOGIN_REQUIRED","message":"비밀번호를 여러 번 틀렸어요. 구글로 로그인해 본인 확인을 해 주세요."}`를 반환합니다. 기존 로그인 세션은 유지됩니다.
- 비밀번호 로그인 성공 또는 해당 계정의 `POST /api/user/login/google/exchange` 성공 시 횟수를 초기화합니다. 차단된 회원은 구글 로그인 교환을 완료해야 합니다.
- PostgreSQL `login_attempt`에 아이디별 횟수를 저장하고 행 잠금으로 동시 요청을 직렬화합니다. 미등록 아이디도 같은 응답을 받습니다. 마지막 시도 후 하루가 지난 미등록 기록은 로그인 요청마다 최대 100개씩 정리합니다. 신규 가입 시 해당 아이디의 이전 실패 기록을 삭제합니다. 기존 DB는 서버 재시작 시 테이블이 추가되며 초기화할 필요가 없습니다.

실패는 `{"code":"...","message":"..."}` 형식입니다. 400 INVALID_REQUEST, 401 SIGNUP_SESSION_INVALID 또는 INVALID_CREDENTIALS 또는 UNAUTHORIZED, 409 LOGIN_ID_ALREADY_EXISTS 또는 WORKSPACE_OWNER, 503 GOOGLE_AUTH_UNAVAILABLE 또는 AUTH_UNAVAILABLE을 처리합니다. 가입 아이디가 중복되면 같은 세션에서 수정 후 다시 제출합니다.

## 이번 구현에서 정한 정책과 통합할 부분

- Google 콜백과 일회용 교환 경로, 세션 제한 시간, 방장 탈퇴 정책은 노션의 미정 항목에 대한 구현안입니다.
- users 상태는 PENDING → ACTIVE → WITHDRAWN입니다. 방장은 위임 또는 방 삭제 후 탈퇴합니다. 탈퇴하면 개인 정보를 비우고 구글 연결을 해제하며 친구, 멤버십, 발급한 미사용 초대, 읽기 위치를 정리합니다. 작성 기록은 유지합니다. 탈퇴한 계정은 작성자 표시 시 별도로 처리해야 합니다.
- JWT는 HS256, 문자열 sub(사용자 ID), iat, exp, jti를 사용합니다. 로그아웃하면 해당 jti를 revoked_access_token에 기록해 해당 토큰만 거부하고 이후 로그아웃 시 만료된 행을 정리합니다.
- 채팅 HTTP와 STOMP CONNECT는 AccessTokens.verify를 사용합니다. 기존 소켓은 사용자 ID, jti, 만료 시각으로 구독·전송·수신 시점에 계정과 토큰 상태를 확인합니다. 폐기된 세션에는 메시지를 전달하지 않습니다. 로그아웃 시 프론트에서도 해당 소켓을 닫아 주세요.
- AuthTests는 구글 응답을 모의 처리합니다. ChatLoginTests는 테스트 회원으로 실제 HTTP 로그인과 WebSocket 연결, 로그아웃 후 송수신 차단을 검증합니다. 실제 Google 인증과 브라우저 쿠키는 별도로 확인합니다.
