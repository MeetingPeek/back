package com.junsmins.meetingpeek.chat;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
@RequiredArgsConstructor
class PeekReplyWriter {
	private final ChatMapper chats;
	private final PeekQuestionMapper questions;

	@Transactional
	public ChatEvent finish(PeekQuestionMapper.Question question, String lease, String text, JsonNode cards) {
		Integer workspace = question.userId() == null ? null : chats.lockRoomForSend(question.roomId(), question.userId());
		if (questions.finish(question.questionId(), lease) != 1 || workspace == null
				|| !chats.isMember(workspace, question.userId())) return null;
		return ChatEvent.peek(questions.answer(workspace, text, cards.toString()), cards);
	}
}
