package com.junsmins.meetingpeek.canvas;

import java.util.Locale;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.event.MeetingEvent;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class CanvasEdits {
	private static final int TABLE_SIDE_LIMIT = 10;
	private static final int TABLE_CELL_LIMIT = 200;
	private static final int TABLE_TEXT_LIMIT = 8000;

	public record Edit(String clientOperationId, String type, Integer elementId, String elementType, ObjectNode data,
			@JsonInclude(JsonInclude.Include.NON_NULL) Integer baseVersion) {}

	private final CanvasMapper mapper;
	private final MeetingEventLog log;
	private final ObjectMapper json;

	public MeetingEvent apply(int meetingId, int userId, Edit edit) {
		checkId(edit.clientOperationId());
		boolean create = "ELEMENT_CREATE".equals(edit.type());
		boolean delete = "ELEMENT_DELETE".equals(edit.type());
		if (!create && !delete && !"ELEMENT_UPDATE".equals(edit.type())) throw invalid();
		if (create) {
			if (edit.elementId() != null || edit.elementType() == null || edit.baseVersion() != null) throw invalid();
		} else if (edit.elementId() == null || edit.elementId() < 1 || edit.elementType() != null) {
			throw invalid();
		}
		if (delete ? edit.data() != null : edit.data() == null) throw invalid();
		var op = new MeetingEventLog.Operation(edit.clientOperationId(), json.writeValueAsString(edit));
		return log.writeElement(meetingId, userId, op, edit.elementId(), () -> {
			if (create) {
				var data = validate(edit.elementType(), edit.data(), true);
				return mapper.insert(meetingId, edit.elementType(), data.toString());
			}
			int id = edit.elementId();
			if (delete) return requireChanged(mapper.delete(meetingId, id, requireBaseVersion(edit)));
			String type = mapper.type(meetingId, id).toUpperCase(Locale.ROOT);
			var patch = validate("NOTE".equals(type) ? "MEMO" : type, edit.data(), false);
			Integer baseVersion = patch.has("text") || patch.has("cells") ? requireBaseVersion(edit) : null;
			return requireChanged(mapper.patch(meetingId, id, patch.toString(), baseVersion));
		});
	}

	private int requireBaseVersion(Edit edit) {
		if (edit.baseVersion() == null || edit.baseVersion() < 0) throw invalid();
		return edit.baseVersion();
	}

	private int requireChanged(int rows) {
		if (rows == 0) {
			throw new ApiException(HttpStatus.CONFLICT, "ERR_ELEMENT_VERSION_CONFLICT",
					"다른 편집이 먼저 저장됐어요. 최신 상태를 확인해 주세요.");
		}
		return rows;
	}

	// front/src/canvas/schema.js와 같은 기본값. 수정에는 요청한 필드만 포함한다.
	private ObjectNode validate(String type, ObjectNode data, boolean create) {
		ObjectNode defaults = json.createObjectNode().put("x", 0).put("y", 0).put("width", 0).put("height", 0).put("z", 0);
		switch (type) {
			case "MEMO", "TEXT" -> {
				boolean memo = type.equals("MEMO");
				defaults.put("text", "").put("fontSize", memo ? 19 : 20)
						.put("textAlign", memo ? "center" : "left").put("textColor", "ink");
				if (memo) defaults.put("fill", "yellow");
			}
			case "RECT", "ELLIPSE", "DIAMOND" -> defaults.put("fill", "white");
			case "TABLE" -> {
				defaults.put("width", 312).put("height", 132);
				var grid = defaults.putArray("cells");
				for (int i = 0; i < 3; i++) grid.addArray().add("").add("").add("");
			}
			case "ARROW", "STROKE" -> {
				if (create && !data.has("points")) throw invalid();
				defaults.putArray("points");
				if (type.equals("ARROW")) defaults.putNull("startLink").putNull("endLink");
			}
			default -> throw invalid();
		}
		if (!create && data.isEmpty()) throw invalid();
		for (var field : data.properties()) {
			String key = field.getKey();
			JsonNode v = field.getValue();
			if (!defaults.has(key)) throw invalid();
			boolean valid = switch (key) {
				case "x", "y" -> finite(v);
				case "z" -> v.isIntegralNumber() && Math.abs(v.asDouble()) <= 1_000_000;
				case "startLink", "endLink" -> link(v);
				case "width", "height" -> finite(v) && v.asDouble() >= 0;
				case "fontSize" -> finite(v) && v.asDouble() >= 12 && v.asDouble() <= 72;
				case "text" -> v.isString() && v.asString().length() <= 10000 && !v.asString().contains("\0");
				case "cells" -> cells(v);
				case "textAlign" -> v.isString() && Set.of("left", "center", "right").contains(v.asString());
				case "textColor", "fill" -> v.isString() && Set.of("yellow", "blue", "green", "pink", "white",
						key.equals("fill") ? "none" : "ink").contains(v.asString());
				case "points" -> points(v, type.equals("ARROW") ? 2 : 2000)
						&& (!type.equals("ARROW") || v.size() == 2);
				default -> false;
			};
			if (!valid) throw invalid();
		}
		if (create) defaults.setAll(data);
		return create ? defaults : data;
	}

	private static boolean link(JsonNode value) {
		if (value.isNull()) return true;
		if (!value.isObject() || value.size() != 3) return false;
		var id = value.path("elementId");
		return id.isIntegralNumber() && id.bigIntegerValue().signum() > 0
				&& ratio(value.get("x")) && ratio(value.get("y"));
	}

	private static boolean cells(JsonNode value) {
		if (!value.isArray() || value.isEmpty() || value.size() > TABLE_SIDE_LIMIT) return false;
		int columns = value.get(0).size();
		if (columns == 0 || columns > TABLE_SIDE_LIMIT) return false;
		int length = 0;
		for (var row : value) {
			if (!row.isArray() || row.size() != columns) return false;
			for (var cell : row) {
				if (!cell.isString() || cell.asString().length() > TABLE_CELL_LIMIT || cell.asString().contains("\0")) return false;
				length += cell.asString().length();
			}
		}
		return length <= TABLE_TEXT_LIMIT;
	}

	private static boolean ratio(JsonNode value) {
		return finite(value) && value.asDouble() >= 0 && value.asDouble() <= 1;
	}

	static boolean points(JsonNode points, int max) {
		if (points == null || !points.isArray() || points.isEmpty() || points.size() > max) return false;
		for (var p : points) {
			if (!p.isArray() || p.size() != 2 || !finite(p.get(0)) || !finite(p.get(1))) return false;
		}
		return true;
	}

	private static boolean finite(JsonNode v) {
		return v != null && v.isNumber() && Double.isFinite(v.asDouble());
	}

	static void checkId(String id) {
		if (id == null || !id.matches("[a-zA-Z0-9_-]{1,100}")) throw invalid();
	}

	static ApiException invalid() {
		return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "캔버스 작업 값을 확인해 주세요.");
	}
}
