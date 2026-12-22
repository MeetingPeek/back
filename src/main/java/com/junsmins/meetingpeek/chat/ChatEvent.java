package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

public record ChatEvent(Long seq, String type, Integer who, Integer el, Payload payload, OffsetDateTime at) {

	static ChatEvent from(ChatMessage message) {
		return new ChatEvent(null, "CHAT", message.senderId(), null,
				new Payload(message.messageId(), message.content(), message.clientMessageId(), null), message.createdAt());
	}

	static ChatEvent peek(ChatMessage message, JsonNode cards) {
		return new ChatEvent(null, "CHAT", null, null,
				new Payload(message.messageId(), message.content(), null, cards), message.createdAt());
	}

	public record Payload(int messageId, String content, String clientMessageId,
			@JsonInclude(JsonInclude.Include.NON_NULL) JsonNode peekCards) {
	}
}
