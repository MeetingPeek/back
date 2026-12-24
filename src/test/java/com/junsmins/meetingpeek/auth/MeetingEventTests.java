package com.junsmins.meetingpeek.auth;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.junsmins.meetingpeek.chat.ChatRoomService;
import com.junsmins.meetingpeek.canvas.CanvasEdits;
import com.junsmins.meetingpeek.canvas.CanvasEdits.Edit;
import com.junsmins.meetingpeek.canvas.CanvasService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.event.MeetingEvent;
import com.junsmins.meetingpeek.event.MeetingEventLog;
import com.junsmins.meetingpeek.event.MeetingEventLog.RestoredFrom;
import com.junsmins.meetingpeek.meeting.MeetingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "CHAT_JWT_SECRET_BASE64=" + AuthTests.KEY)
@AutoConfigureMockMvc
@Import(MeetingEventTests.Deliveries.class)
class MeetingEventTests {
	@Autowired MeetingEventLog log;
	@Autowired CanvasEdits edits;
	@Autowired CanvasService canvas;
	@Autowired ObjectMapper json;
	@Autowired MeetingService meetings;
	@Autowired ChatRoomService rooms;
	@Autowired AccessTokens tokens;
	@Autowired JdbcTemplate db;
	@Autowired MockMvc mvc;
	@Autowired TransactionTemplate transaction;
	@Autowired Deliveries deliveries;

	static class Deliveries {
		final List<MeetingEventLog.Appended> committed = java.util.Collections.synchronizedList(new ArrayList<>());

		@TransactionalEventListener
		public void onCommit(MeetingEventLog.Appended appended) {
			committed.add(appended);
		}
	}

	private int user, stranger, room, meeting;
	private String header;

	private int user() {
		return db.queryForObject("INSERT INTO users(nickname, google_sub, status) VALUES ('참여자', ?, 'ACTIVE') RETURNING user_id",
				Integer.class, UUID.randomUUID().toString());
	}

	@BeforeEach
	void setup() {
		deliveries.committed.clear();
		user = user();
		stranger = user();
		header = "Bearer " + tokens.issue(user).accessToken();
		room = rooms.create(user, "이벤트 테스트").chatroomId();
		meeting = meetings.create(room, user, "회의").meeting().meetingId();
	}

	@AfterEach
	void cleanup() {
		if (room != 0) {
			rooms.members(room, user).stream()
					.filter(member -> !member.owner())
					.forEach(member -> rooms.leave(room, member.userId()));
			rooms.delete(room, user);
		}
		db.update("DELETE FROM users WHERE user_id IN (?, ?)", user, stranger);
	}

	private int message(int id) {
		return db.queryForObject("""
				INSERT INTO meeting_chat_message(meeting_id, meeting_chat_sender_id, content)
				VALUES (?, ?, '왼쪽으로 옮길까요?') RETURNING meeting_chat_id
				""", Integer.class, id, user);
	}

