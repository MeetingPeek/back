package com.junsmins.meetingpeek.chat;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/direct-chat")
@RequiredArgsConstructor
public class DirectChatController {

	private final ChatAuthentication authentication;
	private final DirectChatService directChats;

	@GetMapping
	public List<DirectChatService.ConversationSummary> list(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		return directChats.list(authentication.authenticate(authorization).userId());
	}

	public record ReadRequest(@Positive int messageId) {}

	@PostMapping("/{chatroomId}/read")
	public DirectChatService.ReadState read(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId, @Valid @RequestBody ReadRequest request) {
		return directChats.read(chatroomId, authentication.authenticate(authorization).userId(), request.messageId());
	}

	@PostMapping("/{friendId}")
	public DirectChatService.Conversation open(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int friendId) {
		return directChats.open(authentication.authenticate(authorization).userId(), friendId);
	}
}
