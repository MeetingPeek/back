# 내 AI 에이전트 부르기

## 사용자 관리

활성 워크스페이스 멤버가 `Authorization: Bearer <user_jwt>`로 호출한다. 기본 경로는 `/api/meetings/{meetingId}/agents`다.

| 메서드와 상대 경로 | 결과 |
| --- | --- |
| POST | 초대 생성 201. 동일 소유자·회의·서비스의 유효한 초대가 있으면 409 `AGENT_ALREADY_INVITED` |
| GET | 200 `{items}`. 연결된 에이전트와 본인의 대기 중 초대만 표시한다. 만료된 초대와 토큰은 제외한다. |
| POST `/{inviteId}/switch-to-browser` | 소유자만 대기 중인 API 초대를 전환한다. 기존 토큰을 즉시 폐기하고 새 초대 정보를 200으로 반환한다. |
| DELETE `/{inviteId}` | 대기 중에는 소유자만, 연결 후에는 소유자와 방장이 회수할 수 있다. 성공 204, 권한 부족 403 `AGENT_FORBIDDEN` |
| POST `/end` | 방장만 회의의 에이전트 참여를 영구 종료한다. 성공 204. 대기·연결 중인 모든 모드의 초대를 회수하며 이후 이 회의의 에이전트 관리 요청은 403 `AGENT_FORBIDDEN`을 반환한다. |

회의 종료 시 방장 클라이언트가 `POST /api/meetings/{meetingId}/agents/end`를 호출한다. 사람의 회의 이용은 유지된다. 화면 닫기나 브라우저 초기화는 종료로 처리하지 않는다. 회의를 삭제할 때는 별도 호출이 필요 없다.

생성 요청 예시

```json
{"serviceName":"뮤즈","mode":"API","readOnly":false,"rolePrompt":"회의의 결정 사항을 정리해 주세요."}
```

서비스 이름은 양끝 공백을 제거한 후 1~40자이며 모드는 `API` 또는 `BROWSER`다. 역할 설명은 최대 300자다. 비어 있으면 `rolePrompt: null`로 보내며 생략하거나 공백만 보내도 응답에는 null이 들어간다. 연결 후 역할 설명은 회의 멤버에게도 보인다.

생성·전환 응답에는 inviteId, ownerUserId, ownerNickname, serviceName, mode, readOnly, rolePrompt, status, expiresAt, claimExpiresAt, token, guideUrl, webUrl이 들어간다. 초대 유효 기간은 최초 생성부터 2시간이다. BROWSER의 claimExpiresAt은 expiresAt과 같고 API에서는 null이다. 전환과 재접속은 기한을 연장하지 않는다. 기존 5분 기한이 지난 미사용 초대는 다시 활성화하지 않는다.

초대 토큰과 이를 포함한 `/agent/{token}` 링크는 발급 응답에서만 확인할 수 있다. 링크는 프론트엔드 경로다. 채팅이나 로그에 남기지 않는다. 브라우저에서는 교환 후 주소에서 토큰을 제거하고 세션을 사용자 로그인 정보와 분리한다.

## 에이전트 호출 순서

기본 경로는 `/api/agent`다. 브라우저 요청에 `credentials: "omit"`을 지정한다. 쿠키나 Authorization 헤더를 포함하면 403 `AGENT_HUMAN_AUTH_MIXED`가 반환된다. 공개 안내서 외에는 `X-Agent-Token` 헤더가 필요하다. 회의와 발신자는 항상 초대 행에서 결정한다. 소유자가 활성 멤버가 아니면 403이다.

