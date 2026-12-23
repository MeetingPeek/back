package com.junsmins.meetingpeek.chat;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.junsmins.meetingpeek.meeting.MeetingMapper;
import com.junsmins.meetingpeek.meeting.MeetingService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.messaging.SessionConnectedEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

@Component
@RequiredArgsConstructor
public class WorkspacePresence {
	public record ConnectionChanged(int userId, boolean online) {}
	public record Status(int userId, boolean online, Integer meetingId) {}
	record Change(String type, int chatroomId, int userId, boolean online, Integer meetingId) {}
	private record Member(int roomId, int userId) {}

	private final ChatRoomMapper rooms;
	private final MeetingMapper meetings;
	private final SimpMessagingTemplate broker;
	private final ApplicationEventPublisher events;
	private final Map<String, Integer> sessions = new HashMap<>();
	private final Map<Integer, Integer> connections = new HashMap<>();
	private final Map<Member, LinkedHashSet<Integer>> active = new HashMap<>();

	synchronized List<Status> snapshot(int roomId, List<ChatRoom.Member> members) {
		return members.stream().map(m -> status(new Member(roomId, m.userId()))).toList();
	}

	private Status status(Member member) {
		boolean online = connections.containsKey(member.userId());
		var ids = active.get(member);
		return new Status(member.userId(), online, online && ids != null ? ids.getLast() : null);
	}

	@EventListener
	public synchronized void connect(SessionConnectedEvent event) {
		if (!(event.getUser() instanceof ChatAuthentication.ChatUser user)) return;
		String session = SimpMessageHeaderAccessor.getSessionId(event.getMessage().getHeaders());
		if (sessions.putIfAbsent(session, user.userId()) != null) return;
		if (connections.merge(user.userId(), 1, Integer::sum) == 1) broadcast(user.userId());
	}

	// 마지막 탭에서는 회의 퇴장보다 먼저 오프라인을 확정해 중간 상태를 보내지 않는다.
	@Order(0)
	@EventListener
	public synchronized void disconnect(SessionDisconnectEvent event) {
		Integer user = sessions.remove(event.getSessionId());
		if (user == null || connections.merge(user, -1, Integer::sum) > 0) return;
		connections.remove(user);
		active.keySet().removeIf(member -> member.userId() == user);
		broadcast(user);
	}

	public synchronized Set<Integer> onlineUserIds() {
		return Set.copyOf(connections.keySet());
	}

	private void broadcast(int user) {
		events.publishEvent(new ConnectionChanged(user, connections.containsKey(user)));
		for (var room : rooms.listForUser(user)) publish(new Member(room.chatroomId(), user));
	}

	public synchronized void joinMeeting(int userId, int meetingId) {
		Integer roomId = meetings.workspaceId(meetingId);
		if (roomId == null) return;
		var member = new Member(roomId, userId);
		if (active.computeIfAbsent(member, key -> new LinkedHashSet<>()).add(meetingId)
				&& connections.containsKey(userId)) publish(member);
	}

	public synchronized void leaveMeeting(int userId, int meetingId) {
		if (!connections.containsKey(userId)) return;
		Integer roomId = meetings.workspaceId(meetingId);
		if (roomId != null) remove(new Member(roomId, userId), meetingId);
	}

	@TransactionalEventListener
	public synchronized void membershipChanged(ChatRoomMemberChange event) {
		if ("MEMBER_LEFT".equals(event.type())) {
			active.remove(new Member(event.chatroomId(), event.userId()));
		} else if ("ROOM_DELETED".equals(event.type())) {
			active.keySet().removeIf(member -> member.roomId() == event.chatroomId());
		}
	}

	@TransactionalEventListener
	public synchronized void deleted(MeetingService.Deleted event) {
		for (var member : List.copyOf(active.keySet())) {
			if (member.roomId() == event.roomId()) remove(member, event.meetingId());
		}
	}

	private void remove(Member member, int meetingId) {
		var ids = active.get(member);
		if (ids == null) return;
		boolean current = ids.getLast() == meetingId;
		ids.remove(meetingId);
		if (ids.isEmpty()) active.remove(member);
		if (current && connections.containsKey(member.userId())) publish(member);
	}

	private void publish(Member member) {
		var value = status(member);
		broker.convertAndSend("/topic/chatroom/" + member.roomId() + "/presence",
				new Change("PRESENCE_CHANGED", member.roomId(), member.userId(), value.online(), value.meetingId()));
	}
}
