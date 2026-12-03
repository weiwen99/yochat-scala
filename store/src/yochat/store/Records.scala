package yochat.store

import scodec.bits.ByteVector

import yochat.core.{Ed25519Public, RatchetState, SessionId, X25519Public}
import yochat.core.s2.{LogicalKey, OrderStamp}

enum MessageState:
  case Pending, Sent, Received, Failed, Delivered, Deleted

object MessageState:

  def code(value: MessageState): Int =
    value match
      case MessageState.Pending   => 1
      case MessageState.Sent      => 2
      case MessageState.Received  => 3
      case MessageState.Failed    => 4
      case MessageState.Delivered => 5
      case MessageState.Deleted   => 6

  def fromCode(value: Int): Either[StorageError, MessageState] =
    value match
      case 1 => Right(MessageState.Pending)
      case 2 => Right(MessageState.Sent)
      case 3 => Right(MessageState.Received)
      case 4 => Right(MessageState.Failed)
      case 5 => Right(MessageState.Delivered)
      case 6 => Right(MessageState.Deleted)
      case _ => Left(StorageError.InvalidEnvelope)

final case class ContactGroupRecord(
  id: ByteVector,
  name: String,
  version: Long,
  members: Vector[Ed25519Public],
  createdAt: Long,
  updatedAt: Long,
  deleted: Boolean
):

  override def toString: String = s"ContactGroupRecord(id=${id.toHex.take(8)}, version=$version, members=${members.size}, deleted=$deleted)"

final case class MessageQuoteRecord(
  replyMessageId: Long,
  quotedConversationId: ByteVector,
  quotedAuthorPub: ByteVector,
  quotedDevicePub: ByteVector,
  quotedSeq: Long,
  excerpt: String
):

  override def toString: String = s"MessageQuoteRecord(reply=$replyMessageId, quotedSeq=$quotedSeq, excerptBytes=${excerpt.length})"

final case class SessionRecord(
  state: RatchetState,
  version: Long,
  generation: Long,
  updatedAt: Long
):

  override def toString: String = s"SessionRecord(version=$version, generation=$generation)"

final case class MessageRecord(
  id: Long,
  conversationId: ByteVector,
  sessionId: SessionId,
  authorPub: Ed25519Public,
  devicePub: Ed25519Public,
  seq: Long,
  body: ByteVector,
  wire: ByteVector,
  state: MessageState,
  createdAt: Long,
  attempts: Int,
  order: Option[OrderStamp] = None
):

  override def toString: String = s"MessageRecord(id=$id, seq=$seq, state=$state)"

final case class AppendResult(session: SessionRecord, message: MessageRecord)

final case class ContactRecord(
  userPub: Ed25519Public,
  data: ContactData,
  version: Long,
  createdAt: Long
):

  def isActive: Boolean = data.state == ContactState.Active

  override def toString: String = s"ContactRecord(version=$version, confirmation=${data.confirmationState})"

/** A tombstone row is kept so a deleted relationship cannot be resurrected by rolling back a row. The row version is compared with
  * `meta["blocked-version/<hex>"]`; a missing or lower row fails closed.
  */
final case class BlockedPeerRecord(
  userPub: Ed25519Public,
  version: Long,
  createdAt: Long,
  updatedAt: Long
):

  override def toString: String = s"BlockedPeerRecord(version=$version)"

final case class InvitationRecord(
  id: ByteVector,
  data: InvitationData,
  version: Long,
  createdAt: Long
):

  override def toString: String = s"InvitationRecord(version=$version, state=${data.state})"

enum GroupMessageDirection:
  case Inbound, Outbound

object GroupMessageDirection:

  def code(value: GroupMessageDirection): Int =
    value match
      case GroupMessageDirection.Inbound  => 1
      case GroupMessageDirection.Outbound => 2

  def fromCode(value: Int): Either[StorageError, GroupMessageDirection] =
    value match
      case 1 => Right(GroupMessageDirection.Inbound)
      case 2 => Right(GroupMessageDirection.Outbound)
      case _ => Left(StorageError.InvalidEnvelope)

enum GroupInviteDirection:
  case Incoming, Outgoing

object GroupInviteDirection:

  def code(value: GroupInviteDirection): Int =
    value match
      case GroupInviteDirection.Incoming => 1
      case GroupInviteDirection.Outgoing => 2

  def fromCode(value: Int): Either[StorageError, GroupInviteDirection] =
    value match
      case 1 => Right(GroupInviteDirection.Incoming)
      case 2 => Right(GroupInviteDirection.Outgoing)
      case _ => Left(StorageError.InvalidEnvelope)

