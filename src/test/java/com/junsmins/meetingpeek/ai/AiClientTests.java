package com.junsmins.meetingpeek.ai;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.junsmins.meetingpeek.common.error.GlobalExceptionHandler;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AiClientTests {
	private final AiClientConfig config = new AiClientConfig();
	private final CountDownLatch releaseStream = new CountDownLatch(1);
	private HttpServer upstream;
	private MockMvc mvc;
	private SimpleAsyncTaskExecutor executor;

	@BeforeEach
	void startServer() throws IOException {
		upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		upstream.start();
		executor = config.aiStreamExecutor();
		var timeout = Duration.ofSeconds(1);
		var restClient = config.aiRestClient("http://127.0.0.1:" + upstream.getAddress().getPort(),
				"shared-token", timeout, timeout);
		mvc = MockMvcBuilders.standaloneSetup(new TestController(new AiClient(restClient, executor, timeout)))
				.setControllerAdvice(new GlobalExceptionHandler())
				.build();
	}

	@AfterEach
	void stopServer() {
		releaseStream.countDown();
		upstream.stop(0);
		executor.close();
	}

	@Test
	void postsJsonWithTheInternalToken() throws Exception {
		upstream.createContext("/json", exchange -> {
			try (exchange) {
				String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
				boolean valid = exchange.getRequestMethod().equals("POST")
						&& "shared-token".equals(exchange.getRequestHeaders().getFirst("X-Internal-Token"))
						&& request.equals("{\"text\":\"회의\"}");
				send(exchange, valid ? 200 : 400, "application/json", "{\"text\":\"회의\"}");
			}
		});

		mvc.perform(post("/test/json"))
				.andExpect(status().isOk())
				.andExpect(content().json("{\"text\":\"회의\"}"));
	}

	@Test
	void returnsCommonJsonErrorsForUpstreamFailureAndTimeout() throws Exception {
		upstream.createContext("/json", exchange -> {
			try (exchange) {
				send(exchange, 504, "application/json", "{\"detail\":\"upstream error\"}");
			}
		});
		mvc.perform(post("/test/json"))
				.andExpect(status().isGatewayTimeout())
				.andExpect(jsonPath("$.code").value("GATEWAY_TIMEOUT"));

		upstream.stop(0);
		mvc.perform(post("/test/json"))
				.andExpect(status().isBadGateway())
				.andExpect(jsonPath("$.code").value("BAD_GATEWAY"));
	}

	@Test
	void relaysSseFramesWithoutAddingExtraDataPrefixes() throws Exception {
		String frames = ": keepalive\n\nid: 17\nevent: item\ndata: {\ndata: \"summary\":\"회의\"}\n\n"
				+ "event: done\ndata: {\"untilSeq\":17}\n\n";
		upstream.createContext("/stream", exchange -> {
			try (exchange) {
				send(exchange, 200, "text/event-stream", frames);
			}
		});
		var ongoing = mvc.perform(post("/test/stream")).andExpect(request().asyncStarted()).andReturn();

		mvc.perform(asyncDispatch(ongoing))
				.andExpect(status().isOk())
				.andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
				.andExpect(content().bytes(frames.getBytes(StandardCharsets.UTF_8)));
	}

	@Test
	void returnsJsonWhenTheUpstreamRejectsTheStreamBeforeAnyEvent() throws Exception {
		upstream.createContext("/stream", exchange -> {
			try (exchange) {
				send(exchange, 503, "application/json", "{\"detail\":\"unavailable\"}");
			}
		});
		var ongoing = mvc.perform(post("/test/stream")).andExpect(request().asyncStarted()).andReturn();

		mvc.perform(asyncDispatch(ongoing))
				.andExpect(status().isBadGateway())
				.andExpect(content().contentType(MediaType.APPLICATION_JSON))
				.andExpect(jsonPath("$.code").value("BAD_GATEWAY"));
	}

	@Test
	void sendsAnSseErrorWhenTheUpstreamStallsAfterTheFirstEvent() throws Exception {
		upstream.createContext("/stream", exchange -> {
			try (exchange) {
				exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
				exchange.sendResponseHeaders(200, 0);
				exchange.getResponseBody().write("event: item\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8));
				exchange.getResponseBody().flush();
				releaseStream.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		});
		var ongoing = mvc.perform(post("/test/stream")).andExpect(request().asyncStarted()).andReturn();
		var response = mvc.perform(asyncDispatch(ongoing)).andExpect(status().isOk()).andReturn().getResponse();

		assertThat(response.getContentAsString(StandardCharsets.UTF_8))
				.startsWith("event: item\ndata: {}\n\n")
				.contains("event:error\ndata:{\"code\":\"AI_TIMEOUT\",\"message\":");
	}

	private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", contentType);
		exchange.sendResponseHeaders(status, bytes.length);
		exchange.getResponseBody().write(bytes);
	}

	@RestController
	static class TestController {
		private final AiClient client;

		TestController(AiClient client) {
			this.client = client;
		}

		@PostMapping("/test/json")
		JsonResult json() {
			return client.postJson("/json", Map.of("text", "회의"), JsonResult.class);
		}

		@PostMapping("/test/stream")
		SseEmitter stream() {
			return client.stream("/stream", Map.of("text", "회의"));
		}
	}

	record JsonResult(String text) {}
}
