package com.junsmins.meetingpeek.chat;

import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
@RequiredArgsConstructor
class PeekReplyWriter {
	private final ChatMapper chats;
	private final PeekQuestionMapper questions;
	private final ChatRoomMapper rooms;
	private final ApplicationEventPublisher events;
	private final WorkspaceActivityService activity;

	@Transactional
	public ChatEvent finish(PeekQuestionMapper.Question question, String lease, String text, JsonNode cards) {
		Integer workspace = question.userId() == null ? null : chats.lockRoomForSend(question.roomId(), question.userId());
		if (questions.finish(question.questionId(), lease) != 1 || workspace == null
				|| !chats.isMember(workspace, question.userId())) return null;
		var message = questions.answer(workspace, text, cards.toString());
		activity.changed(workspace, null);
		events.publishEvent(new ChatRoomNotifications.WorkspaceDelivery(workspace, message.messageId(),
				rooms.listMembers(workspace).stream().map(ChatRoom.Member::userId).toList()));
		return ChatEvent.peek(message, cards);
	}
}
