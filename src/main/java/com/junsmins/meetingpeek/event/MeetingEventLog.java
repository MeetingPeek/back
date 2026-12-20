package com.junsmins.meetingpeek.event;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntSupplier;

import com.junsmins.meetingpeek.chat.ChatService;
import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class MeetingEventLog {
	public record Page(List<MeetingEvent> items, long nextAfter, boolean hasMore) {}
	// 소켓 전송은 @TransactionalEventListener(AFTER_COMMIT)에서만 처리한다.
	public record Appended(int meetingId, MeetingEvent event) {}

	private static final Set<String> TYPES = Set.of("MEMO", "TEXT", "RECT", "ELLIPSE", "ARROW", "STROKE");
	private final MeetingEventMapper mapper;
	private final ChatService chat;
	private final ObjectMapper json;
	private final ApplicationEventPublisher publisher;

	MeetingEventLog(MeetingEventMapper mapper, ChatService chat, ObjectMapper json, ApplicationEventPublisher publisher) {
		this.mapper = mapper;
		this.chat = chat;
		this.json = json;
		this.publisher = publisher;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Page history(int meetingId, int userId, long after, Long until, int limit) {
		long end = until == null ? Long.MAX_VALUE : until;
		if (after < 0 || end < after || limit < 1 || limit > 100) {
			throw invalid();
		}
		requireMember(meetingId, userId);
		var rows = mapper.range(meetingId, after, end, limit + 1);
		var items = rows.stream().limit(limit).map(this::event).toList();
		return new Page(items, items.isEmpty() ? after : items.getLast().seq(), rows.size() > limit);
	}

	public void requireMember(int meetingId, int userId) {
		requireWorkspaceMember(mapper.workspace(meetingId), userId);
	}

	public boolean isMember(int meetingId, int userId) {
		Integer roomId = mapper.workspace(meetingId);
		return roomId != null && chat.isMember(roomId, userId);
	}

	// 저장 콜백은 같은 트랜잭션에서 실행하고, 재전송이면 기존 메시지 ID를 돌려준다.
	@Transactional
	public MeetingEvent chat(int meetingId, int userId, IntSupplier saveMessage) {
		lock(meetingId, userId);
		int messageId = saveMessage.getAsInt();
		if (mapper.ownMessage(meetingId, messageId, userId) == null) throw invalid();
		var previous = mapper.previousChat(meetingId, messageId);
		if (previous != null) return event(previous);
		return append(meetingId, userId, "CHAT", null, messageId, null);
	}

	@Transactional
	public MeetingEvent createElement(int meetingId, int userId, IntSupplier insertElement) {
		lock(meetingId, userId);
		int id = insertElement.getAsInt();
		var row = mapper.element(meetingId, id);
		if (row == null || row.deleted() || row.version() != 0) throw invalid();
		return append(meetingId, userId, "ELEMENT_CREATE", id, null, snapshot(row));
	}

	// 변경 전후를 DB에서 읽어 당시 상태를 보존한다. 삭제는 deleted_at을 설정하는 방식이다.
	@Transactional
	public MeetingEvent changeElement(int meetingId, int userId, int elementId, Runnable saveChange) {
		lock(meetingId, userId);
		var before = mapper.element(meetingId, elementId);
		if (before == null) throw notFound();
		if (before.deleted()) {
			throw new ApiException(HttpStatus.CONFLICT, "ERR_ELEMENT_DELETED", "이미 삭제된 요소입니다.");
		}
		saveChange.run();
		var after = mapper.element(meetingId, elementId);
		if (after == null || !before.type().equals(after.type())) throw invalid();
		ObjectNode payload = json.createObjectNode();
		ObjectNode original = snapshot(before);
		payload.set("before", original);
		if (after.deleted()) return append(meetingId, userId, "ELEMENT_DELETE", elementId, null, payload);
		if (after.version() != before.version() + 1) throw invalid();

		var oldData = original.get("data");
		var newData = data(after);
		if (!newData.propertyNames().containsAll(oldData.propertyNames())) throw invalid();
		ObjectNode changes = json.createObjectNode();
		newData.properties().forEach(entry -> {
			if (!entry.getValue().equals(oldData.get(entry.getKey()))) changes.set(entry.getKey(), entry.getValue());
		});
		payload.set("data", changes);
		payload.put("version", after.version());
		return append(meetingId, userId, "ELEMENT_UPDATE", elementId, null, payload);
	}

	private ObjectNode snapshot(MeetingEventMapper.Element row) {
		String type = row.type().toUpperCase(Locale.ROOT);
		if (type.equals("NOTE")) type = "MEMO";
		if (!TYPES.contains(type)) throw invalid();
		ObjectNode result = json.createObjectNode().put("type", type).put("version", row.version());
		result.set("data", data(row));
		return result;
	}

	private ObjectNode data(MeetingEventMapper.Element row) {
		if (json.readTree(row.data()) instanceof ObjectNode data) return data;
		throw invalid();
	}

	private MeetingEvent append(int meetingId, int userId, String type, Integer el, Integer messageId, ObjectNode payload) {
		long seq = mapper.append(meetingId, userId, type, el, messageId, payload == null ? null : payload.toString());
		// 실시간 전달과 재조회가 같은 JSON과 DB 시각을 사용한다.
		var result = event(mapper.range(meetingId, seq - 1, seq, 1).getFirst());
		publisher.publishEvent(new Appended(meetingId, result));
		return result;
	}

	private MeetingEvent event(MeetingEventMapper.Row row) {
		return new MeetingEvent(row.seq(), row.type(), row.who(), row.el(),
				row.payload() == null ? null : json.readTree(row.payload()), row.at());
	}

	private void lock(int meetingId, int userId) {
		requireWorkspaceMember(mapper.lockWorkspace(meetingId), userId);
		if (mapper.lockMeeting(meetingId) == null) throw notFound();
	}

	private void requireWorkspaceMember(Integer roomId, int userId) {
		if (roomId == null) throw notFound();
		if (!chat.isMember(roomId, userId)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "접근 권한이 없습니다.");
		}
	}

	private ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "대상을 찾을 수 없습니다.");
	}

	private ApiException invalid() {
		return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "요청 값이 올바르지 않습니다.");
	}
}
