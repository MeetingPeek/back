package com.junsmins.meetingpeek.auth;

import java.util.List;
import java.util.Optional;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface UserMapper {

	record Profile(int userId, String loginId, String nickname, boolean hasPassword) {}
	record GoogleAccount(int userId, String status, String loginId) {}
	record Login(int userId, String passwordHash, boolean linked) {}
	record Pending(String googleSub, String email) {}

	@Select(value = """
			INSERT INTO users (login_id, password_hash, nickname, status)
			VALUES (#{loginId}, #{hash}, #{nickname}, 'ACTIVE') RETURNING user_id
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	int createLocal(String loginId, String hash, String nickname);

	@Select(value = """
			DELETE FROM users WHERE user_id=#{id} AND status='PENDING' AND google_sub IS NOT NULL
			RETURNING google_sub, email
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	Optional<Pending> takePending(int id);

	@Update("""
			UPDATE users SET google_sub=#{pending.googleSub}, email=#{pending.email}
			WHERE user_id=#{id} AND status='ACTIVE' AND google_sub IS NULL
			""")
	int linkGoogle(int id, Pending pending);

	@Select(value = """
			INSERT INTO users (google_sub, email) VALUES (#{sub}, #{email})
			ON CONFLICT (google_sub) DO UPDATE SET email = EXCLUDED.email
			RETURNING user_id, status, login_id
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	GoogleAccount upsertGoogleAccount(@Param("sub") String sub, @Param("email") String email);

	@Update("""
			UPDATE users SET login_id=#{loginId}, password_hash=#{passwordHash}, nickname=#{nickname}, status='ACTIVE'
			WHERE user_id=#{userId} AND status='PENDING'
			""")
	int activate(@Param("userId") int userId, @Param("loginId") String loginId,
			@Param("passwordHash") String passwordHash, @Param("nickname") String nickname);

	@Select("""
			SELECT user_id, password_hash, google_sub IS NOT NULL AS linked FROM users
			WHERE login_id IN (#{loginId}, #{normalized}) AND status='ACTIVE'
			ORDER BY login_id=#{loginId} DESC LIMIT 1 FOR UPDATE
			""")
	Optional<Login> findLogin(String loginId, String normalized);

	@Select("SELECT user_id, login_id, nickname, password_hash IS NOT NULL AS has_password FROM users WHERE user_id=#{userId} AND status='ACTIVE'")
	Optional<Profile> findProfile(@Param("userId") int userId);

	@Select(value = """
			UPDATE users SET nickname=#{nickname} WHERE user_id=#{userId} AND status='ACTIVE'
			RETURNING user_id, login_id, nickname, password_hash IS NOT NULL AS has_password
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	Optional<Profile> rename(@Param("userId") int userId, @Param("nickname") String nickname);

	@Select("SELECT password_hash FROM users WHERE user_id=#{userId} AND status='ACTIVE'")
	Optional<String> passwordHash(int userId);

	@Update("""
			UPDATE users SET password_hash=#{newHash}
			WHERE user_id=#{userId} AND status='ACTIVE' AND password_hash=#{currentHash}
			""")
	int changePassword(@Param("userId") int userId, @Param("currentHash") String currentHash,
			@Param("newHash") String newHash);

	@Select("""
			SELECT chatting_room_id FROM work_space WHERE chatting_room_id IN
			(SELECT chatting_room_id FROM work_space_member WHERE user_id=#{userId})
			ORDER BY chatting_room_id FOR UPDATE
			""")
	List<Integer> lockWorkspaces(@Param("userId") int userId);

	@Select("""
			SELECT EXISTS (SELECT 1 FROM chatting_room JOIN work_space USING (chatting_room_id)
			WHERE owner_id=#{userId})
			""")
	boolean ownsRoom(@Param("userId") int userId);

	@Update("""
			UPDATE users SET nickname=NULL, login_id=NULL, password_hash=NULL, email=NULL,
			google_sub=#{replacementSub}, status='WITHDRAWN', last_seen_at=NULL
			WHERE user_id=#{userId} AND status='ACTIVE'
			""")
	int anonymize(@Param("userId") int userId, @Param("replacementSub") String replacementSub);

	@Delete("DELETE FROM friend WHERE requester_user_id=#{userId} OR receiver_user_id=#{userId}")
	void deleteFriendships(@Param("userId") int userId);

	@Delete("DELETE FROM work_space_member WHERE user_id=#{userId}")
	void deleteMemberships(@Param("userId") int userId);

	@Delete("DELETE FROM chatting_room_invitation WHERE requester_user_id=#{userId} AND status='PENDING'")
	void deletePendingInvites(@Param("userId") int userId);

	@Delete("DELETE FROM my_watching_history WHERE user_id=#{userId}")
	void deleteWatchingHistory(@Param("userId") int userId);
}
