package com.junsmins.meetingpeek.auth;

import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;

import com.junsmins.meetingpeek.common.error.ApiException;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

@Component
public class AccessTokens {
	private final TokenMapper tokenMapper;
	private final long ttlSeconds;
	private final JwtEncoder encoder;
	private final JwtDecoder decoder;

	AccessTokens(@Value("${meetingpeek.chat.jwt-secret-base64}") String secret, TokenMapper tokenMapper,
			@Value("${meetingpeek.auth.access-token-ttl-seconds}") long ttlSeconds) {
		if (ttlSeconds <= 0) throw new IllegalArgumentException("access-token-ttl-seconds must be positive");
		this.ttlSeconds = ttlSeconds;
		this.tokenMapper = tokenMapper;
		if (secret.isBlank()) {
			encoder = null;
			decoder = null;
			return;
		}
		byte[] bytes = Base64.getDecoder().decode(secret);
		if (bytes.length < 32) throw new IllegalArgumentException("CHAT_JWT_SECRET_BASE64 requires at least 32 bytes");
		var key = new SecretKeySpec(bytes, "HmacSHA256");
		encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
		decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
	}

	record Token(String accessToken, String tokenType, long expiresIn) {}

	Token issue(int id) {
		if (encoder == null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_UNAVAILABLE", "인증 설정을 확인해 주세요.");
		var now = Instant.now();
		var claims = JwtClaimsSet.builder().id(UUID.randomUUID().toString()).subject(Integer.toString(id))
				.issuedAt(now).expiresAt(now.plusSeconds(ttlSeconds)).build();
		var header = JwsHeader.with(MacAlgorithm.HS256).build();
		return new Token(encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue(), "Bearer", ttlSeconds);
	}

	public int userId(String header) {
		return Integer.parseInt(verify(header).getSubject());
	}

	void revoke(String header) {
		var jwt = verify(header);
		tokenMapper.deleteExpired();
		tokenMapper.revoke(jwt.getId(), jwt.getExpiresAt());
	}

	public Jwt verify(String header) {
		if (decoder == null || header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)
				|| header.substring(7).isBlank()) throw unauthorized();
		try {
			Jwt jwt = decoder.decode(header.substring(7));
			int id = Integer.parseInt(jwt.getSubject());
			if (isUsable(id, jwt.getId(), jwt.getExpiresAt())) return jwt;
		} catch (JwtException | NumberFormatException ignored) {
			// Do not expose token parsing details.
		}
		throw unauthorized();
	}

	// 서명을 검증한 세션도 연결 중 로그아웃하거나 탈퇴할 수 있다.
	public boolean isUsable(int userId, String tokenId, Instant expiresAt) {
		return userId > 0 && tokenId != null && !tokenId.isBlank() && expiresAt != null
				&& Instant.now().isBefore(expiresAt) && tokenMapper.isUsable(userId, tokenId);
	}

	static ApiException unauthorized() {
		return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "다시 로그인해 주세요.");
	}
}
