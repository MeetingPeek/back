package com.junsmins.meetingpeek.canvas;

import java.util.Locale;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.junsmins.meetingpeek.common.ContentModeration;
import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.event.MeetingEvent;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import com.junsmins.meetingpeek.event.MeetingEventLog.RestoredFrom;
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
			@JsonInclude(JsonInclude.Include.NON_NULL) Integer baseVersion,
			@JsonInclude(JsonInclude.Include.NON_NULL) Boolean undoCreate,
			@JsonInclude(JsonInclude.Include.NON_NULL) RestoredFrom restoredFrom) {
		public Edit(String clientOperationId, String type, Integer elementId, String elementType, ObjectNode data,
				Integer baseVersion, Boolean undoCreate) {
			this(clientOperationId, type, elementId, elementType, data, baseVersion, undoCreate, null);
		}

		public Edit(String clientOperationId, String type, Integer elementId, String elementType, ObjectNode data,
				Integer baseVersion) {
			this(clientOperationId, type, elementId, elementType, data, baseVersion, null);
		}
	}

	private final CanvasMapper mapper;
	private final MeetingEventLog log;
	private final ObjectMapper json;

	public MeetingEvent apply(int meetingId, int userId, Edit edit) {
		checkId(edit.clientOperationId());
		boolean create = "ELEMENT_CREATE".equals(edit.type());
		boolean delete = "ELEMENT_DELETE".equals(edit.type());
		if (!create && !delete && !"ELEMENT_UPDATE".equals(edit.type())) throw invalid();
		if (Boolean.TRUE.equals(edit.undoCreate()) && !delete) throw invalid();
		if (create) {
			if (edit.elementId() != null || edit.elementType() == null || edit.baseVersion() != null) throw invalid();
		} else if (edit.restoredFrom() != null || edit.elementId() == null || edit.elementId() < 1 || edit.elementType() != null) {
			throw invalid();
		}
		if (delete ? edit.data() != null : edit.data() == null) throw invalid();
		var op = new MeetingEventLog.Operation(edit.clientOperationId(), json.writeValueAsString(edit));
		return log.writeElement(meetingId, userId, op, edit.elementId(), edit.restoredFrom(), () -> {
			if (create) {
				var data = validate(edit.elementType(), edit.data(), true);
				return mapper.insert(meetingId, edit.elementType(), data.toString());
			}
			int id = edit.elementId();
			if (delete) return delete(meetingId, userId, id, edit);
			var before = mapper.row(meetingId, id);
			String type = before.type().toUpperCase(Locale.ROOT);
			var patch = validate("NOTE".equals(type) ? "MEMO" : type, edit.data(), false);
			boolean tableLayout = patch.has("cells") || patch.has("columnWidths") || patch.has("rowHeights");
			Integer baseVersion = patch.has("text") || tableLayout ? requireBaseVersion(edit) : null;
			if (baseVersion != null && before.version() != baseVersion) {
				boolean textOnly = patch.size() == 1 && patch.has("text");
				if (!textOnly || baseVersion >= before.version()
						|| !mapper.onlyPositionChanged(meetingId, id, baseVersion, before.version())) {
					throw versionConflict();
				}
			}
			if (tableLayout) {
				var table = json.readValue(before.data(), ObjectNode.class).setAll(patch);
				validateTableTracks(table);
			}
			// 회의 잠금 안에서 확인한 최신 버전을 저장 조건에 사용한다.
			Integer expectedVersion = baseVersion == null ? null : before.version();
			return requireChanged(mapper.patch(meetingId, id, patch.toString(), expectedVersion));
		});
	}

	private int delete(int meetingId, int userId, int id, Edit edit) {
		int baseVersion = requireBaseVersion(edit);
		if (Boolean.TRUE.equals(edit.undoCreate()) && !mapper.canUndoCreation(meetingId, id, userId)) {
			throw new ApiException(HttpStatus.CONFLICT, "ERR_ELEMENT_CREATION_CHANGED",
					"다른 참여자의 작업이 있는 요소는 만들기를 되돌릴 수 없어요.");
		}

		var target = json.readValue(mapper.row(meetingId, id).data(), ObjectNode.class);
		int deleted = requireChanged(mapper.delete(meetingId, id, baseVersion));
		// 요청의 회의 잠금과 트랜잭션 안에서 연결 변경도 이벤트로 기록한다.
		for (var row : mapper.arrowsLinkedTo(meetingId, id)) {
			var arrow = json.readValue(row.data(), ObjectNode.class);
			var patch = detachedArrow(arrow, target, id);
			log.changeElement(meetingId, userId, row.elementId(),
					() -> requireChanged(mapper.patch(meetingId, row.elementId(), patch.toString(), row.version())));
		}
		return deleted;
	}

	private ObjectNode detachedArrow(ObjectNode arrow, ObjectNode target, int id) {
		var patch = json.createObjectNode();
		var points = arrow.path("points");
		double[][] ends = new double[2][2];
		String[] linkKeys = {"startLink", "endLink"};
		for (int i = 0; i < linkKeys.length; i++) {
			String key = linkKeys[i];
			var link = arrow.path(key);
			if (link.path("elementId").asInt() == id) {
				patch.putNull(key);
				ends[i][0] = anchor(target, link, "x", "width");
				ends[i][1] = anchor(target, link, "y", "height");
			} else {
				ends[i][0] = arrow.path("x").asDouble() + points.path(i).path(0).asDouble();
				ends[i][1] = arrow.path("y").asDouble() + points.path(i).path(1).asDouble();
			}
		}
		double x = Math.min(ends[0][0], ends[1][0]);
		double y = Math.min(ends[0][1], ends[1][1]);
		patch.put("x", x).put("y", y);
		patch.put("width", Math.abs(ends[0][0] - ends[1][0]));
		patch.put("height", Math.abs(ends[0][1] - ends[1][1]));
		var relative = patch.putArray("points");
		for (var end : ends) relative.addArray().add(end[0] - x).add(end[1] - y);
		return patch;
	}

	private double anchor(ObjectNode target, JsonNode link, String axis, String length) {
		return Math.round((target.path(axis).asDouble() + target.path(length).asDouble() * link.path(axis).asDouble()) * 10) / 10.0;
	}

	private int requireBaseVersion(Edit edit) {
		if (edit.baseVersion() == null || edit.baseVersion() < 0) throw invalid();
		return edit.baseVersion();
	}

	private int requireChanged(int rows) {
		if (rows == 0) throw versionConflict();
		return rows;
	}

	private ApiException versionConflict() {
		return new ApiException(HttpStatus.CONFLICT, "ERR_ELEMENT_VERSION_CONFLICT",
				"다른 편집이 먼저 저장됐어요. 최신 상태를 확인해 주세요.");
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
				defaults.putArray("columnWidths");
				defaults.putArray("rowHeights");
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
				case "columnWidths", "rowHeights" -> tracks(v);
				case "textAlign" -> v.isString() && Set.of("left", "center", "right").contains(v.asString());
				case "textColor", "fill" -> v.isString() && Set.of("yellow", "blue", "green", "pink", "white",
						key.equals("fill") ? "none" : "ink").contains(v.asString());
				case "points" -> points(v, type.equals("ARROW") ? 2 : 2000)
						&& (!type.equals("ARROW") || v.size() == 2);
				default -> false;
			};
			if (!valid) throw invalid();
			if (key.equals("text")) ContentModeration.requireAllowedText(v.asString());
		}
		if (create) {
			defaults.setAll(data);
			if (type.equals("TABLE")) validateTableTracks(defaults);
		}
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
				ContentModeration.requireAllowedText(cell.asString());
				length += cell.asString().length();
			}
		}
		return length <= TABLE_TEXT_LIMIT;
	}

	private static boolean tracks(JsonNode value) {
		if (!value.isArray() || value.size() > TABLE_SIDE_LIMIT) return false;
		for (var size : value) {
			if (!finite(size) || size.asDouble() <= 0 || size.asDouble() > 1_000_000) return false;
		}
		return true;
	}

	private static void validateTableTracks(JsonNode table) {
		var cells = table.get("cells");
		int widths = table.path("columnWidths").size();
		int heights = table.path("rowHeights").size();
		if ((widths != 0 && widths != cells.get(0).size()) || (heights != 0 && heights != cells.size())) throw invalid();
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
