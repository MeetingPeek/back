package com.junsmins.meetingpeek.chat;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
interface MeetingChatMapper {

	record SavedMessage(int messageId, String content) {}

	@Select("""
			SELECT meeting_chat_id, content FROM meeting_chat_message
			WHERE meeting_id = #{meetingId} AND meeting_chat_sender_id = #{userId}
			  AND client_message_id = #{clientMessageId}
			""")
	SavedMessage find(@Param("meetingId") int meetingId, @Param("userId") int userId,
			@Param("clientMessageId") String clientMessageId);

	@Select(value = """
			INSERT INTO meeting_chat_message (meeting_id, meeting_chat_sender_id, content, client_message_id)
			VALUES (#{meetingId}, #{userId}, #{request.content}, #{request.clientMessageId})
			RETURNING meeting_chat_id
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE)
	int insert(@Param("meetingId") int meetingId, @Param("userId") int userId,
			@Param("request") ChatSendRequest request);
}
