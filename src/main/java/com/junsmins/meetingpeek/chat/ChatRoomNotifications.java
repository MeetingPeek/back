package com.junsmins.meetingpeek.chat;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class ChatRoomNotifications {

	static final String QUEUE = "/queue/chatroom-events";
	static final String SUBSCRIPTION = "/user" + QUEUE;

	private final SimpMessagingTemplate messaging;

	public ChatRoomNotifications(SimpMessagingTemplate messaging) {
		this.messaging = messaging;
	}

	@TransactionalEventListener
	public void send(ChatRoomMemberChange change) {
		ChatRoomMemberChange.Notification notification = change.notification();
		for (int userId : change.recipientIds()) {
			messaging.convertAndSendToUser(Integer.toString(userId), QUEUE, notification);
		}
	}
}
