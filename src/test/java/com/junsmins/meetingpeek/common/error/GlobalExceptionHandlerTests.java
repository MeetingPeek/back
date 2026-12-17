package com.junsmins.meetingpeek.common.error;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(GlobalExceptionHandlerTests.TestController.class)
@Import(GlobalExceptionHandlerTests.TestController.class)
class GlobalExceptionHandlerTests {

	@Autowired
	private MockMvc mvc;

	@Test
	void returnsBadRequestForInvalidInput() throws Exception {
		mvc.perform(post("/meetings").contentType(MediaType.APPLICATION_JSON).content("{}"))
				.andExpect(status().isBadRequest())
				.andExpect(content().json("""
						{"code":"BAD_REQUEST","message":"요청 형식이나 입력값을 확인해 주세요."}
						""", JsonCompareMode.STRICT));
	}

	@Test
	void returnsBadRequestForMalformedJson() throws Exception {
		mvc.perform(post("/meetings").contentType(MediaType.APPLICATION_JSON).content("{"))
				.andExpect(status().isBadRequest())
				.andExpect(content().json("""
						{"code":"BAD_REQUEST","message":"요청 형식이나 입력값을 확인해 주세요."}
						""", JsonCompareMode.STRICT));
	}

	@Test
	void keepsTheAllowHeaderForAnUnsupportedMethod() throws Exception {
		mvc.perform(get("/meetings"))
				.andExpect(status().isMethodNotAllowed())
				.andExpect(header().string(HttpHeaders.ALLOW, "POST"))
				.andExpect(content().json("""
						{"code":"METHOD_NOT_ALLOWED","message":"지원하지 않는 HTTP 메서드입니다."}
						""", JsonCompareMode.STRICT));
	}

	@Test
	void returnsNotFoundForAnUnmappedPath() throws Exception {
		mvc.perform(get("/missing"))
				.andExpect(status().isNotFound())
				.andExpect(content().json("""
						{"code":"NOT_FOUND","message":"요청한 경로 또는 리소스를 찾을 수 없습니다."}
						""", JsonCompareMode.STRICT));
	}

	@Test
	void preservesTheStatusAndCodeOfAnApiException() throws Exception {
		mvc.perform(get("/meetings/conflict"))
				.andExpect(status().isConflict())
				.andExpect(content().contentType(MediaType.APPLICATION_JSON))
				.andExpect(content().json("""
						{"code":"MEETING_ALREADY_EXISTS","message":"이미 존재하는 모임입니다."}
						""", JsonCompareMode.STRICT));
	}

	@Test
	void hidesTheMessageOfAnUnexpectedException() throws Exception {
		mvc.perform(get("/meetings/failure"))
				.andExpect(status().isInternalServerError())
				.andExpect(content().json("""
						{"code":"INTERNAL_SERVER_ERROR","message":"서버에서 요청을 처리하는 중 오류가 발생했습니다."}
						""", JsonCompareMode.STRICT));
	}

	@RestController
	static class TestController {

		@PostMapping("/meetings")
		void create(@Valid @RequestBody CreateMeetingRequest request) {
		}

		@GetMapping("/meetings/conflict")
		void conflict() {
			throw new ApiException(HttpStatus.CONFLICT, "MEETING_ALREADY_EXISTS", "이미 존재하는 모임입니다.");
		}

		@GetMapping("/meetings/failure")
		void failure() {
			throw new IllegalStateException("Internal failure details");
		}
	}

	record CreateMeetingRequest(@NotBlank String title) {
	}
}
