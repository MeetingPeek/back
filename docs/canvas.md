# 현재 캔버스 조회 · F-011

[이슈 #11](https://github.com/MeetingPeek/back/issues/11) · [조회 명세](https://app.notion.com/p/43922813cc458012a7e5cc0e4c7ec937)

워크스페이스의 활성 멤버가 회의를 열 때 호출한다. 회의 ID로 소속 워크스페이스를 찾고 JWT에서 요청자를 확인한다.

```http
GET /api/meetings/34/canvas
Authorization: Bearer <accessToken>
```

200 응답 예시

```json
{
  "elements": [
    {"elementId":4,"type":"TEXT","data":{"x":20,"y":30,"z":1,"text":"결정 사항"},"version":1},
    {"elementId":7,"type":"STROKE","data":{"x":10,"y":5,"width":4,"height":9,"z":0,"points":[[0,0],[4,9]]},"version":0}
  ],
  "lastAppliedSeq":80
}
```

- elements는 삭제되지 않은 요소만 elementId 오름차순으로 담는다. 화면은 z가 큰 요소를 앞에 그리고, z가 같으면 elementId가 큰 요소를 앞에 그린다. 예시에서는 TEXT가 STROKE보다 앞에 보인다.
- elementId는 PostgreSQL이 부여하는 정수다. version은 해당 요소의 수정 버전이며 0부터 시작한다.
- lastAppliedSeq는 요소 목록과 같은 시점에 읽은 **회의 전체**의 마지막 이벤트 순번이다. 채팅도 포함한다. 이벤트가 없으면 0이다. 요소를 전부 삭제해도 순번은 유지된다.
- 회의 생성 응답의 초기 canvas.seq는 기존 계약대로 0이다. 이 조회 API는 lastAppliedSeq를 사용한다.
- 인증 실패는 401 UNAUTHORIZED, 워크스페이스 비멤버는 403 FORBIDDEN, 존재하지 않는 회의는 404 NOT_FOUND다. 오류 본문은 공통 형식인 `{"code":"FORBIDDEN","message":"접근 권한이 없습니다."}`을 따른다.

## 요소 데이터

data는 JSON 객체다. DB의 JSONB를 문자열로 한 번 더 감싸지 않는다. 아래는 front의 src/canvas/schema.js와 맞춘 조회 규격이다. 기존 데이터에 빠진 속성은 화면에서 기본값을 채운다.

| API type | 화면 type | 공통 속성 외 data 필드 |
| --- | --- | --- |
| MEMO | memo | text, fontSize, textAlign, textColor, fill |
| TEXT | text | text, fontSize, textAlign, textColor |
| TABLE | table | cells, columnWidths, rowHeights |
| RECT | rect | fill |
| ELLIPSE | ellipse | fill |
| DIAMOND | diamond | fill (RECT, ELLIPSE와 같은 기본값 white) |
| ARROW | arrow | points에 정확히 두 점, 시작점 연결 startLink와 끝점 연결 endLink |
| STROKE | stroke | points에 순서대로 그린 펜 좌표 |

- 공통 필드는 왼쪽 위 위치 x, y와 음수가 아닌 width, height, 앞뒤 순서 z다. points는 이 위치를 기준으로 한 상대 좌표 [dx, dy]의 배열이다. 예시의 마지막 점은 캔버스 좌표 (14, 14)다.
- z는 -1,000,000 이상 1,000,000 이하의 정수다. 생성 시 생략하면 0으로 저장하고, 기존 데이터에 없으면 화면에서 0으로 읽는다. 소수, 문자열, null, 범위 밖 값은 `INVALID_REQUEST`로 거절한다.
- 글자 크기는 12~72, 정렬은 left, center, right다. 색상은 이름으로 저장한다. 배경은 yellow, blue, green, pink, white, none, 글자는 ink, white, yellow, blue, green, pink를 지원한다.
- 조회 시 소문자 종류도 대문자로 변환하고 기존 회의 테스트에 쓰인 NOTE는 MEMO로 읽는다. 화면에서 fromRow를 재사용할 때는 elementId를 element_id로, type을 소문자로 바꾼다. 화면 내부 ID는 문자열로 맞춘다.

### 화살표 연결

`ARROW`에만 다음과 같이 연결을 지정할 수 있다.

```json
{"points":[[0,0],[80,40]],"startLink":{"elementId":7,"x":1,"y":0.5},"endLink":null}
```

- 각 연결은 null 또는 elementId, x, y 세 필드만 가진 객체다. elementId는 1 이상의 정수이며 x, y는 각각 대상의 너비와 높이에 대한 0 이상 1 이하의 유한한 비율이다. 예시의 시작점은 요소 7의 오른쪽 변 중앙에 붙는다.
- 생성 시 생략한 연결은 null이다. 수정 시 null은 해당 연결을 끊고, 생략한 쪽은 유지한다. points와 연결을 함께 수정할 수 있다.
- 연결을 설정할 때 서버는 대상의 존재를 검사하지 않는다. 대상이 이동하면 화면이 연결 위치를 계산하며, 대상이 없으면 저장된 points를 사용한다.

## 실시간 연동 · #14

기존 /ws 연결에서 STOMP CONNECT에 Authorization 헤더를 보낸다. 회의 34를 기준으로 아래 채널을 사용한다.

| 동작 | 주소 | 용도 |
| --- | --- | --- |
| SUBSCRIBE | /topic/meeting/34 | 채팅과 확정 편집의 [공통 이벤트](meeting-events.md) |
| SUBSCRIBE | /user/queue/canvas-ack | 전송 세션의 성공·실패 응답 |
| SUBSCRIBE | /user/queue/errors | 본문 변환 오류 및 미리보기 오류 |
| SEND | /app/meeting/34/element | 아래 확정 작업 중 하나 |
| SEND / SUBSCRIBE | /app/meeting/34/preview → /topic/meeting/34/preview | 커서와 펜 미리보기, 서버가 보내는 접속·퇴장 알림 |

```jsonl
{"type":"ELEMENT_CREATE","clientOperationId":"a1","elementType":"MEMO","data":{"text":"안건"}}
{"type":"ELEMENT_UPDATE","clientOperationId":"a2","elementId":7,"data":{"x":20}}
{"type":"ELEMENT_UPDATE","clientOperationId":"a3","elementId":7,"baseVersion":1,"data":{"text":"확정 안건"}}
{"type":"ELEMENT_DELETE","clientOperationId":"a4","elementId":7,"baseVersion":2}
{"type":"ELEMENT_CREATE","clientOperationId":"a5","elementType":"MEMO","data":{"text":"안건"},"restoredFrom":{"elementId":12,"seq":40}}
```

- 생성 결과의 event.el이 실제 elementId다. 생성 확인 후 수정·삭제한다. 위치 등 본문 이외의 속성은 서버 순번이 늦은 값으로 덮고 나머지는 유지한다.
- z만 바꾸거나 화살표의 startLink, endLink, points를 수정할 때는 baseVersion을 생략할 수 있다. 수정 한 건마다 version이 1 증가한다. 수정 이벤트의 payload.data에는 바뀐 값만, payload.before.data에는 수정 전 속성 전체가 남는다.
- 메모·텍스트 본문과 표 셀·행 높이·열 너비를 수정할 때는 편집 기준 버전인 baseVersion이 필요하다. 삭제에는 삭제를 요청할 때 본 요소 버전이 필요하다. 버전이 달라졌으면 ERR_ELEMENT_VERSION_CONFLICT를 응답하며 변경과 이벤트를 저장하지 않는다.
- 만들기 되돌리기는 삭제 요청에 `undoCreate: true`를 보낸다. 요청자가 만든 요소이고 다른 참여자의 수정 이력이 없을 때만 허용하며, 그 외에는 `ERR_ELEMENT_CREATION_CHANGED`를 응답한다.
- 요소 삭제에 성공하면 서버가 연결된 화살표의 해당 끝점을 저장된 도형 위치에 고정하고 연결을 해제한다. 화살표 수정 이벤트와 요소 삭제 이벤트는 같은 트랜잭션에서 저장한다.
- 표의 cells는 행마다 열 수가 같은 문자열 배열이다. 행과 열은 각각 1~10개, 셀은 200자, 전체는 8,000자까지 허용한다. 셀을 수정할 때는 cells 전체를 보낸다.
- columnWidths와 rowHeights는 양수 배열이며 항목 수는 표의 열·행 수와 같다. 빠졌거나 빈 배열이면 균등하게 나눈다. 전체 표의 크기를 바꿔도 각 열과 행의 상대적인 크기는 유지된다.
- 응답은 {meetingId, clientOperationId, event, error}다. 성공 시 event를 방송과 같은 sync.receive에 넣고 seq로 중복을 걸러낸다. 실패 시 error.code와 error.message를 확인한다. 삭제된 요소는 ERR_ELEMENT_DELETED다. STOMP에서는 HTTP 상태 대신 오류 코드를 쓴다.
- clientOperationId는 영문·숫자·밑줄·하이픈 1~100자다. 같은 회의·사용자의 동일 요청 재시도는 기존 결과만 돌려준다. 같은 키로 내용을 바꾸면 ERR_OPERATION_REUSED다. 미확인 작업은 재연결 후 같은 키와 본문으로 다시 보낸다.

### 복원 출처 기록

요소를 복원할 때는 `ELEMENT_CREATE`의 `data`와 같은 단계에 선택 필드 `restoredFrom`을 보낸다. 서버는 요청의 `data`로 새 요소를 만들고 생성 이벤트에만 출처를 기록한다. 생략하면 기존 생성과 같다.

- `elementId`는 같은 회의에 있는 원본의 ID로 1 이상이어야 한다. 삭제된 원본도 허용한다. 종류는 대소문자를 구분하지 않고 예전 `NOTE`는 `MEMO`로 비교한다.
- `seq`는 1 이상의 회의 순번이다. 현재로 가져오기는 보고 있던 순번, 버린 아이디어 복원은 삭제 순번을 보낸다. 실행 취소와 다시 실행은 생략한다.
- 서버는 해당 순번 이하의 마지막 원본 이벤트 순번을 저장한다. 예시의 40번이 채팅이고 당시 원본의 마지막 변경이 38번이면 38을 기록한다. 생략하면 삭제를 포함한 최신 원본 이벤트를 사용한다. 재전송 시에는 처음 확정한 결과를 반환한다.
- 원본을 찾을 수 없거나 종류가 다르거나 해당 시점까지 원본 이벤트가 없으면 `INVALID_REQUEST`로 거절한다. 잘못된 ID·순번이나 수정·삭제 요청의 `restoredFrom`도 같은 오류로 처리하며 요소와 이벤트를 저장하지 않는다.

### 커서와 펜 미리보기

```jsonl
{"type":"CURSOR","points":[[100,80]]}
{"type":"STROKE_PREVIEW","strokeId":"p1","chunk":0,"points":[[100,80],[105,84]]}
{"type":"STROKE_CANCEL","strokeId":"p1"}
```

미리보기는 서버가 who를 붙인다. 캔버스 절대좌표를 한 묶음에 최대 64점씩 보내고, 완료 시 같은 strokeId를 clientOperationId로 사용해 상대좌표 STROKE를 생성한다. 확정 이벤트의 who와 payload.clientOperationId로 임시 선을 제거한다. 취소할 때만 STROKE_CANCEL을 보낸다. 최종 획은 최대 2,000점, 글은 10,000자, STOMP 프레임은 128 KiB 이하다.

### 위치 이동 중 본문 편집

메모·텍스트의 본문만 저장할 때는 기준 버전 이후의 변경 이력이 모두 있고, 변경된 속성이 위치(x, y)뿐이면 최신 좌표를 유지한 채 본문을 저장한다. 그사이 본문이 바뀌었거나 이력이 누락된 경우에는 충돌로 처리한다.

### 회의 접속자

로그인한 워크스페이스 멤버는 `GET /api/meetings/{meetingId}/participants`에 `Authorization: Bearer <JWT>`를 보내 현재 접속자를 조회한다. 해당 회의의 `/topic/meeting/{meetingId}/preview` 구독자만 사용자 ID 오름차순으로 반환한다. 접속자가 없으면 200과 함께 `[]`를 반환한다. 비멤버는 403 `FORBIDDEN`, 존재하지 않는 회의는 404 `NOT_FOUND`다.

```json
[{"userId":12},{"userId":23}]
```

같은 preview 채널로 서버가 보내는 접속·퇴장 이벤트는 다음과 같다. `who`는 인증된 사용자 ID다.

```jsonl
{"type":"JOIN","who":23}
{"type":"LEAVE","who":23}
```

- 한 사용자가 같은 회의의 preview를 처음 구독하면 JOIN, 마지막 구독을 해제하거나 마지막 연결이 끊기면 LEAVE를 보낸다. 여러 탭이나 같은 탭의 여러 구독은 한 명으로 집계한다.
- 구독 후 목록을 조회하고, 조회 중 받은 JOIN은 사용자 ID로 추가하고 LEAVE는 제거한다. 본인의 JOIN 수신 여부에 의존하지 않는다. 재연결하면 다시 구독한 뒤 목록을 조회한다.
- 접속 상태는 서버 한 대의 메모리에서 관리한다. JOIN과 LEAVE는 클라이언트가 전송하지 않으며 저장하거나 seq를 부여하지 않는다.

## 화면 동기화 및 복기

- 회의 채널을 먼저 구독하고 조회 중 도착한 이벤트를 보관한다. 기준이 80이면 순번 80 이하를 무시하고 81부터 차례로 적용한다. 채팅도 순번을 전진시킨다. 중간에 비면 누락된 이벤트부터 조회한다.
- 확정 조작은 요소 변경과 회의 이벤트를 한 트랜잭션에 기록하고 커밋 후 전파한다. UUID를 요청 대조용으로 쓸 경우 재전송에는 같은 값을 사용하고 영구 요소 ID와 분리한다.
- 커서와 펜 미리보기는 저장하거나 회의 순번을 발급하지 않는다. 획별 임시 ID와 묶음 순서로 미리보기를 그린다. 완료 시 전체 좌표를 담은 STROKE로 교체하고 취소·연결 끊김·시간 초과 시 임시 선을 지운다.
- 복기와 AI 캐치업은 같은 이력에서 근거를 다시 찾을 수 있어야 한다. 회의 ID와 순번, 시각, 작성자, 요소 또는 메시지 ID를 보존한다. 생성 시점의 속성, 수정한 값, 삭제 사실을 순서대로 재생해 당시 상태를 만든다. 채팅의 메시지 ID는 본문과 연결한다. AI가 인용한 회의와 순번으로 원본을 다시 열 때도 멤버 권한을 확인한다.
- 펜과 화살표는 텍스트만으로 의미를 알기 어렵다. 필요한 시점의 그림을 재구성할 수 있도록 상대 좌표, 크기, 순서와 스타일을 유지한다. 향후 AI 편집도 사용자 요청과 확정된 변경을 구분해 기록한다.
