package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;
import java.util.List;

import com.junsmins.meetingpeek.common.error.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class DirectChatService {

	private final DirectChatMapper directChats;
	private final ChatMapper chats;
	private final ChatRoomMapper rooms;
	private final ApplicationEventPublisher events;

	public List<ConversationSummary> list(int userId) {
		return directChats.list(userId).stream().map(row -> new ConversationSummary(row.roomId(), row.userId(),
				row.nickname(), row.messageId() == null ? null : new LastMessage(row.messageId(), row.content(),
						row.senderUserId(), row.at()), row.unreadCount())).toList();
	}

	@Transactional
	public ReadState read(int roomId, int userId, int messageId) {
		// 전송과 같은 방 행을 잠가 읽음 위치와 남은 메시지 수를 함께 확정한다.
		Integer peer = chats.lockDirectChatForSend(roomId, userId);
		if (peer == null) {
			throw new ApiException(HttpStatus.FORBIDDEN, "CHAT_ACCESS_DENIED", "1:1 채팅에 접근할 권한이 없습니다.");
		}
		if (!directChats.containsMessage(roomId, messageId)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "DIRECT_MESSAGE_NOT_FOUND", "채팅방의 메시지를 찾을 수 없습니다.");
		}
		boolean advanced = directChats.advanceRead(roomId, userId, messageId) == 1;
		ReadState state = directChats.readState(roomId, userId, peer);
		if (advanced) {
			events.publishEvent(new ChatRoomNotifications.DirectRead(userId, state));
		}
		return state;
	}

	@Transactional
	public Conversation open(int userId, int friendId) {
		if (userId == friendId || directChats.lockParticipants(userId, friendId).size() != 2
				|| !rooms.areFriends(userId, friendId)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "DIRECT_CHAT_NOT_FRIEND", "친구와만 1:1 채팅을 시작할 수 있어요.");
		}
		Conversation existing = directChats.find(userId, friendId);
		if (existing != null) {
			return existing;
		}

		int roomId = rooms.insertRoom("1:1 채팅", userId).chatroomId();
		directChats.insert(roomId, userId, friendId);
		events.publishEvent(new ChatRoomNotifications.DirectChatOpened("DIRECT_CHAT_OPENED", roomId, userId, friendId));
		return directChats.find(userId, friendId);
	}

	public record Conversation(int chatroomId, int userId, String nickname) {}
	public record LastMessage(int messageId, String content, Integer senderUserId, OffsetDateTime at) {}
	public record ConversationSummary(int chatroomId, int userId, String nickname, LastMessage lastMessage,
			long unreadCount) {}
	public record ReadState(int chatroomId, int messageId, long unreadCount) {}
}
