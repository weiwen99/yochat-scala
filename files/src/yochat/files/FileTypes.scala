package yochat.files

import scodec.bits.ByteVector

import yochat.core.{Ed25519Public, FileDescriptor}
import yochat.store.{FileSendInsert, FileShareKind}

/** A send prepared by the local side: descriptor for the message, the row to persist with it, and the leaf hashes. */
final case class PreparedSend(descriptor: FileDescriptor, insert: FileSendInsert, leaves: Vector[ByteVector])

final case class ShareView(
  shareId: String,
  displayName: String,
  isDirectory: Boolean,
  size: Option[Long],
  expiresAt: Option[Long]
)

final case class BrowseEntry(name: String, isDirectory: Boolean, size: Long)

final case class BrowseView(entries: Vector[BrowseEntry], next: Option[String], skippedSymlinks: Int)

final case class DownloadView(
  downloadId: String,
  contentId: String,
  displayName: String,
  size: Long,
  receivedChunks: Int,
  chunkCount: Int,
  bytes: Long,
  state: String,
  error: Option[String],
  sources: Int,
  path: Option[String]
)

final case class MirrorCandidate(devicePub: String, lease: String)

final case class PendingConsentView(
  id: String,
  contentTag: String,
  requesterUser: String,
  requesterDevice: String,
  displayName: String,
  size: Long
)

final case class ActiveTransferView(
  transferId: String,
  peerUser: String,
  peerDevice: String,
  bytes: Long,
  rate: Long,
  relativePath: String,
  startedAt: Long,
  relay: String
)

final case class FileStats(
  rejected: Long,
  queued: Long,
  activeTransfers: Int,
  pendingConsents: Int
)

final case class ShareGrantInput(scope: String, id: String)

final case class SendRequest(
  conversationId: ByteVector,
  peerUser: Ed25519Public,
  peerDevice: Ed25519Public,
  path: java.nio.file.Path,
  copy: Boolean,
  expiresAt: Long,
  displayName: Option[String]
)

final case class RegisterShareRequest(
  path: String,
  displayName: Option[String],
  kind: FileShareKind,
  grants: Vector[ShareGrantInput],
  expiresAt: Option[Long]
)
