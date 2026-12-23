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

import com.junsmins.meetingpeek.common.ContentModeration;
import com.junsmins.meetingpeek.common.error.ApiException;
import com.junsmins.meetingpeek.meeting.MeetingMapper;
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
	private final MeetingMapper meetings;
	private final ChatService chat;
	private final ApplicationEventPublisher events;
	private final Duration inviteTtl;
	private final WorkspaceActivityService activity;

	public ChatRoomService(ChatRoomMapper rooms, MeetingMapper meetings, ChatService chat, ApplicationEventPublisher events,
			WorkspaceActivityService activity, @Value("${meetingpeek.chat.invite-ttl:PT24H}") String inviteTtl) {
		this.rooms = rooms;
		this.meetings = meetings;
		this.chat = chat;
		this.events = events;
		this.activity = activity;
		this.inviteTtl = Duration.parse(inviteTtl);
		if (this.inviteTtl.isZero() || this.inviteTtl.isNegative()) {
			throw new IllegalArgumentException("CHAT_INVITE_TTL must be a positive ISO 8601 duration");
		}
	}

	@Transactional
	public ChatRoom create(int userId, String name) {
		requireActiveUser(userId);
		ContentModeration.requireAllowedText(name);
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
		leave(roomId, userId, null);
	}

	@Transactional
	public void leave(int roomId, int userId, Integer successorId) {
		ChatRoom room = lockRoom(roomId);
		chat.requireMember(roomId, userId);
		if (successorId != null) {
			requireOwner(room, userId);
			if (successorId == userId) {
				throw new ApiException(HttpStatus.BAD_REQUEST, "CHATROOM_OWNER_TARGET_INVALID", "다른 멤버에게 방장을 위임해 주세요.");
			}
			changeOwner(roomId, userId, successorId);
		} else if (room.ownerId() == userId) {
			String message = rooms.countMembers(roomId) == 1
					? "혼자 남은 방장은 워크스페이스를 삭제할 수 있습니다."
					: "방장을 위임한 뒤 나갈 수 있습니다.";
			throw new ApiException(HttpStatus.CONFLICT, "CHATROOM_OWNER_CANNOT_LEAVE", message);
		}
		List<ChatRoom.Member> members = rooms.listMembers(roomId);
		rooms.deleteMember(roomId, userId);
		activity.changed(roomId, userId);
		publish("MEMBER_LEFT", roomId, userId, members);
	}

	@Transactional
	public ChatRoom transferOwner(int roomId, int userId, int newOwnerId) {
		ChatRoom room = lockRoom(roomId);
		requireOwner(room, userId);
		changeOwner(roomId, userId, newOwnerId);
		return rooms.findRoom(roomId);
	}

	private void changeOwner(int roomId, int userId, int newOwnerId) {
		if (rooms.findMember(roomId, newOwnerId) == null) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "CHATROOM_OWNER_TARGET_INVALID", "방 안의 활성 멤버에게만 위임할 수 있습니다.");
		}
		if (userId == newOwnerId) {
			return;
		}
		rooms.updateOwner(roomId, newOwnerId);
		activity.changed(roomId, userId);
		publish("OWNER_CHANGED", roomId, newOwnerId, rooms.listMembers(roomId));
	}

	@Transactional
	public void delete(int roomId, int userId) {
		ChatRoom room = lockRoom(roomId);
		requireOwner(room, userId);
		if (rooms.countMembers(roomId) != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "CHATROOM_HAS_OTHER_MEMBERS", "방장만 남았을 때 워크스페이스를 삭제할 수 있습니다.");
		}
		List<ChatRoom.Member> members = rooms.listMembers(roomId);

		meetings.deleteWithRecords(roomId, null);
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
		return issueInvite(roomId, userId, null);
	}

	@Transactional
	public IssuedInvite inviteUser(int roomId, int userId, int receiver) {
		lockRoom(roomId);
		chat.requireMember(roomId, userId);
		if (!rooms.areFriends(userId, receiver)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "INVITE_NOT_FRIEND", "친구에게만 초대를 보낼 수 있습니다.");
		}
		if (rooms.findMember(roomId, receiver) != null) {
			throw new ApiException(HttpStatus.CONFLICT, "CHATROOM_ALREADY_MEMBER", "이미 참여 중인 멤버입니다.");
		}
		if (rooms.hasPendingInvite(roomId, receiver)) {
			throw new ApiException(HttpStatus.CONFLICT, "INVITE_PENDING", "이미 대기 중인 초대가 있습니다.");
		}
		var invite = issueInvite(roomId, userId, receiver);
		events.publishEvent(new ChatRoomNotifications.InviteReceived("INVITE_RECEIVED", roomId, userId,
				receiver, invite.inviteToken(), invite.expiresAt()));
		return invite;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public List<PendingDirectInvite> pendingInvites(int roomId, int userId) {
		findRoom(roomId);
		chat.requireMember(roomId, userId);
		return rooms.pendingInvites(roomId);
	}

	@Transactional(readOnly = true)
	public List<ReceivedInvite> receivedInvites(int userId) {
		requireActiveUser(userId);
		return rooms.receivedInvites(userId).stream()
				.map(i -> new ReceivedInvite(i.chatroomId(), i.name(), i.requesterUserId(), i.nickname(),
						directToken(i.id()), i.expiresAt()))
				.toList();
	}

	private IssuedInvite issueInvite(int roomId, int userId, Integer receiver) {
		byte[] random = new byte[32];
		RANDOM.nextBytes(random);
		String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
		OffsetDateTime expiresAt = now().plus(inviteTtl);
		int id = rooms.insertInvite(roomId, userId, receiver, hash(token), expiresAt);
		return new IssuedInvite(roomId, receiver == null ? token : directToken(id), expiresAt);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public InvitePreview previewInvite(String token, int userId) {
		requireActiveUser(userId);
		ChatRoomMapper.Invite invite = visibleInvite(rooms.findInvite(tokenHash(token, userId)), userId);
		return new InvitePreview(findRoom(invite.chatroomId()), invite.expiresAt(), invite.status());
	}

	@Transactional
	public InviteResponse respondToInvite(String token, int userId, InviteDecision decision) {
		requireActiveUser(userId);
		String tokenHash = tokenHash(token, userId);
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
			// 링크 초대도 응답 후에는 수신자가 기록되므로 잠금 시점의 값으로 구분한다.
			if (invite.receiverUserId() != null) {
				var notification = new ChatRoomNotifications.InviteRejected("INVITE_REJECTED", roomId,
						invite.requesterUserId(), userId);
				events.publishEvent(new ChatRoomNotifications.RoomRejection(notification,
						rooms.listMembers(roomId).stream().map(ChatRoom.Member::userId).toList()));
			}
			return new InviteResponse(roomId, decision, null);
		}
		if (member != null) {
			return new InviteResponse(roomId, decision, member);
		}
		if (rooms.countMembers(roomId) >= MAX_MEMBERS) {
			throw new ApiException(HttpStatus.CONFLICT, "CHATROOM_FULL", "채팅방 정원은 10명입니다.");
		}

		rooms.insertMember(roomId, userId);
		activity.changed(roomId, userId);
		rooms.respondToInvite(invite.invitationId(), userId, status);
		// 링크로 먼저 입장해도 같은 방의 직접 초대를 대기 목록에 남기지 않는다.
		if (invite.receiverUserId() == null) rooms.acceptPendingInvites(roomId, userId);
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

	private static String directToken(int id) {
		return "user-" + id;
	}

	private String tokenHash(String token, int userId) {
		// 직접 초대 ID는 비밀이 아니다. 지정된 사용자에 한해 내부 조회 키로 변환한다.
		if (token.matches("user-[1-9][0-9]{0,9}")) {
			long id = Long.parseLong(token.substring(5));
			if (id > Integer.MAX_VALUE) throw inviteNotFound();
			String hash = rooms.directInviteHash((int) id, userId);
			if (hash == null) throw inviteNotFound();
			return hash;
		}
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

	public record PendingDirectInvite(int receiverUserId, int requesterUserId, OffsetDateTime expiresAt) {}

	public record ReceivedInvite(int chatroomId, String name, int requesterUserId, String nickname,
			String inviteToken, OffsetDateTime expiresAt) {}

	public record InvitePreview(ChatRoom room, OffsetDateTime expiresAt, String status) {
	}

	public record InviteResponse(int chatroomId, InviteDecision decision, ChatRoom.Member member) {
	}
}
