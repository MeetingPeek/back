package com.junsmins.meetingpeek.auth;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

@Mapper
interface LoginAttempts {
	// The UPSERT holds the row lock through password verification, including the first attempt.
	@Select(value = """
			INSERT INTO login_attempt (login_id) VALUES (#{key})
			ON CONFLICT (login_id) DO UPDATE SET attempted_at = clock_timestamp()
			RETURNING failures
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	int lock(String key);

	@Select(value = """
			UPDATE login_attempt SET failures = failures + 1 WHERE login_id = #{key}
			RETURNING failures
			""", affectData = true)
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	int fail(String key);

	@Delete("DELETE FROM login_attempt WHERE login_id = #{key}")
	void clear(String key);

	@Delete("""
			DELETE FROM login_attempt WHERE login_id IN (
				SELECT a.login_id FROM login_attempt a
				WHERE attempted_at < now() - interval '1 day'
				AND NOT EXISTS (SELECT 1 FROM users u WHERE u.login_id = a.login_id AND u.status = 'ACTIVE')
				ORDER BY attempted_at LIMIT 100 FOR UPDATE OF a SKIP LOCKED
			)
			""")
	void cleanUnknown();
}
