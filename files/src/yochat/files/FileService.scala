package yochat.files

// Map lookups for transfer maps are Option-safe; Ref reads are IO.
// scalafix:off DisableSyntax.no-unsafe-get

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption, StandardOpenOption}
import java.time.Clock

import scala.concurrent.duration.*

import cats.effect.{FiberIO, IO, Ref, Resource}
import scodec.bits.ByteVector
import ujson.Value

import yochat.core.{Crypto, DisplayName, Ed25519Public, FileDescriptor}
import yochat.core.app.LocalIdentity
import yochat.store.{
  FileDirection,
  FileSendInsert,
  FileSendMeta,
  FileSendStatus,
  FileShareGrant,
  FileShareKind,
  FileShareMeta,
  FileShareRecord,
  FileShareStatus,
  GrantScope,
  MirrorConsentDecision,
  MirrorConsentRecord,
  MirrorContentMeta,
  MirrorContentStatus,
  Store
}
import yochat.transport.{RelayClient, RelayIncoming, RelayPayload}

/** S5 file transfer entry point: outbound preparation, local shares, browse/download requests, lifecycle frames, records and diagnostics.
  * Inbound frames are owned by a single dispatcher loop; provider and requester handlers live in [[FileProvider]] and [[FileRequester]].
  */
