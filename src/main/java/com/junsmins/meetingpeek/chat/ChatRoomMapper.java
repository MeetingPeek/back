package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ChatRoomMapper {

	String ROOM_COLUMNS = "r.chatting_room_id, r.chatting_room_name, r.owner_id, r.created_at";
	String MEETINGS_IN_ROOM = "SELECT meeting_id FROM meeting WHERE chatting_room_id = #{roomId}";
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
			RETURNING chatting_room_id, chatting_room_name, owner_id, created_at
			""", affectData = true)
	ChatRoom insertRoom(@Param("name") String name, @Param("ownerId") int ownerId);

	@Insert("INSERT INTO work_space (chatting_room_id) VALUES (#{roomId})")
	void insertWorkspace(int roomId);

	@Insert("""
			INSERT INTO work_space_member (chatting_room_id, user_id) VALUES (#{roomId}, #{userId})
			ON CONFLICT (chatting_room_id, user_id) DO NOTHING
			""")
	void insertMember(@Param("roomId") int roomId, @Param("userId") int userId);

	@Select("SELECT " + ROOM_COLUMNS + """
			 FROM chatting_room r JOIN work_space_member wm ON wm.chatting_room_id = r.chatting_room_id
			WHERE wm.user_id = #{userId}
			ORDER BY r.created_at DESC, r.chatting_room_id DESC
			""")
	List<ChatRoom> listForUser(int userId);

	@Select("SELECT chatting_room_id FROM work_space WHERE chatting_room_id = #{roomId} FOR UPDATE")
	Integer lockWorkspace(int roomId);

	@Select("SELECT " + ROOM_COLUMNS + " FROM chatting_room r WHERE r.chatting_room_id = #{roomId}")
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

	@Insert("""
			INSERT INTO chatting_room_invitation (chatting_room_id, requester_user_id, token_hash, expires_at)
			VALUES (#{roomId}, #{userId}, #{tokenHash}, #{expiresAt})
			""")
	void insertInvite(@Param("roomId") int roomId, @Param("userId") int userId,
			@Param("tokenHash") String tokenHash, @Param("expiresAt") OffsetDateTime expiresAt);

	@Select("""
			SELECT invitation_id, chatting_room_id, receiver_user_id, status, expires_at
			FROM chatting_room_invitation WHERE token_hash = #{tokenHash}
			""")
	Invite findInvite(String tokenHash);

	@Select("""
			SELECT invitation_id, chatting_room_id, receiver_user_id, status, expires_at
			FROM chatting_room_invitation WHERE token_hash = #{tokenHash} FOR UPDATE
			""")
	Invite lockInvite(String tokenHash);

	@Update("""
			UPDATE chatting_room_invitation SET receiver_user_id = #{userId}, status = #{status}, responded_at = now()
			WHERE invitation_id = #{inviteId}
			""")
	void respondToInvite(@Param("inviteId") int inviteId, @Param("userId") int userId, @Param("status") String status);

	@Select(MEETINGS_IN_ROOM + " ORDER BY meeting_id FOR UPDATE")
	List<Integer> lockMeetings(int roomId);

	@Select("SELECT meeting_id FROM meeting_chat WHERE meeting_id IN (" + MEETINGS_IN_ROOM + ") ORDER BY meeting_id FOR UPDATE")
	List<Integer> lockMeetingChats(int roomId);

	@Delete("DELETE FROM my_watching_history WHERE meeting_id IN (" + MEETINGS_IN_ROOM + ")")
	void deleteWatchingHistory(int roomId);

	@Delete("DELETE FROM event WHERE meeting_id IN (" + MEETINGS_IN_ROOM + ")")
	void deleteEvents(int roomId);

	@Delete("DELETE FROM canvas_element WHERE meeting_id IN (" + MEETINGS_IN_ROOM + ")")
	void deleteCanvasElements(int roomId);

	@Delete("DELETE FROM meeting_chat_message WHERE meeting_id IN (" + MEETINGS_IN_ROOM + ")")
	void deleteMeetingMessages(int roomId);

	@Delete("DELETE FROM meeting_chat WHERE meeting_id IN (" + MEETINGS_IN_ROOM + ")")
	void deleteMeetingChats(int roomId);

	@Delete("DELETE FROM meeting WHERE chatting_room_id = #{roomId}")
	void deleteMeetings(int roomId);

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

	record Invite(int invitationId, int chatroomId, Integer receiverUserId, String status, OffsetDateTime expiresAt) {
	}
}
