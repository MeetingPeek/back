package com.junsmins.meetingpeek.auth;

import java.util.UUID;

import com.junsmins.meetingpeek.ai.AiClient;
import com.junsmins.meetingpeek.chat.ChatRoomService;
import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import com.junsmins.meetingpeek.meeting.MeetingService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "CHAT_JWT_SECRET_BASE64=" + AuthTests.KEY)
@AutoConfigureMockMvc
class PeekRouteTests {
	static final String ROUTE = "/internal/ai/peek-route";
	static final String INPUT = "{\"text\":\"어디에 정리할까?\"}";
	@Autowired ChatRoomService rooms;
	@Autowired MeetingService meetings;
	@Autowired AccessTokens tokens;
	@Autowired JdbcTemplate db;
	@Autowired MockMvc mvc;
	@Autowired ObjectMapper json;
	@MockitoBean AiClient ai;
	@MockitoSpyBean MeetingEventLog log;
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
		room = rooms.create(user, "라우팅").chatroomId();
		meeting = meetings.create(room, user, "테스트 회의").meeting().meetingId();
		path = "/api/meetings/" + meeting + "/peek-route";
	}

	@AfterEach
	void cleanup() {
		if (room != 0) rooms.delete(room, user);
		db.update("DELETE FROM users WHERE user_id IN (?, ?)", user, other);
	}

	ResultActions route(String body) throws Exception {
		return mvc.perform(post(path).header("Authorization", auth).contentType("application/json").content(body));
	}

	@Test
	void requiresActiveMembership() throws Exception {
		mvc.perform(post(path).contentType("application/json").content(INPUT))
				.andExpect(status().isUnauthorized())
				.andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
		mvc.perform(post(path).header("Authorization", "Bearer " + tokens.issue(other).accessToken())
				.contentType("application/json").content(INPUT))
				.andExpect(status().isForbidden())
				.andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.code").value("FORBIDDEN"));
		path = "/api/meetings/2147483647/peek-route";
		route(INPUT).andExpect(status().isNotFound())
				.andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.code").value("NOT_FOUND"));
		verifyNoInteractions(ai);
	}

	@Test
	void rejectsInvalidInputBeforeCallingAi() throws Exception {
		for (String body : new String[]{"", "{", "null", "[]", "{}", "{\"text\":null}", "{\"text\":123}",
				"{\"text\":true}", "{\"text\":\"  \\n\\t　\"}", "{\"text\":\"" + "가".repeat(501) + "\"}",
				"{\"text\":\"a\",\"hasDrafts\":\"true\"}", "{\"text\":\"a\",\"hasDrafts\":null}",
				"{\"text\":\"a\",\"hasRecentCommit\":1}", "{\"text\":\"a\",\"hasRecentCommit\":null}",
				"{\"text\":\"a\",\"view\":false}", "{\"text\":\"a\",\"view\":null}",
				"{\"text\":\"a\",\"view\":\"" + "a".repeat(33) + "\"}"}) {
			route(body).andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"))
					.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		for (String id : new String[]{"0", "abc"}) {
			path = "/api/meetings/" + id + "/peek-route";
			route(INPUT).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		verifyNoInteractions(ai);
	}

	@Test
	void checksOnlyMembershipAndSendsDefaultsWithoutMeetingData() throws Exception {
		String expected = """
				{"text":"어디에 정리할까?","hasDrafts":false,"hasRecentCommit":false,"view":"home"}
				""";
		when(ai.postJson(ROUTE, json.readTree(expected), JsonNode.class))
				.thenReturn(json.readTree("{\"target\":\"ask\"}"));
		clearInvocations(log);
		route("{\"text\":\"  어디에 정리할까?  \",\"events\":[{}],\"meetingId\":123}")
				.andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.target").value("ask"));
		verify(log).requireMember(meeting, user);
		verifyNoMoreInteractions(log);
	}

	@Test
	void forwardsStateAtLengthLimits() throws Exception {
		String body = """
				{"text":"%s","hasDrafts":true,"hasRecentCommit":true,"view":"%s"}
				""".formatted("가".repeat(500), "v".repeat(32));
		String answer = "{\"target\":\"board-plan\"}";
		when(ai.postJson(ROUTE, json.readTree(body), JsonNode.class)).thenReturn(json.readTree(answer));
		route(body).andExpect(status().isOk()).andExpect(content().json(answer));
	}

	@Test
	void preservesAiErrorsWithoutCaching() throws Exception {
		when(ai.postJson(eq(ROUTE), any(), eq(JsonNode.class)))
				.thenThrow(new ApiException(HttpStatus.BAD_GATEWAY, "AI_UNAVAILABLE", "사용 불가"))
				.thenThrow(new ApiException(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "시간 초과"));
		route(INPUT).andExpect(status().isBadGateway()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.code").value("AI_UNAVAILABLE"));
		route(INPUT).andExpect(status().isGatewayTimeout()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.code").value("AI_TIMEOUT"));
	}
}
