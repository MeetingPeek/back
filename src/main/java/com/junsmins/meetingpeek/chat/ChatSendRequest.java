package com.junsmins.meetingpeek.chat;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ChatSendRequest(
		@NotBlank @Size(max = 4000) String content,
		@NotBlank @Size(max = 100) String clientMessageId) {
}
