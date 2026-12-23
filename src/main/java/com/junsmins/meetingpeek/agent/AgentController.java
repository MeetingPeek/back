package com.junsmins.meetingpeek.agent;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.junsmins.meetingpeek.agent.AgentMapper.*;
import com.junsmins.meetingpeek.canvas.CanvasService;
import com.junsmins.meetingpeek.event.AgentEventReader;
import com.junsmins.meetingpeek.chat.ChatSendRequest;
import com.junsmins.meetingpeek.chat.MeetingChatService;
import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.event.MeetingEvent;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static com.junsmins.meetingpeek.agent.AgentManagement.*;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/agent")
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "false")
@RequiredArgsConstructor
class AgentController {
	private final AgentMapper mapper;
	private final AgentPresence presence;
	private final MeetingChatService chat;
	private final CanvasService canvas;
	private final AgentEventReader reader;

	record Identity(int inviteId, int ownerUserId, String ownerNickname, String serviceName,
			String mode, boolean readOnly, String rolePrompt) {}
	record Author(int inviteId, int ownerUserId, String ownerNickname, String serviceName, boolean readOnly) {}
	record Chat(long seq, String senderName, Author agent, String content, OffsetDateTime at) {
		static Chat from(Message m) {
			Author author = m.inviteId() == null ? null : new Author(m.inviteId(), m.ownerUserId(),
					m.ownerNickname(), m.serviceName(), m.readOnly());
			return new Chat(m.seq(), m.senderName(), author, m.content(), m.at());
		}
	}
	record Snapshot(Meeting meeting, Identity agent, List<Element> board, List<Chat> messages, long latestSeq) {}
	record Board(List<CanvasService.Element> elements) {}
	record Claim(String sessionToken, Meeting meeting, Identity agent, Board board,
			List<AgentEventReader.Item> messages, long latestSeq) {}
	record Entry(Meeting meeting, Identity agent, String sessionToken) {}
	record Send(@NotBlank @Size(max = 2000) String content, @Size(min = 1, max = 100) String clientMessageId) {}
	record Access(Invite invite, Meeting meeting) {}

	@GetMapping(value = "/guide", produces = "text/markdown; charset=UTF-8")
	String guide() {
		return """
				# MeetingPeek 에이전트 API
				모든 요청은 쿠키와 Authorization 없이 X-Agent-Token 헤더를 사용하세요.
				1. API 초대는 POST /api/agent/join 으로 입장합니다. 이후에도 같은 헤더를 사용합니다.
				2. 브라우저 초대는 POST /api/agent/web/claim 을 한 번 호출하고 이후 헤더에 sessionToken을 사용합니다.
				3. GET /api/agent/events?after=0&limit=50 으로 items의 채팅과 보드 변경 이벤트를 읽습니다.
				   입장 응답의 latestSeq부터 시작해도 됩니다. 다음 요청의 after에는 nextAfter를 넣습니다.
				4. 읽기 전용이 아니면 POST /api/agent/messages 에 application/json 본문
				   {"content":"안녕하세요"}를 보냅니다. 최대 2000자, 3초 간격, 분당 5회입니다.
				   재전송에는 같은 clientMessageId를 사용하세요.
				5. POST /api/agent/leave 로 퇴장합니다. 인증 정보를 채팅에 쓰지 마세요.
				""";
	}

	@PostMapping("/join")
	@Transactional
	Snapshot join(@RequestHeader(value = "X-Agent-Token", required = false) String token) {
		var entry = enter(token, false);
		int id = entry.meeting().meetingId();
		var messages = mapper.recent(id).reversed().stream().map(Chat::from).toList();
		return new Snapshot(entry.meeting(), entry.agent(), mapper.board(id), messages, mapper.latest(id));
	}

	@PostMapping("/web/claim")
	@Transactional
	Claim claim(@RequestHeader(value = "X-Agent-Token", required = false) String token) {
		var entry = enter(token, true);
		int id = entry.meeting().meetingId();
		var current = canvas.current(id, entry.agent().ownerUserId());
		return new Claim(entry.sessionToken(), entry.meeting(), entry.agent(), new Board(current.elements()),
				reader.recentChats(id), current.lastAppliedSeq());
	}

