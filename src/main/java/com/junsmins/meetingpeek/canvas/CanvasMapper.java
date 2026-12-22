package com.junsmins.meetingpeek.canvas;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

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
	@Select(value = """
			INSERT INTO canvas_element(meeting_id, type, data)
			VALUES (#{meetingId}, #{type}, CAST(#{data} AS jsonb)) RETURNING element_id
			""", affectData = true)
	int insert(int meetingId, String type, String data);

	@Select("""
			SELECT element_id, type, data::text, version
			FROM canvas_element WHERE meeting_id = #{meetingId} AND element_id = #{id}
			""")
	Row row(int meetingId, int id);

	@Update("""
			UPDATE canvas_element SET data = data || CAST(#{patch} AS jsonb),
			       version = version + 1, updated_at = clock_timestamp()
			WHERE meeting_id = #{meetingId} AND element_id = #{id} AND deleted_at IS NULL
			  AND version = COALESCE(#{baseVersion,jdbcType=INTEGER}, version)
			""")
	int patch(int meetingId, int id, String patch, Integer baseVersion);

	@Update("""
			UPDATE canvas_element SET deleted_at = clock_timestamp(), updated_at = clock_timestamp()
			WHERE meeting_id = #{meetingId} AND element_id = #{id} AND deleted_at IS NULL
			  AND version = #{baseVersion}
			""")
	int delete(int meetingId, int id, int baseVersion);
}
