package com.junsmins.meetingpeek.meeting;

import java.util.UUID;

import com.junsmins.meetingpeek.chat.ChatRoomMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "CHAT_JWT_SECRET_BASE64=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
@AutoConfigureMockMvc
@Transactional
class MeetingApiTests {

	@Autowired
	private MockMvc mvc;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private ObjectMapper json;

	@Autowired
	private ChatRoomMapper rooms;

	@Test
	void onlyWorkspaceOwnerAndMeetingAuthorCanManageTheMeeting() throws Exception {
		User owner = login("방장");
		User author = login("회의 작성자");
		User member = login("일반 멤버");
		User outsider = login("외부 사용자");
		int roomId = createRoom(owner);
		int otherRoomId = createRoom(owner);
		String meetings = path(roomId);

		rooms.insertMember(roomId, author.id());
		rooms.insertMember(roomId, member.id());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM work_space WHERE chatting_room_id = ?", Integer.class, roomId))
				.isEqualTo(1);

		mvc.perform(get(meetings)).andExpect(status().isUnauthorized());
		mvc.perform(get(meetings).header(HttpHeaders.AUTHORIZATION, outsider.header()))
				.andExpect(status().isForbidden());
		mvc.perform(post(meetings).header(HttpHeaders.AUTHORIZATION, outsider.header()).contentType("application/json")
				.content("{\"title\":\"접근 불가\"}")).andExpect(status().isForbidden());
		mvc.perform(post(meetings).header(HttpHeaders.AUTHORIZATION, member.header()).contentType("application/json")
				.content("{\"title\":\"   \"}")).andExpect(status().isBadRequest());

		int meetingId = createMeeting(meetings, author);
		String detail = meetings + "/" + meetingId;
		mvc.perform(get(meetings).header(HttpHeaders.AUTHORIZATION, owner.header())).andExpect(status().isOk())
				.andExpect(jsonPath("$[0].meetingId").value(meetingId))
				.andExpect(jsonPath("$[0].creatorNickname").value("회의 작성자"));
		mvc.perform(get(detail).header(HttpHeaders.AUTHORIZATION, member.header())).andExpect(status().isOk())
				.andExpect(jsonPath("$.creatorId").value(author.id()));
		mvc.perform(get(path(otherRoomId) + "/" + meetingId).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("MEETING_NOT_FOUND"));
		mvc.perform(delete(path(otherRoomId) + "/" + meetingId).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isNotFound());

		mvc.perform(patch(detail).header(HttpHeaders.AUTHORIZATION, member.header()).contentType("application/json")
				.content("{\"title\":\"수정 불가\"}")).andExpect(status().isForbidden());
		mvc.perform(delete(detail).header(HttpHeaders.AUTHORIZATION, member.header())).andExpect(status().isForbidden());
		mvc.perform(patch(detail).header(HttpHeaders.AUTHORIZATION, owner.header()).contentType("application/json")
				.content("{\"title\":\"방장이 수정한 회의\"}")).andExpect(status().isOk())
				.andExpect(jsonPath("$.title").value("방장이 수정한 회의"));
		mvc.perform(patch(detail).header(HttpHeaders.AUTHORIZATION, author.header()).contentType("application/json")
				.content("{\"title\":\"작성자가 수정한 회의\"}")).andExpect(status().isOk())
				.andExpect(jsonPath("$.title").value("작성자가 수정한 회의"));

		mvc.perform(delete(detail).header(HttpHeaders.AUTHORIZATION, author.header())).andExpect(status().isNoContent())
				.andExpect(content().string(""));
		mvc.perform(get(meetings).header(HttpHeaders.AUTHORIZATION, owner.header())).andExpect(status().isOk())
				.andExpect(jsonPath("$").isEmpty());
	}

