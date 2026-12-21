package com.junsmins.meetingpeek.event;

import java.time.OffsetDateTime;

import tools.jackson.databind.JsonNode;

public record MeetingEvent(long seq, String type, Integer who, Integer el, JsonNode payload, OffsetDateTime at) {
}
