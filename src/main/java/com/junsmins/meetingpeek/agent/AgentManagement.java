package com.junsmins.meetingpeek.agent;

import java.time.OffsetDateTime;
import java.util.List;

import com.junsmins.meetingpeek.agent.AgentMapper.Invite;
import com.junsmins.meetingpeek.auth.AccessTokens;
import com.junsmins.meetingpeek.common.error.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/meetings/{meetingId}/agents")
@CrossOrigin(origins = "${AUTH_FRONTEND_ORIGIN:http://localhost:5173}", allowCredentials = "true")
@RequiredArgsConstructor
@Transactional
class AgentManagement {
	private final AccessTokens tokens;
	private final AgentMapper mapper;
	private final AgentPresence presence;

	record Create(@NotBlank @Size(max = 40) String serviceName, @NotNull @Pattern(regexp = "API|BROWSER") String mode,
			@NotNull Boolean readOnly, @Size(max = 300) String rolePrompt) {
		Create {
			if (serviceName != null) serviceName = serviceName.strip();
			if (rolePrompt != null && rolePrompt.isBlank()) rolePrompt = null;
		}
	}
	record Created(int inviteId, int ownerUserId, String ownerNickname, String serviceName, String mode,
			boolean readOnly, String rolePrompt, String status, OffsetDateTime expiresAt, OffsetDateTime claimExpiresAt,
			String token, String guideUrl, String webUrl) {}
	record Item(int inviteId, int ownerUserId, String ownerNickname, String serviceName, String mode,
			boolean readOnly, String rolePrompt, String status, OffsetDateTime joinedAt, OffsetDateTime expiresAt,
			OffsetDateTime claimExpiresAt) {}
	record Items(List<Item> items) {}

	@PostMapping
	ResponseEntity<Created> create(@PathVariable int meetingId,
			@RequestHeader(value = "Authorization", required = false) String auth, @Valid @RequestBody Create request) {
		int user = tokens.userId(auth);
		member(meetingId, user);
		if (mapper.duplicate(meetingId, user, request.serviceName())) {
			throw new ApiException(CONFLICT, "AGENT_ALREADY_INVITED", "이미 초대한 서비스입니다.");
		}
		String token = AgentTokens.issue("mpa_");
		int id = mapper.insert(meetingId, user, request, AgentTokens.hash(token));
		return created(CREATED, mapper.lock(meetingId, id), token);
	}

	@GetMapping
	Items list(@PathVariable int meetingId, @RequestHeader(value = "Authorization", required = false) String auth) {
		int user = tokens.userId(auth);
		member(meetingId, user);
		return new Items(mapper.list(meetingId, user).stream().map(a -> new Item(a.inviteId(), a.ownerUserId(),
				a.ownerNickname(), a.serviceName(), a.mode(), a.readOnly(), a.rolePrompt(), a.status(), a.joinedAt(),
				a.expiresAt(), a.claimExpiresAt())).toList());
	}

	@PostMapping("/{inviteId}/switch-to-browser")
	ResponseEntity<Created> switchMode(@PathVariable int meetingId, @PathVariable int inviteId,
			@RequestHeader(value = "Authorization", required = false) String auth) {
		int user = tokens.userId(auth);
		member(meetingId, user);
		var a = invite(meetingId, inviteId);
		if (a.ownerUserId() != user) throw forbidden();
		if (!a.status().equals("PENDING") || !a.mode().equals("API") || a.expired()) throw conflict();
		String token = AgentTokens.issue("mpa_");
		mapper.switchMode(inviteId, AgentTokens.hash(token));
		return created(OK, mapper.lock(meetingId, inviteId), token);
	}

	@PostMapping("/end")
	@ResponseStatus(NO_CONTENT)
	void end(@PathVariable int meetingId, @RequestHeader(value = "Authorization", required = false) String auth) {
		int user = tokens.userId(auth);
		if (member(meetingId, user) != user) throw forbidden();
		mapper.endParticipation(meetingId);
		for (int id : mapper.revokeAll(meetingId)) presence.left(meetingId, id, "REMOVED");
	}

	@DeleteMapping("/{inviteId}")
	@ResponseStatus(NO_CONTENT)
	void remove(@PathVariable int meetingId, @PathVariable int inviteId,
			@RequestHeader(value = "Authorization", required = false) String auth) {
		int user = tokens.userId(auth);
		int host = member(meetingId, user);
		var a = invite(meetingId, inviteId);
		boolean connected = a.status().equals("CONNECTED");
		if (user != a.ownerUserId() && !(connected && user == host)) throw forbidden();
		if (a.expired() || (!connected && (!a.status().equals("PENDING") || a.claimExpired()))) throw conflict();
		mapper.revoke(inviteId);
		if (connected) presence.left(meetingId, inviteId, "REMOVED");
	}

	private int member(int meetingId, int user) {
		Integer room = mapper.lockWorkspace(meetingId);
		if (room == null) throw forbidden();
		Integer host = mapper.roomOwnerForMember(room, user);
		if (host == null || mapper.lockMeeting(meetingId) == null) throw forbidden();
		return host;
	}

	private Invite invite(int meetingId, int id) {
		var a = mapper.lock(meetingId, id);
		if (a == null) throw new ApiException(NOT_FOUND, "AGENT_NOT_FOUND", "초대를 찾을 수 없습니다.");
		return a;
	}

	private ResponseEntity<Created> created(org.springframework.http.HttpStatus status, Invite a, String token) {
		return ResponseEntity.status(status).header("Cache-Control", "no-store").body(new Created(a.inviteId(),
				a.ownerUserId(), a.ownerNickname(), a.serviceName(), a.mode(), a.readOnly(), a.rolePrompt(),
				a.status(), a.expiresAt(), a.claimExpiresAt(), token, "/api/agent/guide", "/agent/" + token));
	}

	static ApiException forbidden() {
		return new ApiException(FORBIDDEN, "AGENT_FORBIDDEN", "에이전트 접근 권한이 없습니다.");
	}

	static ApiException conflict() {
		return new ApiException(CONFLICT, "AGENT_INVALID_STATE", "현재 초대 상태에서는 처리할 수 없습니다.");
	}
}
