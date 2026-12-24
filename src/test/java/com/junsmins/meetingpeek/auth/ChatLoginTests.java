package com.junsmins.meetingpeek.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.stream.LongStream;

import com.junsmins.meetingpeek.canvas.CanvasEdits;
import com.junsmins.meetingpeek.canvas.CanvasEdits.Edit;
import com.junsmins.meetingpeek.chat.ChatRoomService;
import com.junsmins.meetingpeek.chat.DirectChatService;
import com.junsmins.meetingpeek.chat.ChatService;
import com.junsmins.meetingpeek.chat.ChatSendRequest;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import com.junsmins.meetingpeek.friend.FriendService;
import com.junsmins.meetingpeek.meeting.MeetingService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"CHAT_JWT_SECRET_BASE64=" + AuthTests.KEY, "CHAT_ALLOWED_ORIGIN=http://localhost:5173",
		"server.address=127.0.0.1", "meetingpeek.auth.access-token-ttl-seconds=7200"})
class ChatLoginTests {
	@Value("${local.server.port}") int port;
	@Autowired AuthService auth;
	@Autowired AccessTokens tokens;
	@Autowired ChatRoomService rooms;
	@Autowired DirectChatService directChats;
	@Autowired ChatService chats;
	@Autowired FriendService friends;
	@Autowired MeetingService meetings;
	@Autowired MeetingEventLog meetingEvents;
	@Autowired CanvasEdits canvasEdits;
	@Autowired ObjectMapper json;
	@Autowired JdbcTemplate db;
	@Autowired SimpMessagingTemplate broker;

	@Test
	void onlyAcceptedFriendsSeeFirstConnectionAndLastDisconnect() throws Exception {
		int owner = participant(), peer = participant(), pending = participant();
		String host = "Bearer " + tokens.issue(owner).accessToken();
		String guest = "Bearer " + tokens.issue(peer).accessToken();
		var query = request("/friend").header("Authorization", host).build();
		try (var client = HttpClient.newHttpClient(); var observer = new Socket(client, host);
				var other = new Socket(client, "Bearer " + tokens.issue(pending).accessToken())) {
			assertThat(observer.next()).startsWith("CONNECTED");
			assertThat(other.next()).startsWith("CONNECTED");
			friends.requestById(peer, owner);
			friends.respond(owner, peer, true);
			friends.requestById(peer, pending);
			observer.personal(owner, "friend-events");
			other.personal(pending, "friend-events");
			assertFriend(client, query, peer, false, null);
			try (var first = new Socket(client, guest)) {
				assertThat(first.next()).startsWith("CONNECTED");
				assertFriendEvent(observer, peer, true);
				try (var second = new Socket(client, guest)) {
					assertThat(second.next()).startsWith("CONNECTED");
					observer.expectSilence();
				}
				observer.expectSilence();
				assertFriend(client, query, peer, true, null);
				assertThat(lastSeen(peer)).isNull();
			}
			String timestamp = assertFriendEvent(observer, peer, false);
			assertThat(OffsetDateTime.parse(timestamp)).isEqualTo(lastSeen(peer));
			assertFriend(client, query, peer, false, timestamp);
			try (var again = new Socket(client, guest)) {
				assertThat(again.next()).startsWith("CONNECTED");
				assertFriendEvent(observer, peer, true);
				assertFriend(client, query, peer, true, null);
			}
			assertFriendEvent(observer, peer, false);
			other.expectSilence();
		} finally {
			db.update("DELETE FROM friend WHERE requester_user_id=?", peer);
			db.update("DELETE FROM users WHERE user_id IN (?, ?, ?)", owner, peer, pending);
		}
	}

	private OffsetDateTime lastSeen(int id) {
		return db.queryForObject("SELECT last_seen_at FROM users WHERE user_id=?", OffsetDateTime.class, id);
	}

	private void assertFriend(HttpClient client, HttpRequest query, int peer, boolean online, String time) throws Exception {
		var list = json.readTree(client.send(query, HttpResponse.BodyHandlers.ofString()).body());
		assertThat(list.size()).isOne();
		var item = list.get(0);
		assertThat(item.propertyNames()).containsExactlyInAnyOrder("userId", "loginId", "nickname", "online", "lastSeenAt");
		assertThat(item.get("userId").asInt()).isEqualTo(peer);
		assertThat(item.get("online").asBoolean()).isEqualTo(online);
		if (time == null) assertThat(item.get("lastSeenAt").isNull()).isTrue();
		else assertThat(item.get("lastSeenAt").asString()).isEqualTo(time);
	}

	private String assertFriendEvent(Socket observer, int peer, boolean online) throws Exception {
		String frame = observer.next();
		var event = json.readTree(frame.substring(frame.indexOf("\n\n") + 2, frame.lastIndexOf('\0')));
		assertThat(event.propertyNames()).containsExactlyInAnyOrder("type", "userId", "online", "lastSeenAt");
		assertThat(event.get("type").asString()).isEqualTo("FRIEND_PRESENCE_CHANGED");
		assertThat(event.get("userId").asInt()).isEqualTo(peer);
		assertThat(event.get("online").asBoolean()).isEqualTo(online);
		assertThat(event.get("lastSeenAt").isNull()).isEqualTo(online);
		return online ? null : event.get("lastSeenAt").asString();
	}

