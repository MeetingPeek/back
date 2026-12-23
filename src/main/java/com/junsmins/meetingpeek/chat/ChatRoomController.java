package com.junsmins.meetingpeek.chat;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/chatroom")
@RequiredArgsConstructor
public class ChatRoomController {

	private final ChatAuthentication authentication;
	private final ChatRoomService rooms;
	private final WorkspacePresence presence;
	private final WorkspaceActivityService activity;

	public record ReadActivity(@Positive long activityId) {}

	@PostMapping("/{chatroomId}/activity/read")
	public WorkspaceActivityService.ReadResult readActivity(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId, @Valid @RequestBody ReadActivity request) {
		return activity.read(chatroomId, userId(authorization), request.activityId());
	}

	@GetMapping("/{chatroomId}/presence")
	public List<WorkspacePresence.Status> presence(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId) {
		return presence.snapshot(chatroomId, rooms.members(chatroomId, userId(authorization)));
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	public ChatRoom create(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@Valid @RequestBody CreateRoom request) {
		return rooms.create(userId(authorization), request.name());
	}

	@GetMapping
	public List<ChatRoom> list(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		return rooms.list(userId(authorization));
	}

	@DeleteMapping("/{chatroomId}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void delete(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId) {
		rooms.delete(chatroomId, userId(authorization));
	}

	@GetMapping("/{chatroomId}/member")
	public List<ChatRoom.Member> members(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId) {
		return rooms.members(chatroomId, userId(authorization));
	}

	@DeleteMapping("/{chatroomId}/member/me")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void leave(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId,
			@RequestParam(required = false) @Positive Integer successorId) {
		rooms.leave(chatroomId, userId(authorization), successorId);
	}

	@PatchMapping("/{chatroomId}/owner")
	public ChatRoom transferOwner(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId, @Valid @RequestBody TransferOwner request) {
		return rooms.transferOwner(chatroomId, userId(authorization), request.userId());
	}

	@PostMapping("/{chatroomId}/invite")
	@ResponseStatus(HttpStatus.CREATED)
	public ChatRoomService.IssuedInvite invite(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId) {
		return rooms.invite(chatroomId, userId(authorization));
	}

	@PostMapping("/{chatroomId}/invite/user")
	@ResponseStatus(HttpStatus.CREATED)
	public ChatRoomService.IssuedInvite inviteUser(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId, @Valid @RequestBody InviteUser request) {
		return rooms.inviteUser(chatroomId, userId(authorization), request.userId());
	}

	@GetMapping("/{chatroomId}/invites/pending")
	public List<ChatRoomService.PendingDirectInvite> pendingInvites(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable @Positive int chatroomId) {
		return rooms.pendingInvites(chatroomId, userId(authorization));
	}

	@GetMapping("/invites/received")
	public List<ChatRoomService.ReceivedInvite> receivedInvites(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		return rooms.receivedInvites(userId(authorization));
	}

	@GetMapping("/invite/{inviteToken}")
	public ChatRoomService.InvitePreview previewInvite(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable String inviteToken) {
		return rooms.previewInvite(inviteToken, userId(authorization));
	}

	@PostMapping("/invite/{inviteToken}")
	public ChatRoomService.InviteResponse respondToInvite(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
			@PathVariable String inviteToken, @Valid @RequestBody RespondToInvite request) {
		return rooms.respondToInvite(inviteToken, userId(authorization), request.decision());
	}

	private int userId(String authorization) {
		return authentication.authenticate(authorization).userId();
	}

	public record CreateRoom(@NotBlank @Size(max = 100) String name) {
	}

	public record TransferOwner(@Positive int userId) {
	}

	public record InviteUser(@Positive int userId) {
	}

	public record RespondToInvite(@NotNull ChatRoomService.InviteDecision decision) {
	}
}
