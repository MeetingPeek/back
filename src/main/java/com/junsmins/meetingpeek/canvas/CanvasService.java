package com.junsmins.meetingpeek.canvas;

import java.util.List;
import java.util.Locale;

import com.junsmins.meetingpeek.chat.ChatService;
import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class CanvasService {
	private final CanvasMapper mapper;
	private final ChatService chat;
	private final ObjectMapper json;

	CanvasService(CanvasMapper mapper, ChatService chat, ObjectMapper json) {
		this.mapper = mapper;
		this.chat = chat;
		this.json = json;
	}

	public enum Type { MEMO, TEXT, RECT, ELLIPSE, ARROW, STROKE }
	public record Element(int elementId, Type type, ObjectNode data, int version) {}
	public record Snapshot(List<Element> elements, long lastAppliedSeq) {}

	// 두 조회 사이에 다른 사용자가 편집해도 같은 시점의 요소와 회의 전체 순번을 읽는다.
	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Snapshot current(int meetingId, int userId) {
		Integer roomId = mapper.workspaceId(meetingId);
		if (roomId == null) {
			throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "대상을 찾을 수 없습니다.");
		}
		if (!chat.isMember(roomId, userId)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "접근 권한이 없습니다.");
		}
		List<Element> elements = mapper.elements(meetingId).stream().map(this::element).toList();
		return new Snapshot(elements, mapper.lastSequence(meetingId));
	}

	private Element element(CanvasMapper.Row row) {
		String type = row.type().toUpperCase(Locale.ROOT);
		// 기존 회의 데이터의 NOTE도 프론트의 memo에 대응한다.
		Type kind = type.equals("NOTE") ? Type.MEMO : Type.valueOf(type);
		return new Element(row.elementId(), kind, json.readValue(row.data(), ObjectNode.class), row.version());
	}
}
