package com.junsmins.meetingpeek.chat;

import java.util.List;

record ChatRoomMemberChange(String type, int chatroomId, int userId, List<Integer> recipientIds) {

	Notification notification() {
		return new Notification(type, chatroomId, userId);
	}

	record Notification(String type, int chatroomId, int userId) {
	}
}
