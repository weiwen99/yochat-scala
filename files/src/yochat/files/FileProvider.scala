package yochat.files

// IO Ref reads and Map lookups are intentional here; the transfer state lives in Refs.
// scalafix:off

import java.nio.file.{Files, Path}

import cats.effect.IO
import scodec.bits.ByteVector
import ujson.Value

import yochat.core.{Crypto, DisplayName, Ed25519Public, FileDescriptor, Merkle, X25519KeyPair, X25519Public}
import yochat.store.{
  ContactState,
  FileDirection,
  FileSendStatus,
  FileShareGrant,
  FileShareKind,
  FileShareRecord,
  FileShareStatus,
  GrantScope,
  MirrorContentStatus,
  MirrorDecision,
  MirrorRegistrationRecord,
  TransferDirection,
  TransferKind,
  TransferOutcome
}
import yochat.transport.RelayPayload

/** Provider role: hello authorization, open authorization, chunk serving, browse, mirror registration and lifecycle frames. */
private[files] object FileProvider:

  def handleHello(ctx: FileContext, from: Ed25519Public, value: Value): IO[Unit] =
    FileControl.parseHello(value) match
      case Left(_)      => IO.unit
      case Right(hello) =>
        val timestamp   = ctx.now
        val input       = FileControl.helloSigningInput(
          hello.transferId,
          hello.requesterUser,
          hello.requesterDevice,
          hello.ephemeral,
          hello.timestamp
        )
        val signatureOk = hello.requesterDevice == from && Crypto.verify(hello.requesterDevice, input, hello.signature) &&
          math.abs(timestamp - hello.timestamp) <= 5L * 60L * 1000L
        if !signatureOk then IO.unit
        else
          authorizeRequester(ctx, hello.requesterUser, hello.requesterDevice).flatMap {
            case Left(_)  => IO.unit
            case Right(_) =>
              ctx.providers.get.flatMap { providers =>
                providers.collectFirst { case (id, value) if id == hello.transferId.toHex => value } match
                  case Some(_) => IO.unit
                  case None    =>
                    X25519Public.from(hello.ephemeral) match
                      case Left(_)       => IO.unit
                      case Right(remote) =>
                        val seed = FileCrypto.randomBytes(32)
                        X25519KeyPair.fromSeed(
                          yochat.core.X25519Private.from(seed).fold(_ => throw new IllegalStateException("seed"), identity)
                        ) match
                          case Left(_)          => IO.unit
                          case Right(ephemeral) =>
                            Crypto.agree(ephemeral.privateKey, remote) match
                              case Left(_)       => IO.unit
                              case Right(shared) =>
                                FileCrypto.handshakeKeys(
                                  shared,
                                  hello.transferId,
                                  hello.requesterDevice.bytes,
                                  ctx.identity.device.publicKey.bytes
                                ) match
                                  case Left(_)                 => IO.unit
                                  case Right((control, chunk)) =>
                                    cats.effect.std.Semaphore[IO](1).flatMap { sessionLock =>
                                      val session  = new ProviderSession(
                                        hello.transferId,
                                        hello.requesterUser,
                                        hello.requesterDevice,
                                        ephemeral,
                                        control,
                                        chunk,
                                        timestamp,
                                        sessionLock
                                      )
                                      val ackInput = FileControl.helloAckSigningInput(
                                        hello.transferId,
                                        ctx.identity.user.publicKey,
                                        ctx.identity.device.publicKey,
                                        ephemeral.publicKey.bytes,
                                        hello.requesterDevice,
                                        timestamp
                                      )
                                      Crypto.sign(ctx.identity.device.privateKey, ackInput) match
                                        case Left(_)       => IO.unit
                                        case Right(signed) =>
                                          val ack  = HelloAckFrame(
                                            hello.transferId,
                                            ctx.identity.user.publicKey,
                                            ctx.identity.device.publicKey,
                                            ephemeral.publicKey.bytes,
                                            hello.requesterDevice,
                                            timestamp,
                                            signed
                                          )
                                          val json = Crypto.text(ujson.write(FileControl.helloAck(ack)))
                                          ctx.relay.send(hello.requesterDevice, RelayPayload.FileControl(json)) *>
                                            ctx.providers.update(_.updated(hello.transferId.toHex, session))
                                    }
              }
          }

  def handleSealed(ctx: FileContext, session: ProviderSession, from: Ed25519Public, frame: SealedFrame): IO[Unit] =
    if from != session.requesterDevice then IO.unit
    else if frame.seq != session.recvSeq + 1L then IO.unit
    else
      FileCrypto.openControl(session.controlKey, frame.transferId, frame.seq, frame.nonce, frame.ciphertext) match
        case Left(_)      => IO.unit
        case Right(plain) =>
          FileService.parseJson(plain) match
            case Left(_)      => IO.unit
            case Right(inner) =>
              FileControl.long(inner, "seq") match
                case Left(_)                        => IO.unit
                case Right(seq) if seq != frame.seq => IO.unit
                case Right(_)                       =>
                  session.recvSeq = frame.seq
                  FileControl.string(inner, "type") match
                    case Right("open")            => handleOpen(ctx, session, inner)
                    case Right("chunk-request")   => handleChunkRequest(ctx, session, inner).start.void
                    case Right("complete")        => handleComplete(ctx, session, inner)
                    case Right("abort")           => handleAbort(ctx, session, inner)
                    case Right("shares")          => handleShares(ctx, session)
                    case Right("list")            => handleList(ctx, session, inner)
                    case Right("mirror-register") => handleMirrorRegister(ctx, session, inner)
                    case _                        => sendReject(ctx, session, FileError.Protocol("control"))

  // ---- open -----------------------------------------------------------------------------------------------------

  private def handleOpen(ctx: FileContext, session: ProviderSession, inner: Value): IO[Unit] =
    session.lock.permit.use { _ =>
      if session.opened.isDefined then sendReject(ctx, session, FileError.Protocol("already-open"))
      else
        parseOpen(ctx, session, inner).flatMap {
          case Left(error)   =>
            ctx.counters.update(current => current.copy(rejected = current.rejected + 1L)) *> sendReject(ctx, session, error)
          case Right(opened) =>
            ctx.store
              .startTransferRecord(
                Some(opened.downloadId),
                TransferDirection.Provider,
                TransferKind.Download,
                Some(opened.contentTag),
                session.requesterUser,
                session.requesterDevice,
                ctx.now
              )
              .flatMap {
                case Left(_)       => sendReject(ctx, session, FileError.Storage)
                case Right(record) =>
                  session.opened = Some(opened)
                  session.recordId = Some(record)
                  val transfer = new ActiveTransferState(
                    session.transferId.toHex,
                    session.requesterUser.bytes.toHex,
                    session.requesterDevice.bytes.toHex,
                    ctx.now,
                    opened.relativePath,
                    cats.effect.Ref.unsafe[IO, ActiveTransferSnapshot](
                      ActiveTransferSnapshot(
                        session.transferId.toHex,
                        session.requesterUser.bytes.toHex,
                        session.requesterDevice.bytes.toHex,
                        0L,
                        ctx.now,
                        opened.relativePath
                      )
                    )
                  )
                  ctx.active.update(_.updated(session.transferId.toHex, transfer)) *>
                    sendAccept(ctx, session, opened)
              }
        }
    }

  private def parseOpen(ctx: FileContext, session: ProviderSession, inner: Value): IO[Either[FileError, ProviderOpen]] =
    val downloadId = FileControl.hex(inner, "downloadId", 16)
    downloadId match
      case Left(error) => IO.pure(Left(error))
      case Right(id)   =>
        if inner.obj.contains("sendId") then openSend(ctx, session, inner, id)
        else if inner.obj.contains("shareId") then openShare(ctx, session, inner, id)
        else if inner.obj.contains("contentId") && inner.obj.contains("lease") then openMirror(ctx, session, inner, id)
        else IO.pure(Left(FileError.Protocol("open")))

  private def openSend(ctx: FileContext, session: ProviderSession, inner: Value, downloadId: ByteVector): IO[Either[FileError, ProviderOpen]] =
    (FileControl.hex(inner, "sendId", 16), expectedContentId(inner)) match
      case (Left(error), _)                 => IO.pure(Left(error))
      case (_, Left(error))                 => IO.pure(Left(error))
      case (Right(sendId), Right(expected)) =>
        ctx.store.loadFileSend(FileDirection.Outbound, session.requesterDevice, sendId).map {
          case Left(_)       => Left(FileError.Unauthorized)
          case Right(record) =>
            val meta = record.meta
            if record.peerUserPub != session.requesterUser then Left(FileError.Unauthorized)
            else if record.status == FileSendStatus.Revoked then Left(FileError.Revoked)
            else if record.expiresAt <= ctx.now then Left(FileError.Expired)
            else if expected.exists(_ != meta.contentId) then Left(FileError.Changed)
            else
              meta.sourcePath match
                case None      => Left(FileError.Unavailable)
                case Some(raw) =>
                  val path = Path.of(raw)
                  if !Files.isRegularFile(path) then Left(FileError.Changed)
                  else
                    val size  = Files.size(path)
                    val mtime = Files.getLastModifiedTime(path).toMillis
                    val stale = if meta.copy then size != meta.sourceSize else size != meta.sourceSize || mtime != meta.sourceMtime
                    if stale then Left(FileError.Changed)
                    else
                      record.leaves match
                        case None         => Left(FileError.Changed)
                        case Some(leaves) =>
                          Right(
                            ProviderOpen(
                              downloadId,
                              meta.contentId,
                              meta.size,
                              meta.chunkSize,
                              meta.chunkCount,
                              meta.chunkRoot,
                              meta.displayName,
                              record.expiresAt,
                              ctx.identity.device.publicKey,
                              ctx.identity.user.publicKey,
                              path,
                              leaves,
                              record.contentTag,
                              meta.displayName,
                              localIsSource = true
                            )
                          )
        }

  private def openShare(ctx: FileContext, session: ProviderSession, inner: Value, downloadId: ByteVector): IO[Either[FileError, ProviderOpen]] =
    val shareId  = FileControl.hex(inner, "shareId", 16)
    val relative = FileControl.string(inner, "relPath").getOrElse("")
    val expected = inner.obj.get("expectedContentId").flatMap(_ => FileControl.hex(inner, "expectedContentId", 32).toOption)
    shareId match
      case Left(error) => IO.pure(Left(error))
      case Right(id)   =>
        ctx.store.loadFileShare(id).flatMap {
          case Left(_)      => IO.pure(Left(FileError.Unauthorized))
          case Right(share) =>
            if share.devicePub != ctx.identity.device.publicKey then IO.pure(Left(FileError.Unauthorized))
            else if share.status != FileShareStatus.Active then IO.pure(Left(FileError.Revoked))
            else if share.expiresAt.exists(_ <= ctx.now) then IO.pure(Left(FileError.Expired))
            else
              visibleTo(ctx, share, session.requesterUser).flatMap {
                case false => IO.pure(Left(FileError.Unauthorized))
                case true  =>
                  FilePaths.resolve(Path.of(share.meta.rootPath), relative) match
                    case Left(error)                               => IO.pure(Left(error))
                    case Right(path) if !Files.isRegularFile(path) => IO.pure(Left(FileError.Changed))
                    case Right(path)                               =>
                      FilePaths.hashFile(path) match
                        case Left(error)                            => IO.pure(Left(error))
                        case Right((contentId, size, leaves, root)) =>
                          if expected.exists(_ != contentId) then IO.pure(Left(FileError.Changed))
                          else
                            IO.pure(
                              Right(
                                ProviderOpen(
                                  downloadId,
                                  contentId,
                                  size,
                                  FileDescriptor.ChunkSize,
                                  leaves.size,
                                  root,
                                  DisplayName.sanitize(path.getFileName.toString),
                                  share.expiresAt.getOrElse(Long.MaxValue),
                                  ctx.identity.device.publicKey,
                                  ctx.identity.user.publicKey,
                                  path,
                                  leaves,
                                  ctx.store.contentTag(contentId),
                                  relative,
                                  localIsSource = true
                                )
                              )
                            )
              }
        }

  private def openMirror(
    ctx: FileContext,
    session: ProviderSession,
    inner: Value,
    downloadId: ByteVector
  ): IO[Either[FileError, ProviderOpen]] =
    val contentId    = FileControl.hex(inner, "contentId", 32)
    val sourceDevice =
      FileControl.hex(inner, "sourceDevicePub", 32).flatMap(raw => Ed25519Public.from(raw).left.map(_ => FileError.Protocol("source")))
    val leaseRaw     = FileControl.string(inner, "lease")
    (contentId, sourceDevice, leaseRaw) match
      case (Left(error), _, _)                               => IO.pure(Left(error))
      case (_, Left(error), _)                               => IO.pure(Left(error))
      case (_, _, Left(error))                               => IO.pure(Left(error))
      case (Right(content), Right(source), Right(leaseText)) =>
        Lease.parse(leaseText) match
          case Left(error)  => IO.pure(Left(error))
          case Right(lease) =>
            val baseValid = lease.contentId == content &&
              lease.requesterUserPub == session.requesterUser &&
              lease.requesterDevicePub == session.requesterDevice &&
              lease.sourceDevicePub == source &&
              Lease.verify(lease, ctx.now)
            if !baseValid then IO.pure(Left(FileError.Unauthorized))
            else
              val contentTag = ctx.store.contentTag(content)
              ctx.store.loadPeerDeviceList(lease.sourceUserPub).flatMap { deviceList =>
                val sourceKnown = deviceList.toOption.exists(list =>
                  list.verify && list.entries.exists(entry => entry.devicePub == source && entry.revokedAt.isEmpty)
                )
                if !sourceKnown then IO.pure(Left(FileError.Unauthorized))
                else openMirrorContent(ctx, session, source, content, contentTag, lease, downloadId)
              }

  private def openMirrorContent(
    ctx: FileContext,
    session: ProviderSession,
    source: Ed25519Public,
    content: ByteVector,
    contentTag: ByteVector,
    lease: MirrorLease,
    downloadId: ByteVector
  ): IO[Either[FileError, ProviderOpen]] =
              ctx.store.loadMirrorContent(contentTag, ctx.identity.device.publicKey).flatMap {
                case Left(_)        => IO.pure(Left(FileError.Unavailable))
                case Right(records) =>
                  records.find(record => record.sourceDevicePub == source && record.status == MirrorContentStatus.Active) match
                    case None              => IO.pure(Left(FileError.Unavailable))
                    case Some(storeRecord) =>
                      val path = Path.of(storeRecord.meta.path)
                      if !Files.isRegularFile(path) then
                        ctx.store.updateMirrorContentStatus(contentTag, ctx.identity.device.publicKey, MirrorContentStatus.Missing, ctx.now) *>
                          IO.pure(Left(FileError.Unavailable))
                      else
                        ctx.store
                          .loadMirrorConsent(contentTag, ctx.identity.device.publicKey, session.requesterUser, session.requesterDevice)
                          .flatMap {
                            case Left(_)              => IO.pure(Left(FileError.Storage))
                            case Right(None)          =>
                              val pending = PendingConsent(
                                FileCrypto.randomBytes(8).toHex,
                                contentTag,
                                session.requesterUser,
                                session.requesterDevice,
                                storeRecord.meta.displayName,
                                storeRecord.meta.size,
                                ctx.identity.device.publicKey,
                                source
                              )
                              ctx.pending.update(_.updated(pending.id, pending)) *>
                                ctx.publish("files").as(Left(FileError.ConsentRequired))
                            case Right(Some(consent)) =>
                              if consent.decision == yochat.store.MirrorConsentDecision.Deny then IO.pure(Left(FileError.Unauthorized))
                              else
                                FilePaths.hashFile(path) match
                                  case Left(error)                                => IO.pure(Left(error))
                                  case Right((actualContent, size, leaves, root)) =>
                                    if actualContent != content then IO.pure(Left(FileError.Integrity))
                                    else
                                      IO.pure(
                                        Right(
                                          ProviderOpen(
                                            downloadId,
                                            content,
                                            size,
                                            FileDescriptor.ChunkSize,
                                            leaves.size,
                                            root,
                                            storeRecord.meta.displayName,
                                            lease.expiresAt,
                                            ctx.identity.device.publicKey,
                                            ctx.identity.user.publicKey,
                                            path,
                                            leaves,
                                            contentTag,
                                            storeRecord.meta.displayName,
                                            localIsSource = false
                                          )
                                        )
                                      )
                          }
              }

  private def sendAccept(ctx: FileContext, session: ProviderSession, opened: ProviderOpen): IO[Unit] =
    val mirrors: IO[Vector[MirrorOffer]] =
      if !opened.localIsSource then IO.pure(Vector.empty)
      else
        ctx.store.listMirrorRegistrations(ctx.identity.device.publicKey, opened.contentTag).map {
          case Left(_)       => Vector.empty
          case Right(values) =>
            values.flatMap { registration =>
              if registration.mirrorDevicePub == session.requesterDevice then None
              else
                Lease
                  .create(
                    opened.contentId,
                    session.requesterUser,
                    session.requesterDevice,
                    ctx.identity.user.publicKey,
                    ctx.identity.device.publicKey,
                    ctx.identity.device.privateKey,
                    math.min(opened.expiresAt, ctx.now + Lease.MaxLifetimeMs),
                    ctx.now
                  )
                  .toOption
                  .map(lease => MirrorOffer(registration.mirrorDevicePub, lease.hex))
            }
        }
    mirrors.flatMap { offers =>
      val fields = Vector(
        "contentId"       -> ujson.Str(opened.contentId.toHex),
        "size"            -> ujson.Num(opened.size.toDouble),
        "chunkSize"       -> ujson.Num(opened.chunkSize.toDouble),
        "chunkCount"      -> ujson.Num(opened.chunkCount.toDouble),
        "chunkRoot"       -> ujson.Str(opened.chunkRoot.toHex),
        "displayName"     -> ujson.Str(opened.displayName),
        "expiresAt"       -> ujson.Num(opened.expiresAt.toDouble),
        "sourceDevicePub" -> ujson.Str(opened.sourceDevicePub.bytes.toHex),
        "sourceUserPub"   -> ujson.Str(opened.sourceUserPub.bytes.toHex),
        "mirrors"         -> ujson.Arr(offers.map(offer => ujson.Obj("devicePub" -> offer.devicePub.bytes.toHex, "lease" -> offer.lease))*)
      )
      sendControl(ctx, session, "accept", fields*)
    }

  // ---- chunks ---------------------------------------------------------------------------------------------------

  private def handleChunkRequest(ctx: FileContext, session: ProviderSession, inner: Value): IO[Unit] =
    session.lock.permit.use { _ =>
      session.opened match
        case None         => sendReject(ctx, session, FileError.Protocol("no-open"))
        case Some(opened) =>
          val indices = inner.obj.get("indices") match
            case Some(ujson.Arr(values)) => values.toVector.collect { case ujson.Num(number) if number.isWhole => number.toInt }
            case _                       => Vector.empty
          val unique  = indices.distinct
          if unique.isEmpty || unique.size > 32 || unique.exists(index => index < 0 || index >= opened.chunkCount) ||
            unique.exists(index => session.requested.contains(index))
          then sendReject(ctx, session, FileError.Protocol("chunk-request"))
          else
            session.requested = session.requested ++ unique
            def serve(current: Vector[Int]): IO[Unit] =
              if current.isEmpty then IO.unit
              else
                val index = current.head
                val rest  = current.tail
                FilePaths.readChunk(opened.path, index, opened.chunkSize, opened.size) match
                  case Left(error)  => finishRecord(ctx, session, TransferOutcome.Failed, Some(error.code)) *> sendReject(ctx, session, error)
                  case Right(bytes) =>
                    val leaf = Merkle.leafHash(bytes)
                    if opened.leaves.lift(index).forall(existing => !Crypto.constantTimeEqual(existing, leaf)) then
                      finishRecord(ctx, session, TransferOutcome.Failed, Some("changed")) *> sendReject(ctx, session, FileError.Changed)
                    else
                      val proof = Merkle.proof(opened.leaves, index)
                      val plain = FileControl.encodeChunkPlaintext(leaf, proof, bytes)
                      FileCrypto.sealChunk(session.chunkKey, session.transferId, index, opened.chunkRoot, plain) match
                        case Left(_)       => sendReject(ctx, session, FileError.Storage)
                        case Right(cipher) =>
                          val frame = FileControl.chunkFrame(session.transferId, index, cipher)
                          session.bytesSent += bytes.size.toLong
                          ctx.active.get.flatMap { values =>
                            values.collectFirst { case (id, value) if id == session.transferId.toHex => value } match
                              case Some(state) => state.add(bytes.size.toLong)
                              case None        => IO.unit
                          } *>
                            ctx.relay.send(session.requesterDevice, RelayPayload.FileChunk(frame)) *>
                            ctx.limiter.pace(session.requesterDevice.bytes.toHex, bytes.size.toLong) *>
                            serve(rest)
            serve(unique)
    }

  // ---- browse ----------------------------------------------------------------------------------------------------

  private def handleShares(ctx: FileContext, session: ProviderSession): IO[Unit] =
    ctx.store.listFileShares(ctx.identity.device.publicKey).flatMap {
      case Left(_)       => sendReject(ctx, session, FileError.Storage)
      case Right(shares) =>
        shares
          .foldLeft(IO.pure(Vector.empty[FileShareRecord])) { (acc, share) =>
            acc.flatMap { values =>
              if share.status != FileShareStatus.Active || share.expiresAt.exists(_ <= ctx.now) then IO.pure(values)
              else visibleTo(ctx, share, session.requesterUser).map(visible => if visible then values :+ share else values)
            }
          }
          .flatMap { visible =>
            val items = visible.map { share =>
              val base = ujson.Obj(
                "shareId"     -> share.shareId.toHex,
                "displayName" -> share.meta.displayName,
                "isDir"       -> (share.meta.kind == FileShareKind.Directory)
              )
              share.meta.size.foreach(size => base("size") = size)
              share.expiresAt.foreach(value => base("expiresAt") = value)
              base
            }
            sendControl(ctx, session, "shares-result", "shares" -> ujson.Arr(items*))
          }
    }

  private def handleList(ctx: FileContext, session: ProviderSession, inner: Value): IO[Unit] =
    ctx.limiter.browse(session.requesterDevice.bytes.toHex).flatMap {
      case false => sendReject(ctx, session, FileError.Busy)
      case true  =>
        val shareId  = FileControl.hex(inner, "shareId", 16)
        val relative = FileControl.string(inner, "relPath").getOrElse("")
        val cursor   = inner.obj.get("cursor").collect { case ujson.Str(value) => value }
        val limit    = FileControl.int(inner, "limit").map(value => math.min(200, math.max(1, value))).getOrElse(200)
        shareId match
          case Left(error) => sendReject(ctx, session, error)
          case Right(id)   =>
            ctx.store.loadFileShare(id).flatMap {
              case Left(_)      => sendReject(ctx, session, FileError.Unauthorized)
              case Right(share) =>
                if share.status != FileShareStatus.Active then sendReject(ctx, session, FileError.Revoked)
                else if share.expiresAt.exists(_ <= ctx.now) then sendReject(ctx, session, FileError.Expired)
                else
                  visibleTo(ctx, share, session.requesterUser).flatMap {
                    case false => sendReject(ctx, session, FileError.Unauthorized)
                    case true  =>
                      recordBrowse(ctx, session, share) *>
                        (FilePaths.resolve(Path.of(share.meta.rootPath), relative) match
                          case Left(error) => sendReject(ctx, session, error)
                          case Right(_)    =>
                            FilePaths.list(Path.of(share.meta.rootPath), relative, cursor, limit) match
                              case Left(error)    => sendReject(ctx, session, error)
                              case Right(listing) =>
                                val entries                        = listing.entries.map { entry =>
                                  val base = ujson.Obj("name" -> entry.name, "isDir" -> entry.isDir)
                                  if !entry.isDir then base("size") = entry.size
                                  base
                                }
                                val extra: Vector[(String, Value)] =
                                  Vector("entries" -> ujson.Arr(entries*), "skipped" -> ujson.Num(listing.skippedSymlinks.toDouble)) ++
                                    listing.next.map(value => "next" -> ujson.Str(value))
                                sendControl(ctx, session, "list-result", extra*))
                  }
            }
    }

  private def recordBrowse(ctx: FileContext, session: ProviderSession, share: FileShareRecord): IO[Unit] =
    val contentTag = share.meta.contentId.map(ctx.store.contentTag)
    ctx.store
      .startTransferRecord(
        None,
        TransferDirection.Provider,
        TransferKind.Browse,
        contentTag,
        session.requesterUser,
        session.requesterDevice,
        ctx.now
      )
      .flatMap {
        case Left(_)       => IO.unit
        case Right(record) => ctx.store.finishTransferRecord(record, ctx.now, 0L, TransferOutcome.Success, None).void
      }

  // ---- mirrors and lifecycle ------------------------------------------------------------------------------------

  private def handleMirrorRegister(ctx: FileContext, session: ProviderSession, inner: Value): IO[Unit] =
    FileControl.hex(inner, "contentId", 32) match
      case Left(error)      => sendReject(ctx, session, error)
      case Right(contentId) =>
        val contentTag = ctx.store.contentTag(contentId)
        ctx.store
          .upsertMirrorRegistration(
            MirrorRegistrationRecord(contentTag, session.requesterDevice, ctx.identity.device.publicKey, MirrorDecision.Registered, ctx.now)
          )
          .flatMap {
            case Left(_)  => sendReject(ctx, session, FileError.Storage)
            case Right(_) => sendControl(ctx, session, "mirror-ack", "ok" -> ujson.Bool(true))
          }

  private def handleComplete(ctx: FileContext, session: ProviderSession, _inner: Value): IO[Unit] =
    finishRecord(ctx, session, TransferOutcome.Success, None) *>
      ctx.active.update(_ - session.transferId.toHex).void

  private def handleAbort(ctx: FileContext, session: ProviderSession, inner: Value): IO[Unit] =
    val reason = FileControl.string(inner, "reason").getOrElse("aborted")
    finishRecord(ctx, session, TransferOutcome.Cancelled, Some(reason)) *>
      ctx.active.update(_ - session.transferId.toHex).void

  private def finishRecord(ctx: FileContext, session: ProviderSession, outcome: TransferOutcome, error: Option[String]): IO[Unit] =
    session.recordId match
      case None        => IO.unit
      case Some(value) => ctx.store.finishTransferRecord(value, ctx.now, session.bytesSent, outcome, error).void

  def handleLifecycle(ctx: FileContext, from: Ed25519Public, value: Value): IO[Unit] =
    FileControl.parseLifecycle(value) match
      case Left(_)      => IO.unit
      case Right(frame) =>
        val timestamp = ctx.now
        val valid     = frame.sourceDevicePub == from &&
          math.abs(timestamp - frame.timestamp) <= 5L * 60L * 1000L &&
          Crypto.verify(frame.sourceDevicePub, FileControl.lifecycleSigningInput(frame), frame.signature)
        if !valid then IO.unit
        else
          ctx.store.loadFileSend(FileDirection.Inbound, from, frame.sendId).flatMap {
            case Left(_)  => IO.unit
            case Right(_) =>
              val status = if frame.action == "revoke" then FileSendStatus.Revoked else FileSendStatus.Active
              ctx.store
                .updateFileSendStatus(FileDirection.Inbound, from, frame.sendId, status, frame.expiresAt, frame.revision, ctx.now)
                .flatMap(result => if result.isRight then ctx.publish("files") else IO.unit)
          }

  // ---- helpers ---------------------------------------------------------------------------------------------------

  private def expectedContentId(inner: Value): Either[FileError, Option[ByteVector]] =
    if inner.obj.contains("expectedContentId") then FileControl.hex(inner, "expectedContentId", 32).map(Some(_))
    else Right(None)

  private def sendControl(ctx: FileContext, session: ProviderSession, messageType: String, fields: (String, Value)*): IO[Unit] =
    val seq   = session.sendSeq + 1L
    val inner = FileControl.inner(seq, messageType, fields*)
    FileCrypto.sealControl(session.controlKey, session.transferId, seq, inner) match
      case Left(_)                => IO.unit
      case Right((nonce, cipher)) =>
        val json = Crypto.text(ujson.write(FileControl.sealedFrame(SealedFrame(session.transferId, seq, nonce, cipher))))
        ctx.relay.send(session.requesterDevice, RelayPayload.FileControl(json)) *> IO.delay(session.sendSeq = seq)

  private def sendReject(ctx: FileContext, session: ProviderSession, error: FileError): IO[Unit] =
    sendControl(ctx, session, "reject", "code" -> ujson.Str(error.code))

  private def authorizeRequester(
    ctx: FileContext,
    user: Ed25519Public,
    device: Ed25519Public
  ): IO[Either[FileError, Unit]] =
    for
      blocked <- ctx.store.isBlocked(user)
      contact <- ctx.store.loadContact(user)
      main    <- ctx.store.peerDeviceFor(user).map(_.toOption.flatten)
      list    <- ctx.store.loadPeerDeviceList(user).map(_.toOption)
    yield contact match
      case Left(_)       => Left(FileError.Unauthorized)
      case Right(record) =>
        val active      = record.data.state == ContactState.Active &&
          record.data.confirmationState != yochat.store.ContactConfirmation.AccountMismatch &&
          record.data.safetyVerified
        val knownDevice = main.contains(device) ||
          list.exists(value => value.verify && value.entries.exists(entry => entry.devicePub == device && entry.revokedAt.isEmpty))
        if blocked || !active || !knownDevice then Left(FileError.Unauthorized) else Right(())

  private def visibleTo(ctx: FileContext, share: FileShareRecord, requester: Ed25519Public): IO[Boolean] =
    if requester == ctx.identity.user.publicKey then IO.pure(true)
    else
      for
        grants <- ctx.store.listFileShareGrants(share.shareId).map(_.toOption.getOrElse(Vector.empty))
        groups <- ctx.store.listContactGroups.map(_.toOption.getOrElse(Nil))
      yield grants.exists {
        case FileShareGrant(GrantScope.All, _)      => true
        case FileShareGrant(GrantScope.Contact, id) => id == requester.bytes
        case FileShareGrant(GrantScope.Group, id)   =>
          groups.exists(group => group.id == id && group.members.contains(requester))
      }
