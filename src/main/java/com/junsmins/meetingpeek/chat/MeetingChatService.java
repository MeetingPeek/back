package com.junsmins.meetingpeek.chat;

import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.event.MeetingEvent;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class MeetingChatService {

	private final MeetingChatMapper mapper;
	private final MeetingEventLog log;

	MeetingEvent send(int meetingId, int userId, ChatSendRequest request) {
		// 회의 행을 잠근 뒤 메시지 중복을 확인한다. 원문과 이벤트는 같이 커밋된다.
		return log.chat(meetingId, userId, () -> saveOrFind(meetingId, userId, request));
	}

	private int saveOrFind(int meetingId, int userId, ChatSendRequest request) {
		var previous = mapper.find(meetingId, userId, request.clientMessageId());
		if (previous == null) {
			return mapper.insert(meetingId, userId, request);
		}
		if (!previous.content().equals(request.content())) {
			throw new ApiException(HttpStatus.CONFLICT, "CHAT_CLIENT_MESSAGE_ID_CONFLICT",
					"같은 전송 ID로 다른 내용을 보낼 수 없습니다.");
		}
		return previous.messageId();
	}
}
