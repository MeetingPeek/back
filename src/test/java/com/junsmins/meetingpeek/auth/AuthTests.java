package com.junsmins.meetingpeek.auth;

import java.net.URI;
import java.time.Instant;
import java.util.Base64;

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
	void signupAndRenameApplyTheSameNicknameRules() throws Exception {
		var session = callback("auth-test-sub", "/signup");
		String[] invalidNames = {"", "\u3164", "\u2800", "\u200B", "\u3000", "\u00A0\uFEFF", "가\t나", "닉\n", "가".repeat(101)};
		for (String invalid : invalidNames) {
			mvc.perform(post(BASE + "/signup").session(session).contentType("application/json")
					.content(json.writeValueAsString(new AuthController.Signup("auth-test", "test-pass-1234", invalid))))
					.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		String name = "가".repeat(100);
		var response = mvc.perform(post(BASE + "/signup").session(session).contentType("application/json")
				.content(FORM.replace("지호", "\u3164\u3000" + name + "\u200B\u2800")))
				.andExpect(status().isCreated()).andReturn().getResponse();
		String header = "Bearer " + json.readTree(response.getContentAsByteArray()).get("accessToken").asString();
		for (String invalid : invalidNames) {
			mvc.perform(patch(BASE + "/me").header("Authorization", header).contentType("application/json")
					.content(json.writeValueAsString(new AuthController.Rename(invalid))))
					.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		mvc.perform(get(BASE + "/me").header("Authorization", header))
				.andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value(name));
		mvc.perform(patch(BASE + "/me").header("Authorization", header).contentType("application/json")
				.content(json.writeValueAsString(new AuthController.Rename("\uFEFF지호 1👩‍💻\u00A0"))))
				.andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value("지호 1👩‍💻"));
	}

	@Test
	void nicknameIsValidatedAfterStrippingAndReturnedAsProfile() throws Exception {
		String header = "Bearer " + signup();
		String name = "가".repeat(100);
		for (String invalid : new String[]{"   ", name + "나"}) {
			mvc.perform(patch(BASE + "/me").header("Authorization", header).contentType("application/json")
					.content(json.writeValueAsString(java.util.Map.of("nickname", invalid))))
					.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		var updated = mvc.perform(patch(BASE + "/me").header("Authorization", header).contentType("application/json")
				.content(json.writeValueAsString(java.util.Map.of("nickname", "  " + name + " "))))
				.andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value(name))
				.andExpect(jsonPath("$.userId").value(fixtures.userId())).andExpect(jsonPath("$.loginId").value("auth-test"))
				.andExpect(jsonPath("$.length()").value(3)).andReturn().getResponse();
		mvc.perform(get(BASE + "/me").header("Authorization", header))
				.andExpect(content().bytes(updated.getContentAsByteArray()));
	}

	@Test
	void passwordChangeChecksCurrentPasswordAndPrintableAsciiLimits() throws Exception {
		String header = "Bearer " + signup();
		String path = BASE + "/me/password";
		String old = "test-pass-1234";
		for (String invalid : new String[]{"1234567", "a".repeat(73), "1234 678", "1234567한", "1234567\n"}) {
			mvc.perform(patch(path).header("Authorization", header).contentType("application/json")
					.content(json.writeValueAsString(new AuthController.ChangePassword(old, invalid))))
					.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		mvc.perform(patch(path).header("Authorization", header).contentType("application/json")
				.content(json.writeValueAsString(new AuthController.ChangePassword("wrong", "12345678"))))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CURRENT_PASSWORD"))
				.andExpect(jsonPath("$.message").isString());
		for (String next : new String[]{"!234567~", "a".repeat(72)}) {
			mvc.perform(patch(path).header("Authorization", header).contentType("application/json")
					.content(json.writeValueAsString(new AuthController.ChangePassword(old, next))))
					.andExpect(status().isNoContent()).andExpect(content().string(""));
			mvc.perform(post(BASE + "/login").contentType("application/json")
					.content(json.writeValueAsString(new AuthController.Login("auth-test", old))))
					.andExpect(status().isUnauthorized());
			mvc.perform(post(BASE + "/login").contentType("application/json")
					.content(json.writeValueAsString(new AuthController.Login("auth-test", next))))
					.andExpect(status().isOk());
			old = next;
		}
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
	void signupRejectsReservedLoginIdAndNickname() throws Exception {
		var session = callback("auth-test-sub", "/signup");
		mvc.perform(post(BASE + "/signup").session(session).contentType("application/json")
				.content(FORM.replace("auth-test", "a.d.m.i.n-7")))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("LOGIN_ID_RESERVED"));
		mvc.perform(post(BASE + "/signup").session(session).contentType("application/json")
				.content(FORM.replace("지호", "공식 운영자")))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("NICKNAME_RESERVED"));
		mvc.perform(post(BASE + "/signup").session(session).contentType("application/json").content(FORM))
				.andExpect(status().isCreated());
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
		mvc.perform(post(BASE + "/signup").session(session).contentType("application/json").content(FORM))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOGIN_ID_ALREADY_EXISTS"));
	}
}
