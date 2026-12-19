package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;

public record ChatMessage(int messageId, Integer senderId, String content, String clientMessageId,
		OffsetDateTime createdAt) {
}