enum GroupInviteState:
  case Pending, Accepted, Rejected, Expired, Failed

object GroupInviteState:

  def code(value: GroupInviteState): Int =
    value match
      case GroupInviteState.Pending  => 1
      case GroupInviteState.Accepted => 2
      case GroupInviteState.Rejected => 3
      case GroupInviteState.Expired  => 4
      case GroupInviteState.Failed   => 5

  def fromCode(value: Int): Either[StorageError, GroupInviteState] =
    value match
      case 1 => Right(GroupInviteState.Pending)
      case 2 => Right(GroupInviteState.Accepted)
      case 3 => Right(GroupInviteState.Rejected)
      case 4 => Right(GroupInviteState.Expired)
      case 5 => Right(GroupInviteState.Failed)
      case _ => Left(StorageError.InvalidEnvelope)

final case class GroupRecord(
  id: ByteVector,
  name: String,
  owner: yochat.core.Ed25519Public,
  ops: Vector[yochat.core.GroupOp],
  version: Long,
  dissolved: Boolean,
  createdAt: Long,
  updatedAt: Long
):

  override def toString: String = s"GroupRecord(id=${id.toHex.take(8)}, ops=${ops.size}, version=$version, dissolved=$dissolved)"

final case class GroupInviteRecord(
  inviteId: ByteVector,
  groupId: ByteVector,
  direction: GroupInviteDirection,
  peerUserPub: yochat.core.Ed25519Public,
  state: GroupInviteState,
  ops: Vector[yochat.core.GroupOp],
  watermarks: Map[yochat.core.Ed25519Public, Long],
  expiresAt: Long,
  createdAt: Long,
  updatedAt: Long
):

  override def toString: String =
    s"GroupInviteRecord(direction=$direction, state=$state, ops=${ops.size})"

final case class GroupMessageMeta(
  messageId: Long,
  groupId: ByteVector,
  authorPub: yochat.core.Ed25519Public,
  devicePub: yochat.core.Ed25519Public,
  authorSeq: Long,
  kind: yochat.core.GroupKind,
  direction: GroupMessageDirection,
  createdAt: Long
):

  override def toString: String = s"GroupMessageMeta(messageId=$messageId, kind=$kind, authorSeq=$authorSeq)"

final case class GroupMessageRow(
  meta: GroupMessageMeta,
  body: ByteVector,
  state: MessageState
):

  override def toString: String = s"GroupMessageRow(messageId=${meta.messageId}, authorSeq=${meta.authorSeq})"

final case class GroupBlockRecord(groupId: ByteVector, userPub: yochat.core.Ed25519Public, createdAt: Long)

final case class GroupMessageInsert(groupId: ByteVector, kind: yochat.core.GroupKind, authorSeq: Long, direction: GroupMessageDirection)

final case class ConversationRecord(
  id: ByteVector,
  peerUserPub: Ed25519Public,
  createdAt: Long,
  lastAppliedSeq: Long
):

  override def toString: String = s"ConversationRecord(lastAppliedSeq=$lastAppliedSeq)"

enum DeviceRole:
  case Primary, Companion

  def code: Int =
    this match
      case DeviceRole.Primary   => 1
      case DeviceRole.Companion => 2

object DeviceRole:

  def fromCode(value: Int): Either[StorageError, DeviceRole] =
    value match
      case 1 => Right(DeviceRole.Primary)
      case 2 => Right(DeviceRole.Companion)
      case _ => Left(StorageError.InvalidEnvelope)

final case class DeviceRecord(
  devicePub: Ed25519Public,
  userPub: Ed25519Public,
  role: DeviceRole,
  name: String,
  authorization: ByteVector,
  version: Long,
  createdAt: Long,
  revokedAt: Option[Long],
  joinEpoch: Long,
  joinManifest: ByteVector,
  joinManifestHash: ByteVector,
  joinCursorSyncSeq: Long,
  pairingNonce: Option[ByteVector],
  requestHash: Option[ByteVector],
  fanoutPub: Option[X25519Public] = None
):

  def isRevoked: Boolean = revokedAt.isDefined

  override def toString: String =
    s"DeviceRecord(role=$role, version=$version, revoked=${isRevoked}, manifestBytes=${joinManifest.size})"