	@Test
	void workspaceMembersCanSaveAndReadMinutesForTheCorrectMeeting() throws Exception {
		User owner = login("방장");
		User member = login("참여자");
		User outsider = login("외부 사용자");
		int roomId = createRoom(owner);
		int otherRoomId = createRoom(owner);
		rooms.insertMember(roomId, member.id());
		String meetings = path(roomId);
		int meetingId = createMeeting(meetings, owner);
		String detail = meetings + "/" + meetingId;
		String content = "{\"content\":\"30초 회의록\\n\\n금요일에 배포하기로 했다.\"}";

		mvc.perform(put(detail + "/minutes").contentType("application/json").content(content))
				.andExpect(status().isUnauthorized());
		mvc.perform(put(detail + "/minutes").header(HttpHeaders.AUTHORIZATION, outsider.header())
				.contentType("application/json").content(content)).andExpect(status().isForbidden());
		mvc.perform(put(path(otherRoomId) + "/" + meetingId + "/minutes").header(HttpHeaders.AUTHORIZATION, owner.header())
				.contentType("application/json").content(content)).andExpect(status().isNotFound());
		mvc.perform(put(detail + "/minutes").header(HttpHeaders.AUTHORIZATION, member.header())
				.contentType("application/json").content("{\"content\":\"  \"}")).andExpect(status().isBadRequest());
		mvc.perform(get(detail).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isOk()).andExpect(jsonPath("$.minutes").isEmpty());

		mvc.perform(put(detail + "/minutes").header(HttpHeaders.AUTHORIZATION, member.header())
				.contentType("application/json").content(content)).andExpect(status().isNoContent());
		for (String blocked : new String[] {"씨 발", "f.u.c.k"}) {
			mvc.perform(put(detail + "/minutes").header(HttpHeaders.AUTHORIZATION, member.header())
					.contentType("application/json").content(json.createObjectNode().put("content", blocked).toString()))
					.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CONTENT_NOT_ALLOWED"));
		}
		mvc.perform(get(meetings).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$[0].minutes").value("30초 회의록\n\n금요일에 배포하기로 했다."));

		mvc.perform(put(detail + "/minutes").header(HttpHeaders.AUTHORIZATION, owner.header())
				.contentType("application/json").content("{\"content\":\"월요일 배포로 변경.\"}"))
				.andExpect(status().isNoContent());
		mvc.perform(get(detail).header(HttpHeaders.AUTHORIZATION, member.header()))
				.andExpect(status().isOk()).andExpect(jsonPath("$.minutes").value("월요일 배포로 변경."));
		mvc.perform(delete(detail).header(HttpHeaders.AUTHORIZATION, owner.header())).andExpect(status().isNoContent());
	}

	@Test
	void meetingChangesMarkOnlyOtherWorkspaceMembers() throws Exception {
		User owner = login("방장");
		User member = login("참여자");
		int roomId = createRoom(owner);
		rooms.insertMember(roomId, member.id());

		int meetingId = createMeeting(path(roomId), owner);
		long first = rooms.listForUser(member.id()).getFirst().activityId();
		assertThat(first).isPositive();
		assertThat(rooms.listForUser(owner.id()).getFirst().activityId()).isZero();

		String minutes = path(roomId) + "/" + meetingId + "/minutes";
		String body = "{\"content\":\"월요일에 검토합니다.\"}";
		mvc.perform(put(minutes).header(HttpHeaders.AUTHORIZATION, owner.header())
				.contentType("application/json").content(body)).andExpect(status().isNoContent());
		long edited = rooms.listForUser(member.id()).getFirst().activityId();
		assertThat(edited).isGreaterThan(first);

		mvc.perform(put(minutes).header(HttpHeaders.AUTHORIZATION, owner.header())
				.contentType("application/json").content(body)).andExpect(status().isNoContent());
		assertThat(rooms.listForUser(member.id()).getFirst().activityId()).isEqualTo(edited);
	}

	@Test
	void deletingOneMeetingRemovesItsRecordsAndRoomDeletionReusesTheSameCleanup() throws Exception {
		User owner = login("방장");
		User author = login("회의 작성자");
		int roomId = createRoom(owner);
		rooms.insertMember(roomId, author.id());
		String path = path(roomId);
		int firstId = createMeeting(path, author);
		int secondId = createMeeting(path, owner);
		insertRecords(firstId, owner.id());
		insertRecords(secondId, owner.id());

		mvc.perform(delete(path + "/" + firstId).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isNoContent());
		assertRecords(firstId, 0);
		assertRecords(secondId, 1);

		mvc.perform(delete("/api/chatroom/{roomId}/member/me", roomId).header(HttpHeaders.AUTHORIZATION, author.header()))
				.andExpect(status().isNoContent());
		mvc.perform(delete("/api/chatroom/{roomId}", roomId).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isNoContent());
		assertRecords(secondId, 0);
	}

	private int createRoom(User owner) throws Exception {
		MvcResult result = mvc.perform(post("/api/chatroom").header(HttpHeaders.AUTHORIZATION, owner.header())
				.contentType("application/json").content("{\"name\":\"워크스페이스\"}"))
				.andExpect(status().isCreated()).andReturn();
		return json.readTree(result.getResponse().getContentAsByteArray()).get("chatroomId").asInt();
	}

	@Test
	void canvasRequiresAnActiveMemberOfTheMeetingsWorkspace() throws Exception {
		User owner = login("방장");
		User member = login("참여자");
		int roomId = createRoom(owner);
		int meetingId = createMeeting(path(roomId), owner);
		String canvas = "/api/meetings/" + meetingId + "/canvas";
		mvc.perform(get(canvas)).andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
		mvc.perform(get(canvas).header(HttpHeaders.AUTHORIZATION, member.header()))
				.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
		rooms.insertMember(roomId, member.id());
		mvc.perform(get(canvas).header(HttpHeaders.AUTHORIZATION, member.header()))
				.andExpect(status().isOk()).andExpect(content().json("{\"elements\":[],\"lastAppliedSeq\":0}"));
		mvc.perform(delete(path(roomId) + "/" + meetingId).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isNoContent());
		mvc.perform(get(canvas).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
	}

	@Test
	void canvasReturnsOnlyLiveElementsAndIncludesChatInMeetingSequence() throws Exception {
		User owner = login("방장");
		String path = path(createRoom(owner));
		int meetingId = createMeeting(path, owner);
		int other = createMeeting(path, owner);
		int first = jdbc.queryForObject("""
				INSERT INTO canvas_element (meeting_id, type, data, version)
				VALUES (?, 'TEXT', '{"x":20,"text":"결정 사항"}', 1) RETURNING element_id
				""", Integer.class, meetingId);
		jdbc.update("""
				INSERT INTO canvas_element (meeting_id, type, data, deleted_at) VALUES
				(?, 'RECT', '{}', now()), (?, 'stroke', '{"points":[[0,0],[4,9]]}', NULL),
				(?, 'NOTE', '{}', NULL), (?, 'ARROW', '{}', NULL)
				""", meetingId, meetingId, meetingId, other);
		jdbc.update("""
				INSERT INTO event (meeting_id, sequence_no, type) VALUES
				(?, 1, 'ELEMENT_CREATE'), (?, 2, 'CHAT'), (?, 3, 'CHAT')
				""", meetingId, meetingId, other);
		mvc.perform(get("/api/meetings/{id}/canvas", meetingId).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isOk()).andExpect(jsonPath("$.lastAppliedSeq").value(2))
				.andExpect(jsonPath("$.elements.length()").value(3))
				.andExpect(jsonPath("$.elements[0].elementId").value(first))
				.andExpect(jsonPath("$.elements[0].type").value("TEXT"))
				.andExpect(jsonPath("$.elements[0].data.text").value("결정 사항"))
				.andExpect(jsonPath("$.elements[0].version").value(1))
				.andExpect(jsonPath("$.elements[1].type").value("STROKE"))
				.andExpect(jsonPath("$.elements[1].data.points[1][1]").value(9))
				.andExpect(jsonPath("$.elements[2].type").value("MEMO"));
	}

	private int createMeeting(String path, User creator) throws Exception {
		MvcResult result = mvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, creator.header())
				.contentType("application/json").content("{\"title\":\"  새 회의  \"}"))
				.andExpect(status().isCreated()).andExpect(jsonPath("$.title").value("새 회의"))
				.andExpect(jsonPath("$.creatorId").value(creator.id()))
				.andExpect(jsonPath("$.canvas.elements").isEmpty()).andExpect(jsonPath("$.canvas.seq").value(0))
				.andReturn();
		var body = json.readTree(result.getResponse().getContentAsByteArray());
		assertThat(body.get("meetingChatId").asInt()).isEqualTo(body.get("meetingId").asInt());
		return body.get("meetingId").asInt();
	}