final class FileService private[files] (
  private[files] val ctx: FileContext,
  private val dispatcher: FiberIO[Unit],
  private val cleanup: FiberIO[Unit]
):

  // ---- send preparation -----------------------------------------------------------------------------------------

  def prepareSend(request: SendRequest): IO[Either[FileError, PreparedSend]] =
    FileService.prepareSend(ctx, request)

  // ---- local shares ---------------------------------------------------------------------------------------------

  def registerShare(request: RegisterShareRequest): IO[Either[FileError, FileShareRecord]] =
    FileService.registerShare(ctx, request)

  def localShares: IO[Either[FileError, Vector[FileShareRecord]]] =
    ctx.store.listFileShares(ctx.identity.device.publicKey).map(_.left.map(_ => FileError.Storage))

  def revokeShare(shareId: ByteVector): IO[Either[FileError, Unit]] =
    ctx.store
      .updateFileShareStatus(shareId, FileShareStatus.Revoked, ctx.now)
      .map(_.left.map(_ => FileError.Storage).map(_ => ()))

  // ---- browse ---------------------------------------------------------------------------------------------------

  def browseShares(providerUser: Ed25519Public, providerDevice: Ed25519Public): IO[Either[FileError, Vector[ShareView]]] =
    FileRequester.browseShares(ctx, providerUser, providerDevice)

  def browseDirectory(
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public,
    shareId: ByteVector,
    relative: String,
    cursor: Option[String]
  ): IO[Either[FileError, BrowseView]] =
    FileRequester.browseDirectory(ctx, providerUser, providerDevice, shareId, relative, cursor)

  // ---- downloads ------------------------------------------------------------------------------------------------

  def startDownloadSend(
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public,
    descriptor: FileDescriptor,
    downloadId: ByteVector
  ): IO[Either[FileError, Unit]] =
    FileDownloader.start(ctx, DownloadRef.Send(providerUser, providerDevice, descriptor), downloadId)

  def startDownloadShare(
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public,
    shareId: ByteVector,
    relative: String,
    expectedContentId: Option[ByteVector],
    downloadId: ByteVector
  ): IO[Either[FileError, Unit]] =
    FileDownloader.start(ctx, DownloadRef.Share(providerUser, providerDevice, shareId, relative, expectedContentId), downloadId)

  def downloadViews: IO[Vector[DownloadView]] =
    ctx.downloads.get.flatMap { states =>
      states.values.toVector.sortBy(_.startedAt).foldLeft(IO.pure(Vector.empty[DownloadView])) { (acc, state) =>
        acc.flatMap(values => state.snapshot.get.map(snapshot => values :+ snapshot.view))
      }
    }

  def cancelDownload(downloadId: ByteVector): IO[Either[FileError, Unit]] =
    ctx.downloads.get.map(_.get(downloadId.toHex)).flatMap {
      case None        => IO.pure(Left(FileError.NotFound))
      case Some(state) =>
        state.update(current => current.copy(state = "cancelled", error = Some("cancelled"))) *>
          state.cancel.complete(()).as(Right(()))
    }

  // ---- lifecycle frames -----------------------------------------------------------------------------------------

  def revokeSend(peerUser: Ed25519Public, peerDevice: Ed25519Public, sendId: ByteVector): IO[Either[FileError, Unit]] =
    ctx.store.loadFileSend(FileDirection.Outbound, peerDevice, sendId).flatMap {
      case Left(_)                                         => IO.pure(Left(FileError.NotFound))
      case Right(record) if record.peerUserPub != peerUser => IO.pure(Left(FileError.Unauthorized))
      case Right(record)                                   =>
        val now      = ctx.now
        val revision = record.revision + 1L
        ctx.store
          .updateFileSendStatus(FileDirection.Outbound, peerDevice, sendId, FileSendStatus.Revoked, record.expiresAt, revision, now)
          .flatMap {
            case Left(_)  => IO.pure(Left(FileError.Storage))
            case Right(_) => FileService.sendLifecycle(ctx, peerDevice, "revoke", sendId, revision, record.expiresAt, now).as(Right(()))
          }
    }

  def extendSend(peerUser: Ed25519Public, peerDevice: Ed25519Public, sendId: ByteVector, expiresAt: Long): IO[Either[FileError, Unit]] =
    ctx.store.loadFileSend(FileDirection.Outbound, peerDevice, sendId).flatMap {
      case Left(_)                                         => IO.pure(Left(FileError.NotFound))
      case Right(record) if record.peerUserPub != peerUser => IO.pure(Left(FileError.Unauthorized))
      case Right(record)                                   =>
        if record.status == FileSendStatus.Revoked then IO.pure(Left(FileError.Revoked))
        else if expiresAt <= ctx.now then IO.pure(Left(FileError.Expired))
        else
          val revision = record.revision + 1L
          ctx.store
            .updateFileSendStatus(FileDirection.Outbound, peerDevice, sendId, FileSendStatus.Active, expiresAt, revision, ctx.now)
            .flatMap {
              case Left(_)  => IO.pure(Left(FileError.Storage))
              case Right(_) => FileService.sendLifecycle(ctx, peerDevice, "expire-update", sendId, revision, expiresAt, ctx.now).as(Right(()))
            }
    }

  // ---- mirrors --------------------------------------------------------------------------------------------------

  def registerAsMirror(
    sourceUser: Ed25519Public,
    sourceDevice: Ed25519Public,
    contentId: ByteVector,
    localPath: Path,
    displayName: String,
    size: Long,
    chunkRoot: ByteVector
  ): IO[Either[FileError, Unit]] =
    val meta = MirrorContentMeta(contentId, localPath.toString, DisplayName.sanitize(displayName), size, chunkRoot)
    ctx.store
      .upsertMirrorContent(ctx.identity.device.publicKey, sourceDevice, meta, MirrorContentStatus.Active, ctx.now)
      .flatMap {
        case Left(_)  => IO.pure(Left(FileError.Storage))
        case Right(_) =>
          FileRequester.withRequester(ctx, sourceUser, sourceDevice) { channel =>
            FileRequester
              .sendSealed(ctx, channel, "mirror-register", "contentId" -> ujson.Str(contentId.toHex))
              .flatMap(_ => FileRequester.awaitControl(channel, Set("mirror-ack"), 15.seconds))
              .map(_.map(_ => ()))
          }
      }

  def registerMirrorForDownload(downloadId: ByteVector): IO[Either[FileError, Unit]] =
    ctx.downloads.get.map(_.get(downloadId.toHex)).flatMap {
      case None        => IO.pure(Left(FileError.NotFound))
      case Some(state) =>
        state.snapshot.get.flatMap { snapshot =>
          (snapshot.state, snapshot.path, snapshot.contentId, snapshot.sourceUser, snapshot.sourceDevice) match
            case ("complete", Some(path), contentId, Some(sourceUser), Some(sourceDevice))
                if contentId.nonEmpty && snapshot.chunkRoot.nonEmpty =>
              (parseKey(sourceUser), parseKey(sourceDevice), ByteVector.fromHex(contentId)) match
                case (Some(user), Some(device), Some(content)) =>
                  registerAsMirror(user, device, content, Path.of(path), snapshot.displayName, snapshot.size, snapshot.chunkRoot)
                case _                                         => IO.pure(Left(FileError.Protocol("mirror-source")))
            case _ => IO.pure(Left(FileError.Unavailable))
        }
    }

  private def parseKey(raw: String): Option[Ed25519Public] =
    ByteVector.fromHex(raw).flatMap(value => Ed25519Public.from(value).toOption)

  def mirrorConsents: IO[Vector[PendingConsentView]] =
    ctx.pending.get.map(_.values.toVector.sortBy(_.id).map(_.view))

  def answerConsent(id: String, decision: String): IO[Either[FileError, Unit]] =
    ctx.pending.get.map(_.get(id)).flatMap {
      case None       => IO.pure(Left(FileError.NotFound))
      case Some(item) =>
        val parsed = decision match
          case "once"   => Some(MirrorConsentDecision.Once)
          case "always" => Some(MirrorConsentDecision.Always)
          case "deny"   => Some(MirrorConsentDecision.Deny)
          case _        => None
        parsed match
          case None       => IO.pure(Left(FileError.Protocol("decision")))
          case Some(mode) =>
            ctx.store
              .upsertMirrorConsent(
                MirrorConsentRecord(item.contentTag, ctx.identity.device.publicKey, item.requesterUser, item.requesterDevice, mode, ctx.now)
              )
              .flatMap {
                case Left(_)  => IO.pure(Left(FileError.Storage))
                case Right(_) => ctx.pending.update(_ - id).as(Right(()))
              }
    }

  // ---- records and diagnostics ----------------------------------------------------------------------------------

  def listRecords(
    contentTag: Option[ByteVector],
    peerUser: Option[Ed25519Public],
    from: Option[Long],
    to: Option[Long],
    limit: Int
  ): IO[Either[FileError, Vector[yochat.store.TransferRecord]]] =
    ctx.store.listTransferRecords(contentTag, peerUser, from, to, limit).map(_.left.map(_ => FileError.Storage))

  def summarize(
    contentTag: Option[ByteVector],
    peerUser: Option[Ed25519Public],
    from: Option[Long],
    to: Option[Long]
  ): IO[Either[FileError, yochat.store.TransferSummary]] =
    ctx.store.transferSummary(contentTag, peerUser, from, to).map(_.left.map(_ => FileError.Storage))

  def deleteRecords(from: Option[Long], to: Option[Long]): IO[Either[FileError, Long]] =
    ctx.store.deleteTransferRecords(from, to).map(_.left.map(_ => FileError.Storage))

  def activeTransfers: IO[Vector[ActiveTransferView]] =
    ctx.active.get.flatMap(_.values.toVector.foldLeft(IO.pure(Vector.empty[ActiveTransferView])) { (acc, item) =>
      acc.flatMap(values => item.viewNow("经中继").map(values :+ _))
    })

  def stats: IO[FileStats] =
    for
      counters <- ctx.counters.get
      current  <- ctx.active.get
      pending  <- ctx.pending.get
    yield FileStats(counters.rejected, counters.queued, current.size, pending.size)

  private def stop: IO[Unit] = dispatcher.cancel *> cleanup.cancel

  // ---- inbound dispatch -----------------------------------------------------------------------------------------

  private[files] def dispatch(incoming: RelayIncoming): IO[Unit] = FileService.dispatch(ctx, incoming)