final case class DeviceSyncRecord(
  peerDevicePub: Ed25519Public,
  syncRoot: ByteVector,
  lastAckedSyncSeq: Long,
  lastBatchSeq: Long,
  lastBatchHash: ByteVector,
  version: Long,
  updatedAt: Long
):

  override def toString: String =
    s"DeviceSyncRecord(lastAckedSyncSeq=$lastAckedSyncSeq, lastBatchSeq=$lastBatchSeq, version=$version)"

final case class DeliveryReceipt(
  conversationId: ByteVector,
  authorDevice: Ed25519Public,
  authorSeq: Long,
  recipientDevice: Ed25519Public,
  logicalKey: LogicalKey,
  state: Int,
  createdAt: Long,
  updatedAt: Long,
  attempts: Int
):

  override def toString: String =
    s"DeliveryReceipt(seq=$authorSeq, recipient=${recipientDevice.bytes.toHex.take(8)}, state=$state, attempts=$attempts)"

final case class CompanionMessageRecord(
  sourceId: Long,
  conversationId: ByteVector,
  authorPub: Ed25519Public,
  devicePub: Ed25519Public,
  seq: Long,
  body: ByteVector,
  state: MessageState,
  createdAt: Long,
  syncSeq: Long,
  logicalKey: Option[LogicalKey] = None
):

  override def toString: String =
    s"CompanionMessageRecord(sourceId=$sourceId, seq=$seq, state=$state, syncSeq=$syncSeq)"

final case class StoreSnapshot(
  contacts: List[ContactRecord],
  invitations: List[InvitationRecord],
  sessions: List[SessionRecord],
  conversations: List[ConversationRecord],
  messages: Map[ByteVector, List[MessageRecord]],
  bindings: Set[ByteVector] = Set.empty,
  groupMessages: Map[Long, GroupMessageMeta] = Map.empty
)

final case class HandshakeWrite(
  contact: Option[(Ed25519Public, ContactData)],
  conversation: Option[(ByteVector, Ed25519Public)],
  sessions: Vector[RatchetState],
  invitation: Option[(ByteVector, InvitationData)],
  deleteInvitation: Option[ByteVector],
  retire: Vector[(SessionId, CutoverRole, CutoverEvidence)],
  deletePendingSessions: Vector[SessionId]
):

  override def toString: String =
    s"HandshakeWrite(contact=${contact.isDefined}, conversation=${conversation.isDefined}, sessions=${sessions.size}, " +
      s"invitation=${invitation.isDefined}, deleteInvitation=${deleteInvitation.isDefined}, retire=${retire.size}, " +
      s"deletePending=${deletePendingSessions.size})"

enum CutoverRole:
  case Initiator, Responder

final case class CutoverEvidence(
  confirmAckReceived: Boolean,
  firstNewSessionDataReceived: Boolean
)

/** Result of a bounded local search. `scanned` counts decrypted rows; `truncated` means the result set is incomplete (the hit limit or the scan
  * limit stopped it while rows remained), so a caller cannot report "no results" for an unfinished scan.
  */
final case class SearchOutcome(hits: List[MessageRecord], scanned: Int, truncated: Boolean):

  override def toString: String = s"SearchOutcome(hits=${hits.size}, scanned=$scanned, truncated=$truncated)"

/** The single source of truth for search bounds (ADR-0013). Server and gates read these constants so the declared limits cannot drift from the
  * code that enforces them.
  */
object SearchLimits:

  val Scan: Int      = 5_000
  val Results: Int   = 50
  val MaxNeedle: Int = 200

enum FileDirection:
  case Outbound, Inbound

object FileDirection:

  def code(value: FileDirection): Int = value match
    case FileDirection.Outbound => 1
    case FileDirection.Inbound  => 2

  def fromCode(value: Int): Either[StorageError, FileDirection] = value match
    case 1 => Right(FileDirection.Outbound)
    case 2 => Right(FileDirection.Inbound)
    case _ => Left(StorageError.InvalidEnvelope)

enum FileSendStatus:
  case Active, Revoked, Expired

object FileSendStatus:

  def code(value: FileSendStatus): Int = value match
    case FileSendStatus.Active  => 1
    case FileSendStatus.Revoked => 2
    case FileSendStatus.Expired => 3

  def fromCode(value: Int): Either[StorageError, FileSendStatus] = value match
    case 1 => Right(FileSendStatus.Active)
    case 2 => Right(FileSendStatus.Revoked)
    case 3 => Right(FileSendStatus.Expired)
    case _ => Left(StorageError.InvalidEnvelope)

