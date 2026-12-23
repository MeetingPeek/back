package com.junsmins.meetingpeek.common;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.http.HttpStatus;

public final class ContentModeration {
	private static final Pattern FORMAT = Pattern.compile("\\p{Cf}");
	private static final Pattern NAME_SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}]");
	private static final Pattern RESERVED_NAME = Pattern.compile(
			"admin|root|superuser|sysop|sysowner|webmaster|moderator|operator|support|staff|official|manager"
			+ "|owner|system|meetingpeekteam|meetingpeekstaff"
			+ "|관리자|관리팀|운영자|운영진|운영팀|운영센터|스태프|모더레이터|고객센터|공식|시스템|미팅피크팀");
	private static final Pattern SHORT_ROLE = Pattern.compile(
			"(?<![\\p{L}])(?:mod|op|gm|ceo|master)(?![\\p{L}])");

	// English word boundaries keep ordinary substrings such as "assessment" and "document class" usable.
	private static final String SEPARATOR = "[\\p{Zs}\\p{P}\\p{S}]{0,3}";
	private static final String KOREAN_BREAK = "[\\p{Zs}\\p{P}\\p{S}\\p{N}]";
	private static final String KOREAN_SEPARATOR = KOREAN_BREAK + "{0,8}";
	private static final Pattern SPLIT_JAMO = Pattern.compile(
			"(?<=[\\u1100-\\u11ff])" + KOREAN_BREAK + "{1,8}(?=[\\u1100-\\u11ff])");
	private static final Pattern ENGLISH = Pattern.compile("(?<![a-z])(?:"
			+ english("fuck", "fucked", "fucker", "fuckers", "fucking", "fucks", "motherfucker", "motherfucking",
					"shit", "shits", "shitty", "bullshit", "dick", "dicks", "dickhead", "bitch", "bitches",
					"bitching", "ass", "asses", "asshole", "assholes", "bastard", "bastards", "cunt", "cunts",
					"pussy", "pussies", "whore", "whores", "slut", "sluts", "faggot", "faggots", "nigger", "niggers",
					"porn", "porno", "pornography", "nsfw", "sex", "sexy", "sexting", "hentai", "xxx",
					"blowjob", "handjob", "dildo", "dildos", "nudes", "orgasm", "masturbate", "masturbation",
					"erection", "deepthroat", "cumshot", "anal sex", "oral sex", "sex tape")
			+ "|f[*_]+(?:ck|k)|sh[*_]+t|b[*_]+tch|p[*_]+rn)(?![a-z])");
	private static final Pattern KOREAN = Pattern.compile("시" + KOREAN_SEPARATOR + "발(?![점역])|" + korean(
			"씨발", "시발놈", "시발년", "씨팔", "시팔", "씨바", "씨빨", "시빨", "씌발", "씌바", "씌팔",
			"ㅆ발", "ㅆ바", "ㅆ팔", "ㅅ발", "ㅆㅣ발", "ㅆㅣ바", "ㅅㅣ발", "개새끼", "개색기", "개셰끼",
			"병신", "븅신", "빙신", "미친놈", "미친년", "좆", "좃", "조까", "졷", "지랄", "염병",
			"존나", "좆나", "좃나", "좆밥", "개년", "쌍년", "쌍놈", "씹새", "씹창", "씹년", "씨부랄",
			"느금마", "니애미", "애미뒤진", "섹스", "쎅스", "섻스", "섹쓰", "야동", "야짤", "야설",
			"포르노", "에로물", "음란물", "성인물", "자위질", "딸딸이", "보빨", "사까시",
			"펠라치오", "오르가즘", "딜도", "애널", "구강성교", "항문성교", "보지년", "자지빨", "ㅅㅂ", "ㅂㅅ", "ㅈㄹ", "ㅈㄴ"));

	private ContentModeration() {}

	public static void requireAllowedName(String value, String code, String field) {
		String normalized = normalize(value);
		String compact = Normalizer.normalize(NAME_SEPARATOR.matcher(normalized.replace('@', 'a')).replaceAll(""), Normalizer.Form.NFKC);
		String substituted = compact.replace('0', 'o').replace('1', 'i').replace('3', 'e')
				.replace('4', 'a').replace('5', 's').replace('7', 't');
		if (RESERVED_NAME.matcher(substituted).find() || SHORT_ROLE.matcher(normalized).find()) {
			throw new ApiException(HttpStatus.BAD_REQUEST, code, "운영 권한으로 오해할 수 있는 표현은 " + field + "에 사용할 수 없어요.");
		}
	}

	public static void requireAllowedText(String value) {
		if (containsBlockedText(value)) throw blockedText();
	}

	public static boolean containsBlockedText(String value) {
		String normalized = normalize(value);
		// Recompose compatibility jamo when a separator was inserted between the initial and vowel.
		String korean = Normalizer.normalize(SPLIT_JAMO.matcher(normalized).replaceAll(""), Normalizer.Form.NFKC);
		return KOREAN.matcher(korean).find() || ENGLISH.matcher(normalized).find();
	}

	public static ApiException blockedText() {
		return new ApiException(HttpStatus.BAD_REQUEST, "CONTENT_NOT_ALLOWED",
				"비속어나 성적으로 노골적인 표현이 포함되어 있어요. 내용을 수정해 주세요.");
	}

	private static String normalize(String value) {
		return Normalizer.normalize(FORMAT.matcher(value).replaceAll(""), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
	}

	private static String korean(String... words) {
		return String.join("|", Arrays.stream(words)
				.map(ContentModeration::normalize)
				.map(word -> word.codePoints().mapToObj(cp -> Pattern.quote(Character.toString(cp)))
						.collect(Collectors.joining(KOREAN_SEPARATOR)))
				.toList());
	}

	private static String english(String... words) {
		return String.join("|", Arrays.stream(words)
				.map(word -> word.replace(" ", "").chars().mapToObj(letter -> switch (letter) {
					case 'a' -> "[a4@]";
					case 'e' -> "[e3]";
					case 'i' -> "[i1!]";
					case 'o' -> "[o0]";
					case 's' -> "[s5$]";
					case 't' -> "[t7]";
					case 'u' -> "[uv]";
					default -> Character.toString(letter);
				}).collect(Collectors.joining(SEPARATOR)))
				.toList());
	}
}
