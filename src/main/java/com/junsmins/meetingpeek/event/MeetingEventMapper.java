package com.junsmins.meetingpeek.event;

import java.time.OffsetDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
interface MeetingEventMapper {
	record Row(long seq, String type, Integer who, Integer el, String payload, OffsetDateTime at) {}
	record NamedRow(long seq, String type, Integer who, Integer el, String payload, OffsetDateTime at, String nickname) {}
	record Element(String type, String data, int version, boolean deleted) {}

	@Select("SELECT chatting_room_id FROM meeting WHERE meeting_id = #{meetingId}")
	Integer workspace(int meetingId);

	@Select("""
			SELECT EXISTS (
			    SELECT 1 FROM meeting m JOIN work_space_member wm USING (chatting_room_id)
			    JOIN users u ON u.user_id = wm.user_id
			    WHERE m.meeting_id = #{meetingId} AND wm.user_id = #{userId} AND u.status = 'ACTIVE'
			)
			""")
	boolean activeMember(int meetingId, int userId);

	// 방 삭제·멤버 변경과 잠금 순서를 맞춘다. 다른 회의의 쓰기끼리는 공유 잠금이 호환된다.
	@Select("""
			SELECT w.chatting_room_id FROM work_space w
			JOIN meeting m USING (chatting_room_id)
			WHERE m.meeting_id = #{meetingId} FOR SHARE OF w
			""")
	Integer lockWorkspace(int meetingId);

	@Select("SELECT meeting_id FROM meeting WHERE meeting_id = #{meetingId} FOR UPDATE")
	Integer lockMeeting(int meetingId);

	@Select("""
			SELECT meeting_chat_id FROM meeting_chat_message
			WHERE meeting_id = #{meetingId} AND meeting_chat_id = #{messageId} AND meeting_chat_sender_id = #{userId}
			""")
	Integer ownMessage(@Param("meetingId") int meetingId, @Param("messageId") int messageId, @Param("userId") int userId);

	@Select("""
			SELECT type, data::text, version, deleted_at IS NOT NULL
			FROM canvas_element WHERE meeting_id = #{meetingId} AND element_id = #{elementId}
			""")
	@Options(flushCache = Options.FlushCachePolicy.TRUE)
	Element element(@Param("meetingId") int meetingId, @Param("elementId") int elementId);

	record SourceEvent(String type, long seq) {}

	@Select("""
			SELECT c.type, e.sequence_no
			FROM event e JOIN canvas_element c USING (meeting_id, element_id)
			WHERE e.meeting_id = #{meetingId} AND e.element_id = #{elementId} AND e.sequence_no <= #{until}
			ORDER BY e.sequence_no DESC LIMIT 1
			""")
	SourceEvent sourceEvent(@Param("meetingId") int meetingId, @Param("elementId") int elementId,
			@Param("until") long until);

	// 회의 행을 잠근 뒤 별도 SQL에서 직전 커밋까지 읽는다. 롤백된 번호는 소비하지 않는다.
	@Select(value = """
			INSERT INTO event (meeting_id, sequence_no, type, user_id, element_id, meeting_chat_id, payload, created_at,
			                   operation_id, operation_hash)
			SELECT #{meetingId}, COALESCE(MAX(sequence_no), 0) + 1, #{type}, #{userId},
			       #{elementId}, #{messageId}, CAST(#{payload} AS jsonb), clock_timestamp(),
			       #{op.id}, sha256(convert_to(CAST(#{op.body} AS jsonb)::text, 'UTF8'))
			FROM event WHERE meeting_id = #{meetingId}
			RETURNING sequence_no
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE)
	long append(@Param("meetingId") int meetingId, @Param("userId") int userId, @Param("type") String type,
			@Param("elementId") Integer elementId, @Param("messageId") Integer messageId, @Param("payload") String payload,
			@Param("op") MeetingEventLog.Operation op);

	String EVENT_FIELDS = """
			SELECT e.sequence_no, e.type, e.user_id, e.element_id,
			       CASE WHEN e.type = 'CHAT'
			            THEN jsonb_build_object('messageId', e.meeting_chat_id, 'content', c.content)
			                 || CASE WHEN c.agent_invite_id IS NULL THEN '{}'::jsonb ELSE
			                    jsonb_build_object('agent', jsonb_build_object(
			                        'inviteId', a.invite_id, 'ownerUserId', a.owner_user_id,
			                        'ownerNickname', CASE WHEN u.status = 'WITHDRAWN' THEN '탈퇴한 사용자' ELSE u.nickname END,
			                        'serviceName', a.service_name,
			                        'readOnly', a.read_only)) END
			            ELSE e.payload END::text, e.created_at
			""";
	String EVENT_FROM = """
			FROM event e LEFT JOIN meeting_chat_message c
			  ON c.meeting_id = e.meeting_id AND c.meeting_chat_id = e.meeting_chat_id
			LEFT JOIN meeting_agent_invite a ON a.invite_id = c.agent_invite_id
			LEFT JOIN users u ON u.user_id = e.user_id
			WHERE e.meeting_id = #{meetingId}
			""";
	String EVENTS = EVENT_FIELDS + EVENT_FROM;
	String NAMED_EVENTS = EVENT_FIELDS + """
			, coalesce(a.service_name, CASE WHEN u.status = 'ACTIVE' THEN nullif(trim(u.nickname), '') END, '참여자')
			""" + EVENT_FROM;

	@Select(NAMED_EVENTS + " AND e.type = 'CHAT' ORDER BY e.sequence_no DESC LIMIT 50")
	List<NamedRow> recentChats(int meetingId);

	@Select(NAMED_EVENTS + " AND e.sequence_no > #{after} ORDER BY e.sequence_no LIMIT #{limit}")
	List<NamedRow> namedRange(int meetingId, long after, int limit);

	@Select(EVENTS + "AND e.meeting_chat_id = #{messageId} AND e.type = 'CHAT'")
	Row previousChat(@Param("meetingId") int meetingId, @Param("messageId") int messageId);

	@Select("""
			SELECT CASE WHEN operation_hash = sha256(convert_to(CAST(#{op.body} AS jsonb)::text, 'UTF8'))
			            THEN sequence_no ELSE -1 END
			FROM event WHERE meeting_id = #{meetingId} AND user_id = #{userId} AND operation_id = #{op.id}
			""")
	Long previousOperation(int meetingId, int userId, MeetingEventLog.Operation op);

	@Select(EVENTS + """
			AND e.sequence_no > #{after} AND e.sequence_no <= #{until}
			ORDER BY e.sequence_no LIMIT #{limit}
			""")
	List<Row> range(@Param("meetingId") int meetingId, @Param("after") long after,
			@Param("until") long until, @Param("limit") int limit);
}
