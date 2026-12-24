package com.junsmins.meetingpeek.agent;

import java.time.OffsetDateTime;
import java.util.List;

import com.junsmins.meetingpeek.canvas.CanvasService;
import com.junsmins.meetingpeek.chat.MeetingChatService;
import com.junsmins.meetingpeek.event.AgentEventReader;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;

class AgentControllerTests {
	@Test
	void reclaimReplacesSessionHashWithoutAnotherPresenceEvent() {
		var mapper = mock(AgentMapper.class);
		var presence = mock(AgentPresence.class);
		var canvas = mock(CanvasService.class);
		var controller = new AgentController(mapper, presence, mock(MeetingChatService.class),
				canvas, mock(AgentEventReader.class));
		String token = AgentTokens.issue("mpa_");
		String hash = AgentTokens.hash(token);
		var now = OffsetDateTime.now();
		when(mapper.locate(false, hash)).thenReturn(7);
		when(mapper.lockWorkspace(7)).thenReturn(2);
		when(mapper.lockMeeting(7)).thenReturn(new AgentMapper.Meeting(7, "회의"));
		when(mapper.authenticate(false, hash)).thenReturn(new AgentMapper.Invite(9, 7, 3, "소유자", "봇",
				"BROWSER", false, null, "CONNECTED", now.minusMinutes(15), now.plusHours(1),
				now.plusHours(1), false, false));
		when(mapper.roomOwnerForMember(2, 3)).thenReturn(1);
		when(canvas.current(7, 3)).thenReturn(new CanvasService.Snapshot(List.of(), 0));

		var claim = controller.claim(token);

		verify(mapper).connect(9, AgentTokens.hash(claim.sessionToken()));
		verifyNoInteractions(presence);
	}
}
