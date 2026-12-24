package com.junsmins.meetingpeek.auth;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Callable;

import com.junsmins.meetingpeek.chat.ChatRoomService;
import com.junsmins.meetingpeek.canvas.CanvasEdits;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import com.junsmins.meetingpeek.meeting.MeetingService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "CHAT_JWT_SECRET_BASE64=" + AuthTests.KEY)
@AutoConfigureMockMvc
class AgentParticipationTests {
	@Autowired MockMvc mvc;
	@Autowired JdbcTemplate db;
	@Autowired ObjectMapper json;
	@Autowired ChatRoomService rooms;
	@Autowired MeetingService meetings;
	@Autowired AccessTokens tokens;
	@Autowired MeetingEventLog log;
	@Autowired CanvasEdits edits;

	private int host, owner, other, room, meeting;
	private String base;

	private int user(String name) {
		return db.queryForObject("INSERT INTO users(nickname,google_sub,status) VALUES (?,?,'ACTIVE') RETURNING user_id",
				Integer.class, name, UUID.randomUUID().toString());
	}

	private String auth(int user) {
		return "Bearer " + tokens.issue(user).accessToken();
	}

	@BeforeEach
	void setup() {
		host = user("뮤즈");
		owner = user("피클");
		other = user("닷츠");
		room = rooms.create(host, "회의").chatroomId();
		for (int id : new int[]{owner, other}) {
			rooms.respondToInvite(rooms.invite(room, host).inviteToken(), id, ChatRoomService.InviteDecision.ACCEPT);
		}
		meeting = meetings.create(room, host, "회의").meeting().meetingId();
		base = "/api/meetings/" + meeting + "/agents";
	}

	@AfterEach
	void cleanup() {
		rooms.members(room, host).stream().filter(m -> !m.owner()).forEach(m -> rooms.leave(room, m.userId()));
		rooms.delete(room, host);
		db.update("DELETE FROM users WHERE user_id IN (?,?,?)", host, owner, other);
	}

	private ResultActions create(String mode, boolean readOnly) throws Exception {
		return mvc.perform(post(base).header("Authorization", auth(owner)).contentType("application/json").content("""
				{"serviceName":"클로드","mode":"%s","readOnly":%s,"rolePrompt":"요약"}
				""".formatted(mode, readOnly)));
	}

	private JsonNode body(ResultActions result) throws Exception {
		return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
	}

	private JsonNode invite(String mode, boolean readOnly) throws Exception {
		var row = body(create(mode, readOnly).andExpect(status().isCreated()));
		assertThat(row.get("token").asString()).matches("mpa_[A-Za-z0-9_-]{43}");
		return row;
	}

	private ResultActions agent(String path, String token) throws Exception {
		return mvc.perform(post("/api/agent/" + path).header("X-Agent-Token", token));
	}

	private ResultActions send(String token, String id) throws Exception {
		return mvc.perform(post("/api/agent/messages").header("X-Agent-Token", token).contentType("application/json")
				.content("""
						{"content":"요약","clientMessageId":"%s","meetingId":0,"serviceName":"뮤즈","owner":0}
						""".formatted(id)));
	}

