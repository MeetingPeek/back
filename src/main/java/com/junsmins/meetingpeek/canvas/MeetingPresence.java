package com.junsmins.meetingpeek.canvas;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.junsmins.meetingpeek.chat.ChatAuthentication;
import com.junsmins.meetingpeek.chat.WorkspacePresence;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;
import org.springframework.web.socket.messaging.SessionSubscribeEvent;
import org.springframework.web.socket.messaging.SessionUnsubscribeEvent;

@Component
@RequiredArgsConstructor
class MeetingPresence {
	private static final Pattern PREVIEW = Pattern.compile("/topic/meeting/([1-9][0-9]{0,9})/preview");

	record Participant(int userId) {}
	record Change(String type, int who) {}
	private record Subscription(int meetingId, int userId) {}

	private final SimpMessagingTemplate broker;
	private final MeetingEventLog meetings;
	private final WorkspacePresence workspace;
	// STOMP 구독 ID는 세션 안에서만 고유하다. 같은 사용자의 다른 탭도 각각 집계한다.
	private final Map<String, Map<String, Subscription>> sessions = new HashMap<>();
	private final Map<Integer, Map<Integer, Integer>> counts = new HashMap<>();

	List<Participant> participants(int meetingId, int userId) {
		meetings.requireMember(meetingId, userId);
		synchronized (this) {
			return counts.getOrDefault(meetingId, Map.of()).keySet().stream()
					.sorted().map(Participant::new).toList();
		}
	}

	@EventListener
	public synchronized void subscribe(SessionSubscribeEvent event) {
		var headers = event.getMessage().getHeaders();
		String destination = SimpMessageHeaderAccessor.getDestination(headers);
		String id = SimpMessageHeaderAccessor.getSubscriptionId(headers);
		if (destination == null || id == null || !(event.getUser() instanceof ChatAuthentication.ChatUser user)) return;
		var match = PREVIEW.matcher(destination);
		if (!match.matches()) return;

		int meetingId = Integer.parseInt(match.group(1));
		String session = SimpMessageHeaderAccessor.getSessionId(headers);
		var subscriptions = sessions.computeIfAbsent(session, key -> new HashMap<>());
		if (subscriptions.putIfAbsent(id, new Subscription(meetingId, user.userId())) != null) return;
		var users = counts.computeIfAbsent(meetingId, key -> new HashMap<>());
		if (users.merge(user.userId(), 1, Integer::sum) == 1) {
			broker.convertAndSend(destination, new Change("JOIN", user.userId()));
			workspace.joinMeeting(user.userId(), meetingId);
		}
	}

	@EventListener
	public synchronized void unsubscribe(SessionUnsubscribeEvent event) {
		var headers = event.getMessage().getHeaders();
		String session = SimpMessageHeaderAccessor.getSessionId(headers);
		var subscriptions = sessions.get(session);
		if (subscriptions == null) return;
		var removed = subscriptions.remove(SimpMessageHeaderAccessor.getSubscriptionId(headers));
		if (subscriptions.isEmpty()) sessions.remove(session);
		if (removed != null) leave(removed);
	}

	@EventListener
	public synchronized void disconnect(SessionDisconnectEvent event) {
		var subscriptions = sessions.remove(event.getSessionId());
		if (subscriptions != null) subscriptions.values().forEach(this::leave);
	}

	private void leave(Subscription sub) {
		var users = counts.get(sub.meetingId());
		if (users.merge(sub.userId(), -1, Integer::sum) > 0) return;
		users.remove(sub.userId());
		if (users.isEmpty()) counts.remove(sub.meetingId());
		broker.convertAndSend("/topic/meeting/" + sub.meetingId() + "/preview", new Change("LEAVE", sub.userId()));
		workspace.leaveMeeting(sub.userId(), sub.meetingId());
	}
}
