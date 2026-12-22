package com.junsmins.meetingpeek.event;

import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
interface CatchUpMapper {
	record ReadState(long lastReadSeq, long latestSeq, int unreadCount, int unreadChatCount, int unreadCanvasCount) {}
	record Member(int userId, String nickname) {}

	String LAST_READ = """
			SELECT COALESCE((
			    SELECT e.sequence_no FROM my_watching_history h
			    JOIN event e ON e.event_id = h.last_read_event_id AND e.meeting_id = h.meeting_id
			    WHERE h.meeting_id = #{meetingId} AND h.user_id = #{userId}
			), 0) AS seq
			""";

	@Select(LAST_READ)
	long lastRead(int meetingId, int userId);

	@Select("WITH position AS (" + LAST_READ + """
			)
			SELECT p.seq, COALESCE((SELECT max(sequence_no) FROM event WHERE meeting_id = #{meetingId}), 0),
			       count(e.event_id)::int AS unread_count, count(*) FILTER (WHERE e.type = 'CHAT')::int AS chat_count,
			       count(*) FILTER (WHERE e.type <> 'CHAT')::int AS canvas_count
			FROM position p LEFT JOIN event e ON e.meeting_id = #{meetingId}
			    AND e.sequence_no > p.seq AND e.user_id IS DISTINCT FROM #{userId}
			GROUP BY p.seq
			""")
	ReadState state(int meetingId, int userId);

	@Select("SELECT event_id FROM event WHERE meeting_id = #{meetingId} AND sequence_no = #{seq}")
	Integer eventId(int meetingId, long seq);

	// 충돌 행을 잠근 뒤 현재 읽음 위치와 비교해 늦게 도착한 요청도 되감지 않는다.
	@Insert("""
			INSERT INTO my_watching_history AS h (user_id, meeting_id, last_read_event_id)
			VALUES (#{userId}, #{meetingId}, #{eventId})
			ON CONFLICT (user_id, meeting_id) DO UPDATE
			SET last_read_event_id = excluded.last_read_event_id, updated_at = clock_timestamp()
			WHERE (SELECT sequence_no FROM event WHERE event_id = h.last_read_event_id) < #{seq}
			""")
	void advance(int meetingId, int userId, int eventId, long seq);

	@Select("SELECT title FROM meeting WHERE meeting_id = #{meetingId}")
	String title(int meetingId);

	@Select(MeetingEventMapper.EVENTS + """
			AND e.sequence_no > #{after}
			ORDER BY e.sequence_no DESC LIMIT #{limit}
			""")
	List<MeetingEventMapper.Row> newestFirst(int meetingId, long after, Integer limit);

	@Select("""
			SELECT u.user_id, CASE WHEN u.status = 'WITHDRAWN' THEN '탈퇴한 사용자' ELSE u.nickname END
			FROM users u WHERE u.user_id IN (
			    SELECT wm.user_id FROM work_space_member wm JOIN meeting m USING (chatting_room_id)
			    WHERE m.meeting_id = #{meetingId}
			    UNION
			    SELECT user_id FROM event WHERE meeting_id = #{meetingId} AND sequence_no >= #{firstSeq}
			)
			""")
	List<Member> members(int meetingId, long firstSeq);
}
