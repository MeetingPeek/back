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
    {"elementId":4,"type":"TEXT","data":{"x":20,"y":30,"text":"결정 사항"},"version":1},
    {"elementId":7,"type":"STROKE","data":{"x":10,"y":5,"width":4,"height":9,"points":[[0,0],[4,9]]},"version":0}
  ],
  "lastAppliedSeq":80
}
```

- elements는 삭제되지 않은 요소만 elementId 오름차순으로 담는다. 뒤에 있는 요소를 위에 그린다.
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
| RECT | rect | fill |
| ELLIPSE | ellipse | fill |
| ARROW | arrow | points에 시작점과 끝점 |
| STROKE | stroke | points에 순서대로 그린 펜 좌표 |

- 공통 필드는 왼쪽 위 위치 x, y와 음수가 아닌 width, height다. points는 이 위치를 기준으로 한 상대 좌표 [dx, dy]의 배열이다. 예시의 마지막 점은 캔버스 좌표 (14, 14)다.
- 글자 크기는 12~72, 정렬은 left, center, right다. 색상은 이름으로 저장한다. 배경은 yellow, blue, green, pink, white, none, 글자는 ink, white, yellow, blue, green, pink를 지원한다.
- 조회 시 소문자 종류도 대문자로 변환하고 기존 회의 테스트에 쓰인 NOTE는 MEMO로 읽는다. 화면에서 fromRow를 재사용할 때는 elementId를 element_id로, type을 소문자로 바꾼다. 화면 내부 ID는 문자열로 맞춘다.

## 후속 실시간 연동 설계안

이번 조회 API는 저장된 상태만 읽는다. 아래 내용은 전송·저장 구현 전 협의 사항이다.

- 회의 채널을 먼저 구독하고 조회 중 도착한 이벤트를 보관한다. 기준이 80이면 순번 80 이하를 무시하고 81부터 차례로 적용한다. 채팅도 순번을 전진시킨다. 중간에 비면 누락된 이벤트부터 조회한다.
- 확정 조작은 요소 변경과 회의 이벤트를 한 트랜잭션에 기록하고 커밋 후 전파한다. UUID를 요청 대조용으로 쓸 경우 재전송에는 같은 값을 사용하고 영구 요소 ID와 분리한다.
- 커서와 펜 미리보기는 저장하거나 회의 순번을 발급하지 않는다. 획별 임시 ID와 묶음 순서로 미리보기를 그린다. 완료 시 전체 좌표를 담은 STROKE로 교체하고 취소·연결 끊김·시간 초과 시 임시 선을 지운다.
- 복기와 AI 캐치업은 같은 이력에서 근거를 다시 찾을 수 있어야 한다. 회의 ID와 순번, 시각, 작성자, 요소 또는 메시지 ID를 보존한다. 생성 시점의 속성, 수정한 값, 삭제 사실을 순서대로 재생해 당시 상태를 만든다. 채팅의 메시지 ID는 본문과 연결한다. AI가 인용한 회의와 순번으로 원본을 다시 열 때도 멤버 권한을 확인한다.
- 펜과 화살표는 텍스트만으로 의미를 알기 어렵다. 필요한 시점의 그림을 재구성할 수 있도록 상대 좌표, 크기, 순서와 스타일을 유지한다. 향후 AI 편집도 사용자 요청과 확정된 변경을 구분해 기록한다.
