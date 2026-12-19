package com.junsmins.meetingpeek.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class GoogleIdentity {
	private final String clientId;
	private final String secret;
	private final String callback;
	private final RestClient client;

	GoogleIdentity(@Value("${GOOGLE_CLIENT_ID:}") String clientId,
			@Value("${GOOGLE_CLIENT_SECRET:}") String secret,
			@Value("${GOOGLE_REDIRECT_URI:http://localhost:8080/api/user/login/google/callback}") String callback) {
		this.clientId = clientId;
		this.secret = secret;
		this.callback = callback;
		var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
		factory.setReadTimeout(Duration.ofSeconds(8));
		client = RestClient.builder().requestFactory(factory).build();
	}

	URI start(String state) {
		if (clientId.isBlank() || secret.isBlank()) throw unavailable();
		return UriComponentsBuilder.fromUriString("https://accounts.google.com/o/oauth2/v2/auth")
				.queryParam("client_id", clientId).queryParam("redirect_uri", callback)
				.queryParam("response_type", "code").queryParam("scope", "openid email")
				.queryParam("state", state).build().encode().toUri();
	}

	record Grant(@JsonProperty("access_token") String accessToken) {}
	record Identity(String sub, String email, @JsonProperty("email_verified") boolean verified) {}

	Identity exchange(String code) {
		var form = new LinkedMultiValueMap<String, String>();
		form.add("code", code);
		form.add("client_id", clientId);
		form.add("client_secret", secret);
		form.add("redirect_uri", callback);
		form.add("grant_type", "authorization_code");
		try {
			var grant = client.post().uri("https://oauth2.googleapis.com/token").body(form)
					.retrieve().body(Grant.class);
			if (grant == null || !StringUtils.hasText(grant.accessToken())) throw unavailable();
			var identity = client.get().uri("https://openidconnect.googleapis.com/v1/userinfo")
					.headers(h -> h.setBearerAuth(grant.accessToken())).retrieve().body(Identity.class);
			if (identity == null || !identity.verified() || !StringUtils.hasText(identity.sub())
					|| !StringUtils.hasText(identity.email())) throw unavailable();
			return identity;
		} catch (RestClientException failure) {
			throw unavailable();
		}
	}

	static ApiException unavailable() {
		return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "GOOGLE_AUTH_UNAVAILABLE", "구글 인증을 사용할 수 없습니다.");
	}
}
