package com.junsmins.meetingpeek.meeting;

import java.util.List;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface MeetingMapper {

	String MEETINGS = """
			SELECT m.meeting_id, m.chatting_room_id, m.title, m.creator_id,
			       CASE WHEN u.status = 'WITHDRAWN' THEN '탈퇴한 사용자' ELSE u.nickname END AS creator_nickname,
			       m.created_at, m.updated_at, c.meeting_id AS meeting_chat_id,
			       (SELECT count(*)::int FROM event e
			        WHERE e.meeting_id = m.meeting_id AND e.sequence_no > COALESCE(r.sequence_no, 0)
			          AND e.user_id IS DISTINCT FROM #{userId}) AS unread_count,
			       m.minutes
			FROM meeting m
			LEFT JOIN users u ON u.user_id = m.creator_id
			LEFT JOIN meeting_chat c ON c.meeting_id = m.meeting_id
			LEFT JOIN my_watching_history h ON h.meeting_id = m.meeting_id AND h.user_id = #{userId}
			LEFT JOIN event r ON r.event_id = h.last_read_event_id AND r.meeting_id = m.meeting_id
			WHERE m.chatting_room_id = #{roomId}
			""";

	String DELETE_SCOPE = """
			chatting_room_id = #{roomId}
			<if test="meetingId != null"> AND meeting_id = #{meetingId}</if>
			""";
	String SCOPED_IDS = "SELECT meeting_id FROM meeting WHERE " + DELETE_SCOPE;

	@Select(value = """
			INSERT INTO meeting (chatting_room_id, title, creator_id)
			VALUES (#{roomId}, #{title}, #{userId})
			RETURNING meeting_id
			""", affectData = true)
	int insert(@Param("roomId") int roomId, @Param("title") String title, @Param("userId") int userId);

	@Insert("INSERT INTO meeting_chat (meeting_id) VALUES (#{meetingId})")
	void insertChat(int meetingId);

	@Select("SELECT chatting_room_id FROM meeting WHERE meeting_id=#{meetingId}")
	Integer workspaceId(int meetingId);

	@Select(MEETINGS + "ORDER BY m.updated_at DESC, m.meeting_id DESC")
	List<Meeting> list(int roomId, int userId);

	@Select(MEETINGS + "AND m.meeting_id = #{meetingId}")
	Meeting find(int roomId, int meetingId, int userId);

	@Update("""
			UPDATE meeting SET title = #{title}, updated_at = statement_timestamp()
			WHERE chatting_room_id = #{roomId} AND meeting_id = #{meetingId}
			""")
	int updateTitle(@Param("roomId") int roomId, @Param("meetingId") int meetingId, @Param("title") String title);

	@Update("""
			UPDATE meeting SET minutes = #{minutes}
			WHERE chatting_room_id = #{roomId} AND meeting_id = #{meetingId}
			""")
	int saveMinutes(int roomId, int meetingId, String minutes);

	// 호출자가 잠근 워크스페이스에서만 삭제한다. meetingId가 null이면 해당 워크스페이스의 회의 전체가 대상이다.
	default int deleteWithRecords(int roomId, Integer meetingId) {
		if (lockMeetings(roomId, meetingId).isEmpty()) {
			return 0;
		}
		lockChats(roomId, meetingId);
		deleteWatchingHistory(roomId, meetingId);
		deleteEvents(roomId, meetingId);
		deleteCanvasElements(roomId, meetingId);
		deleteChatMessages(roomId, meetingId);
		deleteChats(roomId, meetingId);
		return deleteMeetings(roomId, meetingId);
	}

	@Select("<script>" + SCOPED_IDS + " ORDER BY meeting_id FOR UPDATE</script>")
	List<Integer> lockMeetings(@Param("roomId") int roomId, @Param("meetingId") Integer meetingId);

	@Select("<script>SELECT meeting_id FROM meeting_chat WHERE meeting_id IN (" + SCOPED_IDS
			+ ") ORDER BY meeting_id FOR UPDATE</script>")
	List<Integer> lockChats(@Param("roomId") int roomId, @Param("meetingId") Integer meetingId);

	@Delete("<script>DELETE FROM my_watching_history WHERE meeting_id IN (" + SCOPED_IDS + ")</script>")
	void deleteWatchingHistory(@Param("roomId") int roomId, @Param("meetingId") Integer meetingId);

	@Delete("<script>DELETE FROM event WHERE meeting_id IN (" + SCOPED_IDS + ")</script>")
	void deleteEvents(@Param("roomId") int roomId, @Param("meetingId") Integer meetingId);

	@Delete("<script>DELETE FROM canvas_element WHERE meeting_id IN (" + SCOPED_IDS + ")</script>")
	void deleteCanvasElements(@Param("roomId") int roomId, @Param("meetingId") Integer meetingId);

	@Delete("<script>DELETE FROM meeting_chat_message WHERE meeting_id IN (" + SCOPED_IDS + ")</script>")
	void deleteChatMessages(@Param("roomId") int roomId, @Param("meetingId") Integer meetingId);

	@Delete("<script>DELETE FROM meeting_chat WHERE meeting_id IN (" + SCOPED_IDS + ")</script>")
	void deleteChats(@Param("roomId") int roomId, @Param("meetingId") Integer meetingId);

	@Delete("<script>DELETE FROM meeting WHERE " + DELETE_SCOPE + "</script>")
	int deleteMeetings(@Param("roomId") int roomId, @Param("meetingId") Integer meetingId);
}
