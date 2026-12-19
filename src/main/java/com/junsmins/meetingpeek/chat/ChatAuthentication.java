package com.junsmins.meetingpeek.chat;

import java.security.Principal;
import java.time.Instant;

import com.junsmins.meetingpeek.auth.AccessTokens;
import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

@Component
public class ChatAuthentication {

	private final AccessTokens tokens;

	public ChatAuthentication(AccessTokens tokens) {
		this.tokens = tokens;
	}

	public ChatUser authenticate(String authorization) {
		try {
			Jwt jwt = tokens.verify(authorization);
			return new ChatUser(Integer.parseInt(jwt.getSubject()), jwt.getId(), jwt.getExpiresAt());
		} catch (ApiException exception) {
			if (exception.getStatus() == HttpStatus.UNAUTHORIZED) throw unauthorized();
			throw exception;
		}
	}

	public ChatUser requireUser(Principal principal) {
		if (principal instanceof ChatUser user && isUsable(user)) return user;
		throw unauthorized();
	}

	boolean isUsable(ChatUser user) {
		return user != null && tokens.isUsable(user.userId(), user.tokenId(), user.expiresAt());
	}

	private ApiException unauthorized() {
		return new ApiException(HttpStatus.UNAUTHORIZED, "CHAT_UNAUTHORIZED", "유효한 로그인 토큰이 필요합니다.");
	}

	public record ChatUser(int userId, String tokenId, Instant expiresAt) implements Principal {
		@Override
		public String getName() {
			return Integer.toString(userId);
		}
	}
}
