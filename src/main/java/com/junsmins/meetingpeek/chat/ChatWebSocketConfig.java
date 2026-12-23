package com.junsmins.meetingpeek.chat;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import com.junsmins.meetingpeek.friend.FriendNotifications;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

@Configuration
@EnableWebSocketMessageBroker
public class ChatWebSocketConfig implements WebSocketMessageBrokerConfigurer {

	private static final Pattern ROOM_TOPIC = Pattern.compile("/topic/chatroom/([1-9][0-9]{0,9})(?:/presence)?");
	private static final Pattern ROOM_SEND = Pattern.compile("/app/chatroom/([1-9][0-9]{0,9})/chat");
	private static final Pattern MEETING_CHAT_TOPIC = Pattern.compile(
			MeetingEventNotifications.TOPIC_PREFIX + "([1-9][0-9]{0,9})(?:" + MeetingEventNotifications.TOPIC_SUFFIX + "|/agents)");
	private static final Pattern MEETING_CHAT_SEND = Pattern.compile("/app" +
			ChatSocketController.MEETING_CHAT_MAPPING.replace("{meetingId}", "([1-9][0-9]{0,9})"));
	private static final Pattern MEETING_CANVAS_TOPIC = Pattern.compile("/topic/meeting/([1-9][0-9]{0,9})(?:/preview)?");
	private static final Pattern MEETING_CANVAS_SEND = Pattern.compile("/app/meeting/([1-9][0-9]{0,9})/(?:element|preview)");

	private final ChatAuthentication authentication;
	private final ChatService chatService;
	private final MeetingEventLog meetingEvents;
	private final String allowedOrigin;
	private final TaskScheduler heartbeatScheduler;
	private final Map<String, ChatAuthentication.ChatUser> connectedUsers = new ConcurrentHashMap<>();

	public ChatWebSocketConfig(ChatAuthentication authentication, ChatService chatService, MeetingEventLog meetingEvents,
			@Lazy @Qualifier("messageBrokerTaskScheduler") TaskScheduler heartbeatScheduler,
			@Value("${meetingpeek.chat.allowed-origin}") String allowedOrigin) {
		this.heartbeatScheduler = heartbeatScheduler;
		this.authentication = authentication;
		this.chatService = chatService;
		this.meetingEvents = meetingEvents;
		this.allowedOrigin = allowedOrigin;
	}

	@Override
	public void registerStompEndpoints(StompEndpointRegistry registry) {
		registry.addEndpoint("/ws").setAllowedOrigins(allowedOrigin);
	}

	@Override
	public void configureWebSocketTransport(WebSocketTransportRegistration registry) {
		// 펜의 최종 좌표 2,000쌍을 한 STOMP 메시지로 받는다.
		registry.setMessageSizeLimit(128 * 1024);
	}

	@Override
	public void configureMessageBroker(MessageBrokerRegistry registry) {
		registry.setApplicationDestinationPrefixes("/app");
		registry.enableSimpleBroker("/topic", "/queue")
				.setTaskScheduler(heartbeatScheduler).setHeartbeatValue(new long[] {10000, 10000});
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
							String destination = headers.getDestination();
							Pattern mapping = matches(MEETING_CHAT_SEND, destination) ? MEETING_CHAT_SEND
									: matches(MEETING_CANVAS_SEND, destination) ? MEETING_CANVAS_SEND : ROOM_SEND;
							destinationId(mapping, destination);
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
				if (SimpMessageHeaderAccessor.getMessageType(message.getHeaders()) != SimpMessageType.MESSAGE) {
					return message;
				}

				String sessionId = SimpMessageHeaderAccessor.getSessionId(message.getHeaders());
				ChatAuthentication.ChatUser user = sessionId == null ? null : connectedUsers.get(sessionId);
				if (!authentication.isUsable(user)) {
					return null;
				}
				String destination = SimpMessageHeaderAccessor.getDestination(message.getHeaders());
				// 채팅을 구독한 뒤 방을 나간 세션에는 새 채팅 메시지를 보내지 않는다.
				if (matches(ROOM_TOPIC, destination)
						&& !chatService.isMember(destinationId(ROOM_TOPIC, destination), user.userId())) {
					return null;
				}
				if (matches(MEETING_CHAT_TOPIC, destination)
						&& !meetingEvents.isMember(destinationId(MEETING_CHAT_TOPIC, destination), user.userId())) {
					return null;
				}
				if (matches(MEETING_CANVAS_TOPIC, destination)
						&& !meetingEvents.isMember(destinationId(MEETING_CANVAS_TOPIC, destination), user.userId())) {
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
				|| "/user/queue/canvas-ack".equals(destination)
				|| ("/user" + ChatSocketController.MEETING_CHAT_ACK).equals(destination)
				|| FriendNotifications.SUBSCRIPTION.equals(destination)
				|| ChatRoomNotifications.SUBSCRIPTION.equals(destination)
				|| WorkspaceActivityService.SUBSCRIPTION.equals(destination)) {
			return;
		}
		if (matches(MEETING_CHAT_TOPIC, destination)) {
			meetingEvents.requireMember(destinationId(MEETING_CHAT_TOPIC, destination), userId);
			return;
		}
		if (matches(MEETING_CANVAS_TOPIC, destination)) {
			meetingEvents.requireMember(destinationId(MEETING_CANVAS_TOPIC, destination), userId);
			return;
		}
		chatService.requireMember(destinationId(ROOM_TOPIC, destination), userId);
	}

	private boolean matches(Pattern pattern, String destination) {
		return destination != null && pattern.matcher(destination).matches();
	}

	private int destinationId(Pattern pattern, String destination) {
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
