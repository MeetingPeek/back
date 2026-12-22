package com.junsmins.meetingpeek.ai;

import com.junsmins.meetingpeek.auth.AccessTokens;
import com.junsmins.meetingpeek.common.error.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
@RequiredArgsConstructor
class ProofreadingController {
	private static final int MAX_TEXT_LENGTH = 10_000;
	private final AccessTokens tokens;
	private final AiClient ai;

	@PostMapping("/api/ai/proofread")
	Result proofread(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@Valid @RequestBody Draft draft) {
		tokens.verify(authorization);
		var result = ai.postJson("/internal/ai/proofread", draft, Result.class);
		String corrected = result.correctedText();
		if (corrected == null || corrected.isBlank() || corrected.indexOf(0) >= 0
				|| corrected.length() > MAX_TEXT_LENGTH) {
			throw new ApiException(HttpStatus.BAD_GATEWAY, "AI_UNAVAILABLE", "맞춤법 교정 응답 형식이 올바르지 않습니다.");
		}
		return result;
	}

	record Draft(@NotBlank @Size(max = MAX_TEXT_LENGTH) @Pattern(regexp = "[^\\x00]*") String text) {}
	record Result(String correctedText) {}
}
