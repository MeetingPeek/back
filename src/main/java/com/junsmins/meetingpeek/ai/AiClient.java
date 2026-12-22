package com.junsmins.meetingpeek.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.FutureTask;

import com.junsmins.meetingpeek.common.error.ApiErrorResponse;
import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
public class AiClient {
	private final RestClient client;
	private final AsyncTaskExecutor streams;
	private final Duration responseTimeout;

	AiClient(@Qualifier("aiRestClient") RestClient client,
			@Qualifier("aiStreamExecutor") AsyncTaskExecutor streams,
			@Value("${meetingpeek.ai.response-timeout}") Duration responseTimeout) {
		this.client = client;
		this.streams = streams;
		this.responseTimeout = responseTimeout;
	}

	public <T> T postJson(String path, Object body, Class<T> responseType) {
		var request = post(path, body).accept(MediaType.APPLICATION_JSON);
		long started = System.nanoTime();
		try {
			return request.retrieve()
					.onStatus(status -> !status.is2xxSuccessful(), (req, res) -> requireSuccess(res.getStatusCode()))
					.requiredBody(responseType);
		} catch (InvalidMediaTypeException failure) {
			throw unavailable();
		} catch (RestClientException failure) {
			throw translate(failure, started);
		}
	}

	public SseEmitter stream(String path, Object body) {
		var request = post(path, body).accept(MediaType.TEXT_EVENT_STREAM);
		// The HTTP deadline expires first so the relay can report a timeout to the client.
		var emitter = new SseEmitter(responseTimeout.plusSeconds(5).toMillis());
		var relay = new EventRelay(emitter);
		var task = new FutureTask<Void>(() -> {
			relay(request, relay);
			return null;
		});
		emitter.onCompletion(() -> task.cancel(true));
		emitter.onError(error -> task.cancel(true));
		emitter.onTimeout(() -> {
			task.cancel(true);
			emitter.completeWithError(timeout());
		});
		try {
			streams.execute(task);
		} catch (TaskRejectedException failure) {
			throw unavailable();
		}
		return emitter;
	}

	private RestClient.RequestHeadersSpec<?> post(String path, Object body) {
		var uri = URI.create(path);
		if (!path.startsWith("/") || path.startsWith("//") || uri.getFragment() != null) {
			throw new IllegalArgumentException("AI route must be a server-relative path");
		}
		return client.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(body);
	}

	private void relay(RestClient.RequestHeadersSpec<?> request, EventRelay relay) {
		long started = System.nanoTime();
		try {
			request.exchange((req, response) -> {
				requireSuccess(response.getStatusCode());
				var contentType = response.getHeaders().getContentType();
				if (contentType == null || !MediaType.TEXT_EVENT_STREAM.isCompatibleWith(contentType)) {
					throw unavailable();
				}
				relay.forward(response.getBody());
				return null;
			});
		} catch (ApiException failure) {
			relay.fail(failure);
		} catch (InvalidMediaTypeException failure) {
			relay.fail(unavailable());
		} catch (RestClientException failure) {
			relay.fail(translate(failure, started));
		}
	}

	private static void requireSuccess(HttpStatusCode status) {
		if (!status.is2xxSuccessful()) {
			throw status.value() == 504 ? timeout() : unavailable();
		}
	}

	private ApiException translate(RestClientException failure, long started) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof HttpTimeoutException) {
				return timeout();
			}
		}
		// On a body timeout the JDK request factory closes the input stream.
		return System.nanoTime() - started >= responseTimeout.toNanos() ? timeout() : unavailable();
	}

	private static ApiException timeout() {
		return new ApiException(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "AI 응답 시간이 초과되었습니다.");
	}

	private static ApiException unavailable() {
		return new ApiException(HttpStatus.BAD_GATEWAY, "AI_UNAVAILABLE", "AI 서비스를 사용할 수 없습니다.");
	}

	private static class EventRelay {
		private final SseEmitter emitter;
		private boolean sent;

		EventRelay(SseEmitter emitter) {
			this.emitter = emitter;
		}

		void forward(InputStream input) throws IOException {
			var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
			var frame = new StringBuilder();
			String line;
			while (!Thread.currentThread().isInterrupted() && (line = reader.readLine()) != null) {
				frame.append(line).append('\n');
				if (line.isEmpty()) {
					// The frame already contains SSE fields and separators.
					var data = new DataWithMediaType(frame.toString().getBytes(StandardCharsets.UTF_8),
							MediaType.TEXT_EVENT_STREAM);
					try {
						emitter.send(Set.of(data));
					} catch (IOException | IllegalStateException disconnected) {
						return;
					}
					sent = true;
					frame.setLength(0);
				}
			}
			if (!sent || !frame.isEmpty()) {
				throw new IOException("Incomplete AI event stream");
			}
			emitter.complete();
		}

		void fail(ApiException failure) {
			if (Thread.currentThread().isInterrupted()) {
				return;
			}
			if (!sent) {
				emitter.completeWithError(failure);
				return;
			}
			try {
				var error = new ApiErrorResponse(failure.getCode(), failure.getMessage());
				emitter.send(SseEmitter.event().name("error").data(error, MediaType.APPLICATION_JSON));
				emitter.complete();
			} catch (IOException | IllegalStateException disconnected) {
				// The servlet container completes a disconnected response.
			}
		}
	}
}
