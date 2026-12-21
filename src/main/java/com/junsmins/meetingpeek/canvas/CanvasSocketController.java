package com.junsmins.meetingpeek.canvas;

import java.security.Principal;

import com.junsmins.meetingpeek.chat.ChatAuthentication;
import com.junsmins.meetingpeek.common.error.ApiErrorResponse;
import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.event.MeetingEvent;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.MessageExceptionHandler;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.JsonNode;

@Controller
public class CanvasSocketController {
	public record Ack(int meetingId, String clientOperationId, MeetingEvent event, ApiErrorResponse error) {}
	public record Preview(String type, String strokeId, Integer chunk, JsonNode points) {}
	public record Live(int who, String type, String strokeId, Integer chunk, JsonNode points) {}

	private final ChatAuthentication auth;
	private final CanvasEdits edits;
	private final MeetingEventLog log;
	private final SimpMessagingTemplate broker;

	CanvasSocketController(ChatAuthentication auth, CanvasEdits edits, MeetingEventLog log, SimpMessagingTemplate broker) {
		this.auth = auth;
		this.edits = edits;
		this.log = log;
		this.broker = broker;
	}

	@MessageMapping("/meeting/{meetingId}/element")
	@SendToUser(destinations = "/queue/canvas-ack", broadcast = false)
	public Ack edit(@DestinationVariable int meetingId, CanvasEdits.Edit edit, Principal principal) {
		int user = auth.requireUser(principal).userId();
		try {
			return new Ack(meetingId, edit.clientOperationId(), edits.apply(meetingId, user, edit), null);
		} catch (ApiException e) {
			return new Ack(meetingId, edit.clientOperationId(), null, new ApiErrorResponse(e.getCode(), e.getMessage()));
		}
	}

	// 채팅과 캔버스 모두 이 한 곳에서 커밋된 새 이벤트만 보낸다.
	@TransactionalEventListener
	public void publish(MeetingEventLog.Appended saved) {
		broker.convertAndSend("/topic/meeting/" + saved.meetingId(), saved.event());
	}

	@MessageMapping("/meeting/{meetingId}/preview")
	public void preview(@DestinationVariable int meetingId, Preview p, Principal principal) {
		int user = auth.requireUser(principal).userId();
		if (!log.isMember(meetingId, user)) throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "접근 권한이 없습니다.");
		if ("CURSOR".equals(p.type())) {
			if (p.strokeId() != null || p.chunk() != null || !CanvasEdits.points(p.points(), 1)) throw CanvasEdits.invalid();
		} else {
			CanvasEdits.checkId(p.strokeId());
			if ("STROKE_PREVIEW".equals(p.type())) {
				if (p.chunk() == null || p.chunk() < 0 || !CanvasEdits.points(p.points(), 64)) throw CanvasEdits.invalid();
			} else if (!"STROKE_CANCEL".equals(p.type()) || p.points() != null || p.chunk() != null) {
				throw CanvasEdits.invalid();
			}
		}
		broker.convertAndSend("/topic/meeting/" + meetingId + "/preview",
				new Live(user, p.type(), p.strokeId(), p.chunk(), p.points()));
	}

	@MessageExceptionHandler(ApiException.class)
	@SendToUser(destinations = "/queue/errors", broadcast = false)
	public ApiErrorResponse error(ApiException e) {
		return new ApiErrorResponse(e.getCode(), e.getMessage());
	}

	@MessageExceptionHandler(MessageConversionException.class)
	@SendToUser(destinations = "/queue/errors", broadcast = false)
	public ApiErrorResponse invalid() {
		return error(CanvasEdits.invalid());
	}
}
