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

	// 기준 이후 버전이 모두 기록돼 있고, 변경된 속성이 좌표뿐일 때만 통과한다.
	@Select("""
			SELECT count(DISTINCT payload -> 'version') = #{currentVersion} - #{baseVersion}
			       AND bool_and(((payload -> 'data') - ARRAY['x', 'y']) IS NOT DISTINCT FROM '{}'::jsonb)
			FROM event
			WHERE meeting_id = #{meetingId} AND element_id = #{id} AND type = 'ELEMENT_UPDATE'
			  AND jsonb_typeof(payload -> 'version') = 'number'
			  AND payload -> 'version' > to_jsonb(CAST(#{baseVersion} AS integer))
			  AND payload -> 'version' <= to_jsonb(CAST(#{currentVersion} AS integer))
			""")
	boolean onlyPositionChanged(int meetingId, int id, int baseVersion, int currentVersion);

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

	@Select("""
			SELECT element_id, type, data::text, version
			FROM canvas_element
			WHERE meeting_id = #{meetingId} AND deleted_at IS NULL AND UPPER(type) = 'ARROW'
			  AND (data #> '{startLink,elementId}' = to_jsonb(CAST(#{id} AS integer))
			    OR data #> '{endLink,elementId}' = to_jsonb(CAST(#{id} AS integer)))
			ORDER BY element_id
			""")
	List<Row> arrowsLinkedTo(int meetingId, int id);

	@Select("""
			SELECT EXISTS (
			    SELECT 1 FROM event WHERE meeting_id = #{meetingId} AND element_id = #{id}
			      AND type = 'ELEMENT_CREATE' AND user_id = #{userId}
			) AND NOT EXISTS (
			    SELECT 1 FROM event WHERE meeting_id = #{meetingId} AND element_id = #{id}
			      AND type = 'ELEMENT_UPDATE' AND user_id IS DISTINCT FROM #{userId}
			)
			""")
	boolean canUndoCreation(int meetingId, int id, int userId);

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
