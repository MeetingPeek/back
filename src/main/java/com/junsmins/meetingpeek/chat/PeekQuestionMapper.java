package com.junsmins.meetingpeek.chat;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
interface PeekQuestionMapper {
	record Question(int questionId, int roomId, Integer userId, String content) {}

	@Insert("INSERT INTO workspace_peek_question (question_id) VALUES (#{questionId}) ON CONFLICT DO NOTHING")
	void enqueue(int questionId);

	@Select(value = """
			WITH next AS (
			    SELECT question_id FROM workspace_peek_question
			    WHERE lease_until <= clock_timestamp()
			    ORDER BY question_id LIMIT 1 FOR UPDATE SKIP LOCKED
			)
			UPDATE workspace_peek_question q
			SET lease_token = CAST(#{token} AS uuid), lease_until = clock_timestamp() + interval '2 minutes'
			FROM next n, chatting_message m
			WHERE q.question_id = n.question_id AND m.chat_id = n.question_id
			RETURNING q.question_id, m.chatting_room_id AS room_id, m.chatting_sender_id AS user_id, m.content
			""", affectData = true)
	Question claim(String token);

	@Delete("DELETE FROM workspace_peek_question WHERE question_id = #{questionId} AND lease_token = CAST(#{token} AS uuid)")
	int finish(int questionId, String token);

	@Select(value = """
			INSERT INTO chatting_message (chatting_room_id, content, peek_cards)
			VALUES (#{roomId}, #{content}, CAST(#{cards} AS jsonb))
			RETURNING chat_id AS message_id, chatting_sender_id AS sender_id, content, client_message_id, created_at
			""", affectData = true)
	ChatMessage answer(int roomId, String content, String cards);
}
