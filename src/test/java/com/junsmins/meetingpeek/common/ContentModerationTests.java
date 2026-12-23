package com.junsmins.meetingpeek.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.junsmins.meetingpeek.common.error.ApiException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ContentModerationTests {
	@ParameterizedTest
	@ValueSource(strings = {"MeetingADMIN42", "r.o.o.t", "ａｄｍｉｎ", "@dm1n", "서비스 관 리 자", "공식운영팀", "MOD_2"})
	void rejectsReservedNames(String value) {
		assertThatThrownBy(() -> ContentModeration.requireAllowedName(value, "LOGIN_ID_RESERVED", "아이디"))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("LOGIN_ID_RESERVED"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"test50", "modeler", "지호"})
	void acceptsOrdinaryNames(String value) {
		ContentModeration.requireAllowedName(value, "NICKNAME_RESERVED", "닉네임");
	}

	@ParameterizedTest
	@ValueSource(strings = {"Fuck!", "f.u.c.k", "F**K", "SH1T", "porn video", "ＢＩＴＣＨ", "씨 발", "시발",
			"ㅅㅂ", "야 동", "섹스", "개새끼", "ㅆ;발", "씌바", "씨1발", "씨１２발", "ㅆ ㅣ 발"})
	void rejectsKoreanAndEnglishContent(String value) {
		assertThatThrownBy(() -> ContentModeration.requireAllowedText(value))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("CONTENT_NOT_ALLOWED"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"class assessment", "Scunthorpe meeting", "assets and documents", "meet tomorrow",
			"시발점부터 다시 보지 못했다", "회의록을 금요일에 저장합니다", "강아지 새끼", "정액 요금", "화면이 꺼져 있어요", "씨1개를 발아시킨다"})
	void acceptsBenignTextAndDoesNotMatchEmbeddedEnglishWords(String value) {
		ContentModeration.requireAllowedText(value);
	}
}
