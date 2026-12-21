package com.junsmins.meetingpeek.friend;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class FriendNotifications {
	private static final String QUEUE = "/queue/friend-events";
	public static final String SUBSCRIPTION = "/user" + QUEUE;

	private final SimpMessagingTemplate messaging;

	FriendNotifications(SimpMessagingTemplate messaging) {
		this.messaging = messaging;
	}

	record Received(String type, int requesterUserId, int receiverUserId, String loginId, String nickname) {}
	record Decided(String type, int requesterUserId, int receiverUserId) {}

	@TransactionalEventListener
	public void send(Received event) {
		messaging.convertAndSendToUser(Integer.toString(event.receiverUserId()), QUEUE, event);
	}

	@TransactionalEventListener
	public void send(Decided event) {
		messaging.convertAndSendToUser(Integer.toString(event.requesterUserId()), QUEUE, event);
	}
}