final case class FileSendMeta(
  displayName: String,
  contentId: ByteVector,
  size: Long,
  chunkSize: Int,
  chunkCount: Int,
  chunkRoot: ByteVector,
  sourceMtime: Long,
  sourceSize: Long,
  sourcePath: Option[String],
  copy: Boolean
):
  override def toString: String = s"FileSendMeta(size=$size, chunks=$chunkCount, copy=$copy)"

final case class FileSendInsert(
  sendId: ByteVector,
  conversationId: ByteVector,
  direction: FileDirection,
  peerUserPub: Ed25519Public,
  peerDevicePub: Ed25519Public,
  status: FileSendStatus,
  expiresAt: Long,
  revision: Long,
  createdAt: Long,
  meta: FileSendMeta,
  leaves: Option[Vector[ByteVector]]
)

final case class FileSendRecord(
  sendId: ByteVector,
  messageId: Long,
  conversationId: ByteVector,
  direction: FileDirection,
  peerUserPub: Ed25519Public,
  peerDevicePub: Ed25519Public,
  status: FileSendStatus,
  expiresAt: Long,
  revision: Long,
  createdAt: Long,
  updatedAt: Long,
  contentTag: ByteVector,
  meta: FileSendMeta,
  leaves: Option[Vector[ByteVector]]
):
  override def toString: String = s"FileSendRecord(direction=$direction, status=$status, revision=$revision)"

enum FileShareKind:
  case File, Directory

object FileShareKind:

  def code(value: FileShareKind): Int = value match
    case FileShareKind.File      => 1
    case FileShareKind.Directory => 2

  def fromCode(value: Int): Either[StorageError, FileShareKind] = value match
    case 1 => Right(FileShareKind.File)
    case 2 => Right(FileShareKind.Directory)
    case _ => Left(StorageError.InvalidEnvelope)

enum FileShareStatus:
  case Active, Revoked, Expired

object FileShareStatus:

  def code(value: FileShareStatus): Int = value match
    case FileShareStatus.Active  => 1
    case FileShareStatus.Revoked => 2
    case FileShareStatus.Expired => 3

  def fromCode(value: Int): Either[StorageError, FileShareStatus] = value match
    case 1 => Right(FileShareStatus.Active)
    case 2 => Right(FileShareStatus.Revoked)
    case 3 => Right(FileShareStatus.Expired)
    case _ => Left(StorageError.InvalidEnvelope)

final case class FileShareMeta(
  rootPath: String,
  displayName: String,
  kind: FileShareKind,
  contentId: Option[ByteVector],
  size: Option[Long]
):
  override def toString: String = s"FileShareMeta(kind=$kind, nameBytes=${displayName.length})"

final case class FileShareRecord(
  shareId: ByteVector,
  devicePub: Ed25519Public,
  status: FileShareStatus,
  expiresAt: Option[Long],
  createdAt: Long,
  updatedAt: Long,
  meta: FileShareMeta
):
  override def toString: String = s"FileShareRecord(share=${shareId.toHex.take(8)}, status=$status)"

enum GrantScope:
  case All, Group, Contact

object GrantScope:

  def code(value: GrantScope): Int = value match
    case GrantScope.All     => 1
    case GrantScope.Group   => 2
    case GrantScope.Contact => 3

  def fromCode(value: Int): Either[StorageError, GrantScope] = value match
    case 1 => Right(GrantScope.All)
    case 2 => Right(GrantScope.Group)
    case 3 => Right(GrantScope.Contact)
    case _ => Left(StorageError.InvalidEnvelope)

final case class FileShareGrant(scope: GrantScope, scopeId: ByteVector)

enum TransferDirection:
  case Provider, Requester

object TransferDirection:

  def code(value: TransferDirection): Int = value match
    case TransferDirection.Provider  => 1
    case TransferDirection.Requester => 2

  def fromCode(value: Int): Either[StorageError, TransferDirection] = value match
    case 1 => Right(TransferDirection.Provider)
    case 2 => Right(TransferDirection.Requester)
    case _ => Left(StorageError.InvalidEnvelope)

enum TransferKind:
  case Download, Browse

object TransferKind:

  def code(value: TransferKind): Int = value match
    case TransferKind.Download => 1
    case TransferKind.Browse   => 2

  def fromCode(value: Int): Either[StorageError, TransferKind] = value match
    case 1 => Right(TransferKind.Download)
    case 2 => Right(TransferKind.Browse)
    case _ => Left(StorageError.InvalidEnvelope)

enum TransferOutcome:
  case Started, Success, Failed, Cancelled

