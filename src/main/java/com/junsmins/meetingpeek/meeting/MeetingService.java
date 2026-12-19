package com.junsmins.meetingpeek.meeting;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.junsmins.meetingpeek.chat.ChatRoomMapper;
import com.junsmins.meetingpeek.chat.ChatService;
import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MeetingService {

	private final MeetingMapper meetings;
	private final ChatRoomMapper rooms;
	private final ChatService chat;

	public MeetingService(MeetingMapper meetings, ChatRoomMapper rooms, ChatService chat) {
		this.meetings = meetings;
		this.rooms = rooms;
		this.chat = chat;
	}

	@Transactional
	public CreatedMeeting create(int roomId, int userId, String title) {
		lockWorkspace(roomId);
		requireWorkspaceMember(roomId, userId);

		int meetingId = meetings.insert(roomId, title.strip(), userId);
		meetings.insertChat(meetingId);
		// 캔버스는 회의의 요소로 구성된다. 생성 직후에는 요소와 이벤트가 없다.
		return new CreatedMeeting(meetings.find(roomId, meetingId), new InitialCanvas(List.of(), 0));
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public List<Meeting> list(int roomId, int userId) {
		requireWorkspaceMember(roomId, userId);
		return meetings.list(roomId);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Meeting detail(int roomId, int meetingId, int userId) {
		requireWorkspaceMember(roomId, userId);
		Meeting meeting = meetings.find(roomId, meetingId);
		if (meeting == null) {
			throw meetingNotFound();
		}
		return meeting;
	}

	@Transactional
	public Meeting rename(int roomId, int meetingId, int userId, String title) {
		lockWorkspace(roomId);
		requireWorkspaceOwner(roomId, userId);
		if (meetings.updateTitle(roomId, meetingId, title.strip()) == 0) {
			throw meetingNotFound();
		}
		return meetings.find(roomId, meetingId);
	}

	@Transactional
	public void delete(int roomId, int meetingId, int userId) {
		lockWorkspace(roomId);
		requireWorkspaceOwner(roomId, userId);
		if (meetings.deleteWithRecords(roomId, meetingId) == 0) {
			throw meetingNotFound();
		}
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

	private void requireWorkspaceOwner(int roomId, int userId) {
		if (requireWorkspaceMember(roomId, userId) != userId) {
			throw new ApiException(HttpStatus.FORBIDDEN, "MEETING_NOT_OWNER", "워크스페이스 방장만 변경할 수 있습니다.");
		}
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
