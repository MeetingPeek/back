package com.junsmins.meetingpeek.event;

import com.junsmins.meetingpeek.auth.AccessTokens;
import com.junsmins.meetingpeek.common.error.ApiErrorResponse;
import jakarta.validation.constraints.Positive;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class MeetingEventController {
	private final AccessTokens tokens;
	private final MeetingEventLog log;

	@GetMapping("/api/meetings/{meetingId}/events")
	MeetingEventLog.Page events(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@RequestParam(defaultValue = "0") long after, @RequestParam(required = false) Long until,
			@RequestParam(defaultValue = "100") int limit) {
		return log.history(meetingId, tokens.userId(authorization), after, until, limit);
	}

	@ExceptionHandler({MethodArgumentTypeMismatchException.class, HandlerMethodValidationException.class})
	@ResponseStatus(HttpStatus.BAD_REQUEST)
	ApiErrorResponse invalid() {
		return new ApiErrorResponse("INVALID_REQUEST", "요청 값이 올바르지 않습니다.");
	}
}
