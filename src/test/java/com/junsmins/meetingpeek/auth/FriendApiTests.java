package com.junsmins.meetingpeek.auth;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.junsmins.meetingpeek.chat.ChatRoomService;
import com.junsmins.meetingpeek.chat.ChatService;
import com.junsmins.meetingpeek.chat.ChatSendRequest;
import com.junsmins.meetingpeek.chat.DirectChatService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "CHAT_JWT_SECRET_BASE64=" + AuthTests.KEY)
@AutoConfigureMockMvc
class FriendApiTests {
	private static final String FRIEND = "/api/friend";
	private static final String REQUEST = FRIEND + "/request";

	@Autowired MockMvc mvc;
	@Autowired AuthService auth;
	@Autowired FriendFixtures fixtures;
	@Autowired ChatRoomService rooms;
	@Autowired ChatService chats;
	@Autowired DirectChatService directChats;
	@Autowired JdbcTemplate db;

	@Mapper
	interface FriendFixtures {
		@Delete("DELETE FROM friend WHERE requester_user_id=#{id} OR receiver_user_id=#{id}")
		void clearRequests(int id);

		@Delete("DELETE FROM users WHERE user_id=#{id}")
		void clearUser(int id);

		@Select("SELECT count(*) FROM friend WHERE requester_user_id=#{id} OR receiver_user_id=#{id}")
		int count(int id);
	}

	record User(int id, String login, String header) {}
	private User a, b, c;

	private User user(String nickname) {
		String login = UUID.randomUUID().toString().substring(0, 20);
		int id = auth.google(new GoogleIdentity.Identity(login, "friend@example.org", true)).userId();
		return new User(id, login, "Bearer " + auth.signup(id, login, "test-password", nickname).accessToken());
	}

	@BeforeEach
	void setup() {
		a = user("신청자");
		b = user("수신자");
		c = user("제3자");
	}

	@AfterEach
	void cleanup() {
		for (User user : new User[]{a, b, c}) {
			if (user == null) continue;
			fixtures.clearRequests(user.id());
			fixtures.clearUser(user.id());
		}
	}

	private ResultActions send(User sender, String login) throws Exception {
		return mvc.perform(post(REQUEST).header("Authorization", sender.header()).contentType("application/json")
				.content("{\"loginId\":\"" + login + "\"}"));
	}

	private ResultActions respond(User receiver, int sender, boolean accept) throws Exception {
		return mvc.perform(post(REQUEST + "/" + sender).header("Authorization", receiver.header())
				.contentType("application/json").content("{\"accept\":" + accept + "}"));
	}

	private ResultActions list(String path, User user) throws Exception {
		return mvc.perform(get(path).header("Authorization", user.header())).andExpect(status().isOk());
	}

	private ResultActions remove(User user, int targetId) throws Exception {
		return mvc.perform(delete(FRIEND + "/" + targetId).header("Authorization", user.header()));
	}

	private ResultActions sendById(User user, int id) throws Exception {
		return mvc.perform(post(REQUEST + "/user").header("Authorization", user.header())
				.contentType("application/json").content("{\"userId\":" + id + "}"));
	}

