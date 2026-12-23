package com.junsmins.meetingpeek.agent;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import static org.mockito.Mockito.*;

class AgentPresenceTests {
	@Test
	void expiryQueuesOnlyChangedRowsAndBrokerWaitsForListener() {
		var mapper = mock(AgentMapper.class);
		var publisher = mock(ApplicationEventPublisher.class);
		var broker = mock(SimpMessagingTemplate.class);
		var presence = new AgentPresence(publisher, broker, mapper);
		when(mapper.expire()).thenReturn(List.of(new AgentMapper.Expired(7, 9))).thenReturn(List.of());

		presence.expire();
		presence.expire();

		var left = new AgentPresence.Left("AGENT_LEFT", 9, "EXPIRED");
		var change = new AgentPresence.Change(7, left);
		verify(publisher).publishEvent(change);
		verifyNoInteractions(broker);
		presence.notifyMembers(change);
		verify(broker).convertAndSend("/topic/meetings/7/agents", left);
	}
}