	@Test
	void workspacePresenceTracksFirstConnectionMeetingSwitchAndLastAbort() throws Exception {
		int owner = participant(), peer = participant();
		int room = rooms.create(owner, "online").chatroomId();
		String path = "/chatroom/" + room + "/presence";
		String host = "Bearer " + tokens.issue(owner).accessToken();
		String guest = "Bearer " + tokens.issue(peer).accessToken();
		try (var client = HttpClient.newHttpClient(); var observer = new Socket(client, host)) {
			assertThat(observer.next()).startsWith("CONNECTED");
			observer.subscribe("/topic" + path);
			assertThat(client.send(request(path).header("Authorization", guest).build(),
					HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
			rooms.respondToInvite(rooms.invite(room, owner).inviteToken(), peer, ChatRoomService.InviteDecision.ACCEPT);
			int one = meetings.create(room, owner, "first").meeting().meetingId();
			int two = meetings.create(room, owner, "second").meeting().meetingId();
			var query = request(path).header("Authorization", host).build();
			var initial = json.readTree(client.send(query, HttpResponse.BodyHandlers.ofString()).body());
			assertThat(initial.get(0).get("online").asBoolean()).isTrue();
			assertThat(initial.get(1).get("online").asBoolean()).isFalse();
			try (var first = new Socket(client, guest)) {
				assertThat(first.next()).startsWith("CONNECTED");
				assertThat(observer.next()).contains("PRESENCE_CHANGED", "\"userId\":" + peer, "\"online\":true", "\"meetingId\":null");
				first.listen("one", "/topic/meeting/" + one + "/preview");
				assertThat(observer.next()).contains("\"meetingId\":" + one);
				try (var second = new Socket(client, guest)) {
					assertThat(second.next()).startsWith("CONNECTED");
					observer.expectSilence();
					second.listen("two", "/topic/meeting/" + two + "/preview");
					assertThat(observer.next()).contains("\"meetingId\":" + two);
					var snapshot = json.readTree(client.send(query, HttpResponse.BodyHandlers.ofString()).body());
					assertThat(snapshot.get(1).get("meetingId").asInt()).isEqualTo(two);
				}
				assertThat(observer.next()).contains("\"online\":true", "\"meetingId\":" + one);
				first.unsubscribe("one");
				assertThat(observer.next()).contains("\"online\":true", "\"meetingId\":null");
				first.listen("again", "/topic/meeting/" + one + "/preview");
				assertThat(observer.next()).contains("\"meetingId\":" + one);
				meetings.delete(room, one, owner);
				assertThat(observer.next()).contains("\"online\":true", "\"meetingId\":null");
			}
			assertThat(observer.next()).contains("\"online\":false", "\"meetingId\":null");
		} finally {
			deleteWorkspace(room, owner);
			db.update("DELETE FROM users WHERE user_id IN (?, ?)", owner, peer);
		}
	}

	@Test
	void directMessageUpdatesBothParticipantsAndReadEventsReachOnlyTheReader() throws Exception {
		int sender = participant(), peer = participant();
		friends.requestById(sender, peer);
		friends.respond(peer, sender, true);
		assertThat(directChats.list(sender)).isEmpty();
		int room = directChats.open(sender, peer).chatroomId();
		String token = "Bearer " + tokens.issue(peer).accessToken();
		try (var client = HttpClient.newHttpClient();
				var a = new Socket(client, "Bearer " + tokens.issue(sender).accessToken());
				var b = new Socket(client, token); var tab = new Socket(client, token)) {
			for (var socket : java.util.List.of(a, b, tab)) assertThat(socket.next()).startsWith("CONNECTED");
			a.personal(sender, "chatroom-events");
			b.personal(peer, "chatroom-events");
			tab.personal(peer, "chatroom-events");
			a.subscribe("errors", "/user/queue/errors");
			a.send("/app/chatroom/" + room + "/chat", "F**K", "blocked-direct");
			assertThat(a.next()).contains("CONTENT_NOT_ALLOWED");
			var message = new ChatSendRequest("hello", "one");
			int id = chats.send(room, sender, message).event().payload().messageId();
			chats.send(room, sender, message);
			assertThat(a.next()).contains("DIRECT_MESSAGE_SENT", "\"messageId\":" + id);
			for (var socket : java.util.List.of(b, tab)) {
				assertThat(socket.next()).contains("DIRECT_MESSAGE_RECEIVED", "\"messageId\":" + id,
						"\"senderUserId\":" + sender, "\"content\":\"hello\"", "\"at\":");
			}
			directChats.read(room, peer, id);
			directChats.read(room, peer, id);
			for (var socket : java.util.List.of(b, tab)) {
				assertThat(socket.next()).contains("DIRECT_CHAT_READ", "\"messageId\":" + id, "\"unreadCount\":0");
				socket.expectSilence();
			}
			a.expectSilence();
		} finally {
			db.update("DELETE FROM chatting_message WHERE chatting_room_id=?", room);
			db.update("DELETE FROM direct_chat WHERE chatting_room_id=?", room);
			db.update("DELETE FROM chatting_room WHERE chatting_room_id=?", room);
			db.update("DELETE FROM friend WHERE requester_user_id=?", sender);
			db.update("DELETE FROM users WHERE user_id IN (?, ?)", sender, peer);
		}
	}

	@Test
	void workspaceActivityReordersRoomsAndReachesMembersOutsideTheRoomTopic() throws Exception {
		int owner = participant(), member = participant();
		int older = rooms.create(owner, "Older").chatroomId();
		int newer = rooms.create(owner, "Newer").chatroomId();
		try (var client = HttpClient.newHttpClient()) {
			rooms.respondToInvite(rooms.invite(older, owner).inviteToken(), member, ChatRoomService.InviteDecision.ACCEPT);
			rooms.respondToInvite(rooms.invite(newer, owner).inviteToken(), member, ChatRoomService.InviteDecision.ACCEPT);
			assertThat(rooms.list(member)).extracting(room -> room.chatroomId()).containsExactly(newer, older);
			String memberToken = "Bearer " + tokens.issue(member).accessToken();
			try (var socket = new Socket(client, memberToken); var activitySocket = new Socket(client, memberToken)) {
				assertThat(socket.next()).startsWith("CONNECTED");
				assertThat(activitySocket.next()).startsWith("CONNECTED");
				socket.personal(member, "chatroom-events");
				activitySocket.personal(member, "workspace-activity");
				var message = chats.send(older, owner, new ChatSendRequest("Update", "workspace-order")).event();
				int messageId = message.payload().messageId();
				assertThat(socket.next()).contains("WORKSPACE_MESSAGE_POSTED", "\"chatroomId\":" + older,
						"\"messageId\":" + messageId);
				var sorted = rooms.list(member);
				assertThat(sorted).extracting(room -> room.chatroomId()).containsExactly(older, newer);
				assertThat(sorted.getFirst().lastMessageId()).isEqualTo(messageId);
				long revision = sorted.getFirst().activityId();
				assertThat(revision).isGreaterThan(sorted.getFirst().seenActivityId());
				assertThat(activitySocket.next()).contains("\"chatroomId\":" + older, "\"activityId\":" + revision);
				chats.send(older, owner, new ChatSendRequest("Another update", "workspace-order-next"));
				var updated = rooms.list(member).getFirst();
				assertThat(updated.activityId()).isGreaterThan(revision);
				assertThat(activitySocket.next()).contains("\"activityId\":" + updated.activityId());
				var read = request("/chatroom/" + older + "/activity/read").header("Authorization", memberToken)
						.header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString("{\"activityId\":" + revision + "}")).build();
				assertThat(client.send(read, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
				assertThat(activitySocket.next()).contains("\"seenActivityId\":" + revision);
				var afterRead = rooms.list(member).getFirst();
				assertThat(afterRead.seenActivityId()).isEqualTo(revision).isLessThan(afterRead.activityId());
			}
		} finally {
			deleteWorkspace(older, owner);
			deleteWorkspace(newer, owner);
			db.update("DELETE FROM users WHERE user_id IN (?, ?)", owner, member);
		}
	}

	@Test
	void friendAndInviteEventsReachTheirRecipientsAfterCommit() throws Exception {
		int owner = participant(), peer = participant(), member = participant();
		int room = rooms.create(owner, "team").chatroomId();
		String login = UUID.randomUUID().toString();
		try (var client = HttpClient.newHttpClient()) {
			db.update("UPDATE users SET login_id=? WHERE user_id=?", login, peer);
			db.update("UPDATE users SET login_id=? WHERE user_id=?", "owner-" + login, owner);
			var token = tokens.issue(owner);
			assertThat(token.expiresIn()).isEqualTo(7200);
			String header = "Bearer " + token.accessToken();
			var jwt = tokens.verify(header);
			assertThat(jwt.getExpiresAt()).isEqualTo(jwt.getIssuedAt().plusSeconds(7200));
			rooms.respondToInvite(rooms.invite(room, owner).inviteToken(), member, ChatRoomService.InviteDecision.ACCEPT);
			try (var a = new Socket(client, header);
					var c = new Socket(client, "Bearer " + tokens.issue(member).accessToken());
					var b = new Socket(client, "Bearer " + tokens.issue(peer).accessToken())) {
				assertThat(c.next()).startsWith("CONNECTED");
				assertThat(a.next()).startsWith("CONNECTED");
				assertThat(b.next()).startsWith("CONNECTED");
				a.personal(owner, "friend-events");
				b.personal(peer, "friend-events");
				friends.requestById(owner, peer);
				assertThat(b.next()).contains("FRIEND_REQUEST_RECEIVED", "\"requesterUserId\":" + owner,
						"\"loginId\":\"owner-" + login + "\"", "\"nickname\":\"tester\"");
				friends.respond(peer, owner, false);
				assertThat(a.next()).contains("FRIEND_REQUEST_REJECTED", "\"receiverUserId\":" + peer);
				friends.request(owner, login);
				assertThat(b.next()).contains("FRIEND_REQUEST_RECEIVED");
				friends.respond(peer, owner, true);
				assertThat(a.next()).contains("FRIEND_REQUEST_ACCEPTED");
				a.personal(owner, "chatroom-events");
				b.personal(peer, "chatroom-events");
				c.personal(member, "chatroom-events");
				var rejected = rooms.inviteUser(room, owner, peer);
				assertThat(b.next()).contains("INVITE_RECEIVED", rejected.inviteToken());
				rooms.respondToInvite(rejected.inviteToken(), peer, ChatRoomService.InviteDecision.REJECT);
				for (var socket : java.util.List.of(a, c)) {
					assertThat(socket.next()).contains("INVITE_REJECTED", "\"chatroomId\":" + room,
							"\"requesterUserId\":" + owner, "\"receiverUserId\":" + peer)
							.doesNotContain("recipientIds", "inviteToken");
				}
				rooms.respondToInvite(rejected.inviteToken(), peer, ChatRoomService.InviteDecision.REJECT);
				rooms.respondToInvite(rooms.invite(room, owner).inviteToken(), peer, ChatRoomService.InviteDecision.REJECT);
				a.expectSilence();
				b.expectSilence();
				c.expectSilence();
				var invite = rooms.inviteUser(room, owner, peer);
				assertThat(b.next()).contains("INVITE_RECEIVED", invite.inviteToken());
				rooms.respondToInvite(invite.inviteToken(), peer, ChatRoomService.InviteDecision.ACCEPT);
				assertThat(a.next()).contains("MEMBER_JOINED", "\"userId\":" + peer);
				assertThat(b.next()).contains("MEMBER_JOINED");
				rooms.respondToInvite(invite.inviteToken(), peer, ChatRoomService.InviteDecision.ACCEPT);
				a.expectSilence();
				b.expectSilence();
				friends.remove(owner, peer);
				assertThat(b.next()).contains("FRIEND_REMOVED", "\"userId\":" + owner,
						"\"friendUserId\":" + peer);
				a.expectSilence();
			}
		} finally {
			deleteWorkspace(room, owner);
			db.update("DELETE FROM friend WHERE requester_user_id=?", owner);
			db.update("DELETE FROM users WHERE user_id IN (?, ?, ?)", owner, peer, member);
		}
	}

	@Test
	void previewPresenceCountsUsersAcrossTabsAndSubscriptions() throws Exception {
		int owner = participant(), peer = participant();
		int room = rooms.create(owner, "presence").chatroomId();
		try (var client = HttpClient.newHttpClient()) {
			int meeting = meetings.create(room, owner, "one").meeting().meetingId();
			int other = meetings.create(room, owner, "two").meeting().meetingId();
			String preview = "/topic/meeting/" + meeting + "/preview";
			String path = "/meetings/" + meeting + "/participants";
			String host = "Bearer " + tokens.issue(owner).accessToken();
			String guest = "Bearer " + tokens.issue(peer).accessToken();
			assertThat(client.send(request(path).header("Authorization", guest).build(),
					HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
			rooms.respondToInvite(rooms.invite(room, owner).inviteToken(), peer, ChatRoomService.InviteDecision.ACCEPT);
			try (var observer = new Socket(client, host); var first = new Socket(client, guest)) {
				assertThat(observer.next()).startsWith("CONNECTED");
				assertThat(first.next()).startsWith("CONNECTED");
				observer.subscribe("/topic/meeting/" + meeting);
				assertParticipants(client, path, host);
				observer.preview("watch", preview);
				first.listen("live", preview);
				assertThat(observer.next()).contains("\"type\":\"JOIN\"", "\"who\":" + peer);
				try (var second = new Socket(client, guest)) {
					assertThat(second.next()).startsWith("CONNECTED");
					second.preview("live", preview);
					first.listen("extra", preview);
					first.unsubscribe("live");
					first.unsubscribe("extra");
					observer.expectSilence();
					assertParticipants(client, path, host, owner, peer);
					assertParticipants(client, "/meetings/" + other + "/participants", host);
				}
				assertThat(observer.next()).contains("\"type\":\"LEAVE\"", "\"who\":" + peer);
				assertParticipants(client, path, host, owner);
				first.listen("again", preview);
				assertThat(observer.next()).contains("\"type\":\"JOIN\"", "\"who\":" + peer);
				first.unsubscribe("again");
				assertThat(observer.next()).contains("\"type\":\"LEAVE\"", "\"who\":" + peer);
				assertParticipants(client, path, host, owner);
			}
		} finally {
			deleteWorkspace(room, owner);
			db.update("DELETE FROM users WHERE user_id IN (?, ?)", owner, peer);
		}
	}

	private void assertParticipants(HttpClient client, String path, String token, int... expected) throws Exception {
		var response = client.send(request(path).header("Authorization", token).build(), HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).isEqualTo(200);
		var participants = json.readTree(response.body());
		assertThat(participants.isArray()).isTrue();
		assertThat(participants.size()).isEqualTo(expected.length);
		for (int i = 0; i < expected.length; i++) {
			assertThat(participants.get(i).get("userId").asInt()).isEqualTo(expected[i]);
		}
	}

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
				b.preview("preview", topic + "/preview");
				String create = """
						{"type":"ELEMENT_CREATE","clientOperationId":"memo","elementType":"MEMO","data":{"text":"안건"}}
						""";
				a.raw(send + "/element", create);
				String ack = a.next();
				assertThat(ack).contains("canvas-ack", "ELEMENT_CREATE");
				String ackBody = ack.substring(ack.indexOf("\n\n") + 2, ack.lastIndexOf('\0'));
				int element = json.readTree(ackBody).get("event").get("el").asInt();
				assertThat(b.next()).contains("ELEMENT_CREATE", "\"seq\":1", "\"who\":" + owner);
				a.raw(send + "/element", create);
				assertThat(a.next()).contains("canvas-ack", "\"seq\":1");
				String edit = """
						{"type":"ELEMENT_UPDATE","clientOperationId":"edit","elementId":%d,"baseVersion":0,"data":{"text":"새 안건"}}
						""".formatted(element);
				a.raw(send + "/element", edit);
				assertThat(a.next()).contains("canvas-ack", "ELEMENT_UPDATE", "\"version\":1");
				assertThat(b.next()).contains("ELEMENT_UPDATE", "\"seq\":2");
				a.raw(send + "/element", edit.replace("\"edit\"", "\"stale\""));
				assertThat(a.next()).contains("canvas-ack", "\"clientOperationId\":\"stale\"", "ERR_ELEMENT_VERSION_CONFLICT");
				a.raw(send + "/preview", """
						{"type":"STROKE_PREVIEW","strokeId":"s2","chunk":0,"points":[[10,11]]}
						""");
				assertThat(b.next()).contains("STROKE_PREVIEW", "\"who\":" + owner).doesNotContain("\"seq\"");
				a.raw(send + "/preview", """
						{"type":"CURSOR","points":[[0,5]]}
						""");
				assertThat(b.next()).contains("CURSOR");
				meetingEvents.chat(meeting, owner, () -> db.queryForObject("""
						INSERT INTO meeting_chat_message(meeting_id, meeting_chat_sender_id, content)
						VALUES (?, ?, 'test') RETURNING meeting_chat_id
						""", Integer.class, meeting, owner));
				assertThat(b.next()).contains("\"seq\":3", "\"type\":\"CHAT\"");
				db.update("DELETE FROM work_space_member WHERE chatting_room_id=? AND user_id=?", room, peer);
				b.listen("ack", "/user/queue/canvas-ack");
				b.raw(send + "/element", create);
				assertThat(b.next()).contains("FORBIDDEN");
				a.raw(send + "/element", create.replace("memo", "second"));
				assertThat(a.next()).contains("\"seq\":4");
				assertThat(b.frames.poll(500, TimeUnit.MILLISECONDS)).isNull();
				a.raw(send + "/element", """
						{"type":"ELEMENT_DELETE","clientOperationId":"undo-create","elementId":%d,"baseVersion":1,"undoCreate":true}
						""".formatted(element));
				assertThat(a.next()).contains("canvas-ack", "ELEMENT_DELETE", "\"seq\":5");
			}
		} finally {
			deleteWorkspace(room, owner);
			db.update("DELETE FROM users WHERE user_id IN (?, ?)", owner, peer);
		}
	}

	private void deleteWorkspace(int room, int owner) {
		rooms.members(room, owner).stream()
				.filter(member -> !member.owner())
				.forEach(member -> rooms.leave(room, member.userId()));
		rooms.delete(room, owner);
	}

	private int participant() {
		return db.queryForObject("INSERT INTO users(nickname, google_sub, status) VALUES ('tester', ?, 'ACTIVE') RETURNING user_id",
				Integer.class, UUID.randomUUID().toString());
	}

	@Test
	void logoutBlocksOnlyTheRevokedLoginOnHttpAndLiveSockets() throws Exception {
		String login = UUID.randomUUID().toString().substring(0, 20);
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

	@Test
	void agentPresenceRequiresMembershipAndPublishesOncePerTransition() throws Exception {
		int host = createActiveUser(), guest = createActiveUser();
		int room = rooms.create(host, "회의").chatroomId();
		String bearer = "Bearer " + tokens.issue(host).accessToken();
		try (var client = HttpClient.newHttpClient()) {
			int meeting = meetings.create(room, host, "회의").meeting().meetingId();
			String topic = "/topic/meetings/" + meeting + "/agents";
			try (var stranger = new Socket(client, "Bearer " + tokens.issue(guest).accessToken())) {
				assertThat(stranger.next()).startsWith("CONNECTED");
				stranger.subscribe("agents", topic);
				assertThat(stranger.next()).startsWith("ERROR").contains("FORBIDDEN");
			}
			try (var observer = new Socket(client, bearer)) {
				assertThat(observer.next()).startsWith("CONNECTED");
				observer.subscribe(topic);
				String path = "/meetings/" + meeting + "/agents";
				var list = request(path).header("Authorization", bearer).GET().build();
				assertThat(client.send(list, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
				var create = request(path).header("Authorization", bearer).header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString("""
								{"serviceName":"뮤즈","mode":"API","readOnly":false}
								""")).build();
				var invite = json.readTree(client.send(create, HttpResponse.BodyHandlers.ofString()).body());
				var join = request("/agent/join").header("X-Agent-Token", invite.get("token").asString())
						.POST(HttpRequest.BodyPublishers.noBody()).build();
				assertThat(client.send(join, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
				assertThat(observer.next()).contains(topic, "AGENT_JOINED", "뮤즈", "joinedAt").doesNotContain("mpa_", "rolePrompt");
				assertThat(client.send(join, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
				var remove = request(path + "/" + invite.get("inviteId").asInt()).header("Authorization", bearer).DELETE().build();
				assertThat(client.send(remove, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
				assertThat(observer.next()).contains(topic, "AGENT_LEFT", "\"status\":\"REMOVED\"", "\"reason\":\"REMOVED\"");
			}
		} finally {
			rooms.delete(room, host);
			db.update("DELETE FROM users WHERE user_id IN (?,?)", host, guest);
		}
	}

	@Test
	void meetingChatUsesOneEventPerClientIdAndStopsDeliveryWhenAMemberLeaves() throws Exception {
		int owner = createActiveUser();
		int member = createActiveUser();
		int room = rooms.create(owner, "회의 채팅 테스트").chatroomId();
		try (var client = HttpClient.newHttpClient()) {
			int meeting = meetings.create(room, owner, "회의").meeting().meetingId();
			int otherMeeting = meetings.create(room, owner, "다른 회의").meeting().meetingId();
			String topic = "/topic/meetings/" + meeting + "/events";
			String destination = "/app/meetings/" + meeting + "/chat";
			String otherTopic = "/topic/meetings/" + otherMeeting + "/events";
			String workspaceTopic = "/topic/chatroom/" + room;
			String ownerToken = "Bearer " + tokens.issue(owner).accessToken();
			String memberToken = "Bearer " + tokens.issue(member).accessToken();

			try (var stranger = new Socket(client, memberToken)) {
				assertThat(stranger.next()).startsWith("CONNECTED");
				stranger.subscribe("room", topic);
				assertThat(stranger.next()).startsWith("ERROR").contains("FORBIDDEN");
			}

			rooms.respondToInvite(rooms.invite(room, owner).inviteToken(), member, ChatRoomService.InviteDecision.ACCEPT);
			try (var sender = new Socket(client, ownerToken); var receiver = new Socket(client, memberToken);
					var other = new Socket(client, ownerToken); var workspace = new Socket(client, ownerToken)) {
				assertThat(sender.next()).startsWith("CONNECTED");
				assertThat(receiver.next()).startsWith("CONNECTED");
				assertThat(other.next()).startsWith("CONNECTED");
				assertThat(workspace.next()).startsWith("CONNECTED");
				sender.subscribe("ack", "/user/queue/meeting-chat-ack");
				sender.subscribe("errors", "/user/queue/errors");
				sender.subscribe(topic);
				receiver.subscribe(topic);
				other.subscribe(otherTopic);
				workspace.subscribe(workspaceTopic);

				workspace.send("/app/chatroom/" + room + "/chat", "workspace message");
				other.send("/app/meetings/" + otherMeeting + "/chat", "other meeting message");
				assertThat(workspace.next()).contains(workspaceTopic, "workspace message");
				assertThat(other.next()).contains(otherTopic, "other meeting message");

				sender.send("/app/chatroom/" + room + "/chat", "야 동", "blocked-workspace");
				assertThat(sender.next()).contains("CONTENT_NOT_ALLOWED");
				for (String variant : List.of("ㅆ;발", "씌바", "씨1발")) {
					sender.send(destination, variant, UUID.randomUUID().toString());
					assertThat(sender.next()).contains("CONTENT_NOT_ALLOWED");
				}

				sender.send(destination, "first", "request-1");
				assertThat(sender.next()).contains(topic, "\"seq\":1", "\"type\":\"CHAT\"");
				assertThat(sender.next()).contains("meeting-chat-ack", "\"clientMessageId\":\"request-1\"", "\"seq\":1");
				assertThat(receiver.next()).contains(topic, "\"seq\":1", "\"content\":\"first\"");

				sender.send(destination, "first", "request-1");
				assertThat(sender.next()).contains("meeting-chat-ack", "\"seq\":1");
				sender.send(destination, "changed", "request-1");
				assertThat(sender.next()).contains("CHAT_CLIENT_MESSAGE_ID_CONFLICT");
				receiver.expectSilence();
				other.expectSilence();
				workspace.expectSilence();

				meetingEvents.createElement(meeting, owner, () -> db.queryForObject("""
						INSERT INTO canvas_element (meeting_id, type, data)
						VALUES (?, 'memo', '{"x":10}') RETURNING element_id
						""", Integer.class, meeting));
				assertThat(sender.next()).contains(topic, "\"seq\":2", "\"type\":\"ELEMENT_CREATE\"");
				assertThat(receiver.next()).contains(topic, "\"seq\":2", "\"type\":\"ELEMENT_CREATE\"");

				rooms.leave(room, member);
				receiver.subscribe("errors", "/user/queue/errors");
				sender.send(destination, "second", "request-2");
				assertThat(sender.next()).contains(topic, "\"seq\":3", "\"type\":\"CHAT\"");
				assertThat(sender.next()).contains("meeting-chat-ack", "\"seq\":3");
				receiver.expectSilence();
				receiver.send(destination, "blocked", "request-3");
				assertThat(receiver.next()).contains("FORBIDDEN");

				var history = request("/meetings/" + meeting + "/events").header("Authorization", ownerToken).build();
				var response = client.send(history, HttpResponse.BodyHandlers.ofString());
				assertThat(response.statusCode()).isEqualTo(200);
				var events = json.readTree(response.body()).get("items");
				assertThat(events.size()).isEqualTo(3);
				assertThat(events.get(0).at("/payload/content").asString()).isEqualTo("first");
				assertThat(events.get(1).get("type").asString()).isEqualTo("ELEMENT_CREATE");
				assertThat(events.get(2).at("/payload/content").asString()).isEqualTo("second");
				var workspaceHistory = request("/chatroom/" + room + "/chat").header("Authorization", ownerToken).build();
				var workspaceResponse = client.send(workspaceHistory, HttpResponse.BodyHandlers.ofString());
				assertThat(workspaceResponse.statusCode()).isEqualTo(200);
				var workspaceMessages = json.readTree(workspaceResponse.body()).get("messages");
				assertThat(workspaceMessages.size()).isEqualTo(1);
				assertThat(workspaceMessages.get(0).at("/payload/content").asString()).isEqualTo("workspace message");
				var otherHistory = request("/meetings/" + otherMeeting + "/events").header("Authorization", ownerToken).build();
				var otherResponse = client.send(otherHistory, HttpResponse.BodyHandlers.ofString());
				assertThat(otherResponse.statusCode()).isEqualTo(200);
				var otherEvents = json.readTree(otherResponse.body()).get("items");
				assertThat(otherEvents.size()).isEqualTo(1);
				assertThat(otherEvents.get(0).at("/payload/content").asString()).isEqualTo("other meeting message");
				assertThat(db.queryForObject("SELECT count(*) FROM meeting_chat_message WHERE meeting_id=?",
						Integer.class, meeting)).isEqualTo(2);
			}
		} finally {
			deleteWorkspace(room, owner);
			db.update("DELETE FROM users WHERE user_id IN (?, ?)", owner, member);
		}
	}

	@Test
	void tenParticipantsKeepTheSameCanvasAfterConcurrentEditsAndReconnects() throws Exception {
		int[] users = new int[10];
		Arrays.setAll(users, i -> participant());
		int room = rooms.create(users[0], "10명 동시 편집").chatroomId();
		var connections = new Socket[users.length];
		var client = HttpClient.newHttpClient();
		try {
			for (int i = 1; i < users.length; i++) {
				rooms.respondToInvite(rooms.invite(room, users[0]).inviteToken(), users[i],
						ChatRoomService.InviteDecision.ACCEPT);
			}
			int meeting = meetings.create(room, users[0], "10명 검증").meeting().meetingId();
			int memo = canvasEdits.apply(meeting, users[0], new Edit("seed-memo", "ELEMENT_CREATE",
					null, "MEMO", json.createObjectNode().put("text", "초안"), null)).el();
			int removed = canvasEdits.apply(meeting, users[0], new Edit("seed-rect", "ELEMENT_CREATE",
					null, "RECT", json.createObjectNode(), null)).el();
			String topic = "/topic/meeting/" + meeting;
			String edit = "/app/meeting/" + meeting + "/element";
			String chat = "/app/meetings/" + meeting + "/chat";
			String history = "/meetings/" + meeting + "/events";
			String snapshot = "/meetings/" + meeting + "/canvas";
			String[] headers = Arrays.stream(users).mapToObj(user -> "Bearer " + tokens.issue(user).accessToken())
					.toArray(String[]::new);
			List<List<JsonNode>> observed = new ArrayList<>();
			for (int i = 0; i < connections.length; i++) {
				connections[i] = openCanvasSocket(client, headers[i], topic);
				var initial = new ArrayList<JsonNode>();
				readJson(client, history, headers[i]).get("items").forEach(initial::add);
				observed.add(initial);
			}

			String create = """
					{"type":"ELEMENT_CREATE","clientOperationId":"retry-create","elementType":"MEMO","data":{"text":"재연결 확인"}}
					""";
			sendTogether(10, i -> {
				var socket = connections[i];
				switch (i) {
					case 0 -> socket.raw(edit, """
							{"type":"ELEMENT_UPDATE","clientOperationId":"move","elementId":%d,"data":{"x":42,"y":18}}
							""".formatted(memo));
					case 1 -> socket.raw(edit, """
							{"type":"ELEMENT_UPDATE","clientOperationId":"text","elementId":%d,"baseVersion":0,"data":{"text":"첫 수정"}}
							""".formatted(memo));
					case 2 -> socket.raw(edit, """
							{"type":"ELEMENT_DELETE","clientOperationId":"delete","elementId":%d,"baseVersion":0}
							""".formatted(removed));
					case 7 -> socket.raw(edit, create);
					default -> socket.send(chat, "첫 채팅 " + i, "first-" + i);
				}
			});
			for (int i = 0; i < connections.length; i++) collectEvents(connections[i], observed.get(i), 10);
			JsonNode firstSnapshot = readJson(client, snapshot, headers[0]);
			assertThat(firstSnapshot.at("/elements/0/data/text").asString()).isEqualTo("첫 수정");
			assertThat(firstSnapshot.at("/elements/0/data/x").asInt()).isEqualTo(42);
			assertThat(firstSnapshot.at("/elements/0/data/y").asInt()).isEqualTo(18);
			assertThat(firstSnapshot.get("lastAppliedSeq").asLong()).isEqualTo(12);

			for (int i = 7; i < connections.length; i++) connections[i].close();
			sendTogether(7, i -> {
				if (i < 2) connections[i].raw(edit, """
						{"type":"ELEMENT_UPDATE","clientOperationId":"race","elementId":%d,"baseVersion":2,"data":{"text":"두 번째 수정 %d"}}
						""".formatted(memo, i));
				else connections[i].send(chat, "연결이 끊긴 동안 " + i, "offline-" + i);
			});
			for (int i = 0; i < 7; i++) collectEvents(connections[i], observed.get(i), 6);
			for (int i = 7; i < connections.length; i++) {
				connections[i] = openCanvasSocket(client, headers[i], topic);
				var missing = readJson(client, history + "?after=12", headers[i]).get("items");
				assertThat(missing.size()).isEqualTo(6);
				missing.forEach(observed.get(i)::add);
			}
			sendTogether(10, i -> {
				if (i == 7) connections[i].raw(edit, create);
				else if (i == 8) connections[i].send(chat, "첫 채팅 8", "first-8");
				else connections[i].send(chat, "재연결 뒤 " + i, "reconnect-" + i);
			});
			for (int i = 0; i < connections.length; i++) collectEvents(connections[i], observed.get(i), 8);
			JsonNode finalSnapshot = readJson(client, snapshot, headers[0]);
			var persisted = readJson(client, history, headers[0]).get("items").valueStream().toList();
			assertThat(persisted.stream().map(event -> event.get("seq").asLong()))
					.containsExactlyElementsOf(LongStream.rangeClosed(1, 26).boxed().toList());
			assertThat(persisted.stream().filter(event -> event.at("/payload/data/text").asString()
					.startsWith("두 번째 수정"))).hasSize(1);
			for (var events : observed) {
				events.sort(Comparator.comparingLong(event -> event.get("seq").asLong()));
				assertThat(events).containsExactlyElementsOf(persisted);
				assertReplayedCanvas(events, finalSnapshot);
			}
		} finally {
			for (var socket : connections) if (socket != null) socket.close();
			client.close();
			deleteWorkspace(room, users[0]);
			for (int user : users) db.update("DELETE FROM users WHERE user_id = ?", user);
		}
	}

	private Socket openCanvasSocket(HttpClient client, String header, String topic) throws InterruptedException {
		var socket = new Socket(client, header);
		assertThat(socket.next()).startsWith("CONNECTED");
		socket.subscribe(topic);
		return socket;
	}

	private void sendTogether(int count, IntConsumer send) throws Exception {
		var start = new CyclicBarrier(count);
		try (var executor = Executors.newFixedThreadPool(count)) {
			List<Future<?>> sent = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				int index = i;
				sent.add(executor.submit(() -> {
					start.await(5, TimeUnit.SECONDS);
					send.accept(index);
					return null;
				}));
			}
			for (var future : sent) future.get(10, TimeUnit.SECONDS);
		}
	}

	private void collectEvents(Socket socket, List<JsonNode> events, int count) throws InterruptedException {
		for (int i = 0; i < count; i++) {
			String frame = socket.next();
			assertThat(frame).startsWith("MESSAGE");
			events.add(json.readTree(frame.substring(frame.indexOf("\n\n") + 2, frame.lastIndexOf('\0'))));
		}
	}

	private JsonNode readJson(HttpClient client, String path, String header) throws Exception {
		var response = client.send(request(path).header("Authorization", header).build(),
				HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).isEqualTo(200);
		return json.readTree(response.body());
	}

	private void assertReplayedCanvas(List<JsonNode> events, JsonNode snapshot) {
		var elements = new HashMap<Integer, ObjectNode>();
		for (var event : events) {
			int id = event.path("el").asInt();
			var payload = event.path("payload");
			switch (event.path("type").asString()) {
				case "ELEMENT_CREATE" -> elements.put(id, json.createObjectNode().put("elementId", id)
						.put("type", payload.path("type").asString()).put("version", payload.path("version").asInt())
						.set("data", payload.get("data").deepCopy()));
				case "ELEMENT_UPDATE" -> {
					var element = elements.get(id);
					((ObjectNode) element.get("data")).setAll((ObjectNode) payload.get("data"));
					element.put("version", payload.path("version").asInt());
				}
				case "ELEMENT_DELETE" -> elements.remove(id);
			}
		}
		assertThat(snapshot.get("lastAppliedSeq").asLong()).isEqualTo(events.getLast().get("seq").asLong());
		assertThat(snapshot.get("elements").valueStream()).containsExactlyInAnyOrderElementsOf(elements.values());
	}

	private int createActiveUser() {
		return db.queryForObject("""
				INSERT INTO users (nickname, google_sub, status) VALUES ('테스터', ?, 'ACTIVE') RETURNING user_id
				""", Integer.class, UUID.randomUUID().toString());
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

		void unsubscribe(String id) {
			ws.sendText("UNSUBSCRIBE\nid:" + id + "\n\n\0", true).join();
		}

		void preview(String id, String topic) throws InterruptedException {
			listen(id, topic);
			// 구독 등록과 본인의 JOIN 도착 순서는 보장되지 않는다.
			for (int i = 0; i < 50; i++) {
				broker.convertAndSend(topic, "probe");
				String frame = frames.poll(100, TimeUnit.MILLISECONDS);
				if (frame != null && frame.contains("probe")) return;
			}
			throw new AssertionError("Preview subscription not active");
		}

		void raw(String destination, String json) {
			ws.sendText("SEND\ndestination:" + destination + "\ncontent-type:application/json\n\n" + json + "\0", true).join();
		}

		void personal(int userId, String queue) throws InterruptedException {
			listen(queue, "/user/queue/" + queue);
			for (int i = 0; i < 50; i++) {
				broker.convertAndSendToUser(Integer.toString(userId), "/queue/" + queue, "probe-" + queue);
				String frame = frames.poll(100, TimeUnit.MILLISECONDS);
				if (frame != null && frame.contains("probe-" + queue)) return;
			}
			throw new AssertionError("Subscription not active: " + queue);
		}

		void subscribe(String topic) throws InterruptedException {
			subscribe("room", topic);
			// The simple broker does not send a subscription receipt. Wait for a probe before sending chat.
			for (int i = 0; i < 50; i++) {
				broker.convertAndSend(topic, "probe");
				if (frames.poll(100, TimeUnit.MILLISECONDS) != null) return;
			}
			throw new AssertionError("Subscription not active");
		}

		void subscribe(String id, String topic) {
			ws.sendText("SUBSCRIBE\nid:" + id + "\ndestination:" + topic + "\n\n\0", true).join();
		}

		void send(String destination, String content) {
			send(destination, content, UUID.randomUUID().toString());
		}

		void send(String destination, String content, String clientMessageId) {
			ws.sendText("SEND\ndestination:" + destination + "\ncontent-type:application/json\n\n"
					+ json.writeValueAsString(new ChatSendRequest(content, clientMessageId))
					+ "\0", true).join();
		}

		void expectSilence() throws InterruptedException {
			String frame;
			do {
				frame = frames.poll(300, TimeUnit.MILLISECONDS);
			} while (frame != null && frame.contains("probe"));
			assertThat(frame).isNull();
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