	private User login(String nickname) throws Exception {
		String loginId = UUID.randomUUID().toString();
		int id = jdbc.queryForObject("""
				INSERT INTO users (nickname, login_id, password_hash, google_sub, status)
				VALUES (?, ?, ?, ?, 'ACTIVE') RETURNING user_id
				""", Integer.class, nickname, loginId, new BCryptPasswordEncoder().encode("meeting-test-password"), loginId);
		MvcResult result = mvc.perform(post("/api/user/login").contentType("application/json")
				.content("{\"loginId\":\"" + loginId + "\",\"password\":\"meeting-test-password\"}"))
				.andExpect(status().isOk()).andReturn();
		return new User(id, "Bearer " + json.readTree(result.getResponse().getContentAsByteArray())
				.get("accessToken").asString());
	}

	private void insertRecords(int meetingId, int userId) {
		int messageId = jdbc.queryForObject("""
				INSERT INTO meeting_chat_message (meeting_id, meeting_chat_sender_id, content)
				VALUES (?, ?, '회의 채팅') RETURNING meeting_chat_id
				""", Integer.class, meetingId, userId);
		int elementId = jdbc.queryForObject("""
				INSERT INTO canvas_element (meeting_id, type, data)
				VALUES (?, 'NOTE', '{}'::jsonb) RETURNING element_id
				""", Integer.class, meetingId);
		int chatEvent = jdbc.queryForObject("""
				INSERT INTO event (meeting_id, sequence_no, type, meeting_chat_id, element_id)
				VALUES (?, 1, 'CHAT', ?, ?) RETURNING event_id
				""", Integer.class, meetingId, messageId, elementId);
		jdbc.update("INSERT INTO my_watching_history (user_id, meeting_id, last_read_event_id) VALUES (?, ?, ?)",
				userId, meetingId, chatEvent);
	}

	private void assertRecords(int meetingId, int expected) {
		for (String table : new String[]{"meeting", "meeting_chat", "meeting_chat_message", "canvas_element",
				"event", "my_watching_history"}) {
			assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE meeting_id = ?",
					Integer.class, meetingId)).as(table).isEqualTo(expected);
		}
	}

	private String path(int roomId) {
		return "/api/chatroom/" + roomId + "/meeting";
	}

	private record User(int id, String header) {
	}
}
