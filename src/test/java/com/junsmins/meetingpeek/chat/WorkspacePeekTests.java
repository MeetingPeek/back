package com.junsmins.meetingpeek.chat;

import java.util.UUID;

import com.junsmins.meetingpeek.ai.AiClient;
import com.junsmins.meetingpeek.event.WorkspacePeekRecords;
import com.junsmins.meetingpeek.meeting.MeetingService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "meetingpeek.workspace-peek.polling=false")
@Transactional
class WorkspacePeekTests {
	@Autowired ChatRoomService rooms;
	@Autowired ChatService chats;
	@Autowired DirectChatService direct;
	@Autowired MeetingService meetings;
	@Autowired MeetingChatService meetingChat;
	@Autowired WorkspacePeekWorker worker;
	@Autowired JdbcTemplate db;
	@Autowired ObjectMapper json;
	@MockitoBean AiClient ai;

	private int user() {
		return db.queryForObject("INSERT INTO users(nickname,google_sub,status) VALUES ('참여자',?,'ACTIVE') RETURNING user_id",
				Integer.class, UUID.randomUUID().toString());
	}

	@Test
	void workspaceQuestionUsesOnlyItsRoomAndStoresOneReply() {
		int user = user();
		int room = rooms.create(user, "공용").chatroomId();
		int otherRoom = rooms.create(user, "다른 워크스페이스").chatroomId();
		int meeting = meetings.create(room, user, "배포 검토").meeting().meetingId();
		meetings.create(otherRoom, user, "다른 워크스페이스 회의");
		meetingChat.send(meeting, user, new ChatSendRequest("배포는 화요일로 확정했습니다.", "evidence"));
		var request = new ChatSendRequest("@피크 배포에 대해 알려줘", "question");
		assertThat(chats.send(room, user, request).created()).isTrue();
		assertThat(chats.send(room, user, request).created()).isFalse();
		assertThat(chats.send(room, user, new ChatSendRequest("example@피크은 계정 예시", "normal")).created()).isTrue();

		when(ai.postJson(eq("/internal/ai/workspace-peek"), any(), eq(JsonNode.class)))
				.thenReturn(json.readTree("{\"answer\":\"배포는 화요일입니다.\",\"cards\":[]}"));
		worker.handleNext();
		worker.handleNext();

		var captor = ArgumentCaptor.forClass(WorkspacePeekRecords.Context.class);
		verify(ai).postJson(eq("/internal/ai/workspace-peek"), captor.capture(), eq(JsonNode.class));
		assertThat(captor.getValue().question()).isEqualTo("배포에 대해 알려줘");
		assertThat(captor.getValue().meetings()).extracting(WorkspacePeekRecords.Candidate::meetingId)
				.containsExactly(meeting);
		assertThat(captor.getValue().meetings().getFirst().events().getFirst().payload().path("content").asString())
				.contains("화요일");
		var history = chats.history(room, user, null, 10).messages();
		assertThat(history).hasSize(3);
		assertThat(history.getFirst().who()).isNull();
		assertThat(history.getFirst().payload().peekCards().isArray()).isTrue();
		assertThat(history.getFirst().payload().content()).isEqualTo("배포는 화요일입니다.");
		assertThat(history.get(1).payload().peekCards()).isNull();
	}

	@Test
	void directChatAndMeetingChatDoNotQueuePeek() {
		int user = user();
		int friend = user();
		db.update("INSERT INTO friend(requester_user_id, receiver_user_id, status) VALUES (?, ?, 'ACCEPTED')", user, friend);
		int directRoom = direct.open(user, friend).chatroomId();
		int room = rooms.create(user, "공용").chatroomId();
		int meeting = meetings.create(room, user, "회의").meeting().meetingId();
		chats.send(directRoom, user, new ChatSendRequest("@피크 개인 채팅", "private"));
		meetingChat.send(meeting, user, new ChatSendRequest("@피크 회의 채팅", "meeting"));
		worker.handleNext();
		verifyNoInteractions(ai);
		assertThat(chats.history(directRoom, user, null, 10).messages()).hasSize(1);
	}
}