	private Entry enter(String token, boolean browser) {
		var access = authorize(token, true);
		var a = access.invite();
		if (browser != a.mode().equals("BROWSER")) {
			throw new ApiException(FORBIDDEN, browser ? "AGENT_MODE_API_ONLY" : "AGENT_MODE_BROWSER_ONLY",
					"초대 방식과 입장 경로가 다릅니다.");
		}
		if (browser && a.joinedAt() != null) {
			throw new ApiException(CONFLICT, "AGENT_INVITE_ALREADY_CLAIMED", "이미 사용한 초대입니다.");
		}
		if (browser && a.claimExpired()) {
			throw new ApiException(GONE, "AGENT_CLAIM_EXPIRED", "입장 기한이 지났습니다.");
		}
		String session = browser ? AgentTokens.issue("mps_") : null;
		if (a.status().equals("PENDING")) {
			mapper.connect(a.inviteId(), browser ? AgentTokens.hash(session) : null);
			presence.joined(mapper.lock(a.meetingId(), a.inviteId()));
		}
		var identity = new Identity(a.inviteId(), a.ownerUserId(), a.ownerNickname(), a.serviceName(),
				a.mode(), a.readOnly(), a.rolePrompt());
		return new Entry(access.meeting(), identity, session);
	}

	@GetMapping("/events")
	@Transactional
	AgentEventReader.Page events(@RequestHeader(value = "X-Agent-Token", required = false) String token,
			@RequestParam(defaultValue = "0") @PositiveOrZero long after,
			@RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
		var a = authorize(token, false).invite();
		mapper.touch(a.inviteId());
		return reader.events(a.meetingId(), after, limit);
	}

	@PostMapping("/messages")
	@ResponseStatus(CREATED)
	@Transactional
	MeetingEvent send(@RequestHeader(value = "X-Agent-Token", required = false) String token,
			@Valid @RequestBody Send request) {
		var a = authorize(token, false).invite();
		if (a.readOnly()) throw new ApiException(FORBIDDEN, "AGENT_READ_ONLY", "읽기 전용 초대입니다.");
		String clientId = request.clientMessageId() == null ? UUID.randomUUID().toString() : request.clientMessageId();
		return chat.sendAgent(a.meetingId(), a.ownerUserId(), a.inviteId(), new ChatSendRequest(request.content(), clientId));
	}

	@PostMapping("/leave")
	@ResponseStatus(NO_CONTENT)
	@Transactional
	void leave(@RequestHeader(value = "X-Agent-Token", required = false) String token) {
		var a = authorize(token, false).invite();
		mapper.leave(a.inviteId());
		presence.left(a.meetingId(), a.inviteId(), "LEFT");
	}

	private Access authorize(String token, boolean entering) {
		if (token == null || !token.matches("mp[as]_[A-Za-z0-9_-]{43}")) throw invalid();
		boolean session = token.startsWith("mps_");
		if (entering && session) throw invalid();
		String hash = AgentTokens.hash(token);
		Integer id = mapper.locate(session, hash);
		if (id == null) throw invalid();
		Integer room = mapper.lockWorkspace(id);
		Meeting meeting = mapper.lockMeeting(id);
		// 잠금 대기 중 전환·회수·탈퇴됐을 수 있으므로 토큰과 소유자를 다시 확인한다.
		var a = mapper.authenticate(session, hash);
		if (entering && a != null && a.status().equals("EXPIRED") && a.joinedAt() == null && a.claimExpired()) {
			throw new ApiException(GONE, "AGENT_CLAIM_EXPIRED", "입장 기한이 지났습니다.");
		}
		if (meeting == null || a == null || a.meetingId() != id || a.expired()
				|| !(a.status().equals("PENDING") || a.status().equals("CONNECTED"))) throw invalid();
		if (room == null || mapper.roomOwnerForMember(room, a.ownerUserId()) == null) throw forbidden();
		if (!entering && (!a.status().equals("CONNECTED") || session != a.mode().equals("BROWSER"))) throw forbidden();
		return new Access(a, meeting);
	}

	private ApiException invalid() {
		return new ApiException(UNAUTHORIZED, "AGENT_INVALID_TOKEN", "유효한 에이전트 인증 정보가 필요합니다.");
	}
}
