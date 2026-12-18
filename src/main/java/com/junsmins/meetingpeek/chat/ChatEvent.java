package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;

public record ChatEvent(Long seq, String type, Integer who, Integer el, Payload payload, OffsetDateTime at) {

	static ChatEvent from(ChatMessage message) {
		return new ChatEvent(null, "CHAT", message.senderId(), null,
				new Payload(message.messageId(), message.content(), message.clientMessageId()), message.createdAt());
	}

	public record Payload(int messageId, String content, String clientMessageId) {
	}
}
