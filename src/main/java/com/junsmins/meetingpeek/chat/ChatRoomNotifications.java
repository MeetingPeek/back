package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;
import java.util.List;

import lombok.RequiredArgsConstructor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
public class ChatRoomNotifications {

	static final String QUEUE = "/queue/chatroom-events";
	static final String SUBSCRIPTION = "/user" + QUEUE;

	private final SimpMessagingTemplate messaging;

	record DirectChatOpened(String type, int chatroomId, int requesterUserId, int receiverUserId) {}

	@TransactionalEventListener
	public void send(DirectChatOpened event) {
		messaging.convertAndSendToUser(Integer.toString(event.requesterUserId()), QUEUE, event);
		messaging.convertAndSendToUser(Integer.toString(event.receiverUserId()), QUEUE, event);
	}

	record InviteReceived(String type, int chatroomId, int requesterUserId, int receiverUserId,
			String inviteToken, OffsetDateTime expiresAt) {}

	@TransactionalEventListener
	public void send(InviteReceived event) {
		messaging.convertAndSendToUser(Integer.toString(event.receiverUserId()), QUEUE, event);
	}

	record InviteRejected(String type, int chatroomId, int requesterUserId, int receiverUserId) {}
	record RoomRejection(InviteRejected notification, List<Integer> recipientIds) {}

	@TransactionalEventListener
	public void send(RoomRejection event) {
		for (int userId : event.recipientIds()) {
			messaging.convertAndSendToUser(Integer.toString(userId), QUEUE, event.notification());
		}
	}

	@TransactionalEventListener
	public void send(ChatRoomMemberChange change) {
		ChatRoomMemberChange.Notification notification = change.notification();
		for (int userId : change.recipientIds()) {
			messaging.convertAndSendToUser(Integer.toString(userId), QUEUE, notification);
		}
	}
}
