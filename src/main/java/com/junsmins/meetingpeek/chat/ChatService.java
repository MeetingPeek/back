package com.junsmins.meetingpeek.chat;

import java.util.List;

import com.junsmins.meetingpeek.common.ContentModeration;
import com.junsmins.meetingpeek.common.error.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class ChatService {

	private final ChatMapper mapper;
	private final ChatRoomMapper rooms;
	private final ApplicationEventPublisher events;
	private final PeekQuestionMapper peek;
	private final ObjectMapper json;
	private final WorkspaceActivityService activity;

	@Transactional
	public SendResult send(int roomId, int userId, ChatSendRequest request) {
		Integer friendId = null;
		if (mapper.lockRoomForSend(roomId, userId) == null) {
			friendId = mapper.lockDirectChatForSend(roomId, userId);
			if (friendId == null) {
				throw forbidden();
			}
			if (!rooms.areFriends(userId, friendId)) {
				throw new ApiException(HttpStatus.FORBIDDEN, "DIRECT_CHAT_NOT_FRIEND",
						"친구 관계일 때만 새 메시지를 보낼 수 있어요.");
			}
		}
		requireMember(roomId, userId);
		if (ContentModeration.containsBlockedText(request.content())
				&& mapper.findMessage(roomId, userId, request.clientMessageId()) == null) {
			throw ContentModeration.blockedText();
		}

		ChatMessage inserted = mapper.insertMessage(roomId, userId, request);
		if (inserted != null) {
			if (friendId != null) {
				events.publishEvent(new ChatRoomNotifications.DirectDelivery(friendId, roomId, inserted));
			} else {
				activity.changed(roomId, userId);
				events.publishEvent(new ChatRoomNotifications.WorkspaceDelivery(roomId, inserted.messageId(),
						rooms.listMembers(roomId).stream().map(ChatRoom.Member::userId).toList()));
				if (WorkspacePeekWorker.MENTION.matcher(request.content()).find()) {
					peek.enqueue(inserted.messageId());
				}
			}
			return new SendResult(ChatEvent.from(inserted), true);
		}

		ChatMessage previous = mapper.findMessage(roomId, userId, request.clientMessageId());
		if (!previous.content().equals(request.content())) {
			throw new ApiException(HttpStatus.CONFLICT, "CHAT_CLIENT_MESSAGE_ID_CONFLICT",
					"같은 전송 ID로 다른 내용을 보낼 수 없습니다.");
		}
		return new SendResult(ChatEvent.from(previous), false);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public HistoryPage history(int roomId, int userId, Long before, int limit) {
		requireMember(roomId, userId);
		var rows = mapper.history(roomId, before, limit + 1);
		var messages = rows.stream().limit(limit).map(row -> row.peekCards() == null
				? ChatEvent.from(row.message()) : ChatEvent.peek(row.message(), json.readTree(row.peekCards()))).toList();
		return new HistoryPage(messages, rows.size() > limit ? rows.get(limit - 1).messageId() : null);
	}

	public void requireMember(int roomId, int userId) {
		if (!isMember(roomId, userId)) {
			throw forbidden();
		}
	}

	public boolean isMember(int roomId, int userId) {
		return mapper.isMember(roomId, userId);
	}

	private ApiException forbidden() {
		return new ApiException(HttpStatus.FORBIDDEN, "CHAT_ACCESS_DENIED", "채팅에 접근할 권한이 없습니다.");
	}

	public record SendResult(ChatEvent event, boolean created) {
	}

	public record HistoryPage(List<ChatEvent> messages, Integer nextBefore) {
	}
}
