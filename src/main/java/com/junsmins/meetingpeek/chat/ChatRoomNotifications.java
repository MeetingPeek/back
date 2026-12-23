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

	record WorkspaceDelivery(int roomId, int messageId, List<Integer> memberIds) {}
	record WorkspaceActivity(String type, int chatroomId, int messageId) {}
	record DirectDelivery(int recipient, int roomId, ChatMessage message) {}
	record DirectMessageReceived(String type, int chatroomId, int senderUserId, int messageId, String content,
			OffsetDateTime at) {}
	record DirectRead(int userId, DirectChatService.ReadState state) {}
	record DirectChatRead(String type, int chatroomId, int messageId, long unreadCount) {}

	@TransactionalEventListener
	public void send(WorkspaceDelivery event) {
		var activity = new WorkspaceActivity("WORKSPACE_MESSAGE_POSTED", event.roomId(), event.messageId());
		for (int userId : event.memberIds()) {
			messaging.convertAndSendToUser(Integer.toString(userId), QUEUE, activity);
		}
	}

	@TransactionalEventListener
	public void send(DirectDelivery event) {
		sendDirect("DIRECT_MESSAGE_RECEIVED", event.recipient(), event);
		sendDirect("DIRECT_MESSAGE_SENT", event.message().senderId(), event);
	}

	private void sendDirect(String type, int userId, DirectDelivery event) {
		var message = event.message();
		messaging.convertAndSendToUser(Integer.toString(userId), QUEUE,
				new DirectMessageReceived(type, event.roomId(), message.senderId(),
						message.messageId(), message.content(), message.createdAt()));
	}

	@TransactionalEventListener
	public void send(DirectRead event) {
		var state = event.state();
		messaging.convertAndSendToUser(Integer.toString(event.userId()), QUEUE,
				new DirectChatRead("DIRECT_CHAT_READ", state.chatroomId(), state.messageId(), state.unreadCount()));
	}

	record DirectChatOpened(String type, int chatroomId, int requesterUserId, int receiverUserId) {}

	@TransactionalEventListener
	public void send(DirectChatOpened event) {
		messaging.convertAndSendToUser(Integer.toString(event.requesterUserId()), QUEUE, event);
		messaging.convertAndSendToUser(Integer.toString(event.receiverUserId()), QUEUE, event);
	}

	@TransactionalEventListener
	public void send(WorkspaceActivityService.Delivery delivery) {
		messaging.convertAndSendToUser(Integer.toString(delivery.userId()), WorkspaceActivityService.QUEUE, delivery.signal());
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