	@Test
	void userIdRequestsShareRulesAndSentShowsOnlyPending() throws Exception {
		String sent = REQUEST + "/sent";
		sendById(a, a.id()).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		sendById(a, Integer.MAX_VALUE).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("USER_NOT_FOUND"));
		sendById(a, b.id()).andExpect(status().isCreated()).andExpect(jsonPath("$.receiverUserId").value(b.id()));
		send(b, a.login()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("FRIEND_REQUEST_CONFLICT"));
		list(sent, a).andExpect(jsonPath("$[0].receiverUserId").value(b.id())).andExpect(jsonPath("$[0].createdAt").isString());
		list(sent, b).andExpect(content().json("[]"));
		respond(b, a.id(), false).andExpect(status().isOk());
		list(sent, a).andExpect(content().json("[]"));
		send(a, b.login()).andExpect(status().isCreated());
		list(sent, a).andExpect(jsonPath("$[0].receiverUserId").value(b.id()));
		respond(b, a.id(), true).andExpect(status().isOk());
		list(sent, a).andExpect(content().json("[]"));
	}

	private ResultActions read(User user, int roomId, int messageId) throws Exception {
		return mvc.perform(post("/api/direct-chat/" + roomId + "/read").header("Authorization", user.header())
				.contentType("application/json").content("{\"messageId\":" + messageId + "}"));
	}

	@Test
	void directChatListOrdersByActivityAndReadNeverMovesBackwards() throws Exception {
		String path = "/api/direct-chat";
		mvc.perform(post(path + "/" + b.id()).header("Authorization", a.header())).andExpect(status().isForbidden());
		for (User peer : List.of(b, c)) {
			sendById(a, peer.id()).andExpect(status().isCreated());
			respond(peer, a.id(), true).andExpect(status().isOk());
		}
		int room = directChats.open(a.id(), b.id()).chatroomId();
		int other = directChats.open(a.id(), c.id()).chatroomId();
		try {
			list(path, a).andExpect(jsonPath("$[0].lastMessage").value(org.hamcrest.Matchers.nullValue()))
					.andExpect(jsonPath("$[0].unreadCount").value(0));
			int foreign = chats.send(other, c.id(), new ChatSendRequest("other", "one")).event().payload().messageId();
			int first = chats.send(room, b.id(), new ChatSendRequest("first", "one")).event().payload().messageId();
			int second = chats.send(room, b.id(), new ChatSendRequest("second", "two")).event().payload().messageId();
			chats.send(room, a.id(), new ChatSendRequest("mine", "three"));
			list(path, a).andExpect(jsonPath("$[0].chatroomId").value(room))
					.andExpect(jsonPath("$[0].lastMessage.content").value("mine"))
					.andExpect(jsonPath("$[0].lastMessage.senderUserId").value(a.id()))
					.andExpect(jsonPath("$[0].lastMessage.at").isString())
					.andExpect(jsonPath("$[0].unreadCount").value(2));
			read(c, room, second).andExpect(status().isForbidden());
			read(a, room, foreign).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DIRECT_MESSAGE_NOT_FOUND"));
			read(a, room, first).andExpect(status().isOk()).andExpect(jsonPath("$.unreadCount").value(1));
			read(a, room, second).andExpect(status().isOk()).andExpect(jsonPath("$.unreadCount").value(0));
			read(a, room, first).andExpect(status().isOk()).andExpect(jsonPath("$.messageId").value(second));
			list(path, a).andExpect(jsonPath("$[0].unreadCount").value(0)).andExpect(jsonPath("$[1].unreadCount").value(1));
			list(path, b).andExpect(jsonPath("$[0].unreadCount").value(1));
		} finally {
			db.update("DELETE FROM chatting_message WHERE chatting_room_id IN (?,?)", room, other);
			db.update("DELETE FROM direct_chat WHERE chatting_room_id IN (?,?)", room, other);
			db.update("DELETE FROM chatting_room WHERE chatting_room_id IN (?,?)", room, other);
		}
	}

	private ResultActions direct(int room, User sender, User target) throws Exception {
		return mvc.perform(post("/api/chatroom/" + room + "/invite/user").header("Authorization", sender.header())
				.contentType("application/json").content("{\"userId\":" + target.id() + "}"));
	}

	private ResultActions decide(String token, User user, String decision) throws Exception {
		return mvc.perform(post("/api/chatroom/invite/" + token).header("Authorization", user.header())
				.contentType("application/json").content("{\"decision\":\"" + decision + "\"}"));
	}

	@Test
	void roomMembersSeeOnlyLiveDirectInvitesForTheirRoom() throws Exception {
		int room = rooms.create(a.id(), "team").chatroomId();
		int other = rooms.create(a.id(), "other").chatroomId();
		String path = "/api/chatroom/" + room + "/invites/pending";
		try {
			send(a, b.login()).andExpect(status().isCreated());
			respond(b, a.id(), true).andExpect(status().isOk());
			rooms.respondToInvite(rooms.invite(room, a.id()).inviteToken(), c.id(), ChatRoomService.InviteDecision.ACCEPT);
			rooms.invite(room, a.id());
			rooms.inviteUser(other, a.id(), b.id());
			list(path, a).andExpect(content().json("[]"));
			var invite = rooms.inviteUser(room, a.id(), b.id());
			mvc.perform(get(path).header("Authorization", b.header()))
					.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CHAT_ACCESS_DENIED"));
			list(path, c).andExpect(jsonPath("$.length()").value(1))
					.andExpect(jsonPath("$[0].length()").value(3))
					.andExpect(jsonPath("$[0].receiverUserId").value(b.id()))
					.andExpect(jsonPath("$[0].requesterUserId").value(a.id()))
					.andExpect(jsonPath("$[0].expiresAt").isString());
			decide(invite.inviteToken(), b, "REJECT").andExpect(status().isOk());
			list(path, c).andExpect(content().json("[]"));
			rooms.inviteUser(room, a.id(), b.id());
			db.update("UPDATE chatting_room_invitation SET expires_at=now() WHERE chatting_room_id=?", room);
			list(path, a).andExpect(content().json("[]"));
			decide(rooms.inviteUser(room, a.id(), b.id()).inviteToken(), b, "ACCEPT").andExpect(status().isOk());
			list(path, b).andExpect(content().json("[]"));
		} finally {
			deleteWorkspace(room, a);
			rooms.delete(other, a.id());
		}
		mvc.perform(get(path).header("Authorization", a.header()))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("CHATROOM_NOT_FOUND"));
		mvc.perform(get("/api/chatroom/" + room + "/presence").header("Authorization", a.header()))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("CHATROOM_NOT_FOUND"));
	}

	@Test
	void onlyInvitedFriendCanViewAndConsumePendingInvite() throws Exception {
		String inbox = "/api/chatroom/invites/received";
		int room = rooms.create(a.id(), "team").chatroomId();
		try {
			send(b, a.login()).andExpect(status().isCreated());
			direct(room, a, b).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("INVITE_NOT_FRIEND"));
			respond(a, b.id(), true).andExpect(status().isOk());
			direct(room, b, a).andExpect(status().isForbidden());
			direct(room, a, b).andExpect(status().isCreated());
			direct(room, a, b).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVITE_PENDING"));
			String token = rooms.receivedInvites(b.id()).getFirst().inviteToken();
			list(inbox, b).andExpect(jsonPath("$[0].name").value("team"))
					.andExpect(jsonPath("$[0].requesterUserId").value(a.id()))
					.andExpect(jsonPath("$[0].inviteToken").value(token));
			list(inbox, c).andExpect(content().json("[]"));
			list("/api/chatroom/invite/" + token, b).andExpect(jsonPath("$.status").value("PENDING"));
			mvc.perform(get("/api/chatroom/invite/" + token).header("Authorization", a.header()))
					.andExpect(status().isNotFound());
			decide(token, c, "ACCEPT").andExpect(status().isNotFound());
			decide(token, b, "REJECT").andExpect(status().isOk());
			list(inbox, b).andExpect(content().json("[]"));
			assertThat(rooms.members(room, a.id())).hasSize(1);
			direct(room, a, b).andExpect(status().isCreated());
			String expired = rooms.receivedInvites(b.id()).getFirst().inviteToken();
			db.update("UPDATE chatting_room_invitation SET expires_at = now() WHERE chatting_room_id = ?", room);
			list(inbox, b).andExpect(content().json("[]"));
			decide(expired, b, "ACCEPT").andExpect(status().isGone());
			direct(room, a, b).andExpect(status().isCreated());
			String link = rooms.invite(room, a.id()).inviteToken();
			decide(link, b, "ACCEPT").andExpect(status().isOk());
			list(inbox, b).andExpect(content().json("[]"));
			direct(room, a, b).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHATROOM_ALREADY_MEMBER"));
		} finally {
			deleteWorkspace(room, a);
		}
	}

	@Test
	void workspaceOwnerCanLeaveWithSuccessorAndOnlyLastOwnerCanDelete() throws Exception {
		int room = rooms.create(a.id(), "team").chatroomId();
		String path = "/api/chatroom/" + room;
		String leavePath = path + "/member/me";
		try {
			rooms.respondToInvite(rooms.invite(room, a.id()).inviteToken(), b.id(), ChatRoomService.InviteDecision.ACCEPT);
			mvc.perform(delete(path).header("Authorization", a.header()))
					.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHATROOM_HAS_OTHER_MEMBERS"));
			mvc.perform(delete(path).header("Authorization", b.header()))
					.andExpect(status().isForbidden());
			mvc.perform(delete(leavePath).header("Authorization", a.header()))
					.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHATROOM_OWNER_CANNOT_LEAVE"));
			mvc.perform(delete(leavePath).header("Authorization", a.header()).param("successorId", String.valueOf(c.id())))
					.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CHATROOM_OWNER_TARGET_INVALID"));
			mvc.perform(delete(leavePath).header("Authorization", b.header()).param("successorId", String.valueOf(a.id())))
					.andExpect(status().isForbidden());
			rooms.respondToInvite(rooms.invite(room, a.id()).inviteToken(), c.id(), ChatRoomService.InviteDecision.ACCEPT);
			mvc.perform(delete(leavePath).header("Authorization", c.header())).andExpect(status().isNoContent());
			assertThat(rooms.list(c.id())).isEmpty();
			assertThat(rooms.members(room, a.id())).hasSize(2);

			mvc.perform(delete(leavePath).header("Authorization", a.header()).param("successorId", String.valueOf(b.id())))
					.andExpect(status().isNoContent());
			assertThat(rooms.list(a.id())).isEmpty();
			assertThat(rooms.members(room, b.id())).singleElement()
					.satisfies(member -> assertThat(member.owner()).isTrue());
			mvc.perform(delete(leavePath).header("Authorization", b.header()))
					.andExpect(status().isConflict());
			mvc.perform(delete(path).header("Authorization", b.header())).andExpect(status().isNoContent());
			assertThat(rooms.list(b.id())).isEmpty();
		} finally {
			if (!rooms.list(a.id()).isEmpty()) deleteWorkspace(room, a);
			else if (!rooms.list(b.id()).isEmpty()) deleteWorkspace(room, b);
		}
	}

	private void deleteWorkspace(int room, User owner) {
		rooms.members(room, owner.id()).stream()
				.filter(member -> !member.owner())
				.forEach(member -> rooms.leave(room, member.userId()));
		rooms.delete(room, owner.id());
	}

	@Test
	void onlyReceiverCanAcceptAndBothSeeEachOther() throws Exception {
		send(a, b.login()).andExpect(status().isCreated()).andExpect(jsonPath("$.requesterUserId").value(a.id()))
				.andExpect(jsonPath("$.receiverUserId").value(b.id())).andExpect(jsonPath("$.status").value("PENDING"));
		list(REQUEST, b).andExpect(jsonPath("$[0].requesterUserId").value(a.id()))
				.andExpect(jsonPath("$[0].loginId").value(a.login())).andExpect(jsonPath("$[0].nickname").value("신청자"))
				.andExpect(jsonPath("$[0].createdAt").isString());
		list(REQUEST, a).andExpect(content().json("[]"));
		list(FRIEND, b).andExpect(content().json("[]"));
		respond(c, a.id(), true).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("FRIEND_REQUEST_NOT_FOUND"));
		respond(b, a.id(), true).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACCEPTED"));
		respond(b, a.id(), false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("FRIEND_REQUEST_ALREADY_PROCESSED"));
		list(REQUEST, b).andExpect(content().json("[]"));
		list(FRIEND, a).andExpect(jsonPath("$[0].userId").value(b.id()));
		list(FRIEND, b).andExpect(jsonPath("$[0].userId").value(a.id()));
		list(FRIEND, c).andExpect(content().json("[]"));
		send(b, a.login()).andExpect(status().isConflict());
	}

	@Test
	void eitherFriendCanRemoveTheRelationshipAndRequestAgain() throws Exception {
		mvc.perform(delete(FRIEND + "/" + b.id())).andExpect(status().isUnauthorized());
		remove(a, 0).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		send(a, b.login()).andExpect(status().isCreated());
		remove(a, b.id()).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("FRIEND_NOT_FOUND"));
		respond(b, a.id(), true).andExpect(status().isOk());
		remove(c, b.id()).andExpect(status().isNotFound());
		list(FRIEND, b).andExpect(jsonPath("$[0].userId").value(a.id()));
		remove(b, a.id()).andExpect(status().isNoContent());
		list(FRIEND, a).andExpect(content().json("[]"));
		list(FRIEND, b).andExpect(content().json("[]"));
		remove(b, a.id()).andExpect(status().isNotFound());
		send(a, b.login()).andExpect(status().isCreated());
		respond(b, a.id(), true).andExpect(status().isOk());
		remove(a, b.id()).andExpect(status().isNoContent());
	}

	@Test
	void rejectAndRetry() throws Exception {
		send(a, b.login()).andExpect(status().isCreated());
		send(a, b.login()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("FRIEND_REQUEST_CONFLICT"));
		send(b, a.login()).andExpect(status().isConflict());
		respond(b, a.id(), false).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REJECTED"));
		list(FRIEND, a).andExpect(content().json("[]"));
		list(FRIEND, b).andExpect(content().json("[]"));
		list(REQUEST, b).andExpect(content().json("[]"));
		send(a, b.login()).andExpect(status().isCreated());
		respond(b, a.id(), true).andExpect(status().isOk());
		assertThat(fixtures.count(a.id())).isOne();
	}

	@Test
	void invalidRequestsAndWithdrawnAccount() throws Exception {
		mvc.perform(get(FRIEND)).andExpect(status().isUnauthorized());
		send(a, a.login()).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		send(a, " ").andExpect(status().isBadRequest());
		send(a, UUID.randomUUID().toString()).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("USER_NOT_FOUND"));
		mvc.perform(post(REQUEST + "/" + a.id()).header("Authorization", b.header()).contentType("application/json")
				.content("{}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		auth.withdraw(b.id());
		send(a, b.login()).andExpect(status().isNotFound());
		send(b, a.login()).andExpect(status().isUnauthorized());
	}

	private List<Integer> race(Callable<ResultActions> one, Callable<ResultActions> two) throws Exception {
		var barrier = new CyclicBarrier(2);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var results = List.of(one, two).stream().map(action -> pool.submit(() -> {
				barrier.await(5, TimeUnit.SECONDS);
				return action.call().andReturn().getResponse().getStatus();
			})).toList();
			return List.of(results.get(0).get(10, TimeUnit.SECONDS), results.get(1).get(10, TimeUnit.SECONDS));
		}
	}

	@Test
	void concurrentOppositeRequestsCreateOneRow() throws Exception {
		assertThat(race(() -> send(a, b.login()), () -> send(b, a.login()))).containsExactlyInAnyOrder(201, 409);
		assertThat(fixtures.count(a.id())).isOne();
	}

	@Test
	void concurrentAcceptAndRejectHaveOneWinner() throws Exception {
		send(a, b.login()).andExpect(status().isCreated());
		assertThat(race(() -> respond(b, a.id(), true), () -> respond(b, a.id(), false)))
				.containsExactlyInAnyOrder(200, 409);
		list(REQUEST, b).andExpect(content().json("[]"));
	}
}
