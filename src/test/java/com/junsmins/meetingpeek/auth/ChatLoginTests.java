package com.junsmins.meetingpeek.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.junsmins.meetingpeek.chat.ChatRoomService;
import com.junsmins.meetingpeek.meeting.MeetingService;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"CHAT_JWT_SECRET_BASE64=" + AuthTests.KEY, "CHAT_ALLOWED_ORIGIN=http://localhost:5173",
		"server.address=127.0.0.1"})
class ChatLoginTests {
	@Value("${local.server.port}") int port;
	@Autowired AuthService auth;
	@Autowired AccessTokens tokens;
	@Autowired ChatRoomService rooms;
	@Autowired ObjectMapper json;
	@Autowired JdbcTemplate db;
	@Autowired SimpMessagingTemplate broker;
	@Autowired MeetingService meetings;
	@Autowired MeetingEventLog events;

	@Test
	void meetingBroadcastsOnceAndStopsDeliveryWhenMemberLeaves() throws Exception {
		int owner = participant(), peer = participant();
		int room = rooms.create(owner, "실시간").chatroomId();
		try (var client = HttpClient.newHttpClient()) {
			int meeting = meetings.create(room, owner, "회의").meeting().meetingId();
			String topic = "/topic/meeting/" + meeting;
			String send = "/app/meeting/" + meeting;
			String token = "Bearer " + tokens.issue(peer).accessToken();
			try (var stranger = new Socket(client, token)) {
				assertThat(stranger.next()).startsWith("CONNECTED");
				stranger.listen("bad", topic);
				assertThat(stranger.next()).startsWith("ERROR");
			}
			db.update("INSERT INTO work_space_member(chatting_room_id,user_id) VALUES (?,?)", room, peer);
			try (var a = new Socket(client, "Bearer " + tokens.issue(owner).accessToken());
					var b = new Socket(client, token)) {
				assertThat(a.next()).startsWith("CONNECTED");
				assertThat(b.next()).startsWith("CONNECTED");
				a.listen("ack", "/user/queue/canvas-ack");
				b.subscribe(topic);
				b.listen("preview", topic + "/preview");
				String create = """
						{"type":"ELEMENT_CREATE","clientOperationId":"line","elementType":"STROKE","data":{"points":[[1,2]]}}
						""";
				a.raw(send + "/element", create);
				assertThat(a.next()).contains("canvas-ack", "ELEMENT_CREATE");
				assertThat(b.next()).contains("ELEMENT_CREATE", "\"seq\":1", "\"who\":" + owner);
				a.raw(send + "/element", create);
				assertThat(a.next()).contains("canvas-ack", "\"seq\":1");
				a.raw(send + "/preview", """
						{"type":"STROKE_PREVIEW","strokeId":"s2","chunk":0,"points":[[10,11]]}
						""");
				assertThat(b.next()).contains("STROKE_PREVIEW", "\"who\":" + owner).doesNotContain("\"seq\"");
				a.raw(send + "/preview", """
						{"type":"CURSOR","points":[[0,5]]}
						""");
				assertThat(b.next()).contains("CURSOR");
				events.chat(meeting, owner, () -> db.queryForObject("""
						INSERT INTO meeting_chat_message(meeting_id, meeting_chat_sender_id, content)
						VALUES (?, ?, 'test') RETURNING meeting_chat_id
						""", Integer.class, meeting, owner));
				assertThat(b.next()).contains("\"seq\":2", "\"type\":\"CHAT\"");
				db.update("DELETE FROM work_space_member WHERE chatting_room_id=? AND user_id=?", room, peer);
				b.listen("ack", "/user/queue/canvas-ack");
				b.raw(send + "/element", create);
				assertThat(b.next()).contains("FORBIDDEN");
				a.raw(send + "/element", create.replace("line", "second"));
				assertThat(a.next()).contains("\"seq\":3");
				assertThat(b.frames.poll(500, TimeUnit.MILLISECONDS)).isNull();
			}
		} finally {
			rooms.delete(room, owner);
			db.update("DELETE FROM users WHERE user_id IN (?, ?)", owner, peer);
		}
	}

	private int participant() {
		return db.queryForObject("INSERT INTO users(nickname, google_sub, status) VALUES ('tester', ?, 'ACTIVE') RETURNING user_id",
				Integer.class, UUID.randomUUID().toString());
	}

