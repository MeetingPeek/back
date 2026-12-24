package com.junsmins.meetingpeek.auth;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

@Mapper
interface AttemptMapper {
	// Hold the key through password verification. Blocked requests never extend expiry.
	@Select(value = """
			INSERT INTO auth_attempt AS a (attempt_key, attempts, expires_at)
			VALUES (#{key}, 1, clock_timestamp() + make_interval(mins => #{minutes}))
			ON CONFLICT (attempt_key) DO UPDATE SET
				attempts = CASE WHEN a.expires_at <= clock_timestamp() THEN 1 ELSE a.attempts + 1 END,
				expires_at = CASE
					WHEN a.expires_at <= clock_timestamp() THEN EXCLUDED.expires_at
					WHEN #{password} AND a.attempts = 9 THEN clock_timestamp() + interval '10 minutes'
					ELSE a.expires_at END
			WHERE a.attempts < #{limit} OR a.expires_at <= clock_timestamp()
			RETURNING attempts
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	Integer reserve(String key, int limit, int minutes, boolean password);

	@Delete("DELETE FROM auth_attempt WHERE attempt_key=#{key}")
	void clear(String key);

	@Delete("DELETE FROM auth_attempt WHERE expires_at <= clock_timestamp()")
	void cleanup();
}
