package com.junsmins.meetingpeek.auth;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
		String login = UUID.randomUUID().toString();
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
