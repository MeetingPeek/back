package com.junsmins.meetingpeek.agent;

import java.time.OffsetDateTime;
import java.util.List;

import org.apache.ibatis.annotations.*;

@Mapper
interface AgentMapper {
	record Invite(int inviteId, int meetingId, int ownerUserId, String ownerNickname, String serviceName,
			String mode, boolean readOnly, String rolePrompt, String status, OffsetDateTime joinedAt,
			OffsetDateTime expiresAt, OffsetDateTime claimExpiresAt, boolean expired, boolean claimExpired) {}
	record Meeting(int meetingId, String title) {}
	record Element(int elementId, String type, String text) {}
	record Message(long seq, String senderName, Integer inviteId, Integer ownerUserId, String ownerNickname,
			String serviceName, Boolean readOnly, String content, OffsetDateTime at) {}
	record Expired(int meetingId, int inviteId) {}

	// 삭제와 동일하게 워크스페이스 → 회의 → 초대 순으로 잠근다.
	@Select("""
			SELECT w.chatting_room_id FROM work_space w JOIN meeting m USING (chatting_room_id)
			WHERE m.meeting_id = #{meetingId} FOR SHARE OF w
			""")
	Integer lockWorkspace(int meetingId);

	@Select("SELECT meeting_id, title FROM meeting WHERE meeting_id = #{meetingId} AND agents_ended_at IS NULL FOR UPDATE")
	Meeting lockMeeting(int meetingId);

	@Select("""
			SELECT r.owner_id FROM chatting_room r JOIN work_space_member wm USING (chatting_room_id)
			JOIN users u ON u.user_id = wm.user_id
			WHERE r.chatting_room_id = #{roomId} AND wm.user_id = #{userId} AND u.status = 'ACTIVE'
			""")
	Integer roomOwnerForMember(int roomId, int userId);

	String LIVE = """
			a.status IN ('PENDING','CONNECTED') AND a.expires_at > statement_timestamp()
			AND (a.status = 'CONNECTED' OR a.claim_expires_at IS NULL OR a.claim_expires_at > statement_timestamp())
			""";

	@Select("""
			SELECT EXISTS (SELECT 1 FROM meeting_agent_invite a WHERE meeting_id = #{meetingId}
			AND owner_user_id = #{userId} AND service_name = #{name} AND
			""" + LIVE + ")")
	boolean duplicate(int meetingId, int userId, String name);

