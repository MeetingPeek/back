package com.junsmins.meetingpeek.chat;

import java.util.UUID;
import java.util.regex.Pattern;

import com.junsmins.meetingpeek.ai.AiClient;
import com.junsmins.meetingpeek.common.ContentModeration;
import com.junsmins.meetingpeek.event.WorkspacePeekRecords;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
class WorkspacePeekWorker {
	static final Pattern MENTION = Pattern.compile("(?<![\\p{L}\\p{N}_])@피크(?![\\p{L}\\p{N}_])");
	private static final Logger logger = LoggerFactory.getLogger(WorkspacePeekWorker.class);

	private final PeekQuestionMapper questions;
	private final WorkspacePeekRecords records;
	private final PeekReplyWriter replies;
	private final AiClient ai;
	private final ObjectMapper json;
	private final SimpMessagingTemplate messaging;

	public void handleNext() {
		String lease = UUID.randomUUID().toString();
		var question = questions.claim(lease);
		if (question == null) return;
		var answer = answer(question);
		var event = replies.finish(question, lease, answer.text(), answer.cards());
		if (event != null) messaging.convertAndSend("/topic/chatroom/" + question.roomId(), event);
	}

	private Answer answer(PeekQuestionMapper.Question question) {
		var empty = json.createArrayNode();
		if (question.userId() == null) return new Answer("", empty);
		String query = MENTION.matcher(question.content()).replaceAll("").strip();
		if (query.isBlank()) return new Answer("어떤 회의가 궁금한가요? 예를 들어 “@피크 지난 회의에서 무엇을 정했어?”라고 물어보세요.", empty);
		try {
			var context = records.load(question.roomId(), question.userId(), query);
			if (context.meetings().isEmpty()) return new Answer("이 워크스페이스에서 볼 수 있는 회의가 없어요.", empty);
			var result = ai.postJson("/internal/ai/workspace-peek", context, JsonNode.class);
			String text = result.path("answer").asString("");
			JsonNode cards = result.path("cards");
			if (text.isBlank() || text.length() > 4000 || !cards.isArray()) {
				throw new IllegalStateException("Invalid workspace Peek response");
			}
			if (ContentModeration.containsBlockedText(text) || ContentModeration.containsBlockedText(cards.toString())) {
				return new Answer("표시할 수 없는 표현이 포함된 답변이에요. 질문을 바꿔 다시 시도해 주세요.", empty);
			}
			return new Answer(text, cards);
		} catch (RuntimeException failure) {
			logger.warn("Workspace Peek could not answer question {} ({})", question.questionId(), failure.getClass().getSimpleName());
			return new Answer("지금은 회의 기록을 확인할 수 없어요. 잠시 뒤 @피크로 다시 물어봐 주세요.", empty);
		}
	}

	private record Answer(String text, JsonNode cards) {}

	@Configuration(proxyBeanMethods = false)
	@EnableScheduling
	@ConditionalOnProperty(name = "meetingpeek.workspace-peek.polling", matchIfMissing = true)
	@RequiredArgsConstructor
	static class Scheduler {
		private final ObjectProvider<WorkspacePeekWorker> worker;

		@Scheduled(fixedDelay = 500, scheduler = "workspacePeekScheduler")
		public void poll() {
			worker.getObject().handleNext();
		}

		@Bean
		ThreadPoolTaskScheduler workspacePeekScheduler() {
			var scheduler = new ThreadPoolTaskScheduler();
			scheduler.setThreadNamePrefix("workspace-peek-");
			return scheduler;
		}
	}
}
