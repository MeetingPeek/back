package com.junsmins.meetingpeek.chat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

import com.junsmins.meetingpeek.common.error.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ChatRoomService {

	private static final int MAX_MEMBERS = 10;
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final Pattern INVITE_TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

	private final ChatRoomMapper rooms;
	private final ChatService chat;
	private final ApplicationEventPublisher events;
	private final Duration inviteTtl;

	public ChatRoomService(ChatRoomMapper rooms, ChatService chat, ApplicationEventPublisher events,
			@Value("${meetingpeek.chat.invite-ttl:PT24H}") String inviteTtl) {
		this.rooms = rooms;
		this.chat = chat;
		this.events = events;
		this.inviteTtl = Duration.parse(inviteTtl);
		if (this.inviteTtl.isZero() || this.inviteTtl.isNegative()) {
			throw new IllegalArgumentException("CHAT_INVITE_TTL must be a positive ISO 8601 duration");
		}
	}

	@Transactional
	public ChatRoom create(int userId, String name) {
		requireActiveUser(userId);
		ChatRoom room = rooms.insertRoom(name.strip(), userId);
		rooms.insertWorkspace(room.chatroomId());
		rooms.insertMember(room.chatroomId(), userId);
		return room;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public List<ChatRoom> list(int userId) {
		requireActiveUser(userId);
		return rooms.listForUser(userId);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public List<ChatRoom.Member> members(int roomId, int userId) {
		findRoom(roomId);
		chat.requireMember(roomId, userId);
		return rooms.listMembers(roomId);
	}

	@Transactional
	public void leave(int roomId, int userId) {
		ChatRoom room = lockRoom(roomId);
		chat.requireMember(roomId, userId);
		if (room.ownerId() == userId) {
			throw new ApiException(HttpStatus.CONFLICT, "CHATROOM_OWNER_CANNOT_LEAVE", "방장을 위임한 뒤 나갈 수 있습니다.");
		}
		List<ChatRoom.Member> members = rooms.listMembers(roomId);
		rooms.deleteMember(roomId, userId);
		publish("MEMBER_LEFT", roomId, userId, members);
	}

	@Transactional
	public ChatRoom transferOwner(int roomId, int userId, int newOwnerId) {
		ChatRoom room = lockRoom(roomId);
		requireOwner(room, userId);
		if (rooms.findMember(roomId, newOwnerId) == null) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "CHATROOM_OWNER_TARGET_INVALID", "방 안의 활성 멤버에게만 위임할 수 있습니다.");
		}
		if (userId == newOwnerId) {
			return room;
		}
		rooms.updateOwner(roomId, newOwnerId);
		publish("OWNER_CHANGED", roomId, newOwnerId, rooms.listMembers(roomId));
		return rooms.findRoom(roomId);
	}

	@Transactional
	public void delete(int roomId, int userId) {
		ChatRoom room = lockRoom(roomId);
		requireOwner(room, userId);
		List<ChatRoom.Member> members = rooms.listMembers(roomId);

		// 회의와 회의 채팅방을 잠근 뒤 자식 테이블부터 삭제한다.
		rooms.lockMeetings(roomId);
		rooms.lockMeetingChats(roomId);
		rooms.deleteWatchingHistory(roomId);
		rooms.deleteEvents(roomId);
		rooms.deleteCanvasElements(roomId);
		rooms.deleteMeetingMessages(roomId);
		rooms.deleteMeetingChats(roomId);
		rooms.deleteMeetings(roomId);
		rooms.deleteMessages(roomId);
		rooms.deleteInvitations(roomId);
		rooms.deleteMembers(roomId);
		rooms.deleteWorkspace(roomId);
		rooms.deleteRoom(roomId);
		publish("ROOM_DELETED", roomId, userId, members);
	}

	@Transactional
	public IssuedInvite invite(int roomId, int userId) {
		lockRoom(roomId);
		chat.requireMember(roomId, userId);

		byte[] random = new byte[32];
		RANDOM.nextBytes(random);
		String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
		OffsetDateTime expiresAt = now().plus(inviteTtl);
		rooms.insertInvite(roomId, userId, hash(token), expiresAt);
		return new IssuedInvite(roomId, token, expiresAt);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public InvitePreview previewInvite(String token, int userId) {
		requireActiveUser(userId);
		ChatRoomMapper.Invite invite = visibleInvite(rooms.findInvite(tokenHash(token)), userId);
		return new InvitePreview(findRoom(invite.chatroomId()), invite.expiresAt(), invite.status());
	}

	@Transactional
	public InviteResponse respondToInvite(String token, int userId, InviteDecision decision) {
		requireActiveUser(userId);
		String tokenHash = tokenHash(token);
		ChatRoomMapper.Invite invite = visibleInvite(rooms.findInvite(tokenHash), userId);
		int roomId = invite.chatroomId();
		if (rooms.lockWorkspace(roomId) == null) {
			throw inviteNotFound();
		}
		// 동시에 응답하거나 다른 링크로 입장한 경우를 반영한다.
		invite = visibleInvite(rooms.lockInvite(tokenHash), userId);
		ChatRoom.Member member = rooms.findMember(roomId, userId);
		String status = decision == InviteDecision.ACCEPT ? "ACCEPTED" : "REJECTED";
		if (!"PENDING".equals(invite.status())) {
			if (status.equals(invite.status()) && (decision == InviteDecision.REJECT || member != null)) {
				return new InviteResponse(roomId, decision, decision == InviteDecision.ACCEPT ? member : null);
			}
			throw new ApiException(HttpStatus.CONFLICT, "INVITE_ALREADY_USED", "이미 응답한 초대입니다.");
		}

		if (decision == InviteDecision.REJECT) {
			rooms.respondToInvite(invite.invitationId(), userId, status);
			return new InviteResponse(roomId, decision, null);
		}
		if (member != null) {
			return new InviteResponse(roomId, decision, member);
		}
		if (rooms.countMembers(roomId) >= MAX_MEMBERS) {
			throw new ApiException(HttpStatus.CONFLICT, "CHATROOM_FULL", "채팅방 정원은 10명입니다.");
		}

		rooms.insertMember(roomId, userId);
		rooms.respondToInvite(invite.invitationId(), userId, status);
		publish("MEMBER_JOINED", roomId, userId, rooms.listMembers(roomId));
		return new InviteResponse(roomId, decision, rooms.findMember(roomId, userId));
	}

	private ChatRoom lockRoom(int roomId) {
		if (rooms.lockWorkspace(roomId) == null) {
			throw roomNotFound();
		}
		return findRoom(roomId);
	}

	private ChatRoom findRoom(int roomId) {
		ChatRoom room = rooms.findRoom(roomId);
		if (room == null) {
			throw roomNotFound();
		}
		return room;
	}

	private void requireOwner(ChatRoom room, int userId) {
		chat.requireMember(room.chatroomId(), userId);
		if (room.ownerId() != userId) {
			throw new ApiException(HttpStatus.FORBIDDEN, "CHATROOM_NOT_OWNER", "방장만 할 수 있습니다.");
		}
	}

	private void requireActiveUser(int userId) {
		if (!rooms.isActiveUser(userId)) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "CHAT_UNAUTHORIZED", "활성화된 로그인 계정이 필요합니다.");
		}
	}

	private ChatRoomMapper.Invite visibleInvite(ChatRoomMapper.Invite invite, int userId) {
		if (invite == null || (invite.receiverUserId() != null && invite.receiverUserId() != userId)) {
			throw inviteNotFound();
		}
		if (!invite.expiresAt().isAfter(now())) {
			throw new ApiException(HttpStatus.GONE, "INVITE_EXPIRED", "만료된 초대입니다.");
		}
		return invite;
	}

	private void publish(String type, int roomId, int userId, List<ChatRoom.Member> members) {
		events.publishEvent(new ChatRoomMemberChange(type, roomId, userId,
				members.stream().map(ChatRoom.Member::userId).toList()));
	}

	private String tokenHash(String token) {
		if (!INVITE_TOKEN.matcher(token).matches()) {
			throw inviteNotFound();
		}
		return hash(token);
	}

	private ApiException roomNotFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "CHATROOM_NOT_FOUND", "채팅방을 찾을 수 없습니다.");
	}

	private ApiException inviteNotFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "INVITE_NOT_FOUND", "초대를 찾을 수 없습니다.");
	}

	private static OffsetDateTime now() {
		return OffsetDateTime.now(ZoneOffset.UTC);
	}

	private static String hash(String token) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(token.getBytes(StandardCharsets.US_ASCII)));
		} catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}

	public enum InviteDecision {
		ACCEPT, REJECT
	}

	public record IssuedInvite(int chatroomId, String inviteToken, OffsetDateTime expiresAt) {
	}

	public record InvitePreview(ChatRoom room, OffsetDateTime expiresAt, String status) {
	}

	public record InviteResponse(int chatroomId, InviteDecision decision, ChatRoom.Member member) {
	}
}
