package com.junsmins.meetingpeek.auth;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.junsmins.meetingpeek.chat.ChatRoomService;
import com.junsmins.meetingpeek.meeting.MeetingService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"CHAT_JWT_SECRET_BASE64=" + AuthTests.KEY, "meetingpeek.ai.internal-token=test"})
@AutoConfigureMockMvc
class CatchUpTests {
	static final ConcurrentLinkedQueue<String> calls = new ConcurrentLinkedQueue<>();
	static HttpServer ai;

	@DynamicPropertySource
	static void upstream(DynamicPropertyRegistry registry) throws IOException {
		ai = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		ai.createContext("/internal/ai/catch-up", exchange -> {
			try (exchange) {
				calls.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
				byte[] frames = "event: headline\ndata: {}\n\nevent: item\ndata: {}\n\nevent: done\ndata: {}\n\n"
						.getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
				exchange.sendResponseHeaders(200, frames.length);
				exchange.getResponseBody().write(frames);
			}
		});
		ai.createContext("/internal/ai/meeting-summary", exchange -> {
			try (exchange) {
				calls.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
				byte[] result = "{\"untilSeq\":2,\"decisions\":[]}".getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().set("Content-Type", "application/json");
				exchange.sendResponseHeaders(200, result.length);
				exchange.getResponseBody().write(result);
			}
		});
		ai.start();
		registry.add("meetingpeek.ai.server-url", () -> "http://127.0.0.1:" + ai.getAddress().getPort());
	}

	@AfterAll
	static void stop() {
		ai.stop(0);
	}

	@Autowired ChatRoomService rooms;
	@Autowired MeetingService meetings;
	@Autowired AccessTokens tokens;
	@Autowired JdbcTemplate db;
	@Autowired MockMvc mvc;
	@Autowired ObjectMapper json;
	int user, other, room, meeting;
	String auth, path;

	int createUser() {
		return db.queryForObject("INSERT INTO users(nickname,google_sub,status) VALUES ('참여자',?,'ACTIVE') RETURNING user_id",
				Integer.class, UUID.randomUUID().toString());
	}

	@BeforeEach
	void setup() {
		calls.clear();
		user = createUser();
		other = createUser();
		auth = "Bearer " + tokens.issue(user).accessToken();
		room = rooms.create(user, "캐치업").chatroomId();
		meeting = meetings.create(room, user, "테스트 회의").meeting().meetingId();
		path = "/api/meetings/" + meeting;
	}

	@AfterEach
	void cleanup() {
		if (room != 0) rooms.delete(room, user);
		db.update("DELETE FROM users WHERE user_id IN (?, ?)", user, other);
	}

	void events(int id, int author, int first, int last) {
		db.update("""
				INSERT INTO event(meeting_id, sequence_no, user_id, type, payload)
				SELECT ?, n, ?, CASE WHEN n = 1 THEN 'CHAT' ELSE 'ELEMENT_UPDATE' END, '{}'::jsonb
				FROM generate_series(?, ?) n
				""", id, author, first, last);
	}

	void advance(int seq) throws Exception {
		mvc.perform(put(path + "/last-read").header("Authorization", auth)
				.contentType("application/json").content("{\"seq\":" + seq + "}")).andExpect(status().isNoContent());
	}

	@Test
	void meetingSummaryChecksMembershipAndUsesTheWholeMeeting() throws Exception {
		var endpoint = path + "/summary";
		mvc.perform(post(endpoint)).andExpect(status().isUnauthorized());
		mvc.perform(post(endpoint).header("Authorization", "Bearer " + tokens.issue(other).accessToken()))
				.andExpect(status().isForbidden());
		mvc.perform(post(endpoint).header("Authorization", auth)).andExpect(status().isOk())
				.andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.untilSeq").value(0)).andExpect(jsonPath("$.tasks").isEmpty());
		assertThat(calls).isEmpty();

		events(meeting, user, 1, 2);
		advance(2);
		mvc.perform(post(endpoint).header("Authorization", auth)).andExpect(status().isOk())
				.andExpect(jsonPath("$.untilSeq").value(2));
		var sent = json.readTree(calls.remove());
		assertThat(sent.at("/events/0/seq").asInt()).isEqualTo(1);
		assertThat(sent.at("/events/1/seq").asInt()).isEqualTo(2);
		assertThat(sent.at("/members/" + user).asString()).isEqualTo("참여자");
	}

