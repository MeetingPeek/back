package com.junsmins.meetingpeek.event;

import java.time.OffsetDateTime;
import java.util.List;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class AgentEventReader {
	private final MeetingEventMapper mapper;
	private final ObjectMapper json;

	public record Item(long seq, String type, Integer who, Integer el, JsonNode payload, OffsetDateTime at,
			String nickname) {}
	public record Page(List<Item> items, long nextAfter, boolean hasMore) {}

	public List<Item> recentChats(int meetingId) {
		return mapper.recentChats(meetingId).reversed().stream().map(this::item).toList();
	}

	public Page events(int meetingId, long after, int limit) {
		var rows = mapper.namedRange(meetingId, after, limit + 1);
		var items = rows.stream().limit(limit).map(this::item).toList();
		return new Page(items, items.isEmpty() ? after : items.getLast().seq(), rows.size() > limit);
	}

	private Item item(MeetingEventMapper.NamedRow row) {
		return new Item(row.seq(), row.type(), row.who(), row.el(),
				row.payload() == null ? null : json.readTree(row.payload()), row.at(), row.nickname());
	}
}
