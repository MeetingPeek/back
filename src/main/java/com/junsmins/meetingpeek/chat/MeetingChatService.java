package com.junsmins.meetingpeek.chat;

import com.junsmins.meetingpeek.common.ContentModeration;
import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.event.MeetingEvent;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class MeetingChatService {

	private final MeetingChatMapper mapper;
	private final MeetingEventLog log;

	MeetingEvent send(int meetingId, int userId, ChatSendRequest request) {
		// 회의 행을 잠근 뒤 메시지 중복을 확인한다. 원문과 이벤트는 같이 커밋된다.
		return log.chat(meetingId, userId, () -> saveOrFind(meetingId, userId, request));
	}

	public MeetingEvent sendAgent(int meetingId, int userId, int inviteId, ChatSendRequest request) {
		return log.chat(meetingId, userId, () -> {
			var previous = mapper.findAgent(inviteId, request.clientMessageId());
			if (previous != null) return retry(previous, request);
			if (mapper.limited(inviteId)) {
				throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "AGENT_RATE_LIMITED", "잠시 후 다시 전송해 주세요.");
			}
			ContentModeration.requireAllowedText(request.content());
			return mapper.insertAgent(meetingId, userId, inviteId, request);
		});
	}

	private int saveOrFind(int meetingId, int userId, ChatSendRequest request) {
		var previous = mapper.find(meetingId, userId, request.clientMessageId());
		if (previous == null) {
			ContentModeration.requireAllowedText(request.content());
			return mapper.insert(meetingId, userId, request);
		}
		return retry(previous, request);
	}

	private int retry(MeetingChatMapper.SavedMessage previous, ChatSendRequest request) {
		if (!previous.content().equals(request.content())) {
			throw new ApiException(HttpStatus.CONFLICT, "CHAT_CLIENT_MESSAGE_ID_CONFLICT",
					"같은 전송 ID로 다른 내용을 보낼 수 없습니다.");
		}
		return previous.messageId();
	}
}