	@Test
	void credentialsAreIsolated() throws Exception {
		String token = invite("API", false).get("token").asString();
		mvc.perform(get(base).header("X-Agent-Token", token)).andExpect(status().isUnauthorized());
		mvc.perform(get(base).header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
		mvc.perform(post("/api/agent/join").header("Authorization", auth(owner)).header("X-Agent-Token", token))
				.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AGENT_HUMAN_AUTH_MIXED"));
		mvc.perform(get("/api/agent/guide").header("Cookie", "signupSession=x")).andExpect(status().isForbidden());
		mvc.perform(get("/api/agent/guide")).andExpect(status().isOk())
				.andExpect(content().contentTypeCompatibleWith("text/markdown"));
		agent("web/claim", token).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AGENT_MODE_API_ONLY"));
		agent("leave", token).andExpect(status().isForbidden());
	}

	@Test
	void onlyOwnerSeesPendingAndHostCanRemoveConnected() throws Exception {
		var row = invite("API", false);
		String token = row.get("token").asString();
		String path = base + "/" + row.get("inviteId").asInt();
		create("BROWSER", true).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AGENT_ALREADY_INVITED"));
		mvc.perform(get(base).header("Authorization", auth(host))).andExpect(jsonPath("$.items").isEmpty());
		mvc.perform(get(base).header("Authorization", auth(owner))).andExpect(jsonPath("$.items[0].status").value("PENDING"))
				.andExpect(jsonPath("$.items[0].token").doesNotExist());
		mvc.perform(delete(path).header("Authorization", auth(host))).andExpect(status().isForbidden());
		mvc.perform(post(path + "/switch-to-browser").header("Authorization", auth(host))).andExpect(status().isForbidden());
		agent("join", token).andExpect(status().isOk());
		mvc.perform(get(base).header("Authorization", auth(other))).andExpect(jsonPath("$.items[0].status").value("CONNECTED"));
		mvc.perform(delete(path).header("Authorization", auth(other))).andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("AGENT_FORBIDDEN"));
		mvc.perform(delete(path).header("Authorization", auth(host))).andExpect(status().isNoContent());
		agent("join", token).andExpect(status().isUnauthorized());
	}

