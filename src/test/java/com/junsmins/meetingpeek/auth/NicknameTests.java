package com.junsmins.meetingpeek.auth;

import com.junsmins.meetingpeek.common.error.ApiException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NicknameTests {
	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {" ", "\u00A0", "\u3000", "\u200B", "\u200C", "\u200D", "\uFEFF", "\u202E",
			"\u115F", "\u1160", "\u3164", "\uFFA0", "\u2800", "\u034F", "\u180E", "\uFE0F",
			"\u0301\u3164\u2800\uFE0F", "\t닉", "닉\n", "가\u0000나", "A\u0085B"})
	void rejectsInvisibleNamesAndControls(String input) {
		assertThatThrownBy(() -> AuthService.normalizeNickname(input))
				.isInstanceOfSatisfying(ApiException.class, e -> {
					assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
					assertThat(e.getCode()).isEqualTo("INVALID_REQUEST");
				});
	}

	@ParameterizedTest
	@ValueSource(strings = {"지호 ABC 123", "👩‍💻", "❤️", "e\u0301", "123", "😀"})
	void preservesVisibleNames(String name) {
		String padding = " \u00A0\u3000\u200B\uFEFF\u202E\u115F\u1160\u3164\uFFA0\u2800\u034F\u180E";
		assertThat(AuthService.normalizeNickname(padding + name + padding)).isEqualTo(name);
	}
}
