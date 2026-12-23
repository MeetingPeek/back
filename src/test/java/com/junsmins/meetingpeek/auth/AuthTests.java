package com.junsmins.meetingpeek.auth;

import java.net.URI;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.test.web.servlet.ResultActions;

import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"CHAT_JWT_SECRET_BASE64=" + AuthTests.KEY, "AUTH_FRONTEND_ORIGIN=http://localhost:5173"})
@AutoConfigureMockMvc
@Transactional
class AuthTests {
	static final String KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
	static final String BASE = "/api/user";
	static final String CALLBACK = BASE + "/login/google/callback";
	static final String FORM = """
			{"loginId":"auth-test","nickname":"지호","password":"test-pass-1234"}
			""";
	@Autowired MockMvc mvc;
	@Autowired JdbcTemplate db;
	@Autowired Fixtures fixtures;

	@Mapper
	interface Fixtures {
		@Select("SELECT count(*) FROM users WHERE google_sub='auth-test-sub' OR login_id='auth-test'")
		int remainingAccounts();

		@Select("SELECT user_id FROM users WHERE google_sub='auth-test-sub'")
		int userId();

		@Insert("""
				WITH room AS (
					INSERT INTO chatting_room (chatting_room_name,owner_id)
					SELECT 'test', user_id FROM users WHERE google_sub='auth-test-sub'
					RETURNING chatting_room_id, owner_id
				), workspace AS (
					INSERT INTO work_space (chatting_room_id)
					SELECT chatting_room_id FROM room RETURNING chatting_room_id
				)
				INSERT INTO work_space_member (chatting_room_id, user_id)
				SELECT workspace.chatting_room_id, room.owner_id FROM workspace JOIN room USING (chatting_room_id)
				""")
		void createOwnedRoom();
	}
	@Autowired ObjectMapper json;
	@MockitoBean GoogleIdentity google;

	private MockHttpSession start() throws Exception {
		when(google.start(anyString())).thenReturn(URI.create("https://accounts.google.com/"));
		return (MockHttpSession) mvc.perform(get(BASE + "/login/google")).andExpect(status().isFound())
				.andReturn().getRequest().getSession(false);
	}

	private MockHttpSession callback(String sub, String path) throws Exception {
		var session = start();
		when(google.exchange("code")).thenReturn(new GoogleIdentity.Identity(sub, "auth@example.org", true));
		mvc.perform(get(CALLBACK).session(session).param("code", "code").param("state", (String) session.getAttribute("state")))
				.andExpect(redirectedUrl("http://localhost:5173" + path));
		return session;
	}

	private String signup() throws Exception {
		var session = callback("auth-test-sub", "/signup");
		var response = mvc.perform(post(BASE + "/signup").session(session).contentType("application/json").content(FORM))
				.andExpect(status().isCreated()).andExpect(jsonPath("$.expiresIn").value(43200))
				.andExpect(jsonPath("$.tokenType").value("Bearer")).andReturn().getResponse();
		return json.readTree(response.getContentAsByteArray()).get("accessToken").asString();
	}

	@Test
	void signupLoginLogoutAndWithdraw() throws Exception {
		String token = signup();
		var key = new SecretKeySpec(Base64.getDecoder().decode(KEY), "HmacSHA256");
		var jwt = NimbusJwtDecoder.withSecretKey(key).build().decode(token);
		assertThat(jwt.getHeaders().get("alg")).isEqualTo("HS256");
		assertThat(jwt.getSubject()).matches("[1-9][0-9]*");
		assertThat(jwt.getExpiresAt()).isAfter(Instant.now());
		assertThat(jwt.getExpiresAt()).isEqualTo(jwt.getIssuedAt().plusSeconds(43200));
		String header = "Bearer " + token;
		mvc.perform(get(BASE + "/me").header("Authorization", header)).andExpect(status().isOk())
				.andExpect(jsonPath("$.nickname").value("지호")).andExpect(jsonPath("$.passwordHash").doesNotExist());
		var login = mvc.perform(post(BASE + "/login").contentType("application/json")
				.content("{\"loginId\":\"auth-test\",\"password\":\"test-pass-1234\"}"))
				.andExpect(status().isOk()).andReturn().getResponse();
		String other = "Bearer " + json.readTree(login.getContentAsByteArray()).get("accessToken").asString();
		mvc.perform(post(BASE + "/logout").header("Authorization", header)).andExpect(status().isNoContent());
		mvc.perform(get(BASE + "/me").header("Authorization", header)).andExpect(status().isUnauthorized());
		mvc.perform(delete(BASE + "/me").header("Authorization", other)).andExpect(status().isNoContent());
		mvc.perform(get(BASE + "/me").header("Authorization", other)).andExpect(status().isUnauthorized());
		assertThat(fixtures.remainingAccounts()).isZero();
	}

