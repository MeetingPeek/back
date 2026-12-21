package com.junsmins.meetingpeek.friend;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class FriendNotifications {
	private static final String QUEUE = "/queue/friend-events";
	public static final String SUBSCRIPTION = "/user" + QUEUE;

	private final SimpMessagingTemplate messaging;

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