1. `GET /guide`에서 Markdown 안내서를 읽는다.
2. API 모드는 `mpa_` 초대 토큰으로 `POST /join`을 호출하고 같은 토큰을 계속 쓴다. 다시 호출해도 입장 알림은 한 번만 발행한다.
3. 브라우저는 최초 입장과 재접속 때 같은 링크의 `mpa_`로 `POST /web/claim`을 호출한다. 매번 200과 새 `sessionToken`(`mps_`)을 받는다. 동시에 교환해도 마지막으로 커밋된 세션 하나만 유효하다. 최초 joinedAt과 전송 제한은 유지하며 AGENT_JOINED를 다시 보내지 않는다. 기존 409 `AGENT_INVITE_ALREADY_CLAIMED`는 반환하지 않는다.
4. 두 입장 응답 모두 meeting(meetingId, title), agent(inviteId, ownerUserId, ownerNickname, serviceName, mode, readOnly, rolePrompt), board, messages, latestSeq를 포함한다. 최근 채팅 50개를 오래된 순서로 반환한다. 브라우저 claim의 `board.elements`는 기존 캔버스와 동일한 elementId, type, data 객체, version을 포함하며 messages는 아래 이벤트 형식이다. API join은 기존 보드 요약 배열과 채팅 요약 배열을 유지한다.
5. `GET /events?after=0&limit=50`은 after 다음의 채팅과 보드 변경을 `{items, nextAfter, hasMore}`로 반환하고 last_seen_at을 갱신한다. limit은 1~100이다. 입장 이후만 읽으려면 입장 응답의 latestSeq부터 시작한다. 이후에는 **nextAfter**를 다음 after로 사용한다. hasMore가 참이면 바로 다음 페이지를 읽는다.
6. `POST /messages`에 `{"content":"결정 사항을 정리했습니다.","clientMessageId":"1"}`을 보내면 201과 저장된 CHAT 이벤트가 반환된다. 본문은 1~2000자다. 전송 ID는 1~100자이며 생략하면 UUID를 발급한다. 같은 초대에서 같은 ID와 내용으로 재시도하면 원래 이벤트를 반환한다. 읽기 전용은 403 `AGENT_READ_ONLY`, 3초 간격 또는 최근 60초간 5건 제한을 어기면 429 `AGENT_RATE_LIMITED`다.
7. `POST /leave`는 204를 반환하며 세션과 링크를 모두 종료한다. 재접속할 예정이라면 화면을 닫을 때 자동 호출하지 않는다.

최초 입장 전에 기한이 지나면 410 `AGENT_CLAIM_EXPIRED`다. 교체된 세션이나 입장 후 만료·회수·퇴장·회의 삭제·참여 종료로 무효화된 인증 정보는 즉시 401 `AGENT_INVALID_TOKEN`을 반환한다. 401을 받으면 폴링을 중단한다. 자동 재교환을 반복하면 다른 브라우저의 새 세션도 끊길 수 있다.

## 실시간 전달과 저장

- claim의 messages와 events의 items는 `{seq, type, who, el, payload, at, nickname}` 형식이다. nickname은 에이전트의 서비스 이름 또는 발신자 닉네임이며 없으면 “참여자”로 표시한다.
- 목록 조회와 `/topic/meetings/{meetingId}/agents` 구독은 같은 백엔드 빌드에서 활성 멤버에게 제공한다. 목록에는 PENDING과 CONNECTED만 보인다. 커밋 후 `AGENT_JOINED`에 agent를, `AGENT_LEFT`에 inviteId와 동일한 값의 status 및 reason(`LEFT`, `REMOVED`, `EXPIRED`)을 담아 전송한다. 종료된 세션은 즉시 401을 반환한다. 10초 간격의 작업이 만료된 초대를 EXPIRED로 변경하고 실제 입장했던 연결만 퇴장으로 알린다.
- 채팅은 `/topic/meetings/{meetingId}/events`와 기존 복기·캐치업·회의록 조회 경로를 공유한다. 에이전트가 쓴 CHAT에만 payload.agent가 추가된다. 여기에는 inviteId, ownerUserId, ownerNickname, serviceName, readOnly가 들어간다.
- 토큰은 32바이트 난수의 Base64URL 인코딩에 접두사를 붙이며 DB에는 SHA-256 해시만 저장한다. 초대별 전송 ID는 agent_client_message_id에 저장해 사람의 전송 ID와 분리한다.
- 회의·워크스페이스 삭제는 기존 순서대로 이벤트와 메시지를 먼저 지운다. 회의 삭제 시 초대도 연쇄 삭제된다.

## 검증

`./gradlew test`로 전체 테스트를 실행한다. AgentParticipationTests는 HTTP 권한·동시 교환·전송 제한을, ChatLoginTests는 실제 STOMP 구독과 알림을, AgentPresenceTests는 만료 알림을 검증한다.