	@Test
	void sharedPositionAndCountsPerMeeting() throws Exception {
		mvc.perform(get(path + "/last-read").header("Authorization", auth)).andExpect(jsonPath("$.seq").value(0));
		events(meeting, other, 1, 3);
		events(meeting, user, 4, 4);
		int second = meetings.create(room, user, "두 번째").meeting().meetingId();
		events(second, user, 1, 1);
		mvc.perform(get(path + "/read-state").header("Authorization", auth))
				.andExpect(jsonPath("$.lastReadSeq").value(0)).andExpect(jsonPath("$.latestSeq").value(4))
				.andExpect(jsonPath("$.unreadCount").value(3)).andExpect(jsonPath("$.unreadChatCount").value(1))
				.andExpect(jsonPath("$.unreadCanvasCount").value(2));
		advance(1);
		mvc.perform(put(path + "/read-state").header("Authorization", auth).contentType("application/json")
				.content("{\"lastReadSeq\":2}")).andExpect(jsonPath("$.lastReadSeq").value(2))
				.andExpect(jsonPath("$.unreadCount").value(1));
		advance(1);
		mvc.perform(get(path + "/last-read").header("Authorization", auth)).andExpect(jsonPath("$.seq").value(2));
		for (String url : List.of("/api/chatrooms/{id}/meetings", "/api/chatroom/{id}/meeting")) {
			mvc.perform(get(url, room).header("Authorization", auth))
					.andExpect(status().isOk())
					.andExpect(jsonPath("$[0].meetingId").value(second)).andExpect(jsonPath("$[0].unreadCount").value(0))
					.andExpect(jsonPath("$[1].meetingId").value(meeting)).andExpect(jsonPath("$[1].unreadCount").value(1));
		}
	}

	@Test
	void accessAndValidation() throws Exception {
		String outsider = "Bearer " + tokens.issue(other).accessToken();
		for (var request : List.of(get(path + "/last-read"), get(path + "/read-state"),
				put(path + "/last-read").contentType("application/json").content("{\"seq\":1}"),
				put(path + "/read-state").contentType("application/json").content("{\"lastReadSeq\":1}"),
				post(path + "/catch-up").accept("text/event-stream"))) {
			mvc.perform(request.header("Authorization", outsider)).andExpect(status().isForbidden())
					.andExpect(jsonPath("$.code").value("FORBIDDEN"));
		}
		mvc.perform(post(path + "/catch-up")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
		mvc.perform(get("/api/meetings/2147483647/read-state").header("Authorization", auth))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
		for (String body : List.of("{\"afterSeq\":-1}", "{\"mode\":\"BAD\"}", "{\"maxItems\":0}", "{\"maxItems\":13}")) {
			mvc.perform(post(path + "/catch-up").header("Authorization", auth).accept("text/event-stream")
					.contentType("application/json").content(body)).andExpect(status().isBadRequest())
					.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		for (int seq : List.of(-1, 0, 1)) {
			mvc.perform(put(path + "/last-read").header("Authorization", auth).contentType("application/json")
					.content("{\"seq\":" + seq + "}")).andExpect(status().isBadRequest())
					.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		assertThat(calls).isEmpty();
	}

	String stream(String body) throws Exception {
		var request = post(path + "/catch-up").header("Authorization", auth).accept("text/event-stream");
		if (body != null) request.contentType("application/json").content(body);
		var result = mvc.perform(request).andExpect(request().asyncStarted()).andReturn();
		return mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
	}

	@Test
	void emptyAndOwnUnreadSkipAi() throws Exception {
		assertThat(stream("{\"afterSeq\":42}")).contains("event:done", "\"untilSeq\":42", "\"empty\":true");
		events(meeting, user, 1, 2);
		assertThat(stream(null)).contains("\"untilSeq\":2", "\"empty\":true");
		assertThat(calls).isEmpty();
		stream("{\"afterSeq\":0}");
		assertThat(json.readTree(calls.remove()).path("events").size()).isEqualTo(2);
		mvc.perform(get(path + "/last-read").header("Authorization", auth)).andExpect(jsonPath("$.seq").value(0));
	}

	@Test
	void explicitRangeWinsEvenAfterReadAndIncludesContext() throws Exception {
		events(meeting, other, 1, 1002);
		events(meeting, user, 1003, 1003);
		db.update("INSERT INTO canvas_element(meeting_id,type,data) VALUES (?, 'stroke','{\"x\":20}')", meeting);
		db.update("UPDATE users SET status='WITHDRAWN' WHERE user_id=?", other);
		advance(2);
		stream("{\"mode\":\"UNREAD\"}");
		assertThat(json.readTree(calls.remove()).at("/events/0/seq").asInt()).isEqualTo(4);
		advance(1003);
		assertThat(stream("{}")).contains("\"empty\":true");
		assertThat(stream("{\"afterSeq\":2,\"mode\":\"ALL\",\"maxItems\":9}"))
				.containsSubsequence("event: headline", "event: item", "event: done");
		var body = json.readTree(calls.remove());
		assertThat(body.path("meetingId").asInt()).isEqualTo(meeting);
		assertThat(body.path("meetingTitle").asString()).isEqualTo("테스트 회의");
		assertThat(body.path("events").size()).isEqualTo(1001);
		assertThat(body.at("/events/0/seq").asInt()).isEqualTo(3);
		assertThat(body.at("/events/1000/who").asInt()).isEqualTo(user);
		assertThat(body.at("/members/" + other).asString()).isEqualTo("탈퇴한 사용자");
		assertThat(body.at("/members/" + user).asString()).isEqualTo("참여자");
		assertThat(body.at("/canvasSnapshot/0/data/x").asInt()).isEqualTo(20);
		assertThat(body.path("maxItems").asInt()).isEqualTo(9);
		stream("{\"mode\":\"ALL\"}");
		var all = json.readTree(calls.remove());
		assertThat(all.path("events").size()).isEqualTo(1000);
		assertThat(all.path("maxItems").asInt()).isEqualTo(6);
	}
}
