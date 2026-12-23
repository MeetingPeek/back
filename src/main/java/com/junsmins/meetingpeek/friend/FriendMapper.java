package com.junsmins.meetingpeek.friend;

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
public interface FriendMapper {
	record Member(int userId, String loginId, String nickname) {}
	record FriendRow(int userId, String loginId, String nickname, OffsetDateTime lastSeenAt) {}
	record Incoming(int requesterUserId, String loginId, String nickname, OffsetDateTime createdAt) {}
	record Sent(int receiverUserId, OffsetDateTime createdAt) {}

	// 서로 동시에 신청해도 같은 순서로 두 사용자를 잠근 뒤 관계를 확인한다.
	@Select("""
			SELECT user_id, login_id, nickname FROM users
			WHERE status='ACTIVE' AND (user_id=#{sender} OR login_id=#{loginId} OR user_id=#{receiver})
			ORDER BY user_id FOR UPDATE
			""")
	List<Member> lockParticipants(@Param("sender") int sender, @Param("loginId") String loginId,
			@Param("receiver") Integer receiver);

	@Select("""
			SELECT EXISTS (SELECT 1 FROM friend WHERE status IN ('PENDING', 'ACCEPTED')
			AND ((requester_user_id=#{sender} AND receiver_user_id=#{receiver})
			  OR (requester_user_id=#{receiver} AND receiver_user_id=#{sender})))
			""")
	boolean hasRelationship(@Param("sender") int sender, @Param("receiver") int receiver);

	@Insert("""
			INSERT INTO friend (requester_user_id, receiver_user_id) VALUES (#{sender}, #{receiver})
			ON CONFLICT (requester_user_id, receiver_user_id) DO UPDATE
			SET status='PENDING', created_at=now(), responded_at=NULL WHERE friend.status='REJECTED'
			""")
	int request(@Param("sender") int sender, @Param("receiver") int receiver);

	@Select("""
			SELECT u.user_id, u.login_id, u.nickname, f.created_at
			FROM friend f JOIN users u ON u.user_id=f.requester_user_id
			WHERE f.receiver_user_id=#{userId} AND f.status='PENDING' AND u.status='ACTIVE'
			ORDER BY f.created_at DESC, u.user_id
			""")
	List<Incoming> incoming(@Param("userId") int userId);

	@Select("""
			SELECT f.receiver_user_id, f.created_at FROM friend f JOIN users u ON u.user_id=f.receiver_user_id
			WHERE f.requester_user_id=#{userId} AND f.status='PENDING' AND u.status='ACTIVE'
			ORDER BY f.created_at DESC, f.receiver_user_id
			""")
	List<Sent> sent(int userId);

	@Update("""
			UPDATE friend SET status=#{status}, responded_at=now()
			WHERE requester_user_id=#{sender} AND receiver_user_id=#{receiver} AND status='PENDING'
			""")
	int respond(@Param("sender") int sender, @Param("receiver") int receiver, @Param("status") String status);

	@Select("""
			SELECT EXISTS (SELECT 1 FROM friend
			WHERE requester_user_id=#{sender} AND receiver_user_id=#{receiver})
			""")
	boolean requestExists(@Param("sender") int sender, @Param("receiver") int receiver);

	String ACCEPTED = """
			FROM friend f
			JOIN users u ON u.user_id = CASE WHEN f.requester_user_id=#{userId}
				THEN f.receiver_user_id ELSE f.requester_user_id END
			WHERE #{userId} IN (f.requester_user_id, f.receiver_user_id)
				AND f.status='ACCEPTED' AND u.status='ACTIVE'
			""";

	@Select("SELECT u.user_id, u.login_id, u.nickname, u.last_seen_at " + ACCEPTED + " ORDER BY u.nickname, u.user_id")
	List<FriendRow> friends(int userId);

	@Select("SELECT u.user_id " + ACCEPTED)
	List<Integer> friendIds(int userId);

	@Select(value = """
			UPDATE users SET last_seen_at=now() WHERE user_id=#{userId} AND status='ACTIVE'
			RETURNING last_seen_at
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	OffsetDateTime markOffline(int userId);

	@Delete("""
			DELETE FROM friend WHERE status='ACCEPTED'
			AND ((requester_user_id=#{userId} AND receiver_user_id=#{friendUserId})
			  OR (requester_user_id=#{friendUserId} AND receiver_user_id=#{userId}))
			""")
	int remove(@Param("userId") int userId, @Param("friendUserId") int friendUserId);
}
