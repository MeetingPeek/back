package com.junsmins.meetingpeek.auth;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Accounts {
	private final JdbcClient db;
	private final AccessTokens tokens;
	private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
	private final String dummyHash = passwords.encode(UUID.randomUUID().toString());

	Accounts(JdbcClient db, AccessTokens tokens) {
		this.db = db;
		this.tokens = tokens;
	}

	record Profile(int userId, String loginId, String nickname) {}
	record GoogleAccount(int userId, String status) {}
	record Login(int userId, String passwordHash) {}

	GoogleAccount google(GoogleIdentity.Identity identity) {
		return db.sql("""
				INSERT INTO users (google_sub, email) VALUES (?, ?)
				ON CONFLICT (google_sub) DO UPDATE SET email = EXCLUDED.email
				RETURNING user_id, status
				""").params(identity.sub(), identity.email()).query(GoogleAccount.class).single();
	}

	@Transactional
	public AccessTokens.Token signup(int id, String loginId, String password, String nickname) {
		if (password.getBytes(StandardCharsets.UTF_8).length > 72) throw invalid();
		try {
			int changed = db.sql("""
					UPDATE users SET login_id=?, password_hash=?, nickname=?, status='ACTIVE'
					WHERE user_id=? AND status='PENDING'
					""").params(loginId.strip(), passwords.encode(password), nickname.strip(), id).update();
			if (changed != 1) throw invalidSession();
		} catch (DuplicateKeyException conflict) {
			throw new ApiException(HttpStatus.CONFLICT, "LOGIN_ID_ALREADY_EXISTS", "이미 사용 중인 아이디입니다.");
		}
		return tokens.issue(id);
	}

	AccessTokens.Token login(String loginId, String password) {
		var row = db.sql("SELECT user_id, password_hash FROM users WHERE login_id=? AND status='ACTIVE'")
				.param(loginId.strip()).query(Login.class).optional();
		if (password.getBytes(StandardCharsets.UTF_8).length > 72
				|| !passwords.matches(password, row.map(Login::passwordHash).orElse(dummyHash)) || row.isEmpty()) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "아이디 또는 비밀번호를 확인해 주세요.");
		}
		return tokens.issue(row.get().userId());
	}

	Profile profile(int id) {
		return db.sql("SELECT user_id, login_id, nickname FROM users WHERE user_id=? AND status='ACTIVE'")
				.param(id).query(Profile.class).optional().orElseThrow(AccessTokens::unauthorized);
	}

	@Transactional
	public void withdraw(int id) {
		// Serialize membership changes with the workspace locks used by chat.
		db.sql("""
				SELECT chatting_room_id FROM work_space WHERE chatting_room_id IN
				(SELECT chatting_room_id FROM work_space_member WHERE user_id=?)
				ORDER BY chatting_room_id FOR UPDATE
				""").param(id).query(Integer.class).list();
		if (db.sql("SELECT EXISTS (SELECT 1 FROM chatting_room WHERE owner_id=?)").param(id).query(Boolean.class).single()) {
			throw new ApiException(HttpStatus.CONFLICT, "WORKSPACE_OWNER", "방장을 위임하거나 방을 삭제한 뒤 탈퇴해 주세요.");
		}
		int changed = db.sql("""
				UPDATE users SET nickname=NULL, login_id=NULL, password_hash=NULL, email=NULL,
				google_sub=?, status='WITHDRAWN', last_seen_at=NULL WHERE user_id=? AND status='ACTIVE'
				""").params("withdrawn:" + UUID.randomUUID(), id).update();
		if (changed != 1) throw AccessTokens.unauthorized();
		db.sql("DELETE FROM friend WHERE requester_user_id=? OR receiver_user_id=?").params(id,id).update();
		db.sql("DELETE FROM work_space_member WHERE user_id=?").param(id).update();
		db.sql("DELETE FROM chatting_room_invitation WHERE requester_user_id=? AND status='PENDING'").param(id).update();
		db.sql("DELETE FROM my_watching_history WHERE user_id=?").param(id).update();
	}

	static ApiException invalidSession() {
		return new ApiException(HttpStatus.UNAUTHORIZED, "SIGNUP_SESSION_INVALID", "구글 인증을 다시 진행해 주세요.");
	}

	static ApiException invalid() {
		return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "입력값을 확인해 주세요.");
	}
}
