package com.junsmins.meetingpeek.event;

import java.util.List;

import com.junsmins.meetingpeek.ai.AiClient;
import com.junsmins.meetingpeek.auth.AccessTokens;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/meetings/{meetingId}")
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
@RequiredArgsConstructor
class MeetingSummaryController {
	private final AccessTokens tokens;
	private final MeetingSummaryRecords records;
	private final AiClient ai;
	private final ObjectMapper json;

	@PostMapping("/summary")
	ResponseEntity<JsonNode> summary(@PathVariable @Positive int meetingId,
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		var context = records.load(meetingId, tokens.userId(authorization));
		JsonNode result = context.events().isEmpty()
				? empty()
				: ai.postJson("/internal/ai/meeting-summary", context, JsonNode.class);
		return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
	}

	private JsonNode empty() {
		var result = json.createObjectNode().put("untilSeq", 0).putNull("conclusion");
		for (String field : List.of("participants", "decisions", "issues", "tasks")) result.putArray(field);
		return result;
	}
}