object FileService:

  private[files] def dispatch(ctx: FileContext, incoming: RelayIncoming): IO[Unit] =
    incoming.payload match
      case RelayPayload.FileControl(bytes) =>
        parseJson(bytes) match
          case Left(_)  => IO.unit
          case Right(v) => handleControl(ctx, incoming.from, v)
      case RelayPayload.FileChunk(bytes)   => handleChunk(ctx, incoming.from, bytes)
      case _                               => IO.unit

  private def handleControl(ctx: FileContext, from: Ed25519Public, value: Value): IO[Unit] =
    FileControl.string(value, "type") match
      case Left(_)                           => IO.unit
      case Right("hello")                    => FileProvider.handleHello(ctx, from, value)
      case Right("hello-ack")                => FileRequester.handleHelloAck(ctx, from, value)
      case Right("sealed")                   => handleSealed(ctx, from, value)
      case Right("revoke" | "expire-update") => FileProvider.handleLifecycle(ctx, from, value)
      case Right(_)                          => IO.unit

  private def handleSealed(ctx: FileContext, from: Ed25519Public, value: Value): IO[Unit] =
    FileControl.parseSealed(value) match
      case Left(_)      => IO.unit
      case Right(frame) =>
        ctx.requesters.get.flatMap { values =>
          values.collectFirst { case (id, channel) if id == frame.transferId.toHex => channel } match
            case Some(channel) => FileRequester.handleSealed(channel, from, frame)
            case None          =>
              ctx.providers.get.flatMap { providers =>
                providers.collectFirst { case (id, session) if id == frame.transferId.toHex => session } match
                  case Some(session) => FileProvider.handleSealed(ctx, session, from, frame)
                  case None          => IO.unit
              }
        }

  private def handleChunk(ctx: FileContext, from: Ed25519Public, bytes: ByteVector): IO[Unit] =
    FileControl.parseChunkFrame(bytes) match
      case Left(_)                                => IO.unit
      case Right((transferId, index, ciphertext)) =>
        ctx.requesters.get.flatMap { values =>
          values.collectFirst { case (id, channel) if id == transferId.toHex => channel } match
            case None          => IO.unit
            case Some(channel) =>
              if from != channel.providerDevice then IO.unit
              else channel.queue.tryOffer(Incoming.Chunk(index, ciphertext)).void
        }

  def create(
    store: Store,
    relay: RelayClient,
    identity: LocalIdentity,
    dataDir: Path,
    clock: Clock = Clock.systemUTC(),
    publish: String => IO[Unit] = _ => IO.unit
  ): Resource[IO, FileService] =
    Resource.make {
      for
        providers  <- Ref.of[IO, Map[String, ProviderSession]](Map.empty)
        requesters <- Ref.of[IO, Map[String, RequesterChannel]](Map.empty)
        downloads  <- Ref.of[IO, Map[String, DownloadState]](Map.empty)
        pending    <- Ref.of[IO, Map[String, PendingConsent]](Map.empty)
        active     <- Ref.of[IO, Map[String, ActiveTransferState]](Map.empty)
        limiter    <- RateLimiter.create
        counters   <- Ref.of[IO, Counters](Counters(0L, 0L))
        context     =
          FileContext(store, relay, identity, clock, dataDir, publish, providers, requesters, downloads, pending, active, limiter, counters)
        dispatcher <- relay.fileIncoming.flatMap(incoming => FileService.dispatch(context, incoming).attempt.void).foreverM.void.start
        cleanup    <- FileService.cleanupLoop(context).start
        ready       = new FileService(context, dispatcher, cleanup)
      yield ready
    }(_.stop)

  private def cleanupLoop(context: FileContext): IO[Unit] =
    def loop: IO[Unit] =
      IO.sleep(1.minute).flatMap(_ => cleanupOnce(context)) *> IO.defer(loop)
    loop

  private def cleanupOnce(context: FileContext): IO[Unit] =
    for
      now   <- IO.realTime.map(_.toMillis)
      _     <- context.providers.update(_.filter { case (_, session) => now - session.createdAt <= 10L * 60L * 1000L })
      _     <- context.requesters.update(_.filter { case (_, channel) => !channel.closed })
      stale <- context.store.listStaleTransferProgress(now - 7L * 24L * 60L * 60L * 1000L)
      _     <- stale match
                 case Right(values) =>
                   values.foldLeft(IO.unit) { (acc, record) =>
                     acc *> IO.blocking(Files.deleteIfExists(Path.of(record.tempPath))).attempt.void *>
                       context.store.deleteTransferProgress(record.downloadId).void
                   }
                 case Left(_)       => IO.unit
    yield ()

  // ---- send preparation -----------------------------------------------------------------------------------------

  private[files] def prepareSend(context: FileContext, request: SendRequest): IO[Either[FileError, PreparedSend]] =
    val path = request.path
    if !path.isAbsolute then IO.pure(Left(FileError.OutsideRoot))
    else
      IO.blocking {
        if !Files.isRegularFile(path) then Left(FileError.Changed)
        else
          val real   = path.toRealPath()
          val name   = DisplayName.sanitize(request.displayName.getOrElse(real.getFileName.toString))
          val now    = context.now
          val sendId = FileCrypto.randomBytes(16)
          FilePaths.hashFile(real).flatMap { case (contentId, size, leaves, chunkRoot) =>
            if size > FileDescriptor.MaxSize || leaves.size > FileDescriptor.MaxChunkCount then Left(FileError.Changed)
            else
              val (storedPath, mtime, storedSize, copied) =
                if request.copy then
                  val target = context.copiesDir.resolve(sendId.toHex)
                  Files.createDirectories(context.copiesDir)
                  Files.copy(real, target, StandardCopyOption.REPLACE_EXISTING)
                  try
                    val channel = java.nio.channels.FileChannel.open(target, StandardOpenOption.WRITE)
                    try channel.force(true)
                    finally channel.close()
                    setPermissions(target)
                  catch case _: java.io.IOException => ()
                  (target.toString, Files.getLastModifiedTime(target).toMillis, Files.size(target), true)
                else (real.toString, Files.getLastModifiedTime(real).toMillis, Files.size(real), false)
              val descriptor                              = FileDescriptor(
                sendId,
                contentId,
                size,
                FileDescriptor.ChunkSize,
                leaves.size,
                chunkRoot,
                request.expiresAt,
                context.identity.device.publicKey,
                copied,
                name
              )
              FileDescriptor.validate(descriptor).left.map(_ => FileError.Protocol("descriptor")).map { valid =>
                val meta   = FileSendMeta(
                  name,
                  contentId,
                  size,
                  FileDescriptor.ChunkSize,
                  leaves.size,
                  chunkRoot,
                  mtime,
                  storedSize,
                  Some(storedPath),
                  copied
                )
                val insert = FileSendInsert(
                  sendId,
                  request.conversationId,
                  FileDirection.Outbound,
                  request.peerUser,
                  request.peerDevice,
                  FileSendStatus.Active,
                  request.expiresAt,
                  0L,
                  now,
                  meta,
                  Some(leaves)
                )
                PreparedSend(valid, insert, leaves)
              }
          }
      }

  private def setPermissions(path: Path): Unit =
    try Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
    catch case _: UnsupportedOperationException => ()

  // ---- local shares ---------------------------------------------------------------------------------------------

  private[files] def registerShare(context: FileContext, request: RegisterShareRequest): IO[Either[FileError, FileShareRecord]] =
    FilePaths.registerRoot(request.path) match
      case Left(error) => IO.pure(Left(error))
      case Right(root) =>
        val kind = if Files.isDirectory(root) then FileShareKind.Directory else FileShareKind.File
        if kind != request.kind then IO.pure(Left(FileError.Protocol("share-kind")))
        else
          FileService.scopeGrants(request.grants) match
            case Left(error)   => IO.pure(Left(error))
            case Right(grants) =>
              val name    = DisplayName.sanitize(request.displayName.getOrElse(root.getFileName.toString))
              val content =
                if kind == FileShareKind.File then FilePaths.hashFile(root).map { case (id, len, _, _) => (Some(id), Some(len)) }
                else Right((None, None))
              content.fold(
                error => IO.pure(Left(error)),
                { case (contentId, size) =>
                  val meta = FileShareMeta(root.toString, name, kind, contentId, size)
                  context.store
                    .createFileShare(context.identity.device.publicKey, meta, grants, request.expiresAt, context.now)
                    .map(_.left.map(_ => FileError.Storage))
                }
              )

  private[files] def scopeGrants(inputs: Vector[ShareGrantInput]): Either[FileError, Vector[FileShareGrant]] =
    inputs.foldLeft[Either[FileError, Vector[FileShareGrant]]](Right(Vector.empty)) { (acc, input) =>
      acc.flatMap { values =>
        input.scope match
          case "all"               => Right(values :+ FileShareGrant(GrantScope.All, ByteVector.fill(32)(0.toByte)))
          case "group" | "contact" =>
            ByteVector.fromHex(input.id).filter(_.size == 32L) match
              case None        => Left(FileError.Protocol("grant"))
              case Some(value) =>
                Right(values :+ FileShareGrant(if input.scope == "group" then GrantScope.Group else GrantScope.Contact, value))
          case _                   => Left(FileError.Protocol("grant"))
      }
    }

  // ---- lifecycle ------------------------------------------------------------------------------------------------

  private[files] def sendLifecycle(
    context: FileContext,
    peerDevice: Ed25519Public,
    action: String,
    sendId: ByteVector,
    revision: Long,
    expiresAt: Long,
    now: Long
  ): IO[Unit] =
    val timestamp = now
    val input     = FileControl.lifecycleSigningInput(
      LifecycleFrame(
        action,
        sendId,
        context.identity.device.publicKey,
        revision,
        expiresAt,
        timestamp,
        yochat.core.Signature.from(ByteVector.fill(64)(0)).fold(_ => throw new IllegalStateException("signature"), identity)
      )
    )
    Crypto.sign(context.identity.device.privateKey, input) match
      case Left(_)       => IO.unit
      case Right(signed) =>
        val frame                             = LifecycleFrame(action, sendId, context.identity.device.publicKey, revision, expiresAt, timestamp, signed)
        val bytes                             = Crypto.text(ujson.write(FileControl.lifecycle(frame)))
        def attempt(remaining: Int): IO[Unit] =
          context.relay.send(peerDevice, RelayPayload.FileControl(bytes)).attempt.flatMap {
            case Right(_)                 => IO.unit
            case Left(_) if remaining > 1 => IO.sleep(5.seconds) *> attempt(remaining - 1)
            case Left(_)                  => IO.unit
          }
        attempt(3)

  private[files] def parseJson(bytes: ByteVector): Either[FileError, Value] =
    try Right(ujson.read(new String(bytes.toArray, StandardCharsets.UTF_8)))
    catch case _: Exception => Left(FileError.Protocol("json"))
