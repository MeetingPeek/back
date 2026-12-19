package com.junsmins.meetingpeek.auth;

import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.sql.Timestamp;
import org.springframework.jdbc.core.simple.JdbcClient;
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
	private final JdbcClient db;
	private static final long TTL = 900;
	private final JwtEncoder encoder;
	private final JwtDecoder decoder;

	AccessTokens(@Value("${CHAT_JWT_SECRET_BASE64:}") String secret, JdbcClient db) {
		this.db = db;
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
				.issuedAt(now).expiresAt(now.plusSeconds(TTL)).build();
		var header = JwsHeader.with(MacAlgorithm.HS256).build();
		return new Token(encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue(), "Bearer", TTL);
	}

	public int userId(String header) {
		return Integer.parseInt(verify(header).getSubject());
	}

	void revoke(String header) {
		var jwt = verify(header);
		db.sql("DELETE FROM revoked_access_token WHERE expires_at <= now()").update();
		db.sql("INSERT INTO revoked_access_token VALUES (?, ?) ON CONFLICT DO NOTHING")
				.params(jwt.getId(), Timestamp.from(jwt.getExpiresAt())).update();
	}

	public Jwt verify(String header) {
		if (decoder == null || header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)
				|| header.substring(7).isBlank()) throw unauthorized();
		try {
			Jwt jwt = decoder.decode(header.substring(7));
			int id = Integer.parseInt(jwt.getSubject());
			if (id > 0 && jwt.getId() != null && jwt.getExpiresAt() != null && Instant.now().isBefore(jwt.getExpiresAt())
					&& db.sql("""
						SELECT EXISTS (SELECT 1 FROM users WHERE user_id=? AND status='ACTIVE'
						AND NOT EXISTS (SELECT 1 FROM revoked_access_token WHERE token_id=?))
						""").params(id, jwt.getId()).query(Boolean.class).single()) return jwt;
		} catch (JwtException | NumberFormatException ignored) {
			// Do not expose token parsing details.
		}
		throw unauthorized();
	}

	static ApiException unauthorized() {
		return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "다시 로그인해 주세요.");
	}
}
