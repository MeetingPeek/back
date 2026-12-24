-- MeetingPeek 테이블 (ERD 통합안 1217-2110 기준)
-- 서버를 켤 때마다 실행돼요 (spring.sql.init.mode: always). 그래서 모든 문장은 여러 번 실행해도 괜찮게 씁니다.
-- 테이블 구조를 바꾼 뒤에는 로컬 DB를 지우고 다시 켜세요: docker compose down -v

-- 유저 (USER는 PostgreSQL 예약어라 users)
CREATE TABLE IF NOT EXISTS users (
    user_id       INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    nickname      VARCHAR(100),                           -- 가입 완료 시 필수
    login_id      VARCHAR(64)  UNIQUE,                    -- 가입 완료 시 필수
    password_hash VARCHAR(255),                           -- BCrypt 해시, Google 전용 계정은 NULL
    google_sub    VARCHAR(255) UNIQUE,           -- Google OAuth 고유 식별자
    email         VARCHAR(255),
    status        VARCHAR(20)  NOT NULL DEFAULT 'PENDING', -- PENDING / ACTIVE / WITHDRAWN
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_seen_at  TIMESTAMPTZ                             -- 마지막 접속 시각 (F-026)
);

ALTER TABLE users ALTER COLUMN google_sub DROP NOT NULL;

