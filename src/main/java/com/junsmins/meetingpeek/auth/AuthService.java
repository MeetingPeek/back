package com.junsmins.meetingpeek.auth;

import java.nio.charset.StandardCharsets;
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
	private final AccessTokens tokens;
	private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
	private final String dummyHash = passwords.encode(UUID.randomUUID().toString());

	UserMapper.GoogleAccount google(GoogleIdentity.Identity identity) {
		return users.upsertGoogleAccount(identity.sub(), identity.email());
	}

	@Transactional
	public AccessTokens.Token signup(int id, String loginId, String password, String nickname) {
		String normalized = normalizeNickname(nickname);
		if (password.getBytes(StandardCharsets.UTF_8).length > 72) throw invalid();
		ContentModeration.requireAllowedName(loginId, "LOGIN_ID_RESERVED", "아이디");
		ContentModeration.requireAllowedName(nickname, "NICKNAME_RESERVED", "닉네임");
		try {
			int changed = users.activate(id, loginId.strip(), passwords.encode(password), normalized);
			if (changed != 1) throw invalidSession();
		} catch (DuplicateKeyException conflict) {
			throw new ApiException(HttpStatus.CONFLICT, "LOGIN_ID_ALREADY_EXISTS", "이미 사용 중인 아이디입니다.");
		}
		return tokens.issue(id);
	}

	AccessTokens.Token login(String loginId, String password) {
		var row = users.findLogin(loginId.strip());
		if (password.getBytes(StandardCharsets.UTF_8).length > 72
				|| !passwords.matches(password, row.map(UserMapper.Login::passwordHash).orElse(dummyHash)) || row.isEmpty()) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "아이디 또는 비밀번호를 확인해 주세요.");
		}
		return tokens.issue(row.get().userId());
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
		String hash = users.passwordHash(id).orElseThrow(AccessTokens::unauthorized);
		if (!passwords.matches(currentPassword, hash)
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
