package com.junsmins.meetingpeek.meeting;

import java.util.UUID;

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

	@Test
	void meetingUsesItsWorkspaceAndCurrentOwnerPermissions() throws Exception {
		User owner = login("방장");
		User member = login("회의 작성자");
		User outsider = login("외부 사용자");
		int roomId = createRoom(owner);
		int otherRoomId = createRoom(owner);
		String meetings = path(roomId);

		jdbc.update("INSERT INTO work_space_member (chatting_room_id, user_id) VALUES (?, ?)", roomId, member.id());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM work_space WHERE chatting_room_id = ?", Integer.class, roomId))
				.isEqualTo(1);

		mvc.perform(get(meetings)).andExpect(status().isUnauthorized());
		mvc.perform(get(meetings).header(HttpHeaders.AUTHORIZATION, outsider.header()))
				.andExpect(status().isForbidden());
		mvc.perform(post(meetings).header(HttpHeaders.AUTHORIZATION, outsider.header()).contentType("application/json")
				.content("{\"title\":\"접근 불가\"}")).andExpect(status().isForbidden());
		mvc.perform(post(meetings).header(HttpHeaders.AUTHORIZATION, member.header()).contentType("application/json")
				.content("{\"title\":\"   \"}")).andExpect(status().isBadRequest());

		int meetingId = createMeeting(meetings, member);
		String detail = meetings + "/" + meetingId;
		mvc.perform(get(meetings).header(HttpHeaders.AUTHORIZATION, owner.header())).andExpect(status().isOk())
				.andExpect(jsonPath("$[0].meetingId").value(meetingId))
				.andExpect(jsonPath("$[0].creatorNickname").value("회의 작성자"));
		mvc.perform(get(detail).header(HttpHeaders.AUTHORIZATION, member.header())).andExpect(status().isOk())
				.andExpect(jsonPath("$.creatorId").value(member.id()));
		mvc.perform(get(path(otherRoomId) + "/" + meetingId).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("MEETING_NOT_FOUND"));
		mvc.perform(delete(path(otherRoomId) + "/" + meetingId).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isNotFound());

		mvc.perform(patch(detail).header(HttpHeaders.AUTHORIZATION, member.header()).contentType("application/json")
				.content("{\"title\":\"수정 불가\"}")).andExpect(status().isForbidden());
		mvc.perform(delete(detail).header(HttpHeaders.AUTHORIZATION, member.header())).andExpect(status().isForbidden());
		mvc.perform(patch(detail).header(HttpHeaders.AUTHORIZATION, owner.header()).contentType("application/json")
				.content("{\"title\":\"수정한 회의\"}")).andExpect(status().isOk())
				.andExpect(jsonPath("$.title").value("수정한 회의"));

		mvc.perform(delete(detail).header(HttpHeaders.AUTHORIZATION, owner.header())).andExpect(status().isNoContent())
				.andExpect(content().string(""));
		mvc.perform(get(meetings).header(HttpHeaders.AUTHORIZATION, owner.header())).andExpect(status().isOk())
				.andExpect(jsonPath("$").isEmpty());
	}

	@Test
	void deletingOneMeetingRemovesItsRecordsAndRoomDeletionReusesTheSameCleanup() throws Exception {
		User owner = login("방장");
		int roomId = createRoom(owner);
		String path = path(roomId);
		int firstId = createMeeting(path, owner);
		int secondId = createMeeting(path, owner);
		insertRecords(firstId, owner.id());
		insertRecords(secondId, owner.id());

		mvc.perform(delete(path + "/" + firstId).header(HttpHeaders.AUTHORIZATION, owner.header()))
				.andExpect(status().isNoContent());
		assertRecords(firstId, 0);
		assertRecords(secondId, 1);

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
