package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;

public record ChatRoom(int chatroomId, String name, int ownerId, OffsetDateTime createdAt) {

	public record Member(int userId, String nickname, boolean owner, OffsetDateTime joinedAt) {
	}
}
