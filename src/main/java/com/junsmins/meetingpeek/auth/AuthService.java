package com.junsmins.meetingpeek.auth;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

import com.junsmins.meetingpeek.common.error.ApiException;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class AuthService {
	private final UserMapper users;
	private final AccessTokens tokens;
	private final LoginAttempts attempts;
	private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
	private final String dummyHash = passwords.encode(UUID.randomUUID().toString());

	UserMapper.GoogleAccount google(GoogleIdentity.Identity identity) {
		return users.upsertGoogleAccount(identity.sub(), identity.email());
	}

	@Transactional
	public AccessTokens.Token signup(int id, String loginId, String password, String nickname) {
		loginId = loginId.toLowerCase(Locale.ROOT);
		if (users.loginIdTaken(loginId)) throw duplicateLoginId();
		try {
			int changed = users.activate(id, loginId, passwords.encode(password), nickname.strip());
			if (changed != 1) throw invalidSession();
		} catch (DuplicateKeyException conflict) {
			throw duplicateLoginId();
		}
		attempts.clear(loginId);
		return tokens.issue(id);
	}

	@Transactional
	public AccessTokens.Token exchange(int id) {
		var account = profile(id);
		var token = tokens.issue(id);
		attempts.clear(account.loginId());
		return token;
	}

	// Commit failed attempts even when the HTTP response is 401 or 429.
	@Transactional(noRollbackFor = LoginFailure.class)
	public AccessTokens.Token login(String loginId, String password) {
		String key = loginId.strip();
		// Preserve exact legacy IDs before falling back to the new lowercase spelling.
		if (key.matches("[!-~]{4,20}") && !key.equals(key.toLowerCase(Locale.ROOT))
				&& users.findLogin(key).isEmpty()) {
			key = key.toLowerCase(Locale.ROOT);
		}
		int failures = attempts.lock(key);
		attempts.cleanUnknown();
		if (failures >= 10) throw googleRequired();
		var row = users.findLogin(key);
		if (password.getBytes(StandardCharsets.UTF_8).length > 72
				|| !passwords.matches(password, row.map(UserMapper.Login::passwordHash).orElse(dummyHash)) || row.isEmpty()) {
			if (attempts.fail(key) >= 10) throw googleRequired();
			throw new LoginFailure(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "아이디 또는 비밀번호를 확인해 주세요.");
		}
		var token = tokens.issue(row.get().userId());
		attempts.clear(key);
		return token;
	}

	private static LoginFailure googleRequired() {
		return new LoginFailure(HttpStatus.TOO_MANY_REQUESTS, "GOOGLE_LOGIN_REQUIRED",
				"비밀번호를 여러 번 틀렸어요. 구글로 로그인해 본인 확인을 해 주세요.");
	}

	private static class LoginFailure extends ApiException {
		LoginFailure(HttpStatus status, String code, String message) {
			super(status, code, message);
		}
	}

	UserMapper.Profile profile(int id) {
		return users.findProfile(id).orElseThrow(AccessTokens::unauthorized);
	}

	@Transactional
	public void withdraw(int id) {
		// Serialize membership changes with the workspace locks used by chat.
		users.lockWorkspaces(id);
		if (users.ownsRoom(id)) {
			throw new ApiException(HttpStatus.CONFLICT, "WORKSPACE_OWNER", "방장을 위임하거나 방을 삭제한 뒤 탈퇴해 주세요.");
		}
		int changed = users.anonymize(id, "withdrawn:" + UUID.randomUUID());
		if (changed != 1) throw AccessTokens.unauthorized();
		users.deleteFriendships(id);
		users.deleteMemberships(id);
		users.deletePendingInvites(id);
		users.deleteWatchingHistory(id);
	}

	private static ApiException duplicateLoginId() {
		return new ApiException(HttpStatus.CONFLICT, "LOGIN_ID_ALREADY_EXISTS", "이미 사용 중인 아이디입니다.");
	}

	static ApiException invalidSession() {
		return new ApiException(HttpStatus.UNAUTHORIZED, "SIGNUP_SESSION_INVALID", "구글 인증을 다시 진행해 주세요.");
	}

	static ApiException invalid() {
		return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "입력값을 확인해 주세요.");
	}
}
