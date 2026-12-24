package com.junsmins.meetingpeek.event;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntSupplier;

import com.junsmins.meetingpeek.chat.ChatService;
import com.junsmins.meetingpeek.chat.WorkspaceActivityService;
import com.junsmins.meetingpeek.common.error.ApiException;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class MeetingEventLog {
	public record Page(List<MeetingEvent> items, long nextAfter, boolean hasMore) {}
	// 소켓 전송은 @TransactionalEventListener(AFTER_COMMIT)에서만 처리한다.
	public record Appended(int meetingId, MeetingEvent event) {}
	public record Operation(String id, String body) {}
	public record RestoredFrom(Integer elementId, Long seq) {}

	private static final Set<String> TYPES = Set.of("MEMO", "TEXT", "TABLE", "RECT", "ELLIPSE", "DIAMOND", "ARROW", "STROKE");
	private final MeetingEventMapper mapper;
	private final ChatService chat;
	private final ObjectMapper json;
	private final ApplicationEventPublisher publisher;
	private final WorkspaceActivityService activity;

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

	// 저장 콜백은 같은 트랜잭션에서 실행하고, 재전송이면 기존 메시지 ID를 돌려준다.
	@Transactional
	public MeetingEvent chat(int meetingId, int userId, IntSupplier saveMessage) {
		int roomId = lock(meetingId, userId);
		int messageId = saveMessage.getAsInt();
		if (mapper.ownMessage(meetingId, messageId, userId) == null) throw invalid();
		var previous = mapper.previousChat(meetingId, messageId);
		if (previous != null) return event(previous);
		var saved = append(meetingId, userId, "CHAT", null, messageId, null, null);
		activity.changed(roomId, userId);
		return saved;
	}

	@Transactional
	public MeetingEvent createElement(int meetingId, int userId, IntSupplier insertElement) {
		return writeElement(meetingId, userId, null, null, null, insertElement);
	}

	// 회의 잠금 뒤 중복을 먼저 판별해야 삭제 재시도도 원래 성공 응답을 받는다.
	@Transactional
	public MeetingEvent writeElement(int meetingId, int userId, Operation op, Integer elementId,
			RestoredFrom restoredFrom, IntSupplier save) {
		int roomId = lock(meetingId, userId);
		if (op != null) {
			Long seq = mapper.previousOperation(meetingId, userId, op);
			if (seq != null) {
				if (seq < 0) throw new ApiException(HttpStatus.CONFLICT, "ERR_OPERATION_REUSED", "다른 작업에 사용한 ID입니다.");
				return event(mapper.range(meetingId, seq - 1, seq, 1).getFirst());
			}
		}
		var saved = elementId == null ? create(meetingId, userId, save, op, restoredFrom)
				: change(meetingId, userId, elementId, save::getAsInt, op);
		activity.changed(roomId, userId);
		return saved;
	}

	private MeetingEvent create(int meetingId, int userId, IntSupplier save, Operation op, RestoredFrom from) {
		var source = from == null ? null : sourceEvent(meetingId, from);
		int id = save.getAsInt();
		var row = mapper.element(meetingId, id);
		if (row == null || row.deleted() || row.version() != 0) throw invalid();
		var payload = snapshot(row);
		if (source != null) {
			if (!elementType(source.type()).equals(elementType(row.type()))) throw invalid();
			payload.putObject("restoredFrom").put("elementId", from.elementId()).put("seq", source.seq());
		}
		return append(meetingId, userId, "ELEMENT_CREATE", id, null, payload, op);
	}

	private MeetingEventMapper.SourceEvent sourceEvent(int meetingId, RestoredFrom from) {
		long until = from.seq() == null ? Long.MAX_VALUE : from.seq();
		if (from.elementId() == null || from.elementId() < 1 || until < 1) throw invalid();
		var source = mapper.sourceEvent(meetingId, from.elementId(), until);
		if (source == null) throw invalid();
		return source;
	}

	// 변경 전후를 DB에서 읽어 당시 상태를 보존한다. 삭제는 deleted_at을 설정하는 방식이다.
	@Transactional
	public MeetingEvent changeElement(int meetingId, int userId, int elementId, Runnable saveChange) {
		lock(meetingId, userId);
		return change(meetingId, userId, elementId, saveChange, null);
	}

	private MeetingEvent change(int meetingId, int userId, int elementId, Runnable saveChange, Operation op) {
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
		if (after.deleted()) return append(meetingId, userId, "ELEMENT_DELETE", elementId, null, payload, op);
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
		return append(meetingId, userId, "ELEMENT_UPDATE", elementId, null, payload, op);
	}

	private String elementType(String raw) {
		String type = raw.toUpperCase(Locale.ROOT);
		if (type.equals("NOTE")) type = "MEMO";
		if (!TYPES.contains(type)) throw invalid();
		return type;
	}

	private ObjectNode snapshot(MeetingEventMapper.Element row) {
		String type = elementType(row.type());
		ObjectNode result = json.createObjectNode().put("type", type).put("version", row.version());
		result.set("data", data(row));
		return result;
	}

	private ObjectNode data(MeetingEventMapper.Element row) {
		if (json.readTree(row.data()) instanceof ObjectNode data) return data;
		throw invalid();
	}

	private MeetingEvent append(int meetingId, int userId, String type, Integer el, Integer messageId,
			ObjectNode payload, Operation op) {
		if (op != null) payload.put("clientOperationId", op.id());
		long seq = mapper.append(meetingId, userId, type, el, messageId, payload == null ? null : payload.toString(), op);
		// 실시간 전달과 재조회가 같은 JSON과 DB 시각을 사용한다.
		var result = event(mapper.range(meetingId, seq - 1, seq, 1).getFirst());
		publisher.publishEvent(new Appended(meetingId, result));
		return result;
	}

	MeetingEvent event(MeetingEventMapper.Row row) {
		return new MeetingEvent(row.seq(), row.type(), row.who(), row.el(),
				row.payload() == null ? null : json.readTree(row.payload()), row.at());
	}

	public boolean isMember(int meetingId, int userId) {
		return mapper.activeMember(meetingId, userId);
	}

	private int lock(int meetingId, int userId) {
		Integer roomId = mapper.lockWorkspace(meetingId);
		requireWorkspaceMember(roomId, userId);
		if (mapper.lockMeeting(meetingId) == null) throw notFound();
		return roomId;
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