	@Test
	void switchKeepsExpiryAndConcurrentClaimsLeaveOneValidSession() throws Exception {
		var row = invite("API", true);
		String path = base + "/" + row.get("inviteId").asInt() + "/switch-to-browser";
		var browser = body(mvc.perform(post(path).header("Authorization", auth(owner))).andExpect(status().isOk()));
		mvc.perform(get(base).header("Authorization", auth(owner)))
				.andExpect(jsonPath("$.items[0].claimExpiresAt").value(browser.get("claimExpiresAt").asString()));
		assertThat(browser.get("claimExpiresAt")).isEqualTo(row.get("expiresAt"));
		String token = browser.get("token").asString();
		agent("join", row.get("token").asString()).andExpect(status().isUnauthorized());
		agent("join", token).andExpect(status().isForbidden());
		try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
			Callable<ResultActions> claim = () -> agent("web/claim", token);
			var first = pool.submit(claim);
			var second = pool.submit(claim);
			String a = body(first.get().andExpect(status().isOk())).get("sessionToken").asString();
			String b = body(second.get().andExpect(status().isOk())).get("sessionToken").asString();
			assertThat(a).isNotEqualTo(b);
			boolean aActive = events(a).andReturn().getResponse().getStatus() == 200;
			String session = aActive ? a : b;
			events(session).andExpect(status().isOk());
			events(aActive ? b : a).andExpect(status().isUnauthorized());
			assertThat(session).matches("mps_[A-Za-z0-9_-]{43}");
			agent("leave", token).andExpect(status().isForbidden());
			send(session, "1").andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AGENT_READ_ONLY"));
			agent("leave", session).andExpect(status().isNoContent());
			agent("leave", session).andExpect(status().isUnauthorized());
			agent("web/claim", token).andExpect(status().isUnauthorized());
		}
	}

	private ResultActions events(String session) throws Exception {
		return mvc.perform(get("/api/agent/events").header("X-Agent-Token", session));
	}

	private String claim(String token) throws Exception {
		return body(agent("web/claim", token).andExpect(status().isOk())).get("sessionToken").asString();
	}

	@Test
	void reconnectRotatesSessionWithoutMovingJoinOrExpiry() throws Exception {
		var row = invite("BROWSER", false);
		assertThat(row.get("claimExpiresAt")).isEqualTo(row.get("expiresAt"));
		assertThat(db.queryForObject("""
				SELECT expires_at - created_at BETWEEN interval '119 minutes' AND interval '121 minutes'
				FROM meeting_agent_invite WHERE meeting_id = ?
				""", Boolean.class, meeting)).isTrue();
		String token = row.get("token").asString();
		String first = claim(token);
		db.update("""
				UPDATE meeting_agent_invite SET last_seen_at = now() - interval '15 minutes',
				joined_at = now() - interval '15 minutes' WHERE meeting_id = ?
				""", meeting);
		String second = claim(token);
		events(first).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AGENT_INVALID_TOKEN"));
		send(first, "old").andExpect(status().isUnauthorized());
		agent("leave", first).andExpect(status().isUnauthorized());
		events(second).andExpect(status().isOk());
		assertThat(db.queryForObject("""
				SELECT last_seen_at - joined_at >= interval '15 minutes' FROM meeting_agent_invite WHERE meeting_id = ?
				""", Boolean.class, meeting)).isTrue();
		mvc.perform(get(base).header("Authorization", auth(owner)))
				.andExpect(jsonPath("$.items[0].expiresAt").value(row.get("expiresAt").asString()));
		db.update("UPDATE meeting_agent_invite SET expires_at = now(), claim_expires_at = now() WHERE meeting_id = ?", meeting);
		events(second).andExpect(status().isUnauthorized());
		agent("web/claim", token).andExpect(status().isUnauthorized());
	}

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(strings = {"owner", "host", "delete", "end"})
	void terminationBlocksSessionAndLink(String action) throws Exception {
		var row = invite("BROWSER", false);
		String token = row.get("token").asString();
		String session = claim(token);
		switch (action) {
			case "delete" -> meetings.delete(room, meeting, host);
			case "end" -> {
				mvc.perform(post(base + "/end").header("Authorization", auth(owner))).andExpect(status().isForbidden());
				events(session).andExpect(status().isOk());
				mvc.perform(post(base + "/end").header("Authorization", auth(host))).andExpect(status().isNoContent());
				create("BROWSER", false).andExpect(status().isForbidden());
			}
			default -> mvc.perform(delete(base + "/" + row.get("inviteId").asInt())
					.header("Authorization", auth(action.equals("owner") ? owner : host))).andExpect(status().isNoContent());
		}
		events(session).andExpect(status().isUnauthorized());
		agent("web/claim", token).andExpect(status().isUnauthorized());
	}

	@Test
	void browserReceivesCanvasAndNamedEventsFromTheSameSequence() throws Exception {
		var first = edits.apply(meeting, host, new CanvasEdits.Edit("1", "ELEMENT_CREATE", null, "MEMO",
				json.createObjectNode().put("text", "회의"), null));
		log.chat(meeting, other, () -> db.queryForObject("""
				INSERT INTO meeting_chat_message(meeting_id, meeting_chat_sender_id, content)
				VALUES (?, ?, '안건') RETURNING meeting_chat_id
				""", Integer.class, meeting, other));
		var invite = body(mvc.perform(post(base).header("Authorization", auth(owner)).contentType("application/json")
				.content("""
						{"serviceName":"뮤즈","mode":"BROWSER","readOnly":false,"rolePrompt":null}
						""")).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING")));
		assertThat(invite.get("rolePrompt").isNull()).isTrue();
		var claim = body(agent("web/claim", invite.get("token").asString()).andExpect(status().isOk())
				.andExpect(jsonPath("$.meeting.title").value("회의"))
				.andExpect(jsonPath("$.agent.ownerNickname").value("피클"))
				.andExpect(jsonPath("$.agent.serviceName").value("뮤즈"))
				.andExpect(jsonPath("$.agent.readOnly").value(false))
				.andExpect(jsonPath("$.board.elements[0].elementId").value(first.el()))
				.andExpect(jsonPath("$.board.elements[0].type").value("MEMO"))
				.andExpect(jsonPath("$.board.elements[0].data.text").value("회의"))
				.andExpect(jsonPath("$.board.elements[0].version").value(0))
				.andExpect(jsonPath("$.messages[0].type").value("CHAT"))
				.andExpect(jsonPath("$.messages[0].nickname").value("닷츠"))
				.andExpect(jsonPath("$.messages[0].payload.content").value("안건"))
				.andExpect(jsonPath("$.latestSeq").value(2)));
		assertThat(claim.get("agent").get("rolePrompt").isNull()).isTrue();
		String session = claim.get("sessionToken").asString();
		var page = body(mvc.perform(get("/api/agent/events?after=0").header("X-Agent-Token", session))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items[0].type").value("ELEMENT_CREATE"))
				.andExpect(jsonPath("$.items[0].payload.data.text").value("회의"))
				.andExpect(jsonPath("$.nextAfter").value(2)).andExpect(jsonPath("$.hasMore").value(false)));
		assertThat(page.size()).isEqualTo(3);
		assertThat(page.get("items").get(1)).isEqualTo(claim.get("messages").get(0));
		db.update("UPDATE meeting_agent_invite SET expires_at = now() WHERE meeting_id = ?", meeting);
		mvc.perform(get("/api/agent/events").header("X-Agent-Token", session)).andExpect(status().isUnauthorized());
	}

	@Test
	void expiredClaimDoesNotBlockNewInvite() throws Exception {
		String token = invite("BROWSER", false).get("token").asString();
		db.update("UPDATE meeting_agent_invite SET claim_expires_at = now() WHERE meeting_id = ?", meeting);
		agent("web/claim", token).andExpect(status().isGone()).andExpect(jsonPath("$.code").value("AGENT_CLAIM_EXPIRED"));
		mvc.perform(get(base).header("Authorization", auth(owner))).andExpect(jsonPath("$.items").isEmpty());
		invite("API", false);
	}

	@Test
	void chatIsBoundToInviteAndRateLimitedAndRequiresActiveOwner() throws Exception {
		String token = invite("API", false).get("token").asString();
		agent("join", token).andExpect(status().isOk()).andExpect(jsonPath("$.meeting.meetingId").value(meeting));
		send(token, "1").andExpect(status().isCreated()).andExpect(jsonPath("$.payload.agent.ownerUserId").value(owner))
				.andExpect(jsonPath("$.payload.agent.serviceName").value("클로드"));
		send(token, "1").andExpect(status().isCreated()).andExpect(jsonPath("$.seq").value(1));
		send(token, "2").andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("AGENT_RATE_LIMITED"));
		for (int i = 2; i <= 6; i++) {
			db.update("UPDATE meeting_chat_message SET created_at = now() - interval '5 seconds' WHERE meeting_id = ?", meeting);
			send(token, "" + i).andExpect(status().is(i == 6 ? 429 : 201));
		}
		assertThat(log.history(meeting, host, 0, null, 10).items()).hasSize(5);
		mvc.perform(get("/api/agent/events?after=1&limit=2").header("X-Agent-Token", token))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items[0].seq").value(2))
				.andExpect(jsonPath("$.items[0].nickname").value("클로드"))
				.andExpect(jsonPath("$.items[0].payload.agent.ownerNickname").value("피클"))
				.andExpect(jsonPath("$.nextAfter").value(3)).andExpect(jsonPath("$.hasMore").value(true));
		rooms.leave(room, owner);
		mvc.perform(get("/api/agent/events").header("X-Agent-Token", token)).andExpect(status().isForbidden());
		send(token, "7").andExpect(status().isForbidden());
		db.update("UPDATE users SET status = 'WITHDRAWN', nickname = NULL WHERE user_id = ?", owner);
		assertThat(log.history(meeting, host, 0, null, 1).items().getFirst().payload()
				.path("agent").path("ownerNickname").asString()).isEqualTo("탈퇴한 사용자");
	}
}
