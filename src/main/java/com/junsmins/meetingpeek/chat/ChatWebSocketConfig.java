package com.junsmins.meetingpeek.chat;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.messaging.support.NativeMessageHeaderAccessor;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

@Configuration
@EnableWebSocketMessageBroker
public class ChatWebSocketConfig implements WebSocketMessageBrokerConfigurer {

	private static final Pattern ROOM_TOPIC = Pattern.compile("/topic/chatroom/([1-9][0-9]{0,9})");
	private static final Pattern ROOM_SEND = Pattern.compile("/app/chatroom/([1-9][0-9]{0,9})/chat");

	private final ChatAuthentication authentication;
	private final ChatService chatService;
	private final String allowedOrigin;
	private final Map<String, ChatAuthentication.ChatUser> connectedUsers = new ConcurrentHashMap<>();

	public ChatWebSocketConfig(ChatAuthentication authentication, ChatService chatService,
			@Value("${meetingpeek.chat.allowed-origin}") String allowedOrigin) {
		this.authentication = authentication;
		this.chatService = chatService;
		this.allowedOrigin = allowedOrigin;
	}

	@Override
	public void registerStompEndpoints(StompEndpointRegistry registry) {
		registry.addEndpoint("/ws").setAllowedOrigins(allowedOrigin);
	}

	@Override
	public void configureMessageBroker(MessageBrokerRegistry registry) {
		registry.setApplicationDestinationPrefixes("/app");
		registry.enableSimpleBroker("/topic", "/queue");
		registry.setPreservePublishOrder(true);
	}

	@Override
	public void configureClientInboundChannel(ChannelRegistration registration) {
		registration.interceptors(new ChannelInterceptor() {
			@Override
			public Message<?> preSend(Message<?> message, MessageChannel channel) {
				StompHeaderAccessor headers = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
				if (headers == null || headers.getCommand() == null) {
					return message;
				}
				try {
					switch (headers.getCommand()) {
						case CONNECT, STOMP -> connect(headers);
						case SUBSCRIBE -> authorizeSubscription(headers);
						case SEND -> {
							authentication.requireUser(headers.getUser());
							// 클라이언트의 SEND가 브로커로 직행하지 않고 컨트롤러를 거치게 한다.
							roomId(ROOM_SEND, headers.getDestination());
						}
						default -> {
						}
					}
				} catch (ApiException exception) {
					throw new MessageDeliveryException(exception.getCode());
				}
				return message;
			}
		});
	}

	@Override
	public void configureClientOutboundChannel(ChannelRegistration registration) {
		registration.interceptors(new ChannelInterceptor() {
			@Override
			public Message<?> preSend(Message<?> message, MessageChannel channel) {
				String destination = SimpMessageHeaderAccessor.getDestination(message.getHeaders());
				boolean roomMessage = destination != null && ROOM_TOPIC.matcher(destination).matches();
				String originalDestination = NativeMessageHeaderAccessor.getFirstNativeHeader(
						SimpMessageHeaderAccessor.ORIGINAL_DESTINATION, message.getHeaders());
				if (!roomMessage && !ChatRoomNotifications.SUBSCRIPTION.equals(originalDestination)) {
					return message;
				}

				String sessionId = SimpMessageHeaderAccessor.getSessionId(message.getHeaders());
				ChatAuthentication.ChatUser user = sessionId == null ? null : connectedUsers.get(sessionId);
				if (user == null || !Instant.now().isBefore(user.expiresAt())) {
					return null;
				}
				// 채팅을 구독한 뒤 방을 나간 세션에는 새 채팅 메시지를 보내지 않는다.
				if (roomMessage && !chatService.isMember(roomId(ROOM_TOPIC, destination), user.userId())) {
					return null;
				}
				return message;
			}
		});
	}

	@EventListener
	public void disconnect(SessionDisconnectEvent event) {
		connectedUsers.remove(event.getSessionId());
	}

	private void connect(StompHeaderAccessor headers) {
		String authorization = headers.getFirstNativeHeader("Authorization");
		headers.removeNativeHeader("Authorization");
		ChatAuthentication.ChatUser user = authentication.authenticate(authorization);
		if (connectedUsers.putIfAbsent(headers.getSessionId(), user) != null) {
			throw new MessageDeliveryException("CHAT_ALREADY_CONNECTED");
		}
		headers.setUser(user);
	}

	private void authorizeSubscription(StompHeaderAccessor headers) {
		int userId = authentication.requireUser(headers.getUser()).userId();
		String destination = headers.getDestination();
		if ("/user/queue/errors".equals(destination) || "/user/queue/chat-ack".equals(destination)
				|| ChatRoomNotifications.SUBSCRIPTION.equals(destination)) {
			return;
		}
		chatService.requireMember(roomId(ROOM_TOPIC, destination), userId);
	}

	private int roomId(Pattern pattern, String destination) {
		Matcher matcher = pattern.matcher(destination == null ? "" : destination);
		if (matcher.matches()) {
			try {
				return Integer.parseInt(matcher.group(1));
			} catch (NumberFormatException exception) {
				throw new MessageDeliveryException("CHAT_DESTINATION_INVALID");
			}
		}
		throw new MessageDeliveryException("CHAT_DESTINATION_INVALID");
	}
}
