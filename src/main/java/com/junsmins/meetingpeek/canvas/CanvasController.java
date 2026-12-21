package com.junsmins.meetingpeek.canvas;

import java.util.List;

import com.junsmins.meetingpeek.auth.AccessTokens;
import jakarta.validation.constraints.Positive;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class CanvasController {
	private final CanvasService canvas;
	private final MeetingPresence presence;
	private final AccessTokens tokens;

	@GetMapping("/api/meetings/{meetingId}/participants")
	List<MeetingPresence.Participant> participants(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		return presence.participants(meetingId, tokens.userId(authorization));
	}

	@GetMapping("/api/meetings/{meetingId}/canvas")
	CanvasService.Snapshot current(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		return canvas.current(meetingId, tokens.userId(authorization));
	}
}
