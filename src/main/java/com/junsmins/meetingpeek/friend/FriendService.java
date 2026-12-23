package com.junsmins.meetingpeek.friend;

import java.time.OffsetDateTime;
import java.util.List;

import com.junsmins.meetingpeek.chat.WorkspacePresence;

import com.junsmins.meetingpeek.common.error.ApiException;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class FriendService {
	private final FriendMapper mapper;
	private final WorkspacePresence presence;
	private final ApplicationEventPublisher events;

	public record Request(int requesterUserId, int receiverUserId, String status) {}
	public record Result(String status) {}

	@Transactional
	public Request request(int sender, String loginId) {
		return request(sender, loginId, null);
	}

	@Transactional
	public Request requestById(int sender, int receiver) {
		return request(sender, null, receiver);
	}

	private Request request(int sender, String loginId, Integer targetId) {
		var participants = mapper.lockParticipants(sender, loginId, targetId);
		var requester = participants.stream().filter(user -> user.userId() == sender).findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다."));
		int receiver = participants.stream()
				.filter(user -> targetId != null ? user.userId() == targetId : loginId.equals(user.loginId()))
				.findFirst().orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
						"USER_NOT_FOUND", "사용자를 찾을 수 없습니다.")).userId();
		if (sender == receiver) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "본인에게 친구 신청을 할 수 없습니다.");
		}
		if (mapper.hasRelationship(sender, receiver) || mapper.request(sender, receiver) != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "FRIEND_REQUEST_CONFLICT", "이미 친구이거나 대기 중인 요청이 있습니다.");
		}
		events.publishEvent(new FriendNotifications.Received("FRIEND_REQUEST_RECEIVED", sender, receiver,
				requester.loginId(), requester.nickname()));
		return new Request(sender, receiver, "PENDING");
	}

	@Transactional
	public Result respond(int receiver, int sender, boolean accept) {
		String status = accept ? "ACCEPTED" : "REJECTED";
		if (mapper.respond(sender, receiver, status) == 1) {
			events.publishEvent(new FriendNotifications.Decided("FRIEND_REQUEST_" + status, sender, receiver));
			return new Result(status);
		}
		if (!mapper.requestExists(sender, receiver)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "FRIEND_REQUEST_NOT_FOUND", "받은 요청을 찾을 수 없습니다.");
		}
		throw new ApiException(HttpStatus.CONFLICT, "FRIEND_REQUEST_ALREADY_PROCESSED", "이미 처리한 친구 신청입니다.");
	}

	public List<FriendMapper.Sent> sent(int userId) {
		return mapper.sent(userId);
	}

	public List<FriendMapper.Incoming> incoming(int userId) {
		return mapper.incoming(userId);
	}

	public record Friend(int userId, String loginId, String nickname, boolean online, OffsetDateTime lastSeenAt) {}

	public List<Friend> friends(int userId) {
		var connected = presence.onlineUserIds();
		return mapper.friends(userId).stream().map(row -> {
			boolean online = connected.contains(row.userId());
			return new Friend(row.userId(), row.loginId(), row.nickname(), online, online ? null : row.lastSeenAt());
		}).toList();
	}

	@Transactional
	public void remove(int userId, int friendUserId) {
		if (mapper.remove(userId, friendUserId) == 0) {
			throw new ApiException(HttpStatus.NOT_FOUND, "FRIEND_NOT_FOUND", "친구 관계를 찾을 수 없습니다.");
		}
		events.publishEvent(new FriendNotifications.Removed("FRIEND_REMOVED", userId, friendUserId));
	}
}
