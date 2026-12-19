package com.junsmins.meetingpeek.chat;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ChatHistoryController {

	private final ChatAuthentication authentication;
	private final ChatService chatService;

	public ChatHistoryController(ChatAuthentication authentication, ChatService chatService) {
		this.authentication = authentication;
		this.chatService = chatService;
	}

	@GetMapping("/api/chatroom/{chatroomId}/chat")
	public ChatService.HistoryPage history(@PathVariable @Positive int chatroomId,
			@RequestParam(required = false) @Positive Long before,
			@RequestParam(defaultValue = "30") @Min(1) @Max(100) int limit,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		int userId = authentication.authenticate(authorization).userId();
		return chatService.history(chatroomId, userId, before, limit);
	}
}