CREATE TABLE IF NOT EXISTS auth_attempt (
    attempt_key TEXT PRIMARY KEY,
    attempts INT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS auth_attempt_expiry ON auth_attempt (expires_at);

-- 로그아웃한 JWT의 식별자만 만료까지 차단합니다.
CREATE TABLE IF NOT EXISTS revoked_access_token (
    token_id VARCHAR(64) PRIMARY KEY,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS revoked_access_token_expiry ON revoked_access_token (expires_at);

-- 친구 (요청자, 수신자 한 쌍에 한 줄)
CREATE TABLE IF NOT EXISTS friend (
    requester_user_id INT         NOT NULL REFERENCES users (user_id),
    receiver_user_id  INT         NOT NULL REFERENCES users (user_id),
    status            VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    responded_at      TIMESTAMPTZ,
    PRIMARY KEY (requester_user_id, receiver_user_id)
);

-- 워크스페이스와 1:1 채팅이 공유하는 채팅방
CREATE TABLE IF NOT EXISTS chatting_room (
    chatting_room_id   INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    chatting_room_name VARCHAR(100) NOT NULL,
    owner_id           INT          NOT NULL REFERENCES users (user_id), -- 방장, 워크스페이스 멤버 중 한 명
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- 워크스페이스 (대표 채팅방 ID를 그대로 씀)
CREATE TABLE IF NOT EXISTS work_space (
    chatting_room_id INT PRIMARY KEY REFERENCES chatting_room (chatting_room_id)
);

-- 항상 작은 사용자 ID를 먼저 저장해 친구 쌍마다 하나의 방만 둔다.
CREATE TABLE IF NOT EXISTS direct_chat (
    chatting_room_id INT PRIMARY KEY REFERENCES chatting_room (chatting_room_id),
    first_user_id    INT NOT NULL REFERENCES users (user_id),
    second_user_id   INT NOT NULL REFERENCES users (user_id),
    CHECK (first_user_id < second_user_id),
    UNIQUE (first_user_id, second_user_id)
);
CREATE INDEX IF NOT EXISTS idx_direct_chat_second_user ON direct_chat (second_user_id);

CREATE TABLE IF NOT EXISTS work_space_member (
    chatting_room_id INT         NOT NULL REFERENCES work_space (chatting_room_id),
    user_id          INT         NOT NULL REFERENCES users (user_id),
    joined_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (chatting_room_id, user_id)
);

CREATE SEQUENCE IF NOT EXISTS workspace_activity_seq;
ALTER TABLE work_space_member ADD COLUMN IF NOT EXISTS activity_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE work_space_member ADD COLUMN IF NOT EXISTS seen_activity_id BIGINT NOT NULL DEFAULT 0;

-- 워크스페이스 초대 (친구 초대와 링크 초대)
CREATE TABLE IF NOT EXISTS chatting_room_invitation (
    invitation_id     INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    chatting_room_id  INT         NOT NULL REFERENCES work_space (chatting_room_id),
    requester_user_id INT         NOT NULL REFERENCES users (user_id), -- 초대 생성자
    receiver_user_id  INT                  REFERENCES users (user_id), -- 직접 초대 대상자 또는 링크 응답자
    token_hash        CHAR(64)    NOT NULL UNIQUE,
    status            VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at        TIMESTAMPTZ NOT NULL,
    responded_at      TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_pending_room_invites
    ON chatting_room_invitation (receiver_user_id, chatting_room_id, expires_at)
    WHERE status = 'PENDING' AND receiver_user_id IS NOT NULL;

-- 워크스페이스 공용 채팅과 1:1 채팅 (회의 이벤트와 별도)
CREATE TABLE IF NOT EXISTS chatting_message (
    chat_id            INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    chatting_room_id   INT         NOT NULL REFERENCES chatting_room (chatting_room_id),
    chatting_sender_id INT                  REFERENCES users (user_id), -- 탈퇴하면 비어 있을 수 있음
    content            TEXT        NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE chatting_message ADD COLUMN IF NOT EXISTS peek_cards JSONB;

-- 질문 저장과 같은 트랜잭션에서 등록한다. 재시작해도 만료된 작업을 다시 처리할 수 있다.
CREATE TABLE IF NOT EXISTS workspace_peek_question (
    question_id INT PRIMARY KEY REFERENCES chatting_message(chat_id) ON DELETE CASCADE,
    lease_token UUID,
    lease_until TIMESTAMPTZ NOT NULL DEFAULT '-infinity'
);

-- 1:1 채팅 참여자별로 읽은 마지막 메시지 위치를 보관한다.
CREATE TABLE IF NOT EXISTS direct_chat_read (
    chatting_room_id INT NOT NULL REFERENCES direct_chat (chatting_room_id) ON DELETE CASCADE,
    user_id          INT NOT NULL REFERENCES users (user_id),
    last_message_id  INT NOT NULL,
    PRIMARY KEY (chatting_room_id, user_id)
);

-- 회의
CREATE TABLE IF NOT EXISTS meeting (
    meeting_id       INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    chatting_room_id INT          NOT NULL REFERENCES work_space (chatting_room_id),
    title            VARCHAR(150) NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- 기존 회의의 작성자는 알 수 없으므로 NULL로 남긴다.
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS creator_id INT REFERENCES users (user_id) ON DELETE SET NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS minutes TEXT;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS agents_ended_at TIMESTAMPTZ;

-- 회의 채팅방 (회의 ID를 그대로 씀)
CREATE TABLE IF NOT EXISTS meeting_chat (
    meeting_id INT PRIMARY KEY REFERENCES meeting (meeting_id)
);

CREATE TABLE IF NOT EXISTS meeting_chat_message (
    meeting_chat_id        INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    meeting_id             INT         NOT NULL REFERENCES meeting_chat (meeting_id),
    meeting_chat_sender_id INT                  REFERENCES users (user_id),
    content                TEXT        NOT NULL,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 캔버스 요소의 최신 상태 (현재 화면은 여기서 바로 읽음)
CREATE TABLE IF NOT EXISTS canvas_element (
    element_id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    meeting_id INT         NOT NULL REFERENCES meeting (meeting_id),
    type       VARCHAR(30) NOT NULL,
    data       JSONB       NOT NULL,           -- 좌표, 크기, 내용
    version    INT         NOT NULL DEFAULT 0, -- 수정 버전
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at TIMESTAMPTZ
);

-- 통합 이벤트 로그: 채팅과 캔버스 변경이 회의별 공통 순번을 씀
CREATE TABLE IF NOT EXISTS event (
    event_id        INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    meeting_id      INT         NOT NULL REFERENCES meeting (meeting_id),
    sequence_no     BIGINT      NOT NULL,
    type            VARCHAR(30) NOT NULL,
    payload         JSONB,                                                  -- 캔버스 변경 내용. 채팅은 메시지 ID만 참조
    user_id         INT                  REFERENCES users (user_id),
    meeting_chat_id INT                  REFERENCES meeting_chat_message (meeting_chat_id),
    element_id      INT                  REFERENCES canvas_element (element_id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (meeting_id, sequence_no)                                        -- 같은 회의에서 순번이 겹치지 않게
);

-- 캔버스 재시도 판별용. 원문 대신 요청의 해시만 보관한다.
ALTER TABLE event ADD COLUMN IF NOT EXISTS operation_id VARCHAR(100);
ALTER TABLE event ADD COLUMN IF NOT EXISTS operation_hash BYTEA;
CREATE UNIQUE INDEX IF NOT EXISTS event_operation_uq
    ON event (meeting_id, user_id, operation_id) WHERE operation_id IS NOT NULL;

-- 회의별로 마지막으로 읽은 위치 (AI 캐치업 시작점)
CREATE TABLE IF NOT EXISTS my_watching_history (
    user_id            INT         NOT NULL REFERENCES users (user_id),
    meeting_id         INT         NOT NULL REFERENCES meeting (meeting_id),
    last_read_event_id INT         NOT NULL REFERENCES event (event_id),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, meeting_id)
);

-- 기존 메시지를 유지하면서 새 메시지에 재전송 식별자를 추가한다.
ALTER TABLE chatting_message ADD COLUMN IF NOT EXISTS client_message_id VARCHAR(100);
ALTER TABLE meeting_chat_message ADD COLUMN IF NOT EXISTS client_message_id VARCHAR(100);

CREATE UNIQUE INDEX IF NOT EXISTS chatting_message_client_id_uq
    ON chatting_message (chatting_room_id, chatting_sender_id, client_message_id);
CREATE UNIQUE INDEX IF NOT EXISTS meeting_chat_message_client_id_uq
    ON meeting_chat_message (meeting_id, meeting_chat_sender_id, client_message_id);
CREATE INDEX IF NOT EXISTS chatting_message_history_idx
    ON chatting_message (chatting_room_id, chat_id);
CREATE INDEX IF NOT EXISTS work_space_member_user_idx
    ON work_space_member (user_id, chatting_room_id);
CREATE INDEX IF NOT EXISTS meeting_workspace_idx
    ON meeting (chatting_room_id, meeting_id);
CREATE UNIQUE INDEX IF NOT EXISTS event_chat_message_uq
    ON event (meeting_id, meeting_chat_id) WHERE type = 'CHAT';
CREATE UNIQUE INDEX IF NOT EXISTS event_created_element_uq
    ON event (meeting_id, element_id) WHERE type = 'ELEMENT_CREATE';

CREATE TABLE IF NOT EXISTS meeting_agent_invite (
    invite_id          INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    meeting_id         INT NOT NULL REFERENCES meeting (meeting_id) ON DELETE CASCADE,
    owner_user_id      INT NOT NULL REFERENCES users (user_id),
    service_name       VARCHAR(40) NOT NULL,
    mode               VARCHAR(20) NOT NULL CHECK (mode IN ('API', 'BROWSER')),
    read_only          BOOLEAN NOT NULL DEFAULT FALSE,
    role_prompt        VARCHAR(300) NOT NULL DEFAULT '',
    token_hash         CHAR(64) NOT NULL UNIQUE,
    session_token_hash CHAR(64) UNIQUE,
    status             VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    claim_expires_at   TIMESTAMPTZ,
    expires_at         TIMESTAMPTZ NOT NULL,
    joined_at          TIMESTAMPTZ,
    last_seen_at       TIMESTAMPTZ,
    revoked_at         TIMESTAMPTZ,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- 초기 버전의 REVOKED 행과 제약도 기존 초대를 보존한 채 전환한다.
ALTER TABLE meeting_agent_invite DROP CONSTRAINT IF EXISTS meeting_agent_invite_status_check;
UPDATE meeting_agent_invite SET status = 'REMOVED' WHERE status = 'REVOKED';
-- 기존 5분 기한이 지난 미사용 링크는 되살리지 않는다.
UPDATE meeting_agent_invite SET claim_expires_at = expires_at
WHERE mode = 'BROWSER' AND expires_at > statement_timestamp()
  AND (status = 'CONNECTED' OR (status = 'PENDING' AND claim_expires_at > statement_timestamp()))
  AND claim_expires_at IS DISTINCT FROM expires_at;
ALTER TABLE meeting_agent_invite ADD CONSTRAINT meeting_agent_invite_status_check
    CHECK (status IN ('PENDING', 'CONNECTED', 'LEFT', 'REMOVED', 'EXPIRED'));
CREATE INDEX IF NOT EXISTS meeting_agent_room_idx ON meeting_agent_invite (meeting_id, owner_user_id);
CREATE INDEX IF NOT EXISTS meeting_agent_expiry_idx ON meeting_agent_invite (expires_at) WHERE status = 'CONNECTED';

ALTER TABLE meeting_chat_message ADD COLUMN IF NOT EXISTS agent_invite_id INT
    REFERENCES meeting_agent_invite (invite_id) ON DELETE SET NULL;
-- 사람의 client_message_id 고유 인덱스와 독립적으로 초대별 재전송을 판별한다.
ALTER TABLE meeting_chat_message ADD COLUMN IF NOT EXISTS agent_client_message_id VARCHAR(100);
CREATE UNIQUE INDEX IF NOT EXISTS meeting_agent_message_uq
    ON meeting_chat_message (agent_invite_id, agent_client_message_id) WHERE agent_invite_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS meeting_agent_rate_idx
    ON meeting_chat_message (agent_invite_id, created_at) WHERE agent_invite_id IS NOT NULL;
