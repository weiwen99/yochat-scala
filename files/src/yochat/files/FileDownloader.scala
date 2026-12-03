package yochat.files

// Map lookups for download channels are Option-safe; Ref reads are IO.
// scalafix:off DisableSyntax.no-unsafe-get

import java.nio.file.{Files, Path, StandardCopyOption, StandardOpenOption}

import scala.concurrent.duration.*

import cats.effect.{Deferred, IO, Ref}
import cats.effect.std.Semaphore
import scodec.bits.ByteVector
import ujson.Value

import yochat.core.{Crypto, Ed25519Public, Merkle}
import yochat.store.{TransferDirection, TransferKind, TransferOutcome}

/** Requester download: open, accept validation, resumable chunk fetch (source plus one mirror), integrity check and atomic rename. */
private[files] object FileDownloader:

  def start(ctx: FileContext, reference: DownloadRef, downloadId: ByteVector): IO[Either[FileError, Unit]] =
    if downloadId.size != 16L then IO.pure(Left(FileError.Protocol("download-id")))
    else
      ctx.downloads.get.map(_.contains(downloadId.toHex)).flatMap {
        case true  => IO.pure(Left(FileError.Busy))
        case false =>
          val initial = DownloadSnapshot(
            downloadId.toHex,
            "",
            reference.displayNameHint,
            reference.sizeHint,
            0,
            reference.chunkCountHint,
            0L,
            "running",
            None,
            1,
            None
          )
          for
            cancel   <- Deferred[IO, Unit]
            snapshot <- Ref.of[IO, DownloadSnapshot](initial)
            state     = new DownloadState(downloadId, reference, ctx.now, cancel, snapshot)
            _        <- ctx.downloads.update(_.updated(downloadId.toHex, state))
            _        <- run(ctx, state).attempt.flatMap {
                          case Right(Right(_))    => IO.unit
                          case Right(Left(error)) => mark(ctx, state, "failed", Some(error.code))
                          case Left(throwable)    => mark(ctx, state, "failed", Some(throwable.getClass.getSimpleName))
                        }.start
          yield Right(())
      }

  private def mark(ctx: FileContext, state: DownloadState, status: String, error: Option[String]): IO[Unit] =
    state.update(current => current.copy(state = status, error = error)) *> ctx.publish("files") *> IO.unit

  private def run(ctx: FileContext, state: DownloadState): IO[Either[FileError, Unit]] =
    val reference = state.reference
    FileRequester.handshake(ctx, reference.targetUser, reference.targetDevice).flatMap {
      case Left(error)    => IO.pure(Left(error))
      case Right(primary) =>
        val body = reference match
          case DownloadRef.Send(_, _, descriptor)                   =>
            openSend(ctx, primary, state, descriptor).flatMap {
              case Left(error)     => IO.pure(Left(error))
              case Right(accepted) => transfer(ctx, state, primary, accepted)
            }
          case DownloadRef.Share(_, _, shareId, relative, expected) =>
            openShare(ctx, primary, state, shareId, relative, expected).flatMap {
              case Left(error)     => IO.pure(Left(error))
              case Right(accepted) => transfer(ctx, state, primary, accepted)
            }
        body.guarantee(FileRequester.close(ctx, primary))
    }

  private def openSend(
    ctx: FileContext,
    channel: RequesterChannel,
    state: DownloadState,
    descriptor: yochat.core.FileDescriptor
  ): IO[Either[FileError, Accepted]] =
    val fields = Vector(
      "sendId"     -> ujson.Str(descriptor.sendId.toHex),
      "downloadId" -> ujson.Str(state.downloadId.toHex),
      "bitmap"     -> ujson.Str("")
    )
    FileRequester.sendSealed(ctx, channel, "open", fields*) *>
      FileRequester.awaitControl(channel, Set("accept", "reject"), 20.seconds).flatMap {
        case Left(error)  => IO.pure(Left(error))
        case Right(value) =>
          parseAccept(value) match
            case Left(error)     => IO.pure(Left(error))
            case Right(accepted) =>
              if accepted.contentId != descriptor.contentId || accepted.chunkRoot != descriptor.chunkRoot ||
                accepted.size != descriptor.size || accepted.chunkCount != descriptor.chunkCount
              then IO.pure(Left(FileError.Integrity))
              else IO.pure(Right(accepted))
      }

  private def openShare(
    ctx: FileContext,
    channel: RequesterChannel,
    state: DownloadState,
    shareId: ByteVector,
    relative: String,
    expected: Option[ByteVector]
  ): IO[Either[FileError, Accepted]] =
    val fields = Vector(
      "shareId"    -> ujson.Str(shareId.toHex),
      "relPath"    -> ujson.Str(relative),
      "downloadId" -> ujson.Str(state.downloadId.toHex),
      "bitmap"     -> ujson.Str("")
    ) ++ expected.map(value => "expectedContentId" -> ujson.Str(value.toHex))
    FileRequester.sendSealed(ctx, channel, "open", fields*) *>
      FileRequester.awaitControl(channel, Set("accept", "reject"), 20.seconds).flatMap {
        case Left(error)  => IO.pure(Left(error))
        case Right(value) =>
          parseAccept(value) match
            case Left(error)     => IO.pure(Left(error))
            case Right(accepted) =>
              if expected.exists(_ != accepted.contentId) then IO.pure(Left(FileError.Changed))
              else IO.pure(Right(accepted))
      }

  def parseAccept(value: Value): Either[FileError, Accepted] =
    for
      contentId    <- FileControl.hex(value, "contentId", 32)
      size         <- FileControl.long(value, "size")
      chunkSize    <- FileControl.int(value, "chunkSize")
      chunkCount   <- FileControl.int(value, "chunkCount")
      chunkRoot    <- FileControl.hex(value, "chunkRoot", 32)
      name         <- FileControl.string(value, "displayName")
      expiresAt    <- FileControl.long(value, "expiresAt")
      sourceDevice <- FileControl.hex(value, "sourceDevicePub", 32)
      sourceUser   <- FileControl.hex(value, "sourceUserPub", 32)
      device       <- Ed25519Public.from(sourceDevice).left.map(_ => FileError.Protocol("source"))
      user         <- Ed25519Public.from(sourceUser).left.map(_ => FileError.Protocol("source"))
      mirrors      <- value.obj.get("mirrors") match
                        case Some(ujson.Arr(items)) =>
                          items.toVector.foldLeft[Either[FileError, Vector[MirrorOffer]]](Right(Vector.empty)) { (acc, item) =>
                            acc.flatMap { values =>
                              for
                                deviceRaw <- FileControl.hex(item, "devicePub", 32)
                                device    <- Ed25519Public.from(deviceRaw).left.map(_ => FileError.Protocol("mirror"))
                                lease     <- FileControl.string(item, "lease")
                              yield values :+ MirrorOffer(device, lease)
                            }
                          }
                        case _                      => Right(Vector.empty)
    yield Accepted(contentId, size, chunkSize, chunkCount, chunkRoot, name, expiresAt, device, user, mirrors)

  private def transfer(
    ctx: FileContext,
    state: DownloadState,
    primary: RequesterChannel,
    accepted: Accepted
  ): IO[Either[FileError, Unit]] =
    val contentTag = ctx.store.contentTag(accepted.contentId)
    val bitmapSize = math.max(1, (accepted.chunkCount + 7) / 8)
    for
      progress                      <- ctx.store.loadTransferProgress(state.downloadId).map(_.toOption)
      _                             <- if progress.exists(_.contentTag != contentTag) then ctx.store.deleteTransferProgress(state.downloadId) else IO.unit
      resume                         = progress.filter(_.contentTag == contentTag)
      bitmap                         = resume.map(_.receivedBitmap.toArray).getOrElse(new Array[Byte](bitmapSize))
      temp                           = resume.map(record => Path.of(record.tempPath)).getOrElse(FilePaths.partialPath(ctx.downloadsDir, state.downloadId))
      _                             <- prepareFile(temp, accepted.size)
      _                             <- state.update(current =>
                                         current.copy(
                                           contentId = accepted.contentId.toHex,
                                           displayName = accepted.displayName,
                                           size = accepted.size,
                                           chunkCount = accepted.chunkCount,
                                           receivedChunks = countBits(bitmap),
                                           bytes = bytesFor(bitmap, accepted),
                                           chunkRoot = accepted.chunkRoot,
                                           sourceUser = Some(accepted.sourceUserPub.bytes.toHex),
                                           sourceDevice = Some(accepted.sourceDevicePub.bytes.toHex)
                                         )
                                       )
      _                             <- ctx.publish("files")
      record                        <- ctx.store.startTransferRecord(
                                         Some(state.downloadId),
                                         TransferDirection.Requester,
                                         TransferKind.Download,
                                         Some(contentTag),
                                         state.reference.targetUser,
                                         state.reference.targetDevice,
                                         ctx.now
                                       )
      mirror                        <- connectMirror(ctx, state, accepted)
      missing                        = (0 until accepted.chunkCount).filterNot(index => bit(bitmap, index)).toVector
      (sourceIndices, mirrorIndices) = mirror match
                                         case Some(_) =>
                                           (
                                             missing.zipWithIndex.collect { case (value, idx) if idx % 2 == 0 => value },
                                             missing.zipWithIndex.collect { case (value, idx) if idx % 2 == 1 => value }
                                           )
                                         case None    => (missing, Vector.empty)
      writeLock                     <- Semaphore[IO](1)
      _                             <- state.update(current => current.copy(sources = if mirror.isDefined then 2 else 1))
      result                        <- mirror match
                                         case None          => fetch(ctx, state, primary, accepted, contentTag, bitmap, temp, sourceIndices, writeLock)
                                         case Some(channel) =>
                                           IO.both(
                                             fetch(ctx, state, primary, accepted, contentTag, bitmap, temp, sourceIndices, writeLock),
                                             fetch(ctx, state, channel, accepted, contentTag, bitmap, temp, mirrorIndices, writeLock)
                                           ).flatMap {
                                             case (Right(_), Right(_))    => IO.pure(Right(()))
                                             case (Left(error), Right(_)) =>
                                               fetchMissing(ctx, state, channel, accepted, contentTag, bitmap, temp, writeLock).map(_.left.map(_ => error))
                                             case (Right(_), Left(error)) =>
                                               fetchMissing(ctx, state, primary, accepted, contentTag, bitmap, temp, writeLock).map(_.left.map(_ => error))
                                             case (Left(error), Left(_))  => IO.pure(Left(error))
                                           }
      outcome                       <- result match
                                         case Left(error) =>
                                           ctx.store.deleteTransferProgress(state.downloadId).map(_ => ()) *>
                                             IO.blocking(Files.deleteIfExists(temp)).attempt.void *>
                                             sendAbort(ctx, primary, error) *>
                                             finishRecord(ctx, record, TransferOutcome.Failed, Some(error.code), 0L) *>
                                             mark(ctx, state, "failed", Some(error.code)).as(Left(error))
                                         case Right(_)    =>
                                           IO.blocking(verifyFile(temp, accepted)).flatMap {
                                             case Left(error) =>
                                               ctx.store.deleteTransferProgress(state.downloadId).map(_ => ()) *>
                                                 IO.blocking(Files.deleteIfExists(temp)).attempt.void *>
                                                 finishRecord(ctx, record, TransferOutcome.Failed, Some(error.code), 0L) *>
                                                 mark(ctx, state, "failed", Some(error.code)).as(Left(error))
                                             case Right(_)    =>
                                               finish(ctx, state, primary, mirror, accepted, temp).flatMap {
                                                 case Right(_) =>
                                                   finishRecord(ctx, record, TransferOutcome.Success, None, accepted.size).as(Right(()))
                                                 case left     => IO.pure(left)
                                               }
                                           }
    yield outcome

  private def connectMirror(ctx: FileContext, state: DownloadState, accepted: Accepted): IO[Option[RequesterChannel]] =
    accepted.mirrors.headOption match
      case None        => IO.pure(None)
      case Some(offer) =>
        findContactByDevice(ctx, offer.devicePub).flatMap {
          case None       => IO.pure(None)
          case Some(user) =>
            FileRequester.handshake(ctx, user, offer.devicePub).flatMap {
              case Left(_)        => IO.pure(None)
              case Right(channel) =>
                val fields = Vector(
                  "contentId"       -> ujson.Str(accepted.contentId.toHex),
                  "sourceDevicePub" -> ujson.Str(accepted.sourceDevicePub.bytes.toHex),
                  "lease"           -> ujson.Str(offer.lease),
                  "downloadId"      -> ujson.Str(state.downloadId.toHex),
                  "bitmap"          -> ujson.Str("")
                )
                FileRequester.sendSealed(ctx, channel, "open", fields*) *>
                  FileRequester.awaitControl(channel, Set("accept", "reject"), 20.seconds).flatMap {
                    case Left(FileError.ConsentRequired) => FileRequester.close(ctx, channel).as(None)
                    case Left(_)                         => FileRequester.close(ctx, channel).as(None)
                    case Right(value)                    =>
                      parseAccept(value) match
                        case Right(mirror)
                            if mirror.contentId == accepted.contentId && mirror.chunkRoot == accepted.chunkRoot &&
                              mirror.size == accepted.size =>
                          IO.pure(Some(channel))
                        case _ => FileRequester.close(ctx, channel).as(None)
                  }
            }
        }

  private def fetch(
    ctx: FileContext,
    state: DownloadState,
    channel: RequesterChannel,
    accepted: Accepted,
    contentTag: ByteVector,
    bitmap: Array[Byte],
    temp: Path,
    indices: Vector[Int],
    writeLock: Semaphore[IO]
  ): IO[Either[FileError, Unit]] =
    def cancelled: IO[Boolean]                                    =
      ctx.downloads.get.map(_.get(state.downloadId.toHex)).flatMap {
        case None        => IO.pure(false)
        case Some(value) => value.snapshot.get.map(_.state == "cancelled")
      }
    def runBatch(batch: Vector[Int]): IO[Either[FileError, Unit]] =
      val fields = Vector(
        "indices"    -> ujson.Arr(batch.map(value => ujson.Num(value.toDouble))*),
        "downloadId" -> ujson.Str(state.downloadId.toHex)
      )
      FileRequester.sendSealed(ctx, channel, "chunk-request", fields*) *>
        receiveChunks(channel, batch.toSet, accepted, 20.seconds).flatMap {
          case Left(error)   => IO.pure(Left(error))
          case Right(chunks) =>
            if chunks.exists(_.invalid) then IO.pure(Left(FileError.Integrity))
            else
              writeLock.permit.use { _ =>
                chunks.foldLeft(IO.unit) { (acc, chunk) =>
                  acc *> IO.blocking {
                    val raf = new java.io.RandomAccessFile(temp.toFile, "rw")
                    try
                      raf.seek(chunk.index.toLong * accepted.chunkSize.toLong)
                      raf.write(chunk.bytes.toArray)
                    finally raf.close()
                    setBit(bitmap, chunk.index)
                  } *> ctx.store
                    .upsertTransferProgress(state.downloadId, contentTag, ByteVector.view(bitmap), temp.toString, ctx.now)
                    .void
                }
              } *>
                state.update(current => current.copy(receivedChunks = countBits(bitmap), bytes = bytesFor(bitmap, accepted))) *>
                ctx.publish("files").as(Right(()))
        }
    def loop(remaining: Vector[Int]): IO[Either[FileError, Unit]] =
      if remaining.isEmpty then IO.pure(Right(()))
      else
        cancelled.flatMap {
          case true  => IO.pure(Left(FileError.Unavailable))
          case false =>
            val batch = remaining.take(8)
            runBatch(batch).flatMap {
              case Left(error) => IO.pure(Left(error))
              case Right(_)    => loop(remaining.drop(8))
            }
        }
    loop(indices)

  private def fetchMissing(
    ctx: FileContext,
    state: DownloadState,
    channel: RequesterChannel,
    accepted: Accepted,
    contentTag: ByteVector,
    bitmap: Array[Byte],
    temp: Path,
    writeLock: Semaphore[IO]
  ): IO[Either[FileError, Unit]] =
    val missing = (0 until accepted.chunkCount).filterNot(index => bit(bitmap, index)).toVector
    if missing.isEmpty then IO.pure(Right(()))
    else fetch(ctx, state, channel, accepted, contentTag, bitmap, temp, missing, writeLock)

  private def receiveChunks(
    channel: RequesterChannel,
    expected: Set[Int],
    accepted: Accepted,
    timeout: FiniteDuration
  ): IO[Either[FileError, Vector[ReceivedChunk]]] =
    val started                                                                                             = System.nanoTime()
    def loop(remaining: Set[Int], acc: Vector[ReceivedChunk]): IO[Either[FileError, Vector[ReceivedChunk]]] =
      if remaining.isEmpty then IO.pure(Right(acc))
      else if (System.nanoTime() - started) / 1_000_000L > timeout.toMillis then IO.pure(Left(FileError.Unavailable))
      else
        channel.queue.tryTake.flatMap {
          case Some(Incoming.Chunk(index, ciphertext)) if remaining.contains(index) =>
            channel.chunkKey match
              case None      => IO.pure(Left(FileError.Protocol("chunk-key")))
              case Some(key) =>
                FileCrypto.openChunk(key, channel.transferId, index, accepted.chunkRoot, ciphertext) match
                  case Left(_)      => IO.pure(Left(FileError.Integrity))
                  case Right(plain) =>
                    FileControl.decodeChunkPlaintext(plain) match
                      case Left(_)                     => IO.pure(Left(FileError.Integrity))
                      case Right((leaf, proof, bytes)) =>
                        val computed = Merkle.leafHash(bytes)
                        if !Crypto.constantTimeEqual(leaf, computed) ||
                          !Merkle.verify(leaf, index, accepted.chunkCount, proof, accepted.chunkRoot)
                        then IO.pure(Left(FileError.Integrity))
                        else loop(remaining - index, acc :+ ReceivedChunk(index, bytes, invalid = false))
          case Some(Incoming.Control(value))                                        =>
            FileControl.string(value, "type") match
              case Right("reject") => IO.pure(Left(FileRequester.rejectCode(value)))
              case Right("abort")  => IO.pure(Left(FileRequester.rejectCode(value)))
              case _               => loop(remaining, acc)
          case Some(_)                                                              => loop(remaining, acc)
          case None                                                                 => IO.sleep(5.millis) *> loop(remaining, acc)
        }
    loop(expected, Vector.empty)

  private def finish(
    ctx: FileContext,
    state: DownloadState,
    primary: RequesterChannel,
    mirror: Option[RequesterChannel],
    accepted: Accepted,
    temp: Path
  ): IO[Either[FileError, Unit]] =
    IO.blocking {
      val channel = java.nio.channels.FileChannel.open(temp, StandardOpenOption.WRITE)
      try channel.force(true)
      finally channel.close()
      val target  = FilePaths.atomicDownloadPath(ctx.downloadsDir, accepted.displayName)
      try Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
      catch case _: java.nio.file.AtomicMoveNotSupportedException => Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
      target
    }.attempt
      .flatMap {
        case Left(_)       => IO.pure(Left(FileError.Storage))
        case Right(target) =>
          val completeFields = Vector("downloadId" -> ujson.Str(state.downloadId.toHex))
          for
            _ <- ctx.store.deleteTransferProgress(state.downloadId).void
            _ <- FileRequester.sendSealed(ctx, primary, "complete", completeFields*)
            _ <- mirror match
                   case None        => IO.unit
                   case Some(value) => FileRequester.sendSealed(ctx, value, "complete", completeFields*).attempt.void
            _ <- mirror match
                   case None        => IO.unit
                   case Some(value) => FileRequester.close(ctx, value)
            _ <- state.update(current => current.copy(state = "complete", receivedChunks = accepted.chunkCount, path = Some(target.toString)))
            _ <- ctx.publish("files")
          yield Right(())
      }

  private def finishRecord(
    ctx: FileContext,
    record: Either[yochat.store.StorageError, Long],
    outcome: TransferOutcome,
    error: Option[String],
    bytes: Long
  ): IO[Unit] =
    record match
      case Left(_)         => IO.unit
      case Right(recordId) =>
        ctx.store
          .finishTransferRecord(recordId, ctx.now, bytes, outcome, error)
          .void

  private def sendAbort(ctx: FileContext, channel: RequesterChannel, error: FileError): IO[Unit] =
    FileRequester.sendSealed(ctx, channel, "abort", "reason" -> ujson.Str(error.code)).attempt.void

  private def verifyFile(temp: Path, accepted: Accepted): Either[FileError, Unit] =
    FilePaths.contentId(temp) match
      case Left(error)                                         => Left(error)
      case Right(contentId) if contentId != accepted.contentId => Left(FileError.Integrity)
      case Right(_)                                            => Right(())

  private def prepareFile(temp: Path, size: Long): IO[Unit] =
    IO.blocking {
      Files.createDirectories(temp.getParent)
      val raf = new java.io.RandomAccessFile(temp.toFile, "rw")
      try if raf.length() != size then raf.setLength(size)
      finally raf.close()
    }

  private def findContactByDevice(ctx: FileContext, device: Ed25519Public): IO[Option[Ed25519Public]] =
    ctx.store.listContacts.flatMap {
      case Left(_)         => IO.pure(None)
      case Right(contacts) =>
        contacts.foldLeft(IO.pure(Option.empty[Ed25519Public])) { (acc, record) =>
          acc.flatMap {
            case Some(found) => IO.pure(Some(found))
            case None        =>
              if record.data.state != yochat.store.ContactState.Active then IO.pure(None)
              else
                ctx.store.peerDeviceFor(record.userPub).map {
                  case Right(Some(main)) if main == device => Some(record.userPub)
                  case _                                   => None
                }
          }
        }
    }

  private def bit(bitmap: Array[Byte], index: Int): Boolean =
    index >= 0 && index / 8 < bitmap.length && ((bitmap(index / 8).toInt >> (index % 8)) & 1) != 0

  private def setBit(bitmap: Array[Byte], index: Int): Unit =
    if index >= 0 && index / 8 < bitmap.length then bitmap(index / 8) = (bitmap(index / 8) | (1 << (index % 8)).toByte).toByte

  private def countBits(bitmap: Array[Byte]): Int =
    bitmap.foldLeft(0)((acc, byte) => acc + Integer.bitCount(byte.toInt & 0xff))

  private def bytesFor(bitmap: Array[Byte], accepted: Accepted): Long =
    (0 until accepted.chunkCount).filter(index => bit(bitmap, index)).foldLeft(0L) { (acc, index) =>
      acc + math.min(accepted.chunkSize.toLong, math.max(0L, accepted.size - index.toLong * accepted.chunkSize.toLong))
    }
