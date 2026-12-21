package com.junsmins.meetingpeek.chat;

import java.time.OffsetDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface DirectChatMapper {

	String CHAT_WITH_PEER = """
			SELECT d.chatting_room_id, peer.user_id, peer.nickname
			FROM direct_chat d
			JOIN users peer ON peer.user_id = CASE WHEN d.first_user_id = #{userId}
				THEN d.second_user_id ELSE d.first_user_id END
			""";

	record Summary(int roomId, int userId, String nickname, Integer messageId, String content,
			Integer senderUserId, OffsetDateTime at, long unreadCount) {}

	@Select("""
			SELECT d.chatting_room_id, peer.user_id, peer.nickname,
			       last.chat_id, last.content, last.chatting_sender_id, last.created_at,
			       (SELECT count(*) FROM chatting_message m
			        WHERE m.chatting_room_id = d.chatting_room_id AND m.chatting_sender_id = peer.user_id
			        AND m.chat_id > COALESCE(r.last_message_id, 0))
			FROM direct_chat d
			JOIN users peer ON peer.user_id = CASE WHEN d.first_user_id = #{userId}
				THEN d.second_user_id ELSE d.first_user_id END
			LEFT JOIN direct_chat_read r ON r.chatting_room_id = d.chatting_room_id AND r.user_id = #{userId}
			LEFT JOIN LATERAL (
				SELECT chat_id, content, chatting_sender_id, created_at FROM chatting_message
				WHERE chatting_room_id = d.chatting_room_id ORDER BY chat_id DESC LIMIT 1
			) last ON true
			WHERE d.first_user_id = #{userId} OR d.second_user_id = #{userId}
			ORDER BY last.chat_id DESC NULLS LAST, d.chatting_room_id DESC
			""")
	List<Summary> list(int userId);

	@Select("SELECT EXISTS (SELECT 1 FROM chatting_message WHERE chatting_room_id=#{roomId} AND chat_id=#{messageId})")
	boolean containsMessage(@Param("roomId") int roomId, @Param("messageId") int messageId);

	@Insert("""
			INSERT INTO direct_chat_read (chatting_room_id, user_id, last_message_id)
			VALUES (#{roomId}, #{userId}, #{messageId})
			ON CONFLICT (chatting_room_id, user_id) DO UPDATE SET last_message_id = EXCLUDED.last_message_id
			WHERE direct_chat_read.last_message_id < EXCLUDED.last_message_id
			""")
	int advanceRead(@Param("roomId") int roomId, @Param("userId") int userId, @Param("messageId") int messageId);

	@Select("""
			SELECT r.chatting_room_id, r.last_message_id,
			       (SELECT count(*) FROM chatting_message m WHERE m.chatting_room_id=r.chatting_room_id
			        AND m.chatting_sender_id=#{peer} AND m.chat_id > r.last_message_id)
			FROM direct_chat_read r WHERE r.chatting_room_id=#{roomId} AND r.user_id=#{userId}
			""")
	DirectChatService.ReadState readState(@Param("roomId") int roomId, @Param("userId") int userId,
			@Param("peer") int peer);

	@Select(CHAT_WITH_PEER + """
			WHERE d.first_user_id = LEAST(#{userId}, #{friendId})
			AND d.second_user_id = GREATEST(#{userId}, #{friendId})
			""")
	DirectChatService.Conversation find(@Param("userId") int userId, @Param("friendId") int friendId);

	// 양쪽에서 동시에 시작해도 동일한 순서로 잠근 뒤 방을 조회한다.
	@Select("""
			SELECT user_id FROM users WHERE user_id IN (#{userId}, #{friendId}) AND status = 'ACTIVE'
			ORDER BY user_id FOR UPDATE
			""")
	List<Integer> lockParticipants(@Param("userId") int userId, @Param("friendId") int friendId);

	@Insert("""
			INSERT INTO direct_chat (chatting_room_id, first_user_id, second_user_id)
			VALUES (#{roomId}, LEAST(#{userId}, #{friendId}), GREATEST(#{userId}, #{friendId}))
			""")
	void insert(@Param("roomId") int roomId, @Param("userId") int userId, @Param("friendId") int friendId);
}
