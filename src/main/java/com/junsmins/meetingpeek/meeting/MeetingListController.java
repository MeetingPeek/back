package com.junsmins.meetingpeek.meeting;

import java.util.List;

import com.junsmins.meetingpeek.auth.AccessTokens;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
class MeetingListController {
	private final MeetingService meetings;
	private final AccessTokens tokens;

	@GetMapping("/api/chatrooms/{roomId}/meetings")
	List<Meeting> list(@PathVariable @Positive int roomId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		return meetings.list(roomId, tokens.userId(authorization));
	}
}
