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
class BoardPlanTests {
	static final String ROUTE = "/internal/ai/board-plan";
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
		room = rooms.create(user, "보드").chatroomId();
		meeting = meetings.create(room, user, "테스트 회의").meeting().meetingId();
		path = "/api/meetings/" + meeting + "/board-plan";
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

	ResultActions plan(String body) throws Exception {
		return mvc.perform(post(path).header("Authorization", auth).contentType("application/json").content(body));
	}

	@Test
	void requiresActiveMembership() throws Exception {
		mvc.perform(post(path).contentType("application/json").content("{}"))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
		mvc.perform(post(path).header("Authorization", "Bearer " + tokens.issue(other).accessToken())
				.contentType("application/json").content("{}"))
				.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
		path = "/api/meetings/2147483647/board-plan";
		plan("{}").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
		verifyNoInteractions(ai);
	}

	@Test
	void validatesBodyAndPath() throws Exception {
		String thirteen = "[{}" + ",{}".repeat(12) + "]";
		for (String body : new String[]{"{", "[]", "null", "1", "{\"instruction\":1}",
				"{\"instruction\":\"" + "가".repeat(501) + "\"}", "{\"currentDrafts\":{}}",
				"{\"currentArrows\":\"[]\"}", "{\"currentDrafts\":null}", "{\"currentArrows\":null}",
				"{\"currentDrafts\":" + thirteen + "}", "{\"currentArrows\":" + thirteen + "}",
				"{\"hasRecentCommit\":\"false\"}", "{\"hasRecentCommit\":0}", "{\"hasRecentCommit\":null}"}) {
			plan(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		for (String id : new String[]{"0", "abc"}) {
			path = "/api/meetings/" + id + "/board-plan";
			plan("{}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		verifyNoInteractions(ai);
	}

	@Test
	void emptyMeetingSkipsAi() throws Exception {
		String clarify = """
				{"action":"CLARIFY","reply":"아직 보드에 정리할 회의 기록이 없어요. 대화나 보드 기록이 쌓인 뒤 다시 요청해 주세요.",
				"untilSeq":0,"limited":false,"layout":"horizontal",
				"placement":{"mode":"empty","targetElementId":null,"side":"right","dx":0,"dy":0},
				"drafts":[],"arrows":[],"sources":[]}
				""";
		mvc.perform(post(path).header("Authorization", auth)).andExpect(status().isOk())
				.andExpect(header().string("Cache-Control", "no-store")).andExpect(content().json(clarify));
		plan("{}").andExpect(status().isOk()).andExpect(content().json(clarify));
		plan("{\"currentArrows\":[{}],\"instruction\":\"정리해줘\"}").andExpect(content().json(clarify));
		verifyNoInteractions(ai);
	}

	@Test
	void forwardsContextAndDefaultsAfterClosingTransaction() throws Exception {
		addEvents();
		when(ai.postJson(eq(ROUTE), any(), eq(JsonNode.class))).thenAnswer(call -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			JsonNode body = call.getArgument(1);
			assertThat(body.size()).isEqualTo(9);
			assertThat(body.get("meetingId").asInt()).isEqualTo(meeting);
			assertThat(body.get("meetingTitle").asString()).isEqualTo("테스트 회의");
			assertThat(body.at("/events/0/seq").asInt()).isEqualTo(1);
			assertThat(body.at("/events/1/seq").asInt()).isEqualTo(2);
			assertThat(body.at("/members/" + user).asString()).isEqualTo("참여자");
			assertThat(body.get("canvasSnapshot").isArray()).isTrue();
			assertThat(body.get("instruction").asString()).isEmpty();
			assertThat(body.get("currentDrafts")).isEqualTo(json.createArrayNode());
			assertThat(body.get("currentArrows")).isEqualTo(json.createArrayNode());
			assertThat(body.get("hasRecentCommit")).isEqualTo(json.readTree("false"));
			return json.readTree("{\"action\":\"UPDATE_DRAFT\"}");
		});
		for (String body : new String[]{"", "{}", "{\"instruction\":null}"}) {
			plan(body).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
					.andExpect(jsonPath("$.action").value("UPDATE_DRAFT"));
		}
	}

	@Test
	void forwardsDraftsAndArrowsEvenWithoutEvents() throws Exception {
		String request = """
				{"instruction":"연결해줘","currentDrafts":[{"draftId":"d1","type":"memo","keepPosition":true},
				{"draftId":"d2","type":"table","cells":[["담당자"]]}],
				"currentArrows":[{"fromDraftId":"d1","toDraftId":"d2"}],"hasRecentCommit":false}
				""";
		String answer = """
				{"action":"UPDATE_DRAFT","reply":"연결했어요.","drafts":[{"draftId":"d1"},{"draftId":"d2"}],
				"arrows":[{"fromDraftId":"d1","toDraftId":"d2"}]}
				""";
		when(ai.postJson(eq(ROUTE), any(), eq(JsonNode.class))).thenAnswer(call -> {
			JsonNode body = call.getArgument(1);
			for (String key : new String[]{"instruction", "currentDrafts", "currentArrows", "hasRecentCommit"}) {
				assertThat(body.get(key)).isEqualTo(json.readTree(request).get(key));
			}
			return json.readTree(answer);
		});
		plan(request).andExpect(status().isOk()).andExpect(content().json(answer));
	}

	@Test
	void forwardsRecentCommitAloneAndAcceptsLimits() throws Exception {
		when(ai.postJson(eq(ROUTE), any(), eq(JsonNode.class))).thenReturn(json.readTree("{\"action\":\"UNDO_LAST_COMMIT\"}"));
		plan("{\"hasRecentCommit\":true}").andExpect(status().isOk()).andExpect(jsonPath("$.action").value("UNDO_LAST_COMMIT"));
		verify(ai).postJson(eq(ROUTE), argThat((JsonNode payload) -> payload.get("hasRecentCommit").asBoolean()), eq(JsonNode.class));
		String twelve = "[{}" + ",{}".repeat(11) + "]";
		plan("{\"instruction\":\"" + "가".repeat(500) + "\",\"currentDrafts\":" + twelve + ",\"currentArrows\":" + twelve + "}")
				.andExpect(status().isOk());
	}

	@Test
	void preservesAiErrorCodes() throws Exception {
		addEvents();
		when(ai.postJson(eq(ROUTE), any(), eq(JsonNode.class)))
				.thenThrow(new ApiException(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "시간 초과"))
				.thenThrow(new ApiException(HttpStatus.BAD_GATEWAY, "AI_UNAVAILABLE", "사용 불가"));
		plan("{}").andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.code").value("AI_TIMEOUT"));
		plan("{}").andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("AI_UNAVAILABLE"));
	}
}
