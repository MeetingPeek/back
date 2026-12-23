package com.junsmins.meetingpeek.meeting;

import java.time.OffsetDateTime;

public record Meeting(int meetingId, int chatroomId, String title, Integer creatorId, String creatorNickname,
		OffsetDateTime createdAt, OffsetDateTime updatedAt, Integer meetingChatId, int unreadCount, String minutes) {
}
