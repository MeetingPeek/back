package com.junsmins.meetingpeek.chat;

import java.security.Principal;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;

import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

@Component
public class ChatAuthentication {

	private final JwtDecoder decoder;

	public ChatAuthentication(@Value("${meetingpeek.chat.jwt-secret-base64}") String encodedSecret) {
		if (encodedSecret.isBlank()) {
			decoder = null;
			return;
		}
		byte[] secret = Base64.getDecoder().decode(encodedSecret);
		if (secret.length < 32) {
			throw new IllegalArgumentException("CHAT_JWT_SECRET_BASE64 must encode at least 32 bytes");
		}
		decoder = NimbusJwtDecoder.withSecretKey(new SecretKeySpec(secret, "HmacSHA256")).build();
	}

	public ChatUser authenticate(String authorization) {
		if (decoder == null || authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)
				|| authorization.substring(7).isBlank()) {
			throw unauthorized();
		}

		try {
			Jwt jwt = decoder.decode(authorization.substring(7));
			int userId = Integer.parseInt(jwt.getSubject());
			ChatUser user = new ChatUser(userId, jwt.getExpiresAt());
			return requireUser(user);
		} catch (JwtException | NumberFormatException exception) {
			throw unauthorized();
		}
	}

	public ChatUser requireUser(Principal principal) {
		if (principal instanceof ChatUser user && user.userId() > 0 && user.expiresAt() != null
				&& Instant.now().isBefore(user.expiresAt())) {
			return user;
		}
		throw unauthorized();
	}

	private ApiException unauthorized() {
		return new ApiException(HttpStatus.UNAUTHORIZED, "CHAT_UNAUTHORIZED", "유효한 로그인 토큰이 필요합니다.");
	}

	public record ChatUser(int userId, Instant expiresAt) implements Principal {
		@Override
		public String getName() {
			return Integer.toString(userId);
		}
	}
}
