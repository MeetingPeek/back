package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ChatRoomMapper {

	String ROOM_COLUMNS = "r.chatting_room_id, r.chatting_room_name, r.owner_id, r.created_at, last.chat_id AS last_message_id";
	String LAST_ROOM_MESSAGE = """
			 LEFT JOIN LATERAL (SELECT chat_id FROM chatting_message
			                    WHERE chatting_room_id = r.chatting_room_id
			                    ORDER BY chat_id DESC LIMIT 1) last ON true
			""";
	String MEMBERS = """
			SELECT u.user_id, u.nickname, r.owner_id = u.user_id AS owner, wm.joined_at
			FROM work_space_member wm
			JOIN users u ON u.user_id = wm.user_id
			JOIN chatting_room r ON r.chatting_room_id = wm.chatting_room_id
			WHERE wm.chatting_room_id = #{roomId} AND u.status = 'ACTIVE'
			""";

	@Select("SELECT EXISTS (SELECT 1 FROM users WHERE user_id = #{userId} AND status = 'ACTIVE')")
	boolean isActiveUser(int userId);

	@Select(value = """
			INSERT INTO chatting_room (chatting_room_name, owner_id) VALUES (#{name}, #{ownerId})
			RETURNING chatting_room_id, chatting_room_name, owner_id, created_at, NULL::integer AS last_message_id,
			          0::bigint AS activity_id, 0::bigint AS seen_activity_id
			""", affectData = true)
	ChatRoom insertRoom(@Param("name") String name, @Param("ownerId") int ownerId);

	@Insert("INSERT INTO work_space (chatting_room_id) VALUES (#{roomId})")
	void insertWorkspace(int roomId);

	@Insert("""
			INSERT INTO work_space_member (chatting_room_id, user_id) VALUES (#{roomId}, #{userId})
			ON CONFLICT (chatting_room_id, user_id) DO NOTHING
			""")
	void insertMember(@Param("roomId") int roomId, @Param("userId") int userId);

	@Select("SELECT " + ROOM_COLUMNS + ", wm.activity_id, wm.seen_activity_id" + """
			 FROM chatting_room r JOIN work_space_member wm ON wm.chatting_room_id = r.chatting_room_id
			""" + LAST_ROOM_MESSAGE + """
			WHERE wm.user_id = #{userId}
			ORDER BY last.chat_id DESC NULLS LAST, r.created_at DESC, r.chatting_room_id DESC
			""")
	List<ChatRoom> listForUser(int userId);

	record ActivityRecipient(int userId, long activityId) {}

	@Select(value = """
			WITH revision AS (SELECT nextval('workspace_activity_seq') AS id)
			UPDATE work_space_member wm
			   SET activity_id = GREATEST(wm.activity_id, revision.id)
			  FROM revision, users u
			 WHERE wm.chatting_room_id = #{roomId}
			   AND wm.user_id = u.user_id AND u.status = 'ACTIVE'
			   AND wm.user_id IS DISTINCT FROM #{actorId,jdbcType=INTEGER}
			RETURNING wm.user_id, wm.activity_id
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	List<ActivityRecipient> recordActivity(@Param("roomId") int roomId, @Param("actorId") Integer actorId);

	@Select(value = """
			UPDATE work_space_member wm
			   SET seen_activity_id = GREATEST(wm.seen_activity_id, LEAST(wm.activity_id, #{activityId}))
			 WHERE wm.chatting_room_id = #{roomId} AND wm.user_id = #{userId}
			   AND EXISTS (SELECT 1 FROM users WHERE user_id = #{userId} AND status = 'ACTIVE')
			RETURNING wm.seen_activity_id
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	Long readActivity(@Param("roomId") int roomId, @Param("userId") int userId, @Param("activityId") long activityId);

	@Select("SELECT chatting_room_id FROM work_space WHERE chatting_room_id = #{roomId} FOR UPDATE")
	Integer lockWorkspace(int roomId);

	@Select("""
			SELECT r.owner_id FROM work_space ws JOIN chatting_room r USING (chatting_room_id)
			WHERE ws.chatting_room_id = #{roomId}
			""")
	Integer findWorkspaceOwner(int roomId);

	@Select("SELECT " + ROOM_COLUMNS + ", 0::bigint AS activity_id, 0::bigint AS seen_activity_id" + """
			 FROM chatting_room r JOIN work_space ws USING (chatting_room_id)
			""" + LAST_ROOM_MESSAGE + "WHERE r.chatting_room_id = #{roomId}")
	ChatRoom findRoom(int roomId);

	@Select(MEMBERS + "ORDER BY owner DESC, wm.joined_at, u.user_id")
	List<ChatRoom.Member> listMembers(int roomId);

	@Select(MEMBERS + "AND u.user_id = #{userId}")
	ChatRoom.Member findMember(@Param("roomId") int roomId, @Param("userId") int userId);

	@Select("SELECT COUNT(*) FROM work_space_member WHERE chatting_room_id = #{roomId}")
	int countMembers(int roomId);

	@Update("UPDATE chatting_room SET owner_id = #{ownerId} WHERE chatting_room_id = #{roomId}")
	void updateOwner(@Param("roomId") int roomId, @Param("ownerId") int ownerId);

	@Delete("DELETE FROM work_space_member WHERE chatting_room_id = #{roomId} AND user_id = #{userId}")
	void deleteMember(@Param("roomId") int roomId, @Param("userId") int userId);

	@Select("""
			SELECT invitation_id, chatting_room_id, requester_user_id, receiver_user_id, status, expires_at
			FROM chatting_room_invitation WHERE token_hash = #{tokenHash}
			""")
	Invite findInvite(String tokenHash);

	@Select("""
			SELECT invitation_id, chatting_room_id, requester_user_id, receiver_user_id, status, expires_at
			FROM chatting_room_invitation WHERE token_hash = #{tokenHash} FOR UPDATE
			""")
	Invite lockInvite(String tokenHash);

	@Update("""
			UPDATE chatting_room_invitation SET receiver_user_id = #{userId}, status = #{status}, responded_at = now()
			WHERE invitation_id = #{inviteId}
			""")
	void respondToInvite(@Param("inviteId") int inviteId, @Param("userId") int userId, @Param("status") String status);

	@Select("""
			SELECT EXISTS (SELECT 1 FROM friend f JOIN users u ON u.user_id = #{receiver}
			WHERE u.status = 'ACTIVE' AND f.status = 'ACCEPTED'
			AND ((f.requester_user_id = #{sender} AND f.receiver_user_id = #{receiver})
			  OR (f.requester_user_id = #{receiver} AND f.receiver_user_id = #{sender})))
			""")
	boolean areFriends(@Param("sender") int sender, @Param("receiver") int receiver);

	@Select("""
			SELECT EXISTS (SELECT 1 FROM chatting_room_invitation
			WHERE chatting_room_id = #{roomId} AND receiver_user_id = #{receiver}
			AND status = 'PENDING' AND expires_at > now())
			""")
	boolean hasPendingInvite(@Param("roomId") int roomId, @Param("receiver") int receiver);

	@Select("""
			SELECT receiver_user_id, requester_user_id, expires_at
			FROM chatting_room_invitation
			WHERE chatting_room_id = #{roomId} AND receiver_user_id IS NOT NULL
			  AND status = 'PENDING' AND expires_at > now()
			ORDER BY created_at DESC, invitation_id DESC
			""")
	List<ChatRoomService.PendingDirectInvite> pendingInvites(int roomId);

	@Select(value = """
			INSERT INTO chatting_room_invitation
				(chatting_room_id, requester_user_id, receiver_user_id, token_hash, expires_at)
			VALUES (#{roomId}, #{sender}, #{receiver}, #{tokenHash}, #{expiresAt})
			RETURNING invitation_id
			""", affectData = true)
	int insertInvite(@Param("roomId") int roomId, @Param("sender") int sender,
			@Param("receiver") Integer receiver, @Param("tokenHash") String tokenHash,
			@Param("expiresAt") OffsetDateTime expiresAt);

	@Select("""
			SELECT i.invitation_id, i.chatting_room_id, r.chatting_room_name, i.requester_user_id,
			       u.nickname, i.expires_at
			FROM chatting_room_invitation i JOIN chatting_room r USING (chatting_room_id)
			JOIN users u ON u.user_id = i.requester_user_id
			WHERE i.receiver_user_id = #{userId} AND i.status = 'PENDING' AND i.expires_at > now()
			ORDER BY i.created_at DESC, i.invitation_id DESC
			""")
	List<PendingInvite> receivedInvites(int userId);

	@Select("""
			SELECT token_hash FROM chatting_room_invitation
			WHERE invitation_id = #{id} AND receiver_user_id = #{userId}
			""")
	String directInviteHash(@Param("id") int id, @Param("userId") int userId);

	@Update("""
			UPDATE chatting_room_invitation SET status = 'ACCEPTED', responded_at = now()
			WHERE chatting_room_id = #{roomId} AND receiver_user_id = #{userId}
			AND status = 'PENDING' AND expires_at > now()
			""")
	void acceptPendingInvites(@Param("roomId") int roomId, @Param("userId") int userId);

	record PendingInvite(int id, int chatroomId, String name, int requesterUserId, String nickname,
			OffsetDateTime expiresAt) {}

	@Delete("DELETE FROM chatting_message WHERE chatting_room_id = #{roomId}")
	void deleteMessages(int roomId);

	@Delete("DELETE FROM chatting_room_invitation WHERE chatting_room_id = #{roomId}")
	void deleteInvitations(int roomId);

	@Delete("DELETE FROM work_space_member WHERE chatting_room_id = #{roomId}")
	void deleteMembers(int roomId);

	@Delete("DELETE FROM work_space WHERE chatting_room_id = #{roomId}")
	void deleteWorkspace(int roomId);

	@Delete("DELETE FROM chatting_room WHERE chatting_room_id = #{roomId}")
	void deleteRoom(int roomId);

	record Invite(int invitationId, int chatroomId, int requesterUserId, Integer receiverUserId,
			String status, OffsetDateTime expiresAt) {
	}
}
