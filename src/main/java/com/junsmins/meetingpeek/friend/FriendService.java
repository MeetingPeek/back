package com.junsmins.meetingpeek.friend;

import java.util.List;

import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FriendService {
	private final FriendMapper mapper;

	private final ApplicationEventPublisher events;

	FriendService(FriendMapper mapper, ApplicationEventPublisher events) {
		this.mapper = mapper;
		this.events = events;
	}

	public record Request(int requesterUserId, int receiverUserId, String status) {}
	public record Result(String status) {}

	@Transactional
	public Request request(int sender, String loginId) {
		var participants = mapper.lockParticipants(sender, loginId);
		var requester = participants.stream().filter(user -> user.userId() == sender).findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다."));
		int receiver = participants.stream().filter(user -> loginId.equals(user.loginId()))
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

	public List<FriendMapper.Incoming> incoming(int userId) {
		return mapper.incoming(userId);
	}

	public List<FriendMapper.Member> friends(int userId) {
		return mapper.friends(userId);
	}
}
