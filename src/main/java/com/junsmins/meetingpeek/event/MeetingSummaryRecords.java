package com.junsmins.meetingpeek.event;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.junsmins.meetingpeek.canvas.CanvasService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class MeetingSummaryRecords {
	record Context(int meetingId, String meetingTitle, List<MeetingEvent> events, Map<Integer, String> members,
			List<CanvasService.Element> canvasSnapshot) {}

	private final MeetingEventLog log;
	private final CatchUpMapper events;
	private final CanvasService canvas;

	// 같은 시점의 기록과 보드를 읽고 모델에 요청하기 전에 트랜잭션을 닫는다.
	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Context load(int meetingId, int userId) {
		log.requireMember(meetingId, userId);
		var rows = events.newestFirst(meetingId, 0, null).reversed();
		if (rows.isEmpty()) return new Context(meetingId, "", List.of(), Map.of(), List.of());
		var names = events.members(meetingId, rows.getFirst().seq()).stream()
				.collect(Collectors.toMap(CatchUpMapper.Member::userId, CatchUpMapper.Member::nickname));
		return new Context(meetingId, events.title(meetingId), rows.stream().map(log::event).toList(),
				names, canvas.current(meetingId, userId).elements());
	}
}