object TransferOutcome:

  def code(value: TransferOutcome): Int = value match
    case TransferOutcome.Started   => 1
    case TransferOutcome.Success   => 2
    case TransferOutcome.Failed    => 3
    case TransferOutcome.Cancelled => 4

  def fromCode(value: Int): Either[StorageError, TransferOutcome] = value match
    case 1 => Right(TransferOutcome.Started)
    case 2 => Right(TransferOutcome.Success)
    case 3 => Right(TransferOutcome.Failed)
    case 4 => Right(TransferOutcome.Cancelled)
    case _ => Left(StorageError.InvalidEnvelope)

final case class TransferRecord(
  id: Long,
  downloadId: Option[ByteVector],
  direction: TransferDirection,
  kind: TransferKind,
  contentTag: Option[ByteVector],
  peerUserPub: Ed25519Public,
  peerDevicePub: Ed25519Public,
  startedAt: Long,
  endedAt: Option[Long],
  bytes: Long,
  outcome: TransferOutcome,
  errorCode: Option[String]
):
  override def toString: String = s"TransferRecord(id=$id, kind=$kind, outcome=$outcome)"

final case class TransferSummary(
  downloads: Long,
  uniqueDownloaders: Long,
  successes: Long,
  uniqueSuccessful: Long,
  browses: Long,
  uniqueBrowsers: Long
):
  override def toString: String = s"TransferSummary(downloads=$downloads, successes=$successes, browses=$browses)"

final case class TransferProgressRecord(
  downloadId: ByteVector,
  contentTag: ByteVector,
  receivedBitmap: ByteVector,
  updatedAt: Long,
  tempPath: String
):
  override def toString: String = s"TransferProgressRecord(download=${downloadId.toHex.take(8)}, bytes=${receivedBitmap.size})"

enum MirrorContentStatus:
  case Active, Revoked, Missing

object MirrorContentStatus:

  def code(value: MirrorContentStatus): Int = value match
    case MirrorContentStatus.Active  => 1
    case MirrorContentStatus.Revoked => 2
    case MirrorContentStatus.Missing => 3

  def fromCode(value: Int): Either[StorageError, MirrorContentStatus] = value match
    case 1 => Right(MirrorContentStatus.Active)
    case 2 => Right(MirrorContentStatus.Revoked)
    case 3 => Right(MirrorContentStatus.Missing)
    case _ => Left(StorageError.InvalidEnvelope)

final case class MirrorContentMeta(
  contentId: ByteVector,
  path: String,
  displayName: String,
  size: Long,
  chunkRoot: ByteVector
):
  override def toString: String = s"MirrorContentMeta(size=$size, nameBytes=${displayName.length})"

final case class MirrorContentRecord(
  contentTag: ByteVector,
  mirrorDevicePub: Ed25519Public,
  sourceDevicePub: Ed25519Public,
  status: MirrorContentStatus,
  createdAt: Long,
  updatedAt: Long,
  meta: MirrorContentMeta
):
  override def toString: String = s"MirrorContentRecord(status=$status)"

enum MirrorDecision:
  case Registered, Revoked

object MirrorDecision:

  def code(value: MirrorDecision): Int = value match
    case MirrorDecision.Registered => 1
    case MirrorDecision.Revoked    => 2

  def fromCode(value: Int): Either[StorageError, MirrorDecision] = value match
    case 1 => Right(MirrorDecision.Registered)
    case 2 => Right(MirrorDecision.Revoked)
    case _ => Left(StorageError.InvalidEnvelope)

final case class MirrorRegistrationRecord(
  contentTag: ByteVector,
  mirrorDevicePub: Ed25519Public,
  sourceDevicePub: Ed25519Public,
  decision: MirrorDecision,
  updatedAt: Long
)

enum MirrorConsentDecision:
  case Once, Always, Deny

object MirrorConsentDecision:

  def code(value: MirrorConsentDecision): Int = value match
    case MirrorConsentDecision.Once   => 1
    case MirrorConsentDecision.Always => 2
    case MirrorConsentDecision.Deny   => 3

  def fromCode(value: Int): Either[StorageError, MirrorConsentDecision] = value match
    case 1 => Right(MirrorConsentDecision.Once)
    case 2 => Right(MirrorConsentDecision.Always)
    case 3 => Right(MirrorConsentDecision.Deny)
    case _ => Left(StorageError.InvalidEnvelope)

final case class MirrorConsentRecord(
  contentTag: ByteVector,
  mirrorDevicePub: Ed25519Public,
  requesterUserPub: Ed25519Public,
  requesterDevicePub: Ed25519Public,
  decision: MirrorConsentDecision,
  updatedAt: Long
)
