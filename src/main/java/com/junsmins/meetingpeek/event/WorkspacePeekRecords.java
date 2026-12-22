package com.junsmins.meetingpeek.event;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class WorkspacePeekRecords {
	private static final Set<String> COMMON = Set.of("회의", "회의록", "워크스페이스", "정리", "최근", "이전", "지난",
			"어떤", "누가", "알려줘", "보여줘", "참여", "결정", "내용");

	public record Candidate(int meetingId, String meetingTitle, OffsetDateTime createdAt,
			List<MeetingEvent> events, Map<Integer, String> members) {}
	public record Context(String question, List<Candidate> meetings) {}

	private final WorkspacePeekMapper mapper;
	private final MeetingEventLog events;

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Context load(int roomId, int userId, String question) {
		if (!mapper.activeMember(roomId, userId)) return new Context(question, List.of());
		String terms = Arrays.stream(question.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
				.map(word -> word.replaceFirst("(에서|까지|으로|은|는|이|가|을|를|에|의)$", ""))
				.filter(word -> word.length() >= 2 && !COMMON.contains(word)).distinct().limit(12)
				.collect(Collectors.joining(" "));
		var candidates = mapper.meetings(roomId, terms).stream().map(meeting -> {
			var rows = mapper.relevantEvents(meeting.meetingId(), terms).stream()
					.sorted(Comparator.comparingLong(MeetingEventMapper.Row::seq)).map(events::event).toList();
			var authors = mapper.authors(meeting.meetingId()).stream()
					.collect(Collectors.toMap(WorkspacePeekMapper.Author::userId, WorkspacePeekMapper.Author::nickname));
			return new Candidate(meeting.meetingId(), meeting.title(), meeting.createdAt(), rows, authors);
		}).toList();
		return new Context(question, candidates);
	}
}
