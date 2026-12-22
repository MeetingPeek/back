package com.junsmins.meetingpeek.event;

import java.time.OffsetDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
interface WorkspacePeekMapper {
	record RoomMeeting(int meetingId, String title, OffsetDateTime createdAt) {}
	record Author(int userId, String nickname) {}

	@Select("""
			SELECT EXISTS (SELECT 1 FROM work_space_member wm JOIN users u USING (user_id)
			  WHERE wm.chatting_room_id = #{roomId} AND wm.user_id = #{userId} AND u.status = 'ACTIVE')
			""")
	boolean activeMember(int roomId, int userId);

	@Select("""
			WITH terms AS (SELECT term FROM regexp_split_to_table(#{terms}, ' ') AS term WHERE term <> '')
			SELECT m.meeting_id, m.title, m.created_at
			FROM meeting m WHERE m.chatting_room_id = #{roomId}
			ORDER BY EXISTS (SELECT 1 FROM terms t WHERE strpos(lower(m.title), t.term) > 0) DESC,
			         EXISTS (
			             SELECT 1 FROM event e
			             LEFT JOIN meeting_chat_message c ON c.meeting_chat_id = e.meeting_chat_id
			             JOIN terms t ON strpos(lower(concat_ws(' ', c.content,
			                 e.payload #>> '{data,text}', e.payload #>> '{data,cells}')), t.term) > 0
			             WHERE e.meeting_id = m.meeting_id
			         ) DESC, m.created_at DESC, m.meeting_id DESC
			LIMIT 8
			""")
	List<RoomMeeting> meetings(int roomId, String terms);

	@Select(MeetingEventMapper.EVENTS + """
			ORDER BY EXISTS (
			    SELECT 1 FROM regexp_split_to_table(#{terms}, ' ') AS term
			    WHERE term <> '' AND strpos(lower(concat_ws(' ', c.content,
			        e.payload #>> '{data,text}', e.payload #>> '{data,cells}')), term) > 0
			) DESC, e.sequence_no DESC
			LIMIT 55
			""")
	List<MeetingEventMapper.Row> relevantEvents(int meetingId, String terms);

	@Select("""
			SELECT u.user_id, CASE WHEN u.status = 'WITHDRAWN' THEN '탈퇴한 사용자' ELSE u.nickname END
			FROM event e JOIN users u USING (user_id)
			WHERE e.meeting_id = #{meetingId} AND (u.nickname IS NOT NULL OR u.status = 'WITHDRAWN')
			GROUP BY u.user_id, u.status, u.nickname ORDER BY min(e.sequence_no)
			""")
	List<Author> authors(int meetingId);
}
