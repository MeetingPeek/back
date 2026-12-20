package com.junsmins.meetingpeek.canvas;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CanvasMapper {
	record Row(int elementId, String type, String data, int version) {}

	@Select("SELECT chatting_room_id FROM meeting WHERE meeting_id = #{meetingId}")
	Integer workspaceId(int meetingId);

	@Select("""
			SELECT element_id, type, data::text, version
			FROM canvas_element
			WHERE meeting_id = #{meetingId} AND deleted_at IS NULL
			ORDER BY element_id
			""")
	List<Row> elements(int meetingId);

	@Select("SELECT COALESCE(MAX(sequence_no), 0) FROM event WHERE meeting_id = #{meetingId}")
	long lastSequence(int meetingId);
}