	@Test
	void partialChangesPreserveOtherFieldsAndDeleteRetryIsSafe() {
		var create = new Edit("initial", "ELEMENT_CREATE", null, "MEMO", json.createObjectNode().put("text", "안건"), null);
		var first = edits.apply(meeting, user, create);
		int id = first.el();
		assertThat(first.payload().get("data").get("fill").asString()).isEqualTo("yellow");
		assertThat(edits.apply(meeting, user, create).seq()).isEqualTo(1);
		var reused = new Edit("initial", "ELEMENT_CREATE", null, "RECT", json.createObjectNode(), null);
		assertThatThrownBy(() -> edits.apply(meeting, user, reused)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getCode()).isEqualTo("ERR_OPERATION_REUSED"));
		for (int x : new int[]{10, 20}) {
			edits.apply(meeting, user, new Edit("move-" + x, "ELEMENT_UPDATE", id, null, json.createObjectNode().put("x", x), null));
		}
		var current = canvas.current(meeting, user).elements().getFirst();
		assertThat(current.version()).isEqualTo(2);
		assertThat(current.data().get("x").asInt()).isEqualTo(20);
		assertThat(current.data().get("text").asString()).isEqualTo("안건");
		var delete = new Edit("erase", "ELEMENT_DELETE", id, null, null, 2);
		assertThat(edits.apply(meeting, user, delete).seq()).isEqualTo(4);
		assertThat(edits.apply(meeting, user, delete).seq()).isEqualTo(4);
		var late = new Edit("late", "ELEMENT_UPDATE", id, null, json.createObjectNode().put("x", 30), null);
		assertThatThrownBy(() -> edits.apply(meeting, user, late)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getCode()).isEqualTo("ERR_ELEMENT_DELETED"));
		assertThat(canvas.current(meeting, user).elements()).isEmpty();
		assertThat(deliveries.committed).hasSize(4);
	}

	private Edit restore(String operation, Integer id, Long seq) {
		return new Edit(operation, "ELEMENT_CREATE", null, "MEMO", json.createObjectNode(), null, null,
				new RestoredFrom(id, seq));
	}

	private void assertSource(MeetingEvent event, MeetingEvent source) {
		assertThat(event.el()).isNotEqualTo(source.el());
		assertThat(event.payload().at("/restoredFrom/elementId").asInt()).isEqualTo(source.el());
		assertThat(event.payload().at("/restoredFrom/seq").asLong()).isEqualTo(source.seq());
		assertThat(event.payload().get("data").has("restoredFrom")).isFalse();
	}

	@Test
	void restoresDeletedMemoAndLinksOnlyTheImmediateSource() {
		var create = new Edit("original", "ELEMENT_CREATE", null, "MEMO", json.createObjectNode(), null);
		assertThat(json.writeValueAsString(create)).doesNotContain("restoredFrom");
		var original = edits.apply(meeting, user, create);
		assertThat(original.payload().propertyNames()).containsExactlyInAnyOrder("type", "version", "data", "clientOperationId");
		var deleted = edits.apply(meeting, user, new Edit("erase", "ELEMENT_DELETE", original.el(), null, null, 0));
		var request = json.readValue("""
				{"type":"ELEMENT_CREATE","clientOperationId":"undo","elementType":"MEMO","data":{},
				 "restoredFrom":{"elementId":%d}}
				""".formatted(original.el()), Edit.class);
		var restored = edits.apply(meeting, user, request);
		assertSource(restored, deleted);
		assertSource(edits.apply(meeting, user, restore("again", restored.el(), null)), restored);
	}

	@Test
	void resolvesChatCutoffAndKeepsOriginalResultOnRetry() {
		var original = log.createElement(meeting, user, () -> db.queryForObject("""
				INSERT INTO canvas_element(meeting_id, type, data) VALUES (?, 'note', '{}') RETURNING element_id
				""", Integer.class, meeting));
		int id = original.el();
		var moved = log.changeElement(meeting, user, id, () -> move(id));
		var chat = log.chat(meeting, user, () -> message(meeting));
		var request = restore("latest", id, null);
		var first = edits.apply(meeting, user, request);
		assertSource(first, moved);
		edits.apply(meeting, user, new Edit("later", "ELEMENT_UPDATE", id, null, json.createObjectNode().put("x", 42), null));
		assertThat(edits.apply(meeting, user, request)).isEqualTo(first);
		assertThat(canvas.current(meeting, user).elements()).hasSize(2);
		assertSource(edits.apply(meeting, user, restore("past", id, chat.seq())), moved);
		assertSource(edits.apply(meeting, user, restore("exact", id, original.seq())), original);
	}

	@Test
	void invalidSourcesLeaveNoElementsOrEvents() {
		var before = log.chat(meeting, user, () -> message(meeting));
		var create = new Edit("original", "ELEMENT_CREATE", null, "MEMO", json.createObjectNode(), null);
		int id = edits.apply(meeting, user, create).el();
		int other = meetings.create(room, user, "다른 회의").meeting().meetingId();
		int foreign = edits.apply(other, user, create).el();
		var from = new RestoredFrom(id, null);
		for (var request : List.of(
				restore("foreign", foreign, null), restore("missing", Integer.MAX_VALUE, null),
				restore("early", id, before.seq()), restore("zero", id, 0L), restore("negative", id, -1L),
				restore("no-id", null, null), restore("zero-id", 0, null), restore("negative-id", -1, null),
				new Edit("wrong", "ELEMENT_CREATE", null, "RECT", json.createObjectNode(), null, null, from),
				new Edit("update", "ELEMENT_UPDATE", id, null, json.createObjectNode().put("x", 8), null, null, from),
				new Edit("delete", "ELEMENT_DELETE", id, null, null, 0, null, from))) {
			assertThatThrownBy(() -> edits.apply(meeting, user, request)).isInstanceOfSatisfying(ApiException.class,
					e -> assertThat(e.getCode()).isEqualTo("INVALID_REQUEST"));
		}
		assertThat(db.queryForObject("SELECT count(*) FROM canvas_element WHERE meeting_id=?", Integer.class, meeting)).isOne();
		assertThat(log.history(meeting, user, 0, null, 100).items()).hasSize(2);
	}

	@Test
	void textAndDeleteRequireCurrentVersion() throws Exception {
		rooms.respondToInvite(rooms.invite(room, user).inviteToken(), stranger, ChatRoomService.InviteDecision.ACCEPT);
		var original = json.createObjectNode().put("text", "안건");
		int id = edits.apply(meeting, user, new Edit("create", "ELEMENT_CREATE", null, "TEXT", original, null)).el();
		var missingVersion = new Edit("missing", "ELEMENT_UPDATE", id, null, original, null);
		assertThatThrownBy(() -> edits.apply(meeting, user, missingVersion)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getCode()).isEqualTo("INVALID_REQUEST"));
		try (var pool = Executors.newFixedThreadPool(2)) {
			var start = new CyclicBarrier(2);
			var attempts = new ArrayList<Future<String>>();
			for (int editor : List.of(user, stranger)) {
				var edit = new Edit("write", "ELEMENT_UPDATE", id, null,
						json.createObjectNode().put("text", "본문 " + editor), 0);
				attempts.add(pool.submit(() -> {
					start.await(5, TimeUnit.SECONDS);
					try {
						edits.apply(meeting, editor, edit);
						return "저장";
					} catch (ApiException e) {
						return e.getCode();
					}
				}));
			}
			assertThat(List.of(attempts.get(0).get(10, TimeUnit.SECONDS), attempts.get(1).get(10, TimeUnit.SECONDS)))
					.containsExactlyInAnyOrder("저장", "ERR_ELEMENT_VERSION_CONFLICT");
		}

		var staleDelete = new Edit("delete", "ELEMENT_DELETE", id, null, null, 0);
		assertThatThrownBy(() -> edits.apply(meeting, user, staleDelete)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getCode()).isEqualTo("ERR_ELEMENT_VERSION_CONFLICT"));
		var current = canvas.current(meeting, user);
		assertThat(current.lastAppliedSeq()).isEqualTo(2);
		assertThat(current.elements().getFirst().version()).isEqualTo(1);
		assertThat(current.elements().getFirst().data().get("text").asString())
				.isIn("본문 " + user, "본문 " + stranger);
		assertThat(deliveries.committed).hasSize(2);
	}

	@Test
	void undoCreationAllowsOwnEditsButPreservesEditsFromAnotherMember() {
		rooms.respondToInvite(rooms.invite(room, user).inviteToken(), stranger, ChatRoomService.InviteDecision.ACCEPT);
		int own = edits.apply(meeting, user, new Edit("own", "ELEMENT_CREATE", null, "MEMO",
				json.createObjectNode().put("text", "초안"), null)).el();
		int shared = edits.apply(meeting, user, new Edit("shared", "ELEMENT_CREATE", null, "MEMO",
				json.createObjectNode().put("text", "안건"), null)).el();
		edits.apply(meeting, user, new Edit("own-edit", "ELEMENT_UPDATE", own, null,
				json.createObjectNode().put("text", "내 수정"), 0));
		edits.apply(meeting, stranger, new Edit("peer-edit", "ELEMENT_UPDATE", shared, null,
				json.createObjectNode().put("text", "팀원 수정"), 0));
		edits.apply(meeting, user, new Edit("restore-text", "ELEMENT_UPDATE", shared, null,
				json.createObjectNode().put("text", "안건"), 1));

		var undoOwn = new Edit("undo-own", "ELEMENT_DELETE", own, null, null, 1, true);
		var deleted = edits.apply(meeting, user, undoOwn);
		assertThat(edits.apply(meeting, user, undoOwn)).isEqualTo(deleted);
		var undoShared = new Edit("undo-shared", "ELEMENT_DELETE", shared, null, null, 2, true);
		assertThatThrownBy(() -> edits.apply(meeting, user, undoShared)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getCode()).isEqualTo("ERR_ELEMENT_CREATION_CHANGED"));
		var current = canvas.current(meeting, user);
		assertThat(current.lastAppliedSeq()).isEqualTo(deleted.seq());
		assertThat(current.elements()).singleElement().satisfies(element -> {
			assertThat(element.elementId()).isEqualTo(shared);
			assertThat(element.version()).isEqualTo(2);
		});
		// 명시적인 삭제에는 기존 버전 규칙이 적용된다.
		edits.apply(meeting, user, new Edit("delete-shared", "ELEMENT_DELETE", shared, null, null, 2));
		assertThat(canvas.current(meeting, user).elements()).isEmpty();
	}

	@Test
	void concurrentRetriesProduceOnlyOneElementAndInvalidOperationsLeaveNoEvents() throws Exception {
		var data = json.createObjectNode().put("fill", "blue");
		var create = new Edit("one", "ELEMENT_CREATE", null, "ELLIPSE", data, null);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var start = new CyclicBarrier(2);
			java.util.concurrent.Callable<MeetingEvent> send = () -> {
				start.await(5, TimeUnit.SECONDS);
				return edits.apply(meeting, user, create);
			};
			var a = pool.submit(send);
			var b = pool.submit(send);
			assertThat(a.get(10, TimeUnit.SECONDS).el()).isEqualTo(b.get(10, TimeUnit.SECONDS).el());
		}
		for (String type : List.of("STROKE", "ARROW", "TEXT", "UNKNOWN")) {
			var bad = new Edit("bad", "ELEMENT_CREATE", null, type, data, null);
			assertThatThrownBy(() -> edits.apply(meeting, user, bad)).isInstanceOf(ApiException.class);
		}
		assertThat(canvas.current(meeting, user).elements()).hasSize(1);
		assertThat(deliveries.committed).hasSize(1);
	}

	@Test
	void textEditsKeepMovesButStillConflictWithOtherTextEdits() {
		rooms.respondToInvite(rooms.invite(room, user).inviteToken(), stranger, ChatRoomService.InviteDecision.ACCEPT);
		var original = json.createObjectNode().put("text", "안건");
		int id = edits.apply(meeting, user, new Edit("memo", "ELEMENT_CREATE", null, "MEMO", original, null)).el();

		edits.apply(meeting, stranger, new Edit("move-x", "ELEMENT_UPDATE", id, null,
				json.createObjectNode().put("x", 40), null));
		edits.apply(meeting, stranger, new Edit("move-y", "ELEMENT_UPDATE", id, null,
				json.createObjectNode().put("y", 60), null));
		var body = json.createObjectNode().put("text", "확정 안건");
		var saved = edits.apply(meeting, user, new Edit("body", "ELEMENT_UPDATE", id, null, body, 0));
		assertThat(saved.payload().get("data")).isEqualTo(body);
		assertThat(saved.payload().get("version").asInt()).isEqualTo(3);
		assertThat(saved.payload().at("/before/data/x").asInt()).isEqualTo(40);
		assertThat(saved.payload().at("/before/data/y").asInt()).isEqualTo(60);

		var staleBody = new Edit("stale-body", "ELEMENT_UPDATE", id, null, original, 0);
		assertThatThrownBy(() -> edits.apply(meeting, stranger, staleBody)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getCode()).isEqualTo("ERR_ELEMENT_VERSION_CONFLICT"));
		var current = canvas.current(meeting, user);
		assertThat(current.lastAppliedSeq()).isEqualTo(saved.seq());
		assertThat(current.elements()).singleElement().satisfies(element -> {
			assertThat(element.data().get("text").asString()).isEqualTo("확정 안건");
			assertThat(element.data().get("x").asInt()).isEqualTo(40);
			assertThat(element.data().get("y").asInt()).isEqualTo(60);
		});
	}

	@Test
	void missingEditHistoryDoesNotAllowAStaleTextEdit() {
		var original = json.createObjectNode().put("text", "이전 메모");
		int id = edits.apply(meeting, user, new Edit("memo", "ELEMENT_CREATE", null, "MEMO", original, null)).el();
		db.update("UPDATE canvas_element SET version = 1 WHERE element_id = ?", id);

		var draft = new Edit("old-draft", "ELEMENT_UPDATE", id, null,
				json.createObjectNode().put("text", "뒤늦은 수정"), 0);
		assertThatThrownBy(() -> edits.apply(meeting, user, draft)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getCode()).isEqualTo("ERR_ELEMENT_VERSION_CONFLICT"));
		var current = canvas.current(meeting, user);
		assertThat(current.lastAppliedSeq()).isEqualTo(1);
		assertThat(current.elements().getFirst().data().get("text").asString()).isEqualTo("이전 메모");
	}

	@Test
	void diamondLayerChangesKeepOtherFieldsAndSnapshotOrder() {
		var diamond = edits.apply(meeting, user, new Edit("diamond", "ELEMENT_CREATE", null, "DIAMOND",
				json.createObjectNode().put("width", 80), null));
		assertThat(diamond.payload().get("type").asString()).isEqualTo("DIAMOND");
		var initial = canvas.current(meeting, user).elements().getFirst();
		assertThat(initial.type()).isEqualTo(CanvasService.Type.DIAMOND);
		assertThat(initial.data().get("fill").asString()).isEqualTo("white");
		assertThat(initial.data().get("z").asInt()).isZero();

		var rect = edits.apply(meeting, user, new Edit("rect", "ELEMENT_CREATE", null, "RECT",
				json.createObjectNode().put("z", -1_000_000), null));
		var changed = edits.apply(meeting, user, new Edit("front", "ELEMENT_UPDATE", diamond.el(), null,
				json.createObjectNode().put("z", 1_000_000), null));
		assertThat(changed.payload().get("before").get("data")).isEqualTo(initial.data());
		var elements = canvas.current(meeting, user).elements();
		assertThat(elements).extracting(CanvasService.Element::elementId).containsExactly(diamond.el(), rect.el());
		assertThat(elements.getFirst().version()).isEqualTo(1);
		assertThat(elements.getFirst().data()).isEqualTo(initial.data().deepCopy().put("z", 1_000_000));
		assertThat(elements.getLast().data().get("z").asInt()).isEqualTo(-1_000_000);
		var deleted = edits.apply(meeting, user, new Edit("erase", "ELEMENT_DELETE", diamond.el(), null, null, 1));
		assertThat(deleted.payload().get("before").get("type").asString()).isEqualTo("DIAMOND");
		assertThat(canvas.current(meeting, user).elements()).containsExactly(elements.getLast());
	}

	@Test
	void arrowLinksCanBeClearedIndividuallyAndSurviveTargetChanges() {
		int id = edits.apply(meeting, user, new Edit("target", "ELEMENT_CREATE", null, "DIAMOND",
				json.createObjectNode(), null)).el();
		var data = json.createObjectNode();
		data.set("points", json.readTree("[[0,0],[20,30]]"));
		data.putObject("startLink").put("elementId", id + 100).put("x", 0).put("y", 1);
		data.putObject("endLink").put("elementId", id).put("x", 1).put("y", 0.5);
		var arrow = edits.apply(meeting, user, new Edit("arrow", "ELEMENT_CREATE", null, "ARROW", data, null));
		var saved = canvas.current(meeting, user).elements().getLast();
		assertThat(saved.data()).isEqualTo(arrow.payload().get("data"));
		assertThat(saved.data().get("startLink")).isEqualTo(data.get("startLink"));
		assertThat(saved.data().get("endLink")).isEqualTo(data.get("endLink"));

		var patch = json.createObjectNode().putNull("startLink");
		patch.set("points", json.readTree("[[2,3],[20,30]]"));
		var update = edits.apply(meeting, user, new Edit("detach", "ELEMENT_UPDATE", arrow.el(), null, patch, null));
		assertThat(update.payload().get("before").get("data")).isEqualTo(saved.data());
		assertThat(update.payload().get("data")).isEqualTo(patch);
		var detached = canvas.current(meeting, user).elements().getLast();
		assertThat(detached.data()).isEqualTo(saved.data().deepCopy().setAll(patch));
		edits.apply(meeting, user, new Edit("move", "ELEMENT_UPDATE", id, null, json.createObjectNode().put("x", 10), null));
		assertThat(canvas.current(meeting, user).elements().getLast()).isEqualTo(detached);
		var beforeDelete = canvas.current(meeting, user);
		assertThatThrownBy(() -> edits.apply(meeting, user, new Edit("stale-erase", "ELEMENT_DELETE", id, null, null, 0)))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.getCode()).isEqualTo("ERR_ELEMENT_VERSION_CONFLICT"));
		assertThat(canvas.current(meeting, user)).isEqualTo(beforeDelete);
		assertThat(deliveries.committed).hasSize((int) beforeDelete.lastAppliedSeq());

		var erase = new Edit("erase", "ELEMENT_DELETE", id, null, null, 1);
		transaction.executeWithoutResult(status -> {
			edits.apply(meeting, user, erase);
			status.setRollbackOnly();
		});
		assertThat(canvas.current(meeting, user)).isEqualTo(beforeDelete);
		assertThat(deliveries.committed).hasSize((int) beforeDelete.lastAppliedSeq());
		var deleted = edits.apply(meeting, user, erase);
		assertThat(edits.apply(meeting, user, erase)).isEqualTo(deleted);
		var events = log.history(meeting, user, beforeDelete.lastAppliedSeq(), null, 10).items();
		assertThat(events).hasSize(2);
		var unlinked = events.getFirst();
		assertThat(unlinked.type()).isEqualTo("ELEMENT_UPDATE");
		assertThat(unlinked.el()).isEqualTo(arrow.el());
		assertThat(unlinked.payload().at("/before/data/endLink")).isEqualTo(data.get("endLink"));
		assertThat(unlinked.payload().at("/data/endLink").isNull()).isTrue();
		assertThat(events.getLast()).isEqualTo(deleted);
		assertThat(canvas.current(meeting, user).elements()).singleElement().satisfies(element -> {
			assertThat(element.elementId()).isEqualTo(arrow.el());
			assertThat(element.version()).isEqualTo(detached.version() + 1);
			assertThat(element.data().get("endLink").isNull()).isTrue();
			assertThat(element.data().path("x").asDouble() + element.data().at("/points/1/0").asDouble()).isEqualTo(10);
		});
	}

	@Test
	void tableCellsPersistInSnapshotAndHistoryAndRequireCurrentVersion() {
		var initial = json.createObjectNode();
		initial.set("cells", json.readTree("[[\"안건\",\"담당자\"],[\"배포\",\"현준\"]]"));
		var created = edits.apply(meeting, user, new Edit("table", "ELEMENT_CREATE", null, "TABLE", initial, null));
		var patch = json.createObjectNode();
		patch.set("cells", json.readTree("[[\"안건\",\"담당자\"],[\"배포\",\"성민\"],[\"검증\",\"현준\"]]"));
		assertThatThrownBy(() -> edits.apply(meeting, user, new Edit("missing", "ELEMENT_UPDATE", created.el(), null, patch, null)))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("INVALID_REQUEST"));
		var updated = edits.apply(meeting, user, new Edit("edit", "ELEMENT_UPDATE", created.el(), null, patch, 0));
		assertThat(updated.payload().at("/before/data/cells")).isEqualTo(initial.get("cells"));
		assertThat(updated.payload().at("/data/cells")).isEqualTo(patch.get("cells"));
		assertThatThrownBy(() -> edits.apply(meeting, user, new Edit("stale", "ELEMENT_UPDATE", created.el(), null, initial, 0)))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("ERR_ELEMENT_VERSION_CONFLICT"));
		var current = canvas.current(meeting, user);
		assertThat(current.lastAppliedSeq()).isEqualTo(2);
		assertThat(current.elements().getFirst().type()).isEqualTo(CanvasService.Type.TABLE);
		assertThat(current.elements().getFirst().data().get("cells")).isEqualTo(patch.get("cells"));
		assertThat(log.history(meeting, user, 0, null, 10).items()).containsExactly(created, updated);
	}

	@Test
	void tableLayoutMustMatchGridAndUsesVersionProtection() {
		var table = json.createObjectNode();
		table.set("cells", json.readTree("[[\"안건\",\"담당\"],[\"배포\",\"현준\"]]"));
		var created = edits.apply(meeting, user, new Edit("table", "ELEMENT_CREATE", null, "TABLE", table, null));
		var wrong = json.createObjectNode();
		wrong.set("columnWidths", json.readTree("[80]"));
		assertThatThrownBy(() -> edits.apply(meeting, user, new Edit("wrong", "ELEMENT_UPDATE", created.el(), null, wrong, 0)))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("INVALID_REQUEST"));

		var tracks = json.createObjectNode();
		tracks.set("columnWidths", json.readTree("[80,160]"));
		tracks.set("rowHeights", json.readTree("[44,64]"));
		var updated = edits.apply(meeting, user, new Edit("tracks", "ELEMENT_UPDATE", created.el(), null, tracks, 0));
		assertThat(updated.payload().at("/data/columnWidths")).isEqualTo(tracks.get("columnWidths"));
		assertThat(updated.payload().at("/before/data/rowHeights").size()).isZero();
		assertThat(canvas.current(meeting, user).elements().getFirst().data().get("rowHeights")).isEqualTo(tracks.get("rowHeights"));
		assertThatThrownBy(() -> edits.apply(meeting, user, new Edit("stale-tracks", "ELEMENT_UPDATE", created.el(), null, tracks, 0)))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("ERR_ELEMENT_VERSION_CONFLICT"));
	}

	@Test
	void malformedTableCellsDoNotCreateCanvasEvents() {
		for (String cells : List.of("[]", "[[]]", "[[\"안건\"],[\"안건\",\"담당\"]]", "[[null]]", "[[1]]")) {
			var data = json.createObjectNode();
			data.set("cells", json.readTree(cells));
			rejectCreate("TABLE", data);
		}
		assertThat(canvas.current(meeting, user).lastAppliedSeq()).isZero();
	}

	@Test
	void invalidLayersAndLinksLeaveNoEvents() {
		for (String z : List.of("1.5", "\"1\"", "null", "1000001", "-1000001", "4294967296")) {
			var data = json.createObjectNode();
			data.set("z", json.readTree(z));
			rejectCreate("MEMO", data);
		}
		rejectCreate("DIAMOND", json.createObjectNode().putNull("endLink"));
		var arrow = json.createObjectNode();
		arrow.set("points", json.readTree("[[0,0],[1,1]]"));
		var link = json.createObjectNode().put("elementId", 1).put("x", 0).put("y", 1);
		for (var invalid : List.of(link.deepCopy().put("elementId", 0), link.deepCopy().put("elementId", -1),
				link.deepCopy().put("elementId", 1.5), link.deepCopy().put("elementId", "1"),
				link.deepCopy().put("x", -0.1), link.deepCopy().put("y", 1.1),
				link.deepCopy().put("extra", 1), json.createObjectNode().put("x", 0).put("elementId", 1))) {
			arrow.set("startLink", invalid);
			rejectCreate("ARROW", arrow);
		}
		assertThat(canvas.current(meeting, user).lastAppliedSeq()).isZero();
	}

	private void rejectCreate(String type, ObjectNode data) {
		var edit = new Edit("bad", "ELEMENT_CREATE", null, type, data, null);
		assertThatThrownBy(() -> edits.apply(meeting, user, edit)).as("%s %s", type, data)
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("INVALID_REQUEST"));
	}

	private int stroke() {
		return db.queryForObject("""
				INSERT INTO canvas_element(meeting_id, type, data)
				VALUES (?, 'stroke', '{"x":20,"points":[[0,0],[4,9]]}') RETURNING element_id
				""", Integer.class, meeting);
	}

	private void move(int id) {
		db.update("UPDATE canvas_element SET data=jsonb_set(data,'{x}','5'), version=version+1 WHERE element_id=?", id);
	}

	private static final String EVENTS = "/api/meetings/{id}/events";

	@Test
	void replayKeepsOldValuesAndReturnsOnlyTheRequestedRange() throws Exception {
		var created = log.createElement(meeting, user, this::stroke);
		int el = created.el();
		var chat = log.chat(meeting, user, () -> message(meeting));
		log.changeElement(meeting, user, el, () -> move(el));
		log.changeElement(meeting, user, el, () -> db.update(
				"UPDATE canvas_element SET deleted_at=now() WHERE element_id=?", el));
		var page = log.history(meeting, user, 0, null, 100);
		assertThat(page.items()).extracting(MeetingEvent::type)
				.containsExactly("ELEMENT_CREATE", "CHAT", "ELEMENT_UPDATE", "ELEMENT_DELETE");
		assertThat(page.items().getFirst()).isEqualTo(created);
		assertThat(page.items().getFirst().payload().at("/data/x").asInt()).isEqualTo(20);
		assertThat(page.items().getFirst().payload().at("/data/points/1/1").asInt()).isEqualTo(9);
		assertThat(page.items().get(3).payload().at("/before/data/x").asInt()).isEqualTo(5);
		assertThatThrownBy(() -> log.changeElement(meeting, user, el, () -> move(el)))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("ERR_ELEMENT_DELETED"));

		mvc.perform(get(EVENTS, meeting).header("Authorization", header).param("after", "1")
						.param("until", "3").param("limit", "1"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.items[0].seq").value(2)).andExpect(jsonPath("$.items[0].type").value("CHAT"))
				.andExpect(jsonPath("$.items[0].payload.messageId").value(chat.payload().get("messageId").asInt()))
				.andExpect(jsonPath("$.items[0].payload.content").value("왼쪽으로 옮길까요?"))
				.andExpect(jsonPath("$.items[0].who").value(user)).andExpect(jsonPath("$.items[0].at").isString())
				.andExpect(jsonPath("$.nextAfter").value(2)).andExpect(jsonPath("$.hasMore").value(true));
		mvc.perform(get(EVENTS, meeting).header("Authorization", header).param("after", "2").param("until", "3"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.items[0].el").value(el)).andExpect(jsonPath("$.items[0].payload.data.x").value(5))
				.andExpect(jsonPath("$.items[0].payload.data.points").doesNotExist())
				.andExpect(jsonPath("$.items[0].payload.before.data.x").value(20))
				.andExpect(jsonPath("$.nextAfter").value(3)).andExpect(jsonPath("$.hasMore").value(false));
		mvc.perform(get(EVENTS, meeting).header("Authorization", header).param("after", "4"))
				.andExpect(status().isOk()).andExpect(content().json("{\"items\":[],\"nextAfter\":4,\"hasMore\":false}"));
		assertThat(deliveries.committed).hasSize(4);
		mvc.perform(get(EVENTS, meeting).header("Authorization", header))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(4))
				.andExpect(jsonPath("$.items[0].payload.type").value("STROKE"))
				.andExpect(jsonPath("$.items[3].payload.before.data.x").value(5));
	}

	@Test
	void rejectsInvalidRangesAndUnauthorizedAccess() throws Exception {
		mvc.perform(get(EVENTS, meeting)).andExpect(status().isUnauthorized());
		mvc.perform(get(EVENTS, meeting).header("Authorization", "Bearer " + tokens.issue(stranger).accessToken()))
				.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
		assertThatThrownBy(() -> log.createElement(meeting, stranger, this::stroke)).isInstanceOf(ApiException.class);
		assertThat(db.queryForObject("SELECT count(*) FROM canvas_element WHERE meeting_id=?", Integer.class, meeting)).isZero();
		for (String query : List.of("after=-1", "after=5&until=4", "until=bad", "limit=0", "limit=101")) {
			mvc.perform(get(EVENTS + "?" + query, meeting).header("Authorization", header))
					.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		}
		meetings.delete(room, meeting, user);
		mvc.perform(get(EVENTS, meeting).header("Authorization", header))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
	}

	@Test
	void failedTransactionDoesNotPublishOrConsumeASequenceAndChatRetryIsIdempotent() {
		transaction.executeWithoutResult(tx -> {
			log.createElement(meeting, user, this::stroke);
			assertThat(deliveries.committed).isEmpty();
			tx.setRollbackOnly();
		});
		assertThat(db.queryForObject("SELECT count(*) FROM canvas_element WHERE meeting_id=?", Integer.class, meeting)).isZero();
		int other = meetings.create(room, user, "다른 회의").meeting().meetingId();
		assertThatThrownBy(() -> log.chat(meeting, user, () -> message(other))).isInstanceOf(ApiException.class);
		assertThat(db.queryForObject("SELECT count(*) FROM meeting_chat_message WHERE meeting_id=?", Integer.class, other)).isZero();
		var chat = log.chat(meeting, user, () -> message(meeting));
		assertThat(chat.seq()).isOne();
		assertThat(log.chat(meeting, user, () -> chat.payload().get("messageId").asInt())).isEqualTo(chat);
		assertThat(deliveries.committed).hasSize(1);
		assertThat(log.chat(other, user, () -> message(other)).seq()).isOne();
		assertThat(log.history(meeting, user, 0, null, 100).items()).containsExactly(chat);
	}

	@Test
	void rejectedDuplicateCreationRollsBackTheWriterAndDoesNotNotify() {
		int id = log.createElement(meeting, user, this::stroke).el();
		// 원본을 변경한 뒤 같은 요소의 생성 이벤트를 또 쓰면 DB의 고유 제약에서 실패한다.
		assertThatThrownBy(() -> log.createElement(meeting, user, () -> {
			db.update("UPDATE canvas_element SET data='{}' WHERE element_id=?", id);
			return id;
		})).isInstanceOf(DuplicateKeyException.class);
		assertThat(db.queryForObject("SELECT data->>'x' FROM canvas_element WHERE element_id=?", String.class, id))
				.isEqualTo("20");
		assertThat(deliveries.committed).hasSize(1);
		assertThat(log.chat(meeting, user, () -> message(meeting)).seq()).isEqualTo(2);
	}

	@Test
	void simultaneousChatAndPenShareOneGaplessSequence() throws Exception {
		var start = new CyclicBarrier(2);
		try (var pool = Executors.newFixedThreadPool(2)) {
			for (int i = 0; i < 10; i++) {
				var chat = pool.submit(() -> {
					start.await(5, TimeUnit.SECONDS);
					return log.chat(meeting, user, () -> message(meeting));
				});
				var pen = pool.submit(() -> {
					start.await(5, TimeUnit.SECONDS);
					return log.createElement(meeting, user, this::stroke);
				});
				assertThat(List.of(chat.get(10, TimeUnit.SECONDS).seq(), pen.get(10, TimeUnit.SECONDS).seq()))
						.containsExactlyInAnyOrder(2L * i + 1, 2L * i + 2);
			}
		}
		assertThat(log.history(meeting, user, 0, null, 100).items()).hasSize(20);
		assertThat(deliveries.committed).hasSize(20);
	}
}
