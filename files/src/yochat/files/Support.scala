package yochat.files

// Mutable in-memory transfer state guarded by locks; refactors to Ref are out of scope.
// scalafix:off DisableSyntax.var
// scalafix:off DisableSyntax.no-unsafe-get
// scalafix:off DisableSyntax.no-bare-clock

import java.nio.file.Path
import java.time.Clock

import cats.effect.{Deferred, IO, Ref}
import cats.effect.std.{Queue, Semaphore}
import scodec.bits.ByteVector
import ujson.Value

import yochat.core.{Ed25519Public, FileDescriptor, Key32, X25519KeyPair}
import yochat.core.app.LocalIdentity
import yochat.store.Store
import yochat.transport.RelayClient

private[files] enum Incoming:
  case Control(value: Value)
  case Chunk(index: Int, ciphertext: ByteVector)

final private[files] class RequesterChannel(
  val transferId: ByteVector,
  val providerUser: Ed25519Public,
  val providerDevice: Ed25519Public,
  val ephemeral: X25519KeyPair,
  val queue: Queue[IO, Incoming],
  val lock: Semaphore[IO]
):
  var controlKey: Option[Key32]      = None
  var chunkKey: Option[Key32]        = None
  var chunkRoot: ByteVector          = ByteVector.empty
  var sendSeq: Long                  = 0L
  var recvSeq: Long                  = 0L
  var negotiated: Boolean            = false
  private[files] var closed: Boolean = false

final private[files] class ProviderSession(
  val transferId: ByteVector,
  val requesterUser: Ed25519Public,
  val requesterDevice: Ed25519Public,
  val ephemeral: X25519KeyPair,
  val controlKey: Key32,
  val chunkKey: Key32,
  val createdAt: Long,
  val lock: Semaphore[IO]
):
  var sendSeq: Long                = 0L
  var recvSeq: Long                = 0L
  var opened: Option[ProviderOpen] = None
  var requested: Set[Int]          = Set.empty
  var recordId: Option[Long]       = None
  var bytesSent: Long              = 0L

final private[files] case class ProviderOpen(
  downloadId: ByteVector,
  contentId: ByteVector,
  size: Long,
  chunkSize: Int,
  chunkCount: Int,
  chunkRoot: ByteVector,
  displayName: String,
  expiresAt: Long,
  sourceDevicePub: Ed25519Public,
  sourceUserPub: Ed25519Public,
  path: Path,
  leaves: Vector[ByteVector],
  contentTag: ByteVector,
  relativePath: String,
  localIsSource: Boolean
)

final private[files] case class MirrorOffer(devicePub: Ed25519Public, lease: String)

final private[files] case class Accepted(
  contentId: ByteVector,
  size: Long,
  chunkSize: Int,
  chunkCount: Int,
  chunkRoot: ByteVector,
  displayName: String,
  expiresAt: Long,
  sourceDevicePub: Ed25519Public,
  sourceUserPub: Ed25519Public,
  mirrors: Vector[MirrorOffer]
)

final private[files] case class ReceivedChunk(index: Int, bytes: ByteVector, invalid: Boolean)

private[files] enum DownloadRef:
  case Send(providerUser: Ed25519Public, providerDevice: Ed25519Public, descriptor: FileDescriptor)

  case Share(
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public,
    shareId: ByteVector,
    relative: String,
    expectedContentId: Option[ByteVector]
  )

  def targetUser: Ed25519Public =
    this match
      case Send(user, _, _)        => user
      case Share(user, _, _, _, _) => user

  def targetDevice: Ed25519Public =
    this match
      case Send(_, device, _)        => device
      case Share(_, device, _, _, _) => device

  def displayNameHint: String =
    this match
      case Send(_, _, descriptor)      => descriptor.displayName
      case Share(_, _, _, relative, _) =>
        relative.split('/').lastOption.filter(_.nonEmpty).getOrElse("file")

  def sizeHint: Long =
    this match
      case Send(_, _, descriptor) => descriptor.size
      case _                      => 0L

  def chunkCountHint: Int =
    this match
      case Send(_, _, descriptor) => descriptor.chunkCount
      case _                      => 0

final private[files] case class DownloadSnapshot(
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
  path: Option[String],
  chunkRoot: ByteVector = ByteVector.empty,
  sourceUser: Option[String] = None,
  sourceDevice: Option[String] = None
):

  def view: DownloadView =
    DownloadView(downloadId, contentId, displayName, size, receivedChunks, chunkCount, bytes, state, error, sources, path)

final private[files] class DownloadState(
  val downloadId: ByteVector,
  val reference: DownloadRef,
  val startedAt: Long,
  val cancel: Deferred[IO, Unit],
  val snapshot: Ref[IO, DownloadSnapshot]
):
  def update(change: DownloadSnapshot => DownloadSnapshot): IO[Unit] = snapshot.update(change)

final private[files] case class PendingConsent(
  id: String,
  contentTag: ByteVector,
  requesterUser: Ed25519Public,
  requesterDevice: Ed25519Public,
  displayName: String,
  size: Long,
  mirrorDevice: Ed25519Public,
  sourceDevice: Ed25519Public
):

  def view: PendingConsentView =
    PendingConsentView(
      id,
      contentTag.toHex,
      requesterUser.bytes.toHex,
      requesterDevice.bytes.toHex,
      displayName,
      size
    )

final private[files] case class ActiveTransferSnapshot(
  transferId: String,
  peerUser: String,
  peerDevice: String,
  bytes: Long,
  startedAt: Long,
  relativePath: String
)

final private[files] class ActiveTransferState(
  val transferId: String,
  val peerUser: String,
  val peerDevice: String,
  val startedAt: Long,
  val relativePath: String,
  val snapshot: Ref[IO, ActiveTransferSnapshot]
):

  def add(bytes: Long): IO[Unit] =
    snapshot.update(current => current.copy(bytes = current.bytes + bytes))

  def view(relayLabel: String): ActiveTransferView =
    ActiveTransferView(transferId, peerUser, peerDevice, bytes = 0L, rate = 0L, relativePath, startedAt, relayLabel)

  def viewNow(relayLabel: String): IO[ActiveTransferView] =
    snapshot.get.map { current =>
      val elapsed = math.max(1L, (System.currentTimeMillis() - current.startedAt) / 1_000L)
      ActiveTransferView(
        current.transferId,
        current.peerUser,
        current.peerDevice,
        current.bytes,
        current.bytes / elapsed,
        current.relativePath,
        current.startedAt,
        relayLabel
      )
    }

final private[files] case class Counters(rejected: Long, queued: Long)

final private[files] case class FileContext(
  store: Store,
  relay: RelayClient,
  identity: LocalIdentity,
  clock: Clock,
  dataDir: Path,
  publish: String => IO[Unit],
  providers: Ref[IO, Map[String, ProviderSession]],
  requesters: Ref[IO, Map[String, RequesterChannel]],
  downloads: Ref[IO, Map[String, DownloadState]],
  pending: Ref[IO, Map[String, PendingConsent]],
  active: Ref[IO, Map[String, ActiveTransferState]],
  limiter: RateLimiter,
  counters: Ref[IO, Counters]
):
  def now: Long = clock.millis()

  def downloadsDir: Path = dataDir.resolve("downloads")

  def copiesDir: Path = dataDir.resolve("files")
