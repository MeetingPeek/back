package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;

public record ChatRoom(int chatroomId, String name, int ownerId, OffsetDateTime createdAt,
		Integer lastMessageId, long activityId, long seenActivityId) {

	public record Member(int userId, String nickname, boolean owner, OffsetDateTime joinedAt) {
	}
}
