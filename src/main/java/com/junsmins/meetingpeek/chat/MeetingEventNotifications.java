package com.junsmins.meetingpeek.chat;

import com.junsmins.meetingpeek.event.MeetingEventLog;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class MeetingEventNotifications {

	static final String TOPIC_PREFIX = "/topic/meetings/";
	static final String TOPIC_SUFFIX = "/events";

	private final SimpMessagingTemplate messaging;

	@TransactionalEventListener
	public void send(MeetingEventLog.Appended appended) {
		messaging.convertAndSend(TOPIC_PREFIX + appended.meetingId() + TOPIC_SUFFIX, appended.event());
	}
}
