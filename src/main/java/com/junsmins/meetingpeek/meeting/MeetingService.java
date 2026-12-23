package com.junsmins.meetingpeek.meeting;

import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.junsmins.meetingpeek.chat.ChatRoomMapper;
import com.junsmins.meetingpeek.chat.ChatService;
import com.junsmins.meetingpeek.chat.WorkspaceActivityService;
import com.junsmins.meetingpeek.common.ContentModeration;
import com.junsmins.meetingpeek.common.error.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class MeetingService {

	private final MeetingMapper meetings;
	private final ChatRoomMapper rooms;
	private final ChatService chat;
	private final ApplicationEventPublisher events;
	private final WorkspaceActivityService activity;

	public record Deleted(int roomId, int meetingId) {}

	@Transactional
	public CreatedMeeting create(int roomId, int userId, String title) {
		lockWorkspace(roomId);
		requireWorkspaceMember(roomId, userId);

		ContentModeration.requireAllowedText(title);
		int meetingId = meetings.insert(roomId, title.strip(), userId);
		meetings.insertChat(meetingId);
		activity.changed(roomId, userId);
		// 캔버스는 회의의 요소로 구성된다. 생성 직후에는 요소와 이벤트가 없다.
		return new CreatedMeeting(meetings.find(roomId, meetingId, userId), new InitialCanvas(List.of(), 0));
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public List<Meeting> list(int roomId, int userId) {
		requireWorkspaceMember(roomId, userId);
		return meetings.list(roomId, userId);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Meeting detail(int roomId, int meetingId, int userId) {
		requireWorkspaceMember(roomId, userId);
		return requireMeeting(roomId, meetingId, userId);
	}

	@Transactional
	public Meeting rename(int roomId, int meetingId, int userId, String title) {
		lockWorkspace(roomId);
		Meeting current = requireCanManageMeeting(roomId, meetingId, userId);
		String normalizedTitle = title.strip();
		if (normalizedTitle.equals(current.title())) return current;
		ContentModeration.requireAllowedText(normalizedTitle);
		if (meetings.updateTitle(roomId, meetingId, normalizedTitle) == 0) {
			throw meetingNotFound();
		}
		activity.changed(roomId, userId);
		return meetings.find(roomId, meetingId, userId);
	}

	@Transactional
	public void saveMinutes(int roomId, int meetingId, int userId, String minutes) {
		lockWorkspace(roomId);
		requireWorkspaceMember(roomId, userId);
		String normalizedMinutes = minutes.strip();
		if (normalizedMinutes.equals(requireMeeting(roomId, meetingId, userId).minutes())) return;
		ContentModeration.requireAllowedText(normalizedMinutes);
		if (meetings.saveMinutes(roomId, meetingId, normalizedMinutes) == 0) {
			throw meetingNotFound();
		}
		activity.changed(roomId, userId);
	}

	@Transactional
	public void delete(int roomId, int meetingId, int userId) {
		lockWorkspace(roomId);
		requireCanManageMeeting(roomId, meetingId, userId);
		if (meetings.deleteWithRecords(roomId, meetingId) == 0) {
			throw meetingNotFound();
		}
		activity.changed(roomId, userId);
		events.publishEvent(new Deleted(roomId, meetingId));
	}

	private void lockWorkspace(int roomId) {
		// 방 삭제, 방장 위임, 멤버 변경과 동일한 워크스페이스 행을 잠근다.
		if (rooms.lockWorkspace(roomId) == null) {
			throw workspaceNotFound();
		}
	}

	private int requireWorkspaceMember(int roomId, int userId) {
		Integer ownerId = rooms.findWorkspaceOwner(roomId);
		if (ownerId == null) {
			throw workspaceNotFound();
		}
		if (!chat.isMember(roomId, userId)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "WORKSPACE_ACCESS_DENIED", "워크스페이스 멤버만 접근할 수 있습니다.");
		}
		return ownerId;
	}

	private Meeting requireCanManageMeeting(int roomId, int meetingId, int userId) {
		int ownerId = requireWorkspaceMember(roomId, userId);
		Meeting meeting = requireMeeting(roomId, meetingId, userId);
		if (ownerId != userId && !Objects.equals(meeting.creatorId(), userId)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "MEETING_NOT_OWNER", "워크스페이스 방장 또는 회의 작성자만 변경할 수 있습니다.");
		}
		return meeting;
	}

	private Meeting requireMeeting(int roomId, int meetingId, int userId) {
		Meeting meeting = meetings.find(roomId, meetingId, userId);
		if (meeting == null) {
			throw meetingNotFound();
		}
		return meeting;
	}

	private ApiException workspaceNotFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "워크스페이스를 찾을 수 없습니다.");
	}

	private ApiException meetingNotFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "MEETING_NOT_FOUND", "회의를 찾을 수 없습니다.");
	}

	public record CreatedMeeting(@JsonUnwrapped Meeting meeting, InitialCanvas canvas) {
	}

	public record InitialCanvas(List<?> elements, long seq) {
	}
}
