package com.junsmins.meetingpeek.chat;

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
	private final ChatRoomMapper rooms;
	private final ApplicationEventPublisher events;

	public List<Conversation> list(int userId) {
		return directChats.list(userId);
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
}
