package com.junsmins.meetingpeek.friend;

import java.util.List;

import com.junsmins.meetingpeek.auth.AccessTokens;
import com.junsmins.meetingpeek.common.error.ApiErrorResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@RequestMapping("/api/friend")
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class FriendController {
	private final FriendService friends;
	private final AccessTokens tokens;

	record Send(@NotBlank @Size(max = 64) String loginId) {}
	record SendById(@Positive int userId) {}
	record Decision(@NotNull Boolean accept) {}

	@PostMapping("/request")
	@ResponseStatus(HttpStatus.CREATED)
	FriendService.Request request(@RequestHeader(name = "Authorization", required = false) String header,
			@Valid @RequestBody Send body) {
		return friends.request(tokens.userId(header), body.loginId().strip());
	}

	@PostMapping("/request/user")
	@ResponseStatus(HttpStatus.CREATED)
	FriendService.Request requestById(@RequestHeader(name = "Authorization", required = false) String header,
			@Valid @RequestBody SendById body) {
		return friends.requestById(tokens.userId(header), body.userId());
	}

	@GetMapping("/request/sent")
	List<FriendMapper.Sent> sent(@RequestHeader(name = "Authorization", required = false) String header) {
		return friends.sent(tokens.userId(header));
	}

	@GetMapping("/request")
	List<FriendMapper.Incoming> incoming(@RequestHeader(name = "Authorization", required = false) String header) {
		return friends.incoming(tokens.userId(header));
	}

	@PostMapping("/request/{requesterUserId}")
	FriendService.Result respond(@RequestHeader(name = "Authorization", required = false) String header,
			@PathVariable @Positive int requesterUserId, @Valid @RequestBody Decision body) {
		return friends.respond(tokens.userId(header), requesterUserId, body.accept());
	}

	@GetMapping
	List<FriendService.Friend> list(@RequestHeader(name = "Authorization", required = false) String header) {
		return friends.friends(tokens.userId(header));
	}

	@DeleteMapping("/{friendUserId}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void remove(@RequestHeader(name = "Authorization", required = false) String header,
			@PathVariable @Positive int friendUserId) {
		friends.remove(tokens.userId(header), friendUserId);
	}

	@ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
			HandlerMethodValidationException.class, MethodArgumentTypeMismatchException.class})
	@ResponseStatus(HttpStatus.BAD_REQUEST)
	ApiErrorResponse invalidRequest() {
		return new ApiErrorResponse("INVALID_REQUEST", "요청 값이 올바르지 않습니다.");
	}
}
