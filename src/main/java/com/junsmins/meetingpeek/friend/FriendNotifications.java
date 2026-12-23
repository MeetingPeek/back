package com.junsmins.meetingpeek.friend;

import java.time.OffsetDateTime;

import com.junsmins.meetingpeek.chat.WorkspacePresence;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class FriendNotifications {
	private static final String QUEUE = "/queue/friend-events";
	public static final String SUBSCRIPTION = "/user" + QUEUE;

	private final SimpMessagingTemplate messaging;
	private final FriendMapper mapper;

	record Presence(String type, int userId, boolean online, OffsetDateTime lastSeenAt) {}

	@EventListener
	public void presenceChanged(WorkspacePresence.ConnectionChanged change) {
		int userId = change.userId();
		var lastSeenAt = change.online() ? null : mapper.markOffline(userId);
		if (!change.online() && lastSeenAt == null) return;
		var event = new Presence("FRIEND_PRESENCE_CHANGED", userId, change.online(), lastSeenAt);
		for (int friendId : mapper.friendIds(userId)) {
			messaging.convertAndSendToUser(Integer.toString(friendId), QUEUE, event);
		}
	}

	record Received(String type, int requesterUserId, int receiverUserId, String loginId, String nickname) {}
	record Decided(String type, int requesterUserId, int receiverUserId) {}
	record Removed(String type, int userId, int friendUserId) {}

	@TransactionalEventListener
	public void send(Received event) {
		messaging.convertAndSendToUser(Integer.toString(event.receiverUserId()), QUEUE, event);
	}

	@TransactionalEventListener
	public void send(Decided event) {
		messaging.convertAndSendToUser(Integer.toString(event.requesterUserId()), QUEUE, event);
	}

	@TransactionalEventListener
	public void send(Removed event) {
		messaging.convertAndSendToUser(Integer.toString(event.friendUserId()), QUEUE, event);
	}
}
