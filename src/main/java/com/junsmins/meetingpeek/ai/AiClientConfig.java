package com.junsmins.meetingpeek.ai;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
class AiClientConfig {
	@Bean(defaultCandidate = false)
	RestClient aiRestClient(@Value("${meetingpeek.ai.server-url}") String serverUrl,
			@Value("${meetingpeek.ai.internal-token}") String internalToken,
			@Value("${meetingpeek.ai.connect-timeout}") Duration connectTimeout,
			@Value("${meetingpeek.ai.response-timeout}") Duration responseTimeout) {
		Assert.isTrue(responseTimeout.toMillis() > 0, "AI response timeout must be at least 1 ms");
		var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
				.connectTimeout(connectTimeout)
				.followRedirects(HttpClient.Redirect.NEVER)
				.build());
		factory.setReadTimeout(responseTimeout);

		var builder = RestClient.builder().baseUrl(serverUrl).requestFactory(factory);
		if (!internalToken.isBlank()) {
			builder.defaultHeader("X-Internal-Token", internalToken.strip());
		}
		return builder.build();
	}

	@Bean(defaultCandidate = false)
	SimpleAsyncTaskExecutor aiStreamExecutor() {
		var executor = new SimpleAsyncTaskExecutor("ai-stream-");
		executor.setVirtualThreads(true);
		executor.setConcurrencyLimit(32);
		executor.setRejectTasksWhenLimitReached(true);
		executor.setTaskTerminationTimeout(1000);
		executor.setCancelRemainingTasksOnClose(true);
		return executor;
	}
}
