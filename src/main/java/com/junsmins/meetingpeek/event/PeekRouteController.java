package com.junsmins.meetingpeek.event;

import com.junsmins.meetingpeek.ai.AiClient;
import com.junsmins.meetingpeek.auth.AccessTokens;
import com.junsmins.meetingpeek.common.error.ApiErrorResponse;
import com.junsmins.meetingpeek.common.error.ApiException;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/meetings/{meetingId}")
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
@RequiredArgsConstructor
class PeekRouteController {
	private final AccessTokens tokens;
	private final MeetingEventLog log;
	private final AiClient ai;
	private final ObjectMapper json;

	@PostMapping("/peek-route")
	ResponseEntity<JsonNode> route(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@RequestBody JsonNode body) {
		int userId = tokens.userId(authorization);
		if (!body.isObject() || !body.path("text").isString()
				|| (body.has("view") && !body.get("view").isString())
				|| (body.has("hasDrafts") && !body.get("hasDrafts").isBoolean())
				|| (body.has("hasRecentCommit") && !body.get("hasRecentCommit").isBoolean())) {
			throw invalidRequest();
		}
		String text = body.get("text").asString().strip();
		String view = body.has("view") ? body.get("view").asString() : "home";
		if (text.isEmpty() || text.codePointCount(0, text.length()) > 500
				|| view.codePointCount(0, view.length()) > 32) {
			throw invalidRequest();
		}

		log.requireMember(meetingId, userId);
		var payload = json.createObjectNode().put("text", text)
				.put("hasDrafts", body.has("hasDrafts") && body.get("hasDrafts").asBoolean())
				.put("hasRecentCommit", body.has("hasRecentCommit") && body.get("hasRecentCommit").asBoolean())
				.put("view", view);
		var result = ai.postJson("/internal/ai/peek-route", payload, JsonNode.class);
		return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
	}

	private ApiException invalidRequest() {
		return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "요청 값이 올바르지 않습니다.");
	}

	@ExceptionHandler({MethodArgumentTypeMismatchException.class, HandlerMethodValidationException.class,
			HttpMessageNotReadableException.class})
	ResponseEntity<ApiErrorResponse> invalid() {
		return error(invalidRequest());
	}

	@ExceptionHandler(ApiException.class)
	ResponseEntity<ApiErrorResponse> error(ApiException e) {
		return ResponseEntity.status(e.getStatus()).cacheControl(CacheControl.noStore())
				.body(new ApiErrorResponse(e.getCode(), e.getMessage()));
	}
}
