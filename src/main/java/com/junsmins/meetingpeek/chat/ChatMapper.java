package com.junsmins.meetingpeek.chat;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ChatMapper {

	String MEMBERSHIP = """
			FROM work_space_member wm JOIN users u ON u.user_id = wm.user_id
			WHERE wm.chatting_room_id = #{roomId} AND wm.user_id = #{userId} AND u.status = 'ACTIVE'
			""";

	String ROOM_MESSAGES = """
			SELECT chat_id AS message_id, chatting_sender_id AS sender_id, content, client_message_id, created_at
			FROM chatting_message WHERE chatting_room_id = #{roomId}
			""";

	@Select("SELECT EXISTS (SELECT 1 " + MEMBERSHIP + ")")
	boolean isMember(@Param("roomId") int roomId, @Param("userId") int userId);

	// 방 관리와 같은 행을 먼저 잠가 전송과 멤버 변경이 겹치지 않게 한다.
	@Select("""
			SELECT ws.chatting_room_id FROM work_space ws
			WHERE ws.chatting_room_id = #{roomId} AND EXISTS (
			SELECT 1
			""" + MEMBERSHIP + ") FOR UPDATE OF ws")
	Integer lockRoomForSend(@Param("roomId") int roomId, @Param("userId") int userId);

	@Select(value = """
			INSERT INTO chatting_message (chatting_room_id, chatting_sender_id, content, client_message_id)
			VALUES (#{roomId}, #{userId}, #{request.content}, #{request.clientMessageId})
			ON CONFLICT (chatting_room_id, chatting_sender_id, client_message_id) DO NOTHING
			RETURNING chat_id AS message_id, chatting_sender_id AS sender_id, content, client_message_id, created_at
			""", affectData = true)
	ChatMessage insertMessage(@Param("roomId") int roomId, @Param("userId") int userId,
			@Param("request") ChatSendRequest request);

	@Select(ROOM_MESSAGES + "AND chatting_sender_id = #{userId} AND client_message_id = #{clientId}")
	ChatMessage findMessage(@Param("roomId") int roomId, @Param("userId") int userId,
			@Param("clientId") String clientId);

	@Select("<script>" + ROOM_MESSAGES + """
			<if test="before != null"> AND chat_id &lt; #{before}</if>
			ORDER BY chat_id DESC LIMIT #{limit}
			</script>
			""")
	List<ChatMessage> history(@Param("roomId") int roomId, @Param("before") Long before, @Param("limit") int limit);
}
