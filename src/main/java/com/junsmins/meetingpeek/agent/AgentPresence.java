package com.junsmins.meetingpeek.agent;

import java.time.OffsetDateTime;

import com.junsmins.meetingpeek.agent.AgentMapper.Invite;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
class AgentPresence {
	private final ApplicationEventPublisher publisher;
	private final SimpMessagingTemplate messaging;
	private final AgentMapper mapper;

	record Participant(int inviteId, int ownerUserId, String ownerNickname, String serviceName,
			String mode, boolean readOnly, OffsetDateTime joinedAt) {}
	record Joined(String type, Participant agent) {}
	record Left(String type, int inviteId, String reason) {
		@com.fasterxml.jackson.annotation.JsonProperty("status")
		public String status() {
			return reason;
		}
	}
	record Change(int meetingId, Object payload) {}

	void joined(Invite a) {
		publisher.publishEvent(new Change(a.meetingId(), new Joined("AGENT_JOINED",
				new Participant(a.inviteId(), a.ownerUserId(), a.ownerNickname(), a.serviceName(),
						a.mode(), a.readOnly(), a.joinedAt()))));
	}

	void left(int meetingId, int id, String reason) {
		publisher.publishEvent(new Change(meetingId, new Left("AGENT_LEFT", id, reason)));
	}

	@Transactional
	@Scheduled(fixedDelay = 10000, scheduler = "agentExpiryScheduler")
	public void expire() {
		for (var a : mapper.expire()) left(a.meetingId(), a.inviteId(), "EXPIRED");
	}

	@TransactionalEventListener
	public void notifyMembers(Change change) {
		messaging.convertAndSend("/topic/meetings/" + change.meetingId() + "/agents", change.payload());
	}
}
