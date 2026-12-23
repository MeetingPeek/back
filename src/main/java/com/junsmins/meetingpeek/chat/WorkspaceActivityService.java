package com.junsmins.meetingpeek.chat;

import com.junsmins.meetingpeek.common.error.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
@RequiredArgsConstructor
public class WorkspaceActivityService {
	static final String QUEUE = "/queue/workspace-activity";
	static final String SUBSCRIPTION = "/user" + QUEUE;

	private final ChatRoomMapper rooms;
	private final ApplicationEventPublisher events;
	private final SimpMessagingTemplate messaging;

	record Signal(int chatroomId, Long activityId, Long seenActivityId) {}
	record Delivery(int userId, Signal signal) {}
	public record ReadResult(long seenActivityId) {}

	@Transactional(propagation = Propagation.MANDATORY)
	public void changed(int roomId, Integer actorId) {
		for (var change : rooms.recordActivity(roomId, actorId)) {
			events.publishEvent(new Delivery(change.userId(), new Signal(roomId, change.activityId(), null)));
		}
	}

	@Transactional
	public ReadResult read(int roomId, int userId, long activityId) {
		Long seen = rooms.readActivity(roomId, userId, activityId);
		if (seen == null) {
			throw new ApiException(HttpStatus.FORBIDDEN, "WORKSPACE_ACCESS_DENIED", "워크스페이스에 접근할 수 없어요.");
		}
		events.publishEvent(new Delivery(userId, new Signal(roomId, null, seen)));
		return new ReadResult(seen);
	}

	@TransactionalEventListener
	public void send(Delivery delivery) {
		messaging.convertAndSendToUser(Integer.toString(delivery.userId()), QUEUE, delivery.signal());
	}
}
