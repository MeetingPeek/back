package com.junsmins.meetingpeek.auth;

import java.time.Instant;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TokenMapper {

	@Delete("DELETE FROM revoked_access_token WHERE expires_at <= now()")
	void deleteExpired();

	@Insert("""
			INSERT INTO revoked_access_token (token_id, expires_at)
			VALUES (#{tokenId}, #{expiresAt}) ON CONFLICT DO NOTHING
			""")
	void revoke(@Param("tokenId") String tokenId, @Param("expiresAt") Instant expiresAt);

	@Select("""
			SELECT EXISTS (SELECT 1 FROM users WHERE user_id=#{userId} AND status='ACTIVE'
			AND NOT EXISTS (SELECT 1 FROM revoked_access_token WHERE token_id=#{tokenId}))
			""")
	boolean isUsable(@Param("userId") int userId, @Param("tokenId") String tokenId);
}
