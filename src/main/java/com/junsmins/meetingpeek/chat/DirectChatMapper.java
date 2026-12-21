package com.junsmins.meetingpeek.chat;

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

	@Select(CHAT_WITH_PEER + """
			WHERE d.first_user_id = #{userId} OR d.second_user_id = #{userId}
			ORDER BY d.chatting_room_id DESC
			""")
	List<DirectChatService.Conversation> list(int userId);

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
