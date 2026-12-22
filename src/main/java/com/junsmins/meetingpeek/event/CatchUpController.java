package com.junsmins.meetingpeek.event;

import java.io.IOException;
import java.util.Objects;

import com.junsmins.meetingpeek.auth.AccessTokens;
import com.junsmins.meetingpeek.common.error.ApiErrorResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/meetings/{meetingId}")
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
@RequiredArgsConstructor
class CatchUpController {
	record Position(@Positive long seq) {}
	record Update(@Positive long lastReadSeq) {}

	private final AccessTokens tokens;
	private final CatchUpService service;

	@GetMapping("/last-read")
	Position position(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		return new Position(service.lastRead(meetingId, tokens.userId(authorization)));
	}

	@PutMapping("/last-read")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void advance(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@Valid @RequestBody Position body) {
		service.advance(meetingId, tokens.userId(authorization), body.seq());
	}

	@GetMapping("/read-state")
	CatchUpMapper.ReadState state(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		return service.state(meetingId, tokens.userId(authorization));
	}

	@PutMapping("/read-state")
	CatchUpMapper.ReadState update(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@Valid @RequestBody Update body) {
		return service.updateState(meetingId, tokens.userId(authorization), body.lastReadSeq());
	}

	@PostMapping(value = "/catch-up", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	SseEmitter stream(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@Valid @RequestBody(required = false) CatchUpService.Request body) throws IOException {
		return service.stream(meetingId, tokens.userId(authorization),
				Objects.requireNonNullElse(body, new CatchUpService.Request(null, null, null)));
	}

	@ExceptionHandler({MethodArgumentTypeMismatchException.class, HandlerMethodValidationException.class,
			MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
	ResponseEntity<ApiErrorResponse> invalid() {
		return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
				.body(new ApiErrorResponse("INVALID_REQUEST", "요청 값이 올바르지 않습니다."));
	}
}
