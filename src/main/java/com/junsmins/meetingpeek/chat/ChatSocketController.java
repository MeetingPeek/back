package com.junsmins.meetingpeek.chat;

import java.security.Principal;

import com.junsmins.meetingpeek.common.error.ApiErrorResponse;
import com.junsmins.meetingpeek.common.error.ApiException;
import jakarta.validation.Valid;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.MessageExceptionHandler;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.handler.annotation.support.MethodArgumentNotValidException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.stereotype.Controller;

@Controller
public class ChatSocketController {

	private final ChatAuthentication authentication;
	private final ChatService chatService;
	private final SimpMessagingTemplate messagingTemplate;

	public ChatSocketController(ChatAuthentication authentication, ChatService chatService,
			SimpMessagingTemplate messagingTemplate) {
		this.authentication = authentication;
		this.chatService = chatService;
		this.messagingTemplate = messagingTemplate;
	}

	@MessageMapping("/chatroom/{chatroomId}/chat")
	@SendToUser(destinations = "/queue/chat-ack", broadcast = false)
	public ChatEvent send(@DestinationVariable int chatroomId, @Payload @Valid ChatSendRequest request,
			Principal principal) {
		int userId = authentication.requireUser(principal).userId();
		ChatService.SendResult result = chatService.send(chatroomId, userId, request);
		if (!result.created()) {
			return result.event();
		}

		// 서비스의 트랜잭션이 커밋되고 돌아온 뒤에만 구독자에게 메시지를 보낸다.
		messagingTemplate.convertAndSend("/topic/chatroom/" + chatroomId, result.event());
		return null;
	}

	@MessageExceptionHandler(ApiException.class)
	@SendToUser(destinations = "/queue/errors", broadcast = false)
	public ApiErrorResponse handleApiError(ApiException exception) {
		return new ApiErrorResponse(exception.getCode(), exception.getMessage());
	}

	@MessageExceptionHandler({MethodArgumentNotValidException.class, MessageConversionException.class})
	@SendToUser(destinations = "/queue/errors", broadcast = false)
	public ApiErrorResponse handleInvalidMessage() {
		return new ApiErrorResponse("CHAT_MESSAGE_INVALID", "메시지 내용과 전송 ID를 확인해 주세요.");
	}
}
