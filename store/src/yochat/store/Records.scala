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
  bindings: Set[ByteVector] = Set.empty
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
