package com.junsmins.meetingpeek.event;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.junsmins.meetingpeek.ai.AiClient;
import com.junsmins.meetingpeek.auth.AccessTokens;
import com.junsmins.meetingpeek.common.error.ApiErrorResponse;
import com.junsmins.meetingpeek.common.error.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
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
class MeetingAskController {
	private final AccessTokens tokens;
	private final MeetingSummaryRecords records;
	private final AiClient ai;
	private final ObjectMapper json;

	record Request(@Size(max = 500) String question, @Positive Integer elementId) {
		// 숫자 질문이나 소수 요소 ID를 Jackson이 문자열이나 정수로 자동 변환하지 않게 한다.
		@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
		static Request parse(JsonNode body) {
			var question = body.get("question");
			var element = body.get("elementId");
			if (!body.isObject() || (body.hasNonNull("question") && !question.isString())
					|| (body.hasNonNull("elementId") && (!element.isIntegralNumber() || !element.canConvertToInt()))) {
				throw new IllegalArgumentException();
			}
			return new Request(body.hasNonNull("question") ? question.asString() : "",
					body.hasNonNull("elementId") ? element.asInt() : null);
		}
	}

	@PostMapping("/ask")
	ResponseEntity<JsonNode> ask(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@Valid @RequestBody Request request) {
		int userId = tokens.userId(authorization);
		if (request.elementId() == null && request.question().isBlank()) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "질문을 입력해 주세요.");
		}
		var context = records.load(meetingId, userId);
		JsonNode result;
		if (context.events().isEmpty()) {
			var empty = json.createObjectNode().put("answer", "아직 기록된 대화나 보드 변경이 없어요.")
					.put("status", "EMPTY").put("untilSeq", 0).put("limited", false);
			empty.putArray("sources");
			result = empty;
		} else {
			ObjectNode payload = json.valueToTree(context);
			payload.put("question", request.question()).put("elementId", request.elementId());
			result = ai.postJson("/internal/ai/ask", payload, JsonNode.class);
		}
		return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
	}

	@ExceptionHandler({MethodArgumentTypeMismatchException.class, HandlerMethodValidationException.class,
			MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
	ResponseEntity<ApiErrorResponse> invalid() {
		return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
				.body(new ApiErrorResponse("INVALID_REQUEST", "요청 값이 올바르지 않습니다."));
	}

	@ExceptionHandler(ApiException.class)
	ResponseEntity<ApiErrorResponse> error(ApiException e) {
		return ResponseEntity.status(e.getStatus()).cacheControl(CacheControl.noStore())
				.body(new ApiErrorResponse(e.getCode(), e.getMessage()));
	}
}
