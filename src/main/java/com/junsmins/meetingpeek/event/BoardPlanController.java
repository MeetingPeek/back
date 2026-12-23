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
import tools.jackson.databind.node.ObjectNode;

@RestController
@RequestMapping("/api/meetings/{meetingId}")
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
@RequiredArgsConstructor
class BoardPlanController {
	private final AccessTokens tokens;
	private final MeetingSummaryRecords records;
	private final AiClient ai;
	private final ObjectMapper json;

	@PostMapping("/board-plan")
	ResponseEntity<JsonNode> plan(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@RequestBody(required = false) JsonNode body) {
		int userId = tokens.userId(authorization);
		if (body == null) body = json.createObjectNode();
		var instruction = body.get("instruction");
		var recent = body.get("hasRecentCommit");
		if (!body.isObject() || (body.hasNonNull("instruction")
				&& (!instruction.isString() || instruction.asString().length() > 500))
				|| (recent != null && !recent.isBoolean())) {
			throw invalidRequest();
		}
		var drafts = items(body, "currentDrafts");
		var arrows = items(body, "currentArrows");
		boolean hasRecentCommit = recent != null && recent.asBoolean();

		var context = records.load(meetingId, userId);
		JsonNode result;
		if (context.events().isEmpty() && drafts.isEmpty() && !hasRecentCommit) {
			result = clarify();
		} else {
			ObjectNode payload = json.valueToTree(context);
			payload.put("instruction", body.hasNonNull("instruction") ? instruction.asString() : "");
			payload.set("currentDrafts", drafts);
			payload.set("currentArrows", arrows);
			payload.put("hasRecentCommit", hasRecentCommit);
			result = ai.postJson("/internal/ai/board-plan", payload, JsonNode.class);
		}
		return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
	}

	private JsonNode items(JsonNode body, String field) {
		var items = body.get(field);
		if (items == null) return json.createArrayNode();
		if (!items.isArray() || items.size() > 12) throw invalidRequest();
		return items;
	}

	private JsonNode clarify() {
		var result = json.createObjectNode().put("action", "CLARIFY")
				.put("reply", "아직 보드에 정리할 회의 기록이 없어요. 대화나 보드 기록이 쌓인 뒤 다시 요청해 주세요.")
				.put("untilSeq", 0).put("limited", false).put("layout", "horizontal");
		result.putObject("placement").put("mode", "empty").putNull("targetElementId")
				.put("side", "right").put("dx", 0).put("dy", 0);
		result.putArray("drafts");
		result.putArray("arrows");
		result.putArray("sources");
		return result;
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
