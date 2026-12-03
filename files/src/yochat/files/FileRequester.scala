package yochat.files

// Map lookups for requester channels are Option-safe; Ref reads are IO.
// scalafix:off DisableSyntax.no-unsafe-get

import scala.concurrent.duration.*

import cats.effect.std.{Queue, Semaphore}
import cats.effect.IO
import scodec.bits.ByteVector
import ujson.Value

import yochat.core.{Crypto, Ed25519Public, X25519KeyPair, X25519Public}
import yochat.store.ContactState
import yochat.transport.RelayPayload

/** Requester role: handshake, sealed control frames, browse and the helper used by downloads. */
private[files] object FileRequester:

  def withRequester[A](
    ctx: FileContext,
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public
  )(body: RequesterChannel => IO[Either[FileError, A]]): IO[Either[FileError, A]] =
    handshake(ctx, providerUser, providerDevice).flatMap {
      case Left(error)    => IO.pure(Left(error))
      case Right(channel) =>
        body(channel).attempt.flatMap { result =>
          close(ctx, channel) *> (result match
            case Right(value) => IO.pure(value)
            case Left(_)      => IO.pure(Left(FileError.Storage)))
        }
    }

  def handshake(ctx: FileContext, providerUser: Ed25519Public, providerDevice: Ed25519Public): IO[Either[FileError, RequesterChannel]] =
    authorizeProvider(ctx, providerUser, providerDevice).flatMap {
      case Left(error) => IO.pure(Left(error))
      case Right(_)    =>
        val transferId = FileCrypto.randomBytes(16)
        val seed       = FileCrypto.randomBytes(32)
        yochat.core.X25519Private
          .from(seed)
          .left
          .map(_ => FileError.Protocol("ephemeral"))
          .flatMap(privateKey => X25519KeyPair.fromSeed(privateKey).left.map(_ => FileError.Protocol("ephemeral"))) match
          case Left(error)      => IO.pure(Left(error))
          case Right(ephemeral) =>
            val timestamp = ctx.now
            val input     = FileControl.helloSigningInput(
              transferId,
              ctx.identity.user.publicKey,
              ctx.identity.device.publicKey,
              ephemeral.publicKey.bytes,
              timestamp
            )
            Crypto.sign(ctx.identity.device.privateKey, input) match
              case Left(_)       => IO.pure(Left(FileError.Protocol("sign")))
              case Right(signed) =>
                val frame = HelloFrame(
                  transferId,
                  ctx.identity.user.publicKey,
                  ctx.identity.device.publicKey,
                  ephemeral.publicKey.bytes,
                  timestamp,
                  signed
                )
                createChannel(ctx, transferId, providerUser, providerDevice, ephemeral).flatMap { channel =>
                  val json = Crypto.text(ujson.write(FileControl.hello(frame)))
                  ctx.relay.send(providerDevice, RelayPayload.FileControl(json)) *>
                    awaitHelloAck(channel, 10.seconds).flatMap {
                      case true  => IO.pure(Right(channel))
                      case false => close(ctx, channel).as(Left(FileError.Unavailable))
                    }
                }
    }

  private def createChannel(
    ctx: FileContext,
    transferId: ByteVector,
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public,
    ephemeral: X25519KeyPair
  ): IO[RequesterChannel] =
    for
      queue  <- Queue.bounded[IO, Incoming](64)
      lock   <- Semaphore[IO](1)
      channel = new RequesterChannel(transferId, providerUser, providerDevice, ephemeral, queue, lock)
      _      <- ctx.requesters.update(_.updated(transferId.toHex, channel))
    yield channel

  private def awaitHelloAck(channel: RequesterChannel, timeout: FiniteDuration): IO[Boolean] =
    val started           = System.nanoTime()
    def loop: IO[Boolean] =
      if (System.nanoTime() - started) / 1_000_000L > timeout.toMillis then IO.pure(false)
      else
        channel.queue.tryTake.flatMap {
          case Some(Incoming.Control(value)) if value("type").str == "hello-ack" => IO.pure(true)
          case Some(Incoming.Control(value)) if value("type").str == "reject"    => IO.pure(false)
          case Some(_)                                                           => loop
          case None                                                              => IO.sleep(5.millis) *> loop
        }
    loop

  private[files] def close(ctx: FileContext, channel: RequesterChannel): IO[Unit] =
    channel.closed = true
    ctx.requesters.update(_ - channel.transferId.toHex)

  def handleHelloAck(ctx: FileContext, from: Ed25519Public, value: Value): IO[Unit] =
    FileControl.parseHelloAck(value) match
      case Left(_)      => IO.unit
      case Right(frame) =>
        ctx.requesters.get.flatMap { values =>
          values.collectFirst { case (id, value) if id == frame.transferId.toHex => value } match
            case None          => IO.unit
            case Some(channel) =>
              val timestamp = ctx.now
              val input     = FileControl.helloAckSigningInput(
                frame.transferId,
                frame.providerUser,
                frame.providerDevice,
                frame.ephemeral,
                frame.requesterDevice,
                frame.timestamp
              )
              val valid     =
                from == channel.providerDevice &&
                  frame.providerUser == channel.providerUser &&
                  frame.providerDevice == channel.providerDevice &&
                  frame.requesterDevice == ctx.identity.device.publicKey &&
                  math.abs(timestamp - frame.timestamp) <= 5L * 60L * 1000L &&
                  Crypto.verify(frame.providerDevice, input, frame.signature)
              if !valid then IO.unit
              else
                X25519Public.from(frame.ephemeral) match
                  case Left(_)       => IO.unit
                  case Right(remote) =>
                    Crypto.agree(channel.ephemeral.privateKey, remote) match
                      case Left(_)       => IO.unit
                      case Right(shared) =>
                        FileCrypto.handshakeKeys(
                          shared,
                          frame.transferId,
                          ctx.identity.device.publicKey.bytes,
                          frame.providerDevice.bytes
                        ) match
                          case Left(_)                 => IO.unit
                          case Right((control, chunk)) =>
                            channel.controlKey = Some(control)
                            channel.chunkKey = Some(chunk)
                            channel.negotiated = true
                            channel.queue.tryOffer(Incoming.Control(value)).void
        }

  def handleSealed(channel: RequesterChannel, from: Ed25519Public, frame: SealedFrame): IO[Unit] =
    if from != channel.providerDevice || !channel.negotiated then IO.unit
    else if frame.seq != channel.recvSeq + 1L then IO.unit
    else
      channel.controlKey match
        case None      => IO.unit
        case Some(key) =>
          FileCrypto.openControl(key, frame.transferId, frame.seq, frame.nonce, frame.ciphertext) match
            case Left(_)      => IO.unit
            case Right(plain) =>
              FileService.parseJson(plain) match
                case Left(_)      => IO.unit
                case Right(inner) =>
                  FileControl.long(inner, "seq") match
                    case Left(_)                        => IO.unit
                    case Right(seq) if seq != frame.seq => IO.unit
                    case Right(_)                       =>
                      channel.recvSeq = frame.seq
                      FileControl.string(inner, "type") match
                        case Right("accept") =>
                          FileControl.hex(inner, "chunkRoot", 32) match
                            case Right(root) =>
                              channel.chunkRoot = root
                              channel.queue.tryOffer(Incoming.Control(inner)).void
                            case Left(_)     => IO.unit
                        case _               => channel.queue.tryOffer(Incoming.Control(inner)).void

  def sendSealed(ctx: FileContext, channel: RequesterChannel, messageType: String, fields: (String, Value)*): IO[Unit] =
    channel.lock.permit.use { _ =>
      channel.controlKey match
        case None      => IO.unit
        case Some(key) =>
          val seq   = channel.sendSeq + 1L
          val inner = FileControl.inner(seq, messageType, fields*)
          FileCrypto.sealControl(key, channel.transferId, seq, inner) match
            case Left(_)                    => IO.unit
            case Right((nonce, ciphertext)) =>
              val json = Crypto.text(ujson.write(FileControl.sealedFrame(SealedFrame(channel.transferId, seq, nonce, ciphertext))))
              ctx.relay.send(channel.providerDevice, RelayPayload.FileControl(json)) *> IO.delay(channel.sendSeq = seq)
    }

  def awaitControl(channel: RequesterChannel, types: Set[String], timeout: FiniteDuration): IO[Either[FileError, Value]] =
    val started                            = System.nanoTime()
    def loop: IO[Either[FileError, Value]] =
      if (System.nanoTime() - started) / 1_000_000L > timeout.toMillis then IO.pure(Left(FileError.Unavailable))
      else
        channel.queue.tryTake.flatMap {
          case Some(Incoming.Control(value)) =>
            FileControl.string(value, "type") match
              case Right("reject")                           => IO.pure(Left(rejectCode(value)))
              case Right("abort")                            => IO.pure(Left(rejectCode(value)))
              case Right(current) if types.contains(current) => IO.pure(Right(value))
              case _                                         => loop
          case Some(_)                       => loop
          case None                          => IO.sleep(5.millis) *> loop
        }
    loop

  def rejectCode(value: Value): FileError =
    FileControl.string(value, "code").orElse(FileControl.string(value, "reason")) match
      case Right(code) => FileError.fromCode(code).getOrElse(FileError.Protocol(code))
      case Left(_)     => FileError.Protocol("reject")

  def browseShares(
    ctx: FileContext,
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public
  ): IO[Either[FileError, Vector[ShareView]]] =
    withRequester(ctx, providerUser, providerDevice) { channel =>
      sendSealed(ctx, channel, "shares") *>
        awaitControl(channel, Set("shares-result"), 15.seconds).map(_.flatMap(parseSharesResult))
    }

  def browseDirectory(
    ctx: FileContext,
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public,
    shareId: ByteVector,
    relative: String,
    cursor: Option[String]
  ): IO[Either[FileError, BrowseView]] =
    withRequester(ctx, providerUser, providerDevice) { channel =>
      val fields = Vector("shareId" -> ujson.Str(shareId.toHex), "relPath" -> ujson.Str(relative), "limit" -> ujson.Num(200)) ++
        cursor.map(value => "cursor" -> ujson.Str(value))
      sendSealed(ctx, channel, "list", fields*) *>
        awaitControl(channel, Set("list-result"), 15.seconds).map(_.flatMap(parseListResult))
    }

  def parseSharesResult(value: Value): Either[FileError, Vector[ShareView]] =
    value("shares") match
      case ujson.Arr(items) =>
        items.toVector.foldLeft[Either[FileError, Vector[ShareView]]](Right(Vector.empty)) { (acc, item) =>
          acc.flatMap { values =>
            for
              shareId <- FileControl.hex(item, "shareId", 16)
              name    <- FileControl.string(item, "displayName")
              isDir   <- FileControl.bool(item, "isDir")
              size     = item.obj.get("size").collect { case ujson.Num(number) => number.toLong }
              expires  = item.obj.get("expiresAt").collect { case ujson.Num(number) => number.toLong }
            yield values :+ ShareView(shareId.toHex, name, isDir, size, expires)
          }
        }
      case _                => Left(FileError.Protocol("shares-result"))

  def parseListResult(value: Value): Either[FileError, BrowseView] =
    value("entries") match
      case ujson.Arr(items) =>
        items.toVector.foldLeft[Either[FileError, Vector[BrowseEntry]]](Right(Vector.empty)) { (acc, item) =>
          acc.flatMap { values =>
            for
              name  <- FileControl.string(item, "name")
              isDir <- FileControl.bool(item, "isDir")
              size   = item.obj.get("size").collect { case ujson.Num(number) => number.toLong }.getOrElse(0L)
            yield values :+ BrowseEntry(name, isDir, size)
          }
        } match
          case Left(error)    => Left(error)
          case Right(entries) =>
            val next = value.obj.get("next").collect { case ujson.Str(text) if text.nonEmpty => text }
            Right(BrowseView(entries, next, value.obj.get("skipped").collect { case ujson.Num(number) => number.toInt }.getOrElse(0)))
      case _                => Left(FileError.Protocol("list-result"))

  private def authorizeProvider(
    ctx: FileContext,
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public
  ): IO[Either[FileError, Unit]] =
    for
      contact <- ctx.store.loadContact(providerUser)
      main    <- ctx.store.peerDeviceFor(providerUser).map(_.toOption.flatten)
      list    <- ctx.store.loadPeerDeviceList(providerUser).map(_.toOption)
    yield contact match
      case Left(_)       => Left(FileError.Unauthorized)
      case Right(record) =>
        val active      = record.data.state == ContactState.Active &&
          record.data.confirmationState != yochat.store.ContactConfirmation.AccountMismatch
        val knownDevice = main.contains(providerDevice) ||
          list.exists(value => value.verify && value.entries.exists(entry => entry.devicePub == providerDevice && entry.revokedAt.isEmpty))
        if active && knownDevice then Right(()) else Left(FileError.Unauthorized)
