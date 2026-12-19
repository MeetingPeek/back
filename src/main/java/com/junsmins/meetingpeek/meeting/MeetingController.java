package com.junsmins.meetingpeek.meeting;

import java.util.List;

import com.junsmins.meetingpeek.auth.AccessTokens;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/chatroom/{chatroomId}/meeting")
public class MeetingController {

	private final MeetingService meetings;
	private final AccessTokens tokens;

	public MeetingController(MeetingService meetings, AccessTokens tokens) {
		this.meetings = meetings;
		this.tokens = tokens;
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	public MeetingService.CreatedMeeting create(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId, @Valid @RequestBody MeetingTitle request) {
		return meetings.create(chatroomId, tokens.userId(authorization), request.title());
	}

	@GetMapping
	public List<Meeting> list(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId) {
		return meetings.list(chatroomId, tokens.userId(authorization));
	}

	@GetMapping("/{meetingId}")
	public Meeting detail(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId, @PathVariable @Positive int meetingId) {
		return meetings.detail(chatroomId, meetingId, tokens.userId(authorization));
	}

	@PatchMapping("/{meetingId}")
	public Meeting rename(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId, @PathVariable @Positive int meetingId,
			@Valid @RequestBody MeetingTitle request) {
		return meetings.rename(chatroomId, meetingId, tokens.userId(authorization), request.title());
	}

	@DeleteMapping("/{meetingId}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void delete(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId, @PathVariable @Positive int meetingId) {
		meetings.delete(chatroomId, meetingId, tokens.userId(authorization));
	}

	public record MeetingTitle(@NotBlank @Size(max = 150) String title) {
	}
}