	@Select(value = """
			INSERT INTO meeting_agent_invite(meeting_id, owner_user_id, service_name, mode, read_only,
			                                 role_prompt, token_hash, expires_at, claim_expires_at)
			VALUES (#{meetingId}, #{userId}, #{req.serviceName}, #{req.mode}, #{req.readOnly},
			        coalesce(#{req.rolePrompt}, ''), #{hash}, statement_timestamp() + interval '2 hours',
			        CASE WHEN #{req.mode} = 'BROWSER' THEN statement_timestamp() + interval '2 hours' END)
			RETURNING invite_id
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE)
	int insert(int meetingId, int userId, AgentManagement.Create req, String hash);

	String ROW = """
			SELECT a.invite_id, a.meeting_id, a.owner_user_id, u.nickname, a.service_name, a.mode,
			       a.read_only, nullif(a.role_prompt, ''), a.status, a.joined_at, a.expires_at, a.claim_expires_at,
			       clock_timestamp() >= a.expires_at, coalesce(clock_timestamp() >= a.claim_expires_at, false)
			FROM meeting_agent_invite a JOIN users u ON u.user_id = a.owner_user_id
			""";

	@Select(ROW + """
			JOIN meeting m ON m.meeting_id = a.meeting_id
			JOIN work_space_member wm ON wm.chatting_room_id = m.chatting_room_id AND wm.user_id = a.owner_user_id
			WHERE a.meeting_id = #{meetingId} AND u.status = 'ACTIVE'
			AND (a.status = 'CONNECTED' OR a.owner_user_id = #{userId}) AND
			""" + LIVE + " ORDER BY a.invite_id")
	List<Invite> list(int meetingId, int userId);

	@Select(ROW + " WHERE a.meeting_id = #{meetingId} AND a.invite_id = #{inviteId} FOR UPDATE OF a")
	Invite lock(int meetingId, int inviteId);

	@Update("""
			UPDATE meeting_agent_invite SET mode = 'BROWSER', token_hash = #{hash},
			       claim_expires_at = expires_at WHERE invite_id = #{id}
			""")
	void switchMode(int id, String hash);

	@Update("""
			UPDATE meeting_agent_invite SET status = 'REMOVED', revoked_at = clock_timestamp()
			WHERE invite_id = #{id}
			""")
	void revoke(int id);

	@Update("UPDATE meeting SET agents_ended_at = clock_timestamp() WHERE meeting_id = #{meetingId}")
	void endParticipation(int meetingId);

	@Select(value = """
			WITH removed AS (
			    UPDATE meeting_agent_invite SET status = 'REMOVED', revoked_at = clock_timestamp()
			    WHERE meeting_id = #{meetingId} AND status IN ('PENDING', 'CONNECTED')
			    RETURNING invite_id, joined_at
			)
			SELECT invite_id FROM removed WHERE joined_at IS NOT NULL
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE)
	List<Integer> revokeAll(int meetingId);

	String KEY = """
			<choose><when test="session">session_token_hash</when><otherwise>token_hash</otherwise></choose> = #{hash}
			""";
	@Select("<script>SELECT meeting_id FROM meeting_agent_invite WHERE " + KEY + "</script>")
	Integer locate(boolean session, String hash);

	@Select("<script>" + ROW + " WHERE " + KEY + " FOR UPDATE OF a</script>")
	Invite authenticate(boolean session, String hash);

	@Update("""
			UPDATE meeting_agent_invite SET status = 'CONNECTED', joined_at = coalesce(joined_at, clock_timestamp()),
			       last_seen_at = clock_timestamp(), session_token_hash = #{hash} WHERE invite_id = #{id}
			""")
	void connect(int id, String hash);

	@Update("UPDATE meeting_agent_invite SET last_seen_at = clock_timestamp() WHERE invite_id = #{id}")
	void touch(int id);

	@Update("UPDATE meeting_agent_invite SET status = 'LEFT' WHERE invite_id = #{id}")
	void leave(int id);

	@Select(value = """
			WITH expired AS (
			    UPDATE meeting_agent_invite SET status = 'EXPIRED'
			    WHERE (status = 'CONNECTED' AND expires_at <= statement_timestamp())
			       OR (status = 'PENDING' AND (expires_at <= statement_timestamp()
			                              OR claim_expires_at <= statement_timestamp()))
			    RETURNING meeting_id, invite_id, joined_at
			)
			SELECT meeting_id, invite_id FROM expired WHERE joined_at IS NOT NULL
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE)
	List<Expired> expire();

	@Select("""
			SELECT element_id, type, coalesce(data->>'text', data->>'cells', '')
			FROM canvas_element WHERE meeting_id = #{meetingId} AND deleted_at IS NULL ORDER BY element_id
			""")
	List<Element> board(int meetingId);

	@Select("SELECT coalesce(max(sequence_no), 0) FROM event WHERE meeting_id = #{meetingId}")
	long latest(int meetingId);

	String CHATS = """
			SELECT e.sequence_no, coalesce(a.service_name, u.nickname), a.invite_id, a.owner_user_id,
			       u.nickname, a.service_name, a.read_only, c.content, e.created_at
			FROM event e JOIN meeting_chat_message c ON c.meeting_chat_id = e.meeting_chat_id
			LEFT JOIN users u ON u.user_id = e.user_id
			LEFT JOIN meeting_agent_invite a ON a.invite_id = c.agent_invite_id
			WHERE e.meeting_id = #{meetingId} AND e.type = 'CHAT'
			""";

	@Select(CHATS + " ORDER BY e.sequence_no DESC LIMIT 50")
	List<Message> recent(int meetingId);

}