	@Test
	void logoutBlocksOnlyTheRevokedLoginOnHttpAndLiveSockets() throws Exception {
		String login = UUID.randomUUID().toString();
		int id = auth.google(new GoogleIdentity.Identity(login, "chat@example.org", true)).userId();
		Integer room = null;
		String revokedId = null;
		try (var client = HttpClient.newHttpClient()) {
			String first = "Bearer " + auth.signup(id, login, "test-password", "tester").accessToken();
			revokedId = tokens.verify(first).getId();
			var response = client.send(request("/user/login")
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
							new AuthController.Login(login, "test-password")))).build(), HttpResponse.BodyHandlers.ofString());
			assertThat(response.statusCode()).isEqualTo(200);
			String second = "Bearer " + json.readTree(response.body()).get("accessToken").asString();
			room = rooms.create(id, "test").chatroomId();
			String topic = "/topic/chatroom/" + room;
			String destination = "/app/chatroom/" + room + "/chat";
			try (var a = new Socket(client, first); var b = new Socket(client, second)) {
				assertThat(a.next()).startsWith("CONNECTED");
				assertThat(b.next()).startsWith("CONNECTED");
				a.subscribe(topic);
				b.subscribe(topic);
				a.send(destination, "before");
				assertThat(a.next()).contains("before");
				assertThat(b.next()).contains("before");

				var logout = request("/user/logout").header("Authorization", first)
						.POST(HttpRequest.BodyPublishers.noBody()).build();
				assertThat(client.send(logout, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
				var history = request("/chatroom/" + room + "/chat").header("Authorization", first).build();
				assertThat(client.send(history, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);

				b.send(destination, "after");
				assertThat(b.next()).contains("after");
				assertThat(a.frames.poll(500, TimeUnit.MILLISECONDS)).isNull();
				a.send(destination, "blocked");
				assertThat(a.next()).startsWith("ERROR");
				try (var retry = new Socket(client, first)) {
					assertThat(retry.next()).startsWith("ERROR");
				}
				var validHistory = request("/chatroom/" + room + "/chat").header("Authorization", second).build();
				var result = client.send(validHistory, HttpResponse.BodyHandlers.ofString());
				assertThat(result.statusCode()).isEqualTo(200);
				assertThat(result.body()).contains("before", "after").doesNotContain("blocked");
			}
		} finally {
			if (room != null) rooms.delete(room, id);
			if (revokedId != null) db.update("DELETE FROM revoked_access_token WHERE token_id=?", revokedId);
			db.update("DELETE FROM users WHERE user_id=?", id);
		}
	}

	private HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path)).timeout(Duration.ofSeconds(8));
	}

	private class Socket implements WebSocket.Listener, AutoCloseable {
		private final WebSocket ws;
		private final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
		private final StringBuilder buffer = new StringBuilder();

		Socket(HttpClient client, String header) {
			ws = client.newWebSocketBuilder().subprotocols("v12.stomp").header("Origin", "http://localhost:5173")
					.buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws"), this).join();
			ws.sendText("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:" + header + "\n\n\0", true).join();
		}

		void listen(String id, String topic) {
			ws.sendText("SUBSCRIBE\nid:" + id + "\ndestination:" + topic + "\n\n\0", true).join();
		}

		void raw(String destination, String json) {
			ws.sendText("SEND\ndestination:" + destination + "\ncontent-type:application/json\n\n" + json + "\0", true).join();
		}

		void subscribe(String topic) throws InterruptedException {
			listen("room", topic);
			// The simple broker does not send a subscription receipt. Wait for a probe before sending chat.
			for (int i = 0; i < 50; i++) {
				broker.convertAndSend(topic, "probe");
				if (frames.poll(100, TimeUnit.MILLISECONDS) != null) return;
			}
			throw new AssertionError("Subscription not active");
		}

		void send(String destination, String content) {
			ws.sendText("SEND\ndestination:" + destination + "\ncontent-type:application/json\n\n"
					+ "{\"content\":\"" + content + "\",\"clientMessageId\":\"" + UUID.randomUUID() + "\"}\0", true).join();
		}

		String next() throws InterruptedException {
			String frame;
			do {
				frame = frames.poll(5, TimeUnit.SECONDS);
			} while (frame != null && frame.contains("probe"));
			return frame;
		}

		@Override
		public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
			buffer.append(data);
			if (last) {
				frames.add(buffer.toString());
				buffer.setLength(0);
			}
			socket.request(1);
			return null;
		}

		@Override
		public void close() {
			ws.abort();
		}
	}
}