	@Test
	void expiredTokenIsRejectedEvenWithinClockSkew() throws Exception {
		signup();
		int id = fixtures.userId();
		var key = new SecretKeySpec(Base64.getDecoder().decode(KEY), "HmacSHA256");
		var encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
		var claims = JwtClaimsSet.builder().subject(Integer.toString(id)).id("expired")
				.issuedAt(Instant.now().minusSeconds(901)).expiresAt(Instant.now().minusSeconds(1)).build();
		String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
				.getTokenValue();
		mvc.perform(get(BASE + "/me").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
	}

	@Test
	void ownerMustTransferBeforeWithdrawal() throws Exception {
		String header = "Bearer " + signup();
		fixtures.createOwnedRoom();
		mvc.perform(delete(BASE + "/me").header("Authorization", header))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WORKSPACE_OWNER"));
		mvc.perform(get(BASE + "/me").header("Authorization", header)).andExpect(status().isOk());
	}

	@Test
	void googleLoginExchangesOnlyOnce() throws Exception {
		signup();
		var session = callback("auth-test-sub", "/auth/callback");
		mvc.perform(post(BASE + "/login/google/exchange").session(session))
				.andExpect(status().isOk()).andExpect(jsonPath("$.accessToken").isString());
		mvc.perform(post(BASE + "/login/google/exchange").session(session)).andExpect(status().isUnauthorized());
	}

	@Test
	void invalidStateAndCancellationCreateNoAccount() throws Exception {
		var session = start();
		mvc.perform(get(CALLBACK).session(session).param("code","code").param("state","wrong")).andExpect(status().isBadRequest());
		mvc.perform(get(CALLBACK).session(session).param("state",(String) session.getAttribute("state")))
				.andExpect(redirectedUrl("http://localhost:5173/login?error=google"));
		verify(google, never()).exchange(anyString());
	}

	private ResultActions login(String id, String password) throws Exception {
		return mvc.perform(post(BASE + "/login").contentType("application/json")
				.content(json.writeValueAsString(Map.of("loginId", id, "password", password))));
	}

	private ResultActions register(MockHttpSession session, String id, String password) throws Exception {
		return mvc.perform(post(BASE + "/signup").session(session).contentType("application/json")
				.content(json.writeValueAsString(Map.of("loginId", id, "password", password, "nickname", "한글"))));
	}

	@Test
	void signupBoundaries() throws Exception {
		var session = callback("auth-test-sub", "/signup");
		for (String id : new String[]{"abc", "a".repeat(21), "a bc", "한글아이디", "abcd\u007f"}) {
			register(session, id, "test-pass").andExpect(status().isBadRequest())
					.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		for (String pw : new String[]{"1234567", "a".repeat(73), "abcdefgh ", "abcdefgh한"}) {
			register(session, "abcd", pw).andExpect(status().isBadRequest())
					.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		register(session, "Ab!~", "123456!~").andExpect(status().isCreated());
		login("ab!~", "123456!~").andExpect(status().isOk());
		var other = callback("second-sub", "/signup");
		register(other, "AB!~", "123456!~").andExpect(status().isConflict());
		register(other, "A".repeat(20), "b".repeat(72)).andExpect(status().isCreated());
		login("A".repeat(20), "b".repeat(72)).andExpect(status().isOk());
	}

	@Test
	void legacyCredentialsStillWork() throws Exception {
		signup();
		for (String id : new String[]{"옛계정", "t!7", "OldCase"}) {
			db.update("UPDATE users SET login_id=?,password_hash=? WHERE user_id=?", id,
					new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode(id), fixtures.userId());
			login(id, id).andExpect(status().isOk());
		}
		register(callback("another-sub", "/signup"), "oldcase", "test-pass").andExpect(status().isConflict());
	}

	private void nineFailures(String id) throws Exception {
		for (int i = 0; i < 9; i++) {
			login(id, "wrong").andExpect(status().isUnauthorized())
					.andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
		}
	}

	@Test
	void onlySuccessfulExchangeUnlocksPasswordLogin() throws Exception {
		String header = "Bearer " + signup();
		nineFailures("auth-test");
		login("auth-test", "test-pass-1234").andExpect(status().isOk());
		nineFailures("auth-test");
		login("AUTH-TEST", "wrong").andExpect(status().isTooManyRequests())
				.andExpect(jsonPath("$.code").value("GOOGLE_LOGIN_REQUIRED"));
		mvc.perform(get(BASE + "/me").header("Authorization", header)).andExpect(status().isOk());
		var session = callback("auth-test-sub", "/auth/callback");
		login("auth-test", "test-pass-1234").andExpect(status().isTooManyRequests());
		mvc.perform(post(BASE + "/login/google/exchange").session(session)).andExpect(status().isOk());
		login("auth-test", "test-pass-1234").andExpect(status().isOk());
	}

	@Test
	void unknownIdIsBlockedAndOldUnknownAttemptsExpire() throws Exception {
		signup();
		nineFailures("missing-test");
		login("missing-test", "wrong").andExpect(status().isTooManyRequests())
				.andExpect(jsonPath("$.code").value("GOOGLE_LOGIN_REQUIRED"));
		login("auth-test", "wrong");
		db.update("UPDATE login_attempt SET attempted_at=now()-interval '2 days' WHERE login_id IN ('auth-test','missing-test')");
		login("cleanup-test", "wrong");
		assertThat(db.queryForList("SELECT login_id FROM login_attempt WHERE login_id IN ('auth-test','missing-test')",
				String.class)).containsExactly("auth-test");
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void simultaneousFailuresCommitAndStopAtTen() throws Exception {
		String id = UUID.randomUUID().toString();
		try (var pool = Executors.newFixedThreadPool(6)) {
			var results = IntStream.range(0, 12).mapToObj(i -> pool.submit(() ->
					login(id, "wrong").andReturn().getResponse().getStatus())).toList();
			var codes = new java.util.ArrayList<Integer>();
			for (var result : results) codes.add(result.get());
			assertThat(codes).containsOnly(401, 429).filteredOn(code -> code == 401).hasSize(9);
			assertThat(db.queryForObject("SELECT failures FROM login_attempt WHERE login_id=?", Integer.class, id))
					.isEqualTo(10);
		} finally {
			db.update("DELETE FROM login_attempt WHERE login_id=?", id);
		}
	}

	@Test
	void failures() throws Exception {
		mvc.perform(get(BASE + "/me").header("Authorization","Bearer bad")).andExpect(status().isUnauthorized());
		mvc.perform(post(BASE + "/signup").contentType("application/json").content(FORM))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SIGNUP_SESSION_INVALID"));
		mvc.perform(post(BASE + "/login").contentType("application/json").content("{}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		mvc.perform(post(BASE + "/login").contentType("application/json").content(FORM))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
		signup();
		var session = callback("another-sub", "/signup");
		mvc.perform(post(BASE + "/signup").session(session).contentType("application/json").content(FORM.replace("auth-test", "AUTH-TEST")))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOGIN_ID_ALREADY_EXISTS"));
	}
}
