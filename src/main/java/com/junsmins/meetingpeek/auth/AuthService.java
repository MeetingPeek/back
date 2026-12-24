package com.junsmins.meetingpeek.auth;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import com.junsmins.meetingpeek.common.ContentModeration;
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
	private static final Pattern NON_PADDING = Pattern.compile(
			"[^\\s\\p{Z}\\p{Cf}\u115F\u1160\u3164\uFFA0\u2800\u034F]");
	private static final Pattern VISIBLE = Pattern.compile("[\\p{L}\\p{N}\\p{P}\\p{S}]");

	private final UserMapper users;
	private final AttemptMapper attempts;
	private final AccessTokens tokens;
	private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
	private final String dummyHash = passwords.encode(UUID.randomUUID().toString());

	UserMapper.GoogleAccount google(GoogleIdentity.Identity identity) {
		var account = users.upsertGoogleAccount(identity.sub(), identity.email());
		if ("ACTIVE".equals(account.status())) attempts.clear(passwordKey(account.loginId()));
		return account;
	}

	@Transactional
	public AccessTokens.Token signup(Integer id, String loginId, String password, String nickname) {
		String normalized = normalizeNickname(nickname);
		if (loginId == null || !loginId.matches("[!-~]{4,20}")) throw invalid();
		if (password == null ? id == null : !password.matches("[!-~]{8,72}")) throw invalid();
		loginId = loginId.toLowerCase(Locale.ROOT);
		ContentModeration.requireAllowedName(loginId, "LOGIN_ID_RESERVED", "아이디");
		ContentModeration.requireAllowedName(nickname, "NICKNAME_RESERVED", "닉네임");
		try {
			String hash = password == null ? null : passwords.encode(password);
			if (id == null) {
				id = users.createLocal(loginId, hash, normalized);
			} else if (users.activate(id, loginId, hash, normalized) != 1) {
				throw invalidSession();
			}
		} catch (DuplicateKeyException conflict) {
			throw new ApiException(HttpStatus.CONFLICT, "LOGIN_ID_ALREADY_EXISTS", "이미 사용 중인 아이디입니다.");
		}
		return tokens.issue(id);
	}

	void checkSignupLimit(String ip) {
		attempts.cleanup();
		if (attempts.reserve("signup:" + ip, 20, 60, false) == null) throw tooMany();
	}

	private static String passwordKey(String loginId) {
		return "password:" + loginId.toLowerCase(Locale.ROOT);
	}

	private static ApiException tooMany() {
		return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS", "시도가 너무 많아요. 잠시 후 다시 시도해 주세요.");
	}

	// Commit the counter on wrong credentials and its reset on a verified link conflict.
	private static class VerificationFailure extends ApiException {
		VerificationFailure(HttpStatus status, String code, String message) {
			super(status, code, message);
		}
	}

	private UserMapper.Login verify(String loginId, String password) {
		String login = loginId.strip();
		String key = passwordKey(login);
		attempts.cleanup();
		if (attempts.reserve(key, 10, 1440, true) == null) throw tooMany();
		var row = users.findLogin(login, login.toLowerCase(Locale.ROOT));
		var hash = row.map(UserMapper.Login::passwordHash);
		if (password.getBytes(StandardCharsets.UTF_8).length > 72
				|| !passwords.matches(password, hash.orElse(dummyHash)) || hash.isEmpty()) {
			throw new VerificationFailure(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "아이디 또는 비밀번호를 확인해 주세요.");
		}
		attempts.clear(key);
		return row.orElseThrow();
	}

	@Transactional(noRollbackFor = VerificationFailure.class)
	public AccessTokens.Token login(String loginId, String password) {
		return tokens.issue(verify(loginId, password).userId());
	}

	@Transactional(noRollbackFor = VerificationFailure.class)
	public AccessTokens.Token link(int pendingId, String loginId, String password) {
		var account = verify(loginId, password);
		if (account.linked()) {
			throw new VerificationFailure(HttpStatus.CONFLICT, "GOOGLE_ALREADY_LINKED", "이미 구글 계정이 연결되어 있습니다.");
		}
		var pending = users.takePending(pendingId).orElseThrow(AuthService::invalidSession);
		if (users.linkGoogle(account.userId(), pending) != 1) throw invalidSession();
		return tokens.issue(account.userId());
	}

	UserMapper.Profile profile(int id) {
		return users.findProfile(id).orElseThrow(AccessTokens::unauthorized);
	}

	UserMapper.Profile rename(int id, String nickname) {
		return users.rename(id, normalizeNickname(nickname)).orElseThrow(AccessTokens::unauthorized);
	}

	static String normalizeNickname(String nickname) {
		if (nickname == null || nickname.codePoints().anyMatch(Character::isISOControl)) throw invalid();

		// Keep internal spaces and joiners, including ZWJ in emoji sequences.
		var chars = NON_PADDING.matcher(nickname);
		int start = -1;
		int end = 0;
		boolean visible = false;
		while (chars.find()) {
			if (start < 0) start = chars.start();
			end = chars.end();
			if (end - start > 100) throw invalid();
			if (!visible) visible = VISIBLE.matcher(chars.group()).matches();
		}
		if (!visible) throw invalid();
		return nickname.substring(start, end);
	}

	void changePassword(int id, String currentPassword, String newPassword) {
		if (currentPassword.getBytes(StandardCharsets.UTF_8).length > 72) throw invalid();
		String hash = users.passwordHash(id).orElse(null);
		if (hash == null || !passwords.matches(currentPassword, hash)
				|| users.changePassword(id, hash, passwords.encode(newPassword)) != 1) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURRENT_PASSWORD", "현재 비밀번호를 확인해 주세요.");
		}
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

	static ApiException invalidSession() {
		return new ApiException(HttpStatus.UNAUTHORIZED, "SIGNUP_SESSION_INVALID", "구글 인증을 다시 진행해 주세요.");
	}

	static ApiException invalid() {
		return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "입력값을 확인해 주세요.");
	}
}
