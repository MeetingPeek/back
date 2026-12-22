package com.junsmins.meetingpeek.event;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import com.junsmins.meetingpeek.ai.AiClient;
import com.junsmins.meetingpeek.canvas.CanvasService;
import com.junsmins.meetingpeek.common.error.ApiException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
@RequiredArgsConstructor
class CatchUpService {
	enum Mode { UNREAD, ALL }
	record Request(Mode mode, @PositiveOrZero Long afterSeq, @Positive @Max(12) Integer maxItems) {}
	record AiRequest(int meetingId, String meetingTitle, List<MeetingEvent> events, Map<Integer, String> members,
			List<CanvasService.Element> canvasSnapshot, int maxItems) {}

	private final MeetingEventLog log;
	private final MeetingEventMapper events;
	private final CatchUpMapper mapper;
	private final CanvasService canvas;
	private final AiClient ai;

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	long lastRead(int meetingId, int userId) {
		log.requireMember(meetingId, userId);
		return mapper.lastRead(meetingId, userId);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	CatchUpMapper.ReadState state(int meetingId, int userId) {
		log.requireMember(meetingId, userId);
		return mapper.state(meetingId, userId);
	}

	@Transactional
	void advance(int meetingId, int userId, long seq) {
		events.lockWorkspace(meetingId);
		log.requireMember(meetingId, userId);
		Integer id = mapper.eventId(meetingId, seq);
		if (id == null) throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "회의 이벤트를 찾을 수 없습니다.");
		mapper.advance(meetingId, userId, id, seq);
	}

	@Transactional
	CatchUpMapper.ReadState updateState(int meetingId, int userId, long seq) {
		advance(meetingId, userId, seq);
		return mapper.state(meetingId, userId);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	SseEmitter stream(int meetingId, int userId, Request request) throws IOException {
		log.requireMember(meetingId, userId);
		boolean explicit = request.afterSeq() != null;
		boolean unread = !explicit && request.mode() != Mode.ALL;
		long after = explicit ? request.afterSeq() : unread ? mapper.lastRead(meetingId, userId) : 0L;
		// 입장 시점의 afterSeq를 보낸 경우 저장된 읽음 위치와 무관하게 전체 범위를 전달한다.
		var rows = mapper.newestFirst(meetingId, after, explicit ? null : 1000);
		if (rows.isEmpty()) return empty(after);
		if (unread && rows.stream().allMatch(row -> Objects.equals(row.who(), userId))) {
			return empty(rows.getFirst().seq());
		}

		var items = rows.reversed().stream().map(log::event).toList();
		var members = mapper.members(meetingId, items.getFirst().seq()).stream()
				.collect(Collectors.toMap(CatchUpMapper.Member::userId, CatchUpMapper.Member::nickname));
		return ai.stream("/internal/ai/catch-up", new AiRequest(meetingId, mapper.title(meetingId), items,
				members, canvas.current(meetingId, userId).elements(), Objects.requireNonNullElse(request.maxItems(), 6)));
	}

	private SseEmitter empty(long untilSeq) throws IOException {
		var emitter = new SseEmitter();
		emitter.send(SseEmitter.event().name("done").data(Map.of(
				"untilSeq", untilSeq, "totalEvents", 0, "compressedLines", 0, "droppedNoiseEvents", 0,
				"mergedEvents", 0, "strategy", "empty", "empty", true, "message", "새로운 내용이 없습니다.")));
		emitter.complete();
		return emitter;
	}
}
