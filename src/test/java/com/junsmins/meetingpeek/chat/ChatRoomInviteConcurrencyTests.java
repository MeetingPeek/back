package com.junsmins.meetingpeek.chat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.junsmins.meetingpeek.common.error.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class ChatRoomInviteConcurrencyTests {

	@Autowired
	private ChatRoomService service;

	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void onlyOneUserCanRedeemTheSameLink() throws Exception {
		int creator = createUser();
		int first = createUser();
		int second = createUser();
		int roomId = service.create(creator, "초대 경쟁 테스트").chatroomId();

		try {
			String token = service.invite(roomId, creator).inviteToken();
			CyclicBarrier start = new CyclicBarrier(2);
			try (var executor = Executors.newFixedThreadPool(2)) {
				var firstResult = executor.submit(acceptAfter(start, token, first));
				var secondResult = executor.submit(acceptAfter(start, token, second));
				assertThat(List.of(firstResult.get(10, TimeUnit.SECONDS), secondResult.get(10, TimeUnit.SECONDS)))
						.containsExactlyInAnyOrder(200, 404);
			}
			assertThat(service.members(roomId, creator)).hasSize(2);
		} finally {
			service.members(roomId, creator).stream()
					.filter(member -> !member.owner())
					.forEach(member -> service.leave(roomId, member.userId()));
			service.delete(roomId, creator);
			jdbc.update("DELETE FROM users WHERE user_id IN (?, ?, ?)", creator, first, second);
		}
	}

	private Callable<Integer> acceptAfter(CyclicBarrier start, String token, int userId) {
		return () -> {
			start.await(5, TimeUnit.SECONDS);
			try {
				service.respondToInvite(token, userId, ChatRoomService.InviteDecision.ACCEPT);
				return 200;
			} catch (ApiException exception) {
				return exception.getStatus().value();
			}
		};
	}

	private int createUser() {
		return jdbc.queryForObject("""
				INSERT INTO users (nickname, google_sub, status)
				VALUES ('초대 테스트', ?, 'ACTIVE')
				RETURNING user_id
				""", Integer.class, "invite-test-" + UUID.randomUUID());
	}
}
