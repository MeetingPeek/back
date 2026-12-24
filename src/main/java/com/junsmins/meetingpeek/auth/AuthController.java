package com.junsmins.meetingpeek.auth;

import java.net.URI;
import java.util.UUID;

import com.junsmins.meetingpeek.common.error.ApiErrorResponse;
import com.junsmins.meetingpeek.common.error.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/user")
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
class AuthController {
	private final AuthService authService;
	private final GoogleIdentity google;
	private final AccessTokens tokens;
	private final String frontend;

	AuthController(AuthService authService, GoogleIdentity google, AccessTokens tokens,
			@Value("${AUTH_FRONTEND_ORIGIN:http://localhost:5173}") String frontend) {
		this.authService = authService;
		this.google = google;
		this.tokens = tokens;
		this.frontend = frontend;
	}

	@GetMapping("/login/google")
	ResponseEntity<Void> start(HttpServletRequest request) {
		String state = UUID.randomUUID().toString();
		URI url = google.start(state);
		if (request.getSession(false) != null) request.getSession().invalidate();
		HttpSession session = request.getSession();
		session.setMaxInactiveInterval(600);
		session.setAttribute("state", state);
		return redirect(url);
	}

	@GetMapping("/login/google/callback")
	ResponseEntity<Void> callback(@RequestParam(required = false) String code,
			@RequestParam(required = false) String state, HttpServletRequest request) {
		HttpSession session = request.getSession(false);
		if (session == null || state == null) throw AuthService.invalid();
		synchronized (session) {
			if (!state.equals(session.getAttribute("state"))) throw AuthService.invalid();
			session.removeAttribute("state");
		}
		if (code == null || code.isBlank()) return redirect(URI.create(frontend + "/login?error=google"));
		GoogleIdentity.Identity identity;
		try {
			identity = google.exchange(code);
		} catch (ApiException failure) {
			return redirect(URI.create(frontend + "/login?error=google"));
		}
		var account = authService.google(identity);
		request.changeSessionId();
		boolean signup = "PENDING".equals(account.status());
		if (!signup && !"ACTIVE".equals(account.status())) throw AccessTokens.unauthorized();
		session.setAttribute(signup ? "signupId" : "loginId", account.userId());
		session.setMaxInactiveInterval(signup ? 600 : 60);
		return redirect(URI.create(frontend + (signup ? "/signup" : "/auth/callback")));
	}

	private ResponseEntity<Void> redirect(URI url) {
		return ResponseEntity.status(302).location(url).cacheControl(CacheControl.noStore())
				.header("Referrer-Policy", "no-referrer").build();
	}

	@PostMapping("/login/google/exchange")
	ResponseEntity<AccessTokens.Token> exchange(HttpServletRequest request) {
		HttpSession session = request.getSession(false);
		if (session == null) throw AccessTokens.unauthorized();
		synchronized (session) {
			if (!(session.getAttribute("loginId") instanceof Integer id)) throw AccessTokens.unauthorized();
			session.removeAttribute("loginId");
			return token(200, tokens.issue(authService.profile(id).userId()));
		}
	}

	record Signup(String loginId, String password, String nickname) {}
	record Login(@NotBlank @Size(max=64) String loginId, @NotBlank @Size(max=72) String password) {}

	@PostMapping("/signup/local")
	ResponseEntity<AccessTokens.Token> local(@RequestBody Signup body, HttpServletRequest request) {
		authService.checkSignupLimit(request.getRemoteAddr());
		return token(201, authService.signup(null, body.loginId(), body.password(), body.nickname()));
	}

	@PostMapping("/login/google/link")
	ResponseEntity<AccessTokens.Token> link(@Valid @RequestBody Login body, HttpServletRequest request) {
		HttpSession session = request.getSession(false);
		if (session == null || !(session.getAttribute("signupId") instanceof Integer id)) throw AuthService.invalidSession();
		var result = authService.link(id, body.loginId(), body.password());
		session.invalidate();
		return token(200, result);
	}

	@PostMapping("/signup")
	ResponseEntity<AccessTokens.Token> signup(@RequestBody Signup body, HttpServletRequest request) {
		HttpSession session = request.getSession(false);
		if (session == null || !(session.getAttribute("signupId") instanceof Integer id)) throw AuthService.invalidSession();
		var result = authService.signup(id, body.loginId(), body.password(), body.nickname());
		session.invalidate();
		return token(201, result);
	}

	@PostMapping("/login")
	ResponseEntity<AccessTokens.Token> login(@Valid @RequestBody Login body) {
		return token(200, authService.login(body.loginId(), body.password()));
	}

	private ResponseEntity<AccessTokens.Token> token(int status, AccessTokens.Token result) {
		return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(result);
	}

	@GetMapping("/me")
	UserMapper.Profile me(@RequestHeader(name="Authorization", required=false) String header) {
		return authService.profile(tokens.userId(header));
	}

	record Rename(String nickname) {}

	record ChangePassword(@NotBlank @Size(max = 72) String currentPassword,
			@NotBlank @Pattern(regexp = "[!-~]{8,72}") String newPassword) {}

	@PatchMapping("/me")
	UserMapper.Profile rename(@RequestHeader(name="Authorization", required=false) String header,
			@RequestBody Rename body) {
		return authService.rename(tokens.userId(header), body.nickname());
	}

	@PatchMapping("/me/password")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void changePassword(@RequestHeader(name="Authorization", required=false) String header,
			@Valid @RequestBody ChangePassword body) {
		authService.changePassword(tokens.userId(header), body.currentPassword(), body.newPassword());
	}

	@PostMapping("/logout")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void logout(@RequestHeader(name="Authorization", required=false) String header, HttpServletRequest request) {
		tokens.revoke(header);
		if (request.getSession(false) != null) request.getSession().invalidate();
	}

	@DeleteMapping("/me")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void withdraw(@RequestHeader(name="Authorization", required=false) String header) {
		authService.withdraw(tokens.userId(header));
	}

	@ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
	ResponseEntity<ApiErrorResponse> invalidBody() {
		return error(AuthService.invalid());
	}

	@ExceptionHandler(ApiException.class)
	ResponseEntity<ApiErrorResponse> error(ApiException e) {
		return ResponseEntity.status(e.getStatus()).body(new ApiErrorResponse(e.getCode(), e.getMessage()));
	}
}
