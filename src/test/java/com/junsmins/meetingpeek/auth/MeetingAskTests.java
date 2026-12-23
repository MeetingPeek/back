package com.junsmins.meetingpeek.auth;

import java.util.UUID;

import com.junsmins.meetingpeek.ai.AiClient;
import com.junsmins.meetingpeek.chat.ChatRoomService;
import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.meeting.MeetingService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "CHAT_JWT_SECRET_BASE64=" + AuthTests.KEY)
@AutoConfigureMockMvc
class MeetingAskTests {
	static final String ROUTE = "/internal/ai/ask";
	static final String QUESTION = """
			{"question":"왜 바꿨어요?","elementId":null}
			""";
	@Autowired ChatRoomService rooms;
	@Autowired MeetingService meetings;
	@Autowired AccessTokens tokens;
	@Autowired JdbcTemplate db;
	@Autowired MockMvc mvc;
	@Autowired ObjectMapper json;
	@MockitoBean AiClient ai;
	int user, other, room, meeting;
	String auth, path;

	int createUser() {
		return db.queryForObject("INSERT INTO users(nickname,google_sub,status) VALUES ('참여자',?,'ACTIVE') RETURNING user_id",
				Integer.class, UUID.randomUUID().toString());
	}

	@BeforeEach
	void setup() {
		user = createUser();
		other = createUser();
		auth = "Bearer " + tokens.issue(user).accessToken();
		room = rooms.create(user, "질문").chatroomId();
		meeting = meetings.create(room, user, "테스트 회의").meeting().meetingId();
		path = "/api/meetings/" + meeting + "/ask";
	}

	@AfterEach
	void cleanup() {
		if (room != 0) rooms.delete(room, user);
		db.update("DELETE FROM users WHERE user_id IN (?, ?)", user, other);
	}

	void addEvents() {
		db.update("""
				INSERT INTO event(meeting_id, sequence_no, user_id, type, payload)
				VALUES (?,1,?,'CHAT','{}'), (?,2,?,'ELEMENT_UPDATE','{}')
				""", meeting, user, meeting, user);
	}

	ResultActions ask(String body) throws Exception {
		return mvc.perform(post(path).header("Authorization", auth).contentType("application/json").content(body));
	}

	@Test
	void requiresActiveMembership() throws Exception {
		mvc.perform(post(path).contentType("application/json").content(QUESTION))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
		mvc.perform(post(path).header("Authorization", "Bearer " + tokens.issue(other).accessToken())
				.contentType("application/json").content(QUESTION))
				.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
		path = "/api/meetings/2147483647/ask";
		ask(QUESTION).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
		verifyNoInteractions(ai);
	}

	@Test
	void validatesBodyAndPath() throws Exception {
		for (String body : new String[]{"", "{", "{}", "{\"question\":null}", "{\"question\":\"  \"}",
				"{\"question\":1}", "{\"elementId\":0}", "{\"elementId\":-1}", "{\"elementId\":1.5}",
				"{\"elementId\":\"1\"}", "{\"elementId\":1,\"question\":\"" + "가".repeat(501) + "\"}"}) {
			ask(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		ask("{\"question\":\"" + "가".repeat(500) + "\"}").andExpect(status().isOk());
		for (String id : new String[]{"0", "abc"}) {
			path = "/api/meetings/" + id + "/ask";
			ask(QUESTION).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		verifyNoInteractions(ai);
	}

	@Test
	void emptyMeetingSkipsAi() throws Exception {
		ask(QUESTION).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(content().json("""
						{"answer":"아직 기록된 대화나 보드 변경이 없어요.","status":"EMPTY","untilSeq":0,"limited":false,"sources":[]}
						"""));
		verifyNoInteractions(ai);
	}

	@Test
	void forwardsContextAfterClosingTransaction() throws Exception {
		addEvents();
		String answer = """
				{"answer":"일정 때문이에요.","status":"ANSWERED","untilSeq":2,"limited":false,"sources":[{"seq":1,"kind":"CHAT"}]}
				""";
		when(ai.postJson(eq(ROUTE), any(), eq(JsonNode.class))).thenAnswer(call -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			JsonNode body = call.getArgument(1);
			assertThat(body.size()).isEqualTo(7);
			assertThat(body.get("meetingId").asInt()).isEqualTo(meeting);
			assertThat(body.get("meetingTitle").asString()).isEqualTo("테스트 회의");
			assertThat(body.at("/events/0/seq").asInt()).isEqualTo(1);
			assertThat(body.at("/events/1/seq").asInt()).isEqualTo(2);
			assertThat(body.at("/members/" + user).asString()).isEqualTo("참여자");
			assertThat(body.get("canvasSnapshot").isArray()).isTrue();
			assertThat(body.get("question").asString()).isEqualTo("왜 바꿨어요?");
			assertThat(body.get("elementId").isNull()).isTrue();
			return json.readTree(answer);
		});
		ask(QUESTION).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(content().json(answer));
	}

	@Test
	void elementHistoryAllowsOmittedQuestion() throws Exception {
		addEvents();
		String answer = """
				{"answer":"변경 기록이에요.","status":"HISTORY_ONLY","untilSeq":2,"limited":false,"sources":[{"seq":2,"kind":"CANVAS"}]}
				""";
		when(ai.postJson(eq(ROUTE), any(), eq(JsonNode.class))).thenReturn(json.readTree(answer));
		for (String body : new String[]{"{\"elementId\":7}", "{\"elementId\":7,\"question\":null}",
				"{\"elementId\":7,\"question\":\"\"}", "{\"elementId\":7,\"question\":\"왜?\"}"}) {
			ask(body).andExpect(status().isOk()).andExpect(content().json(answer));
		}
		var sent = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
		verify(ai, times(4)).postJson(eq(ROUTE), sent.capture(), eq(JsonNode.class));
		assertThat(sent.getAllValues()).allMatch(node -> node.get("elementId").asInt() == 7)
				.extracting(node -> node.get("question").asString()).containsExactly("", "", "", "왜?");
	}

	@Test
	void preservesAiErrorCodes() throws Exception {
		addEvents();
		when(ai.postJson(eq(ROUTE), any(), eq(JsonNode.class)))
				.thenThrow(new ApiException(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "시간 초과"))
				.thenThrow(new ApiException(HttpStatus.BAD_GATEWAY, "AI_UNAVAILABLE", "사용 불가"));
		ask(QUESTION).andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.code").value("AI_TIMEOUT"));
		ask(QUESTION).andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("AI_UNAVAILABLE"));
	}
}
