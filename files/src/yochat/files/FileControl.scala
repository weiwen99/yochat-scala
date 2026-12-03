package yochat.files

// Binary frame writer and parser use bounded mutable buffers.
// scalafix:off DisableSyntax.var
// scalafix:off DisableSyntax.while

import java.nio.{ByteBuffer, ByteOrder}

import scodec.bits.ByteVector
import ujson.Value

import yochat.core.{Crypto, Ed25519Public, Nonce, Signature}

final case class HelloFrame(
  transferId: ByteVector,
  requesterUser: Ed25519Public,
  requesterDevice: Ed25519Public,
  ephemeral: ByteVector,
  timestamp: Long,
  signature: Signature
)

final case class HelloAckFrame(
  transferId: ByteVector,
  providerUser: Ed25519Public,
  providerDevice: Ed25519Public,
  ephemeral: ByteVector,
  requesterDevice: Ed25519Public,
  timestamp: Long,
  signature: Signature
)

final case class SealedFrame(transferId: ByteVector, seq: Long, nonce: Nonce, ciphertext: ByteVector)

final case class LifecycleFrame(
  action: String,
  sendId: ByteVector,
  sourceDevicePub: Ed25519Public,
  revision: Long,
  expiresAt: Long,
  timestamp: Long,
  signature: Signature
)

/** JSON control frames (plain hello/hello-ack, sealed control, lifecycle) and the binary chunk frame. */
object FileControl:

  val HelloType: String        = "hello"
  val HelloAckType: String     = "hello-ack"
  val SealedType: String       = "sealed"
  val RevokeType: String       = "revoke"
  val ExpireUpdateType: String = "expire-update"

  def hello(frame: HelloFrame): Value =
    ujson.Obj(
      "type"            -> HelloType,
      "transferId"      -> frame.transferId.toHex,
      "requesterUser"   -> frame.requesterUser.bytes.toHex,
      "requesterDevice" -> frame.requesterDevice.bytes.toHex,
      "ephemeral"       -> frame.ephemeral.toHex,
      "timestamp"       -> frame.timestamp,
      "signature"       -> frame.signature.bytes.toHex
    )

  def parseHello(value: Value): Either[FileError, HelloFrame] =
    for
      transferId <- hex(value, "transferId", 16)
      user       <- publicKey(value, "requesterUser")
      device     <- publicKey(value, "requesterDevice")
      ephemeral  <- hex(value, "ephemeral", 32)
      timestamp  <- long(value, "timestamp")
      signature  <- signature(value, "signature")
    yield HelloFrame(transferId, user, device, ephemeral, timestamp, signature)

  def helloAck(frame: HelloAckFrame): Value =
    ujson.Obj(
      "type"            -> HelloAckType,
      "transferId"      -> frame.transferId.toHex,
      "providerUser"    -> frame.providerUser.bytes.toHex,
      "providerDevice"  -> frame.providerDevice.bytes.toHex,
      "ephemeral"       -> frame.ephemeral.toHex,
      "requesterDevice" -> frame.requesterDevice.bytes.toHex,
      "timestamp"       -> frame.timestamp,
      "signature"       -> frame.signature.bytes.toHex
    )

  def parseHelloAck(value: Value): Either[FileError, HelloAckFrame] =
    for
      transferId <- hex(value, "transferId", 16)
      user       <- publicKey(value, "providerUser")
      device     <- publicKey(value, "providerDevice")
      ephemeral  <- hex(value, "ephemeral", 32)
      requester  <- publicKey(value, "requesterDevice")
      timestamp  <- long(value, "timestamp")
      signature  <- signature(value, "signature")
    yield HelloAckFrame(transferId, user, device, ephemeral, requester, timestamp, signature)

  def sealedFrame(frame: SealedFrame): Value =
    ujson.Obj(
      "type"       -> SealedType,
      "transferId" -> frame.transferId.toHex,
      "seq"        -> frame.seq,
      "nonce"      -> frame.nonce.bytes.toHex,
      "ciphertext" -> frame.ciphertext.toHex
    )

  def parseSealed(value: Value): Either[FileError, SealedFrame] =
    for
      transferId <- hex(value, "transferId", 16)
      seq        <- long(value, "seq")
      nonce      <- hex(value, "nonce", 12).flatMap(raw => Nonce.from(raw).left.map(_ => FileError.Protocol("nonce")))
      ciphertext <- hex(value, "ciphertext", -1)
    yield SealedFrame(transferId, seq, nonce, ciphertext)

  def lifecycle(frame: LifecycleFrame): Value =
    ujson.Obj(
      "type"            -> frame.action,
      "sendId"          -> frame.sendId.toHex,
      "sourceDevicePub" -> frame.sourceDevicePub.bytes.toHex,
      "revision"        -> frame.revision,
      "expiresAt"       -> frame.expiresAt,
      "timestamp"       -> frame.timestamp,
      "signature"       -> frame.signature.bytes.toHex
    )

  def parseLifecycle(value: Value): Either[FileError, LifecycleFrame] =
    for
      action    <- string(value, "type")
      sendId    <- hex(value, "sendId", 16)
      device    <- publicKey(value, "sourceDevicePub")
      revision  <- long(value, "revision")
      expiresAt <- long(value, "expiresAt")
      timestamp <- long(value, "timestamp")
      signature <- signature(value, "signature")
    yield LifecycleFrame(action, sendId, device, revision, expiresAt, timestamp, signature)

  def helloSigningInput(
    transferId: ByteVector,
    requesterUser: Ed25519Public,
    requesterDevice: Ed25519Public,
    ephemeral: ByteVector,
    timestamp: Long
  ): ByteVector =
    Crypto.ascii("yochat-file-hello/v1") ++ transferId ++ requesterUser.bytes ++ requesterDevice.bytes ++ ephemeral ++ FileCrypto.u64(timestamp)

  def helloAckSigningInput(
    transferId: ByteVector,
    providerUser: Ed25519Public,
    providerDevice: Ed25519Public,
    ephemeral: ByteVector,
    requesterDevice: Ed25519Public,
    timestamp: Long
  ): ByteVector =
    Crypto.ascii("yochat-file-hello-ack/v1") ++ transferId ++ providerUser.bytes ++ providerDevice.bytes ++ ephemeral ++
      requesterDevice.bytes ++ FileCrypto.u64(timestamp)

  def lifecycleSigningInput(frame: LifecycleFrame): ByteVector =
    Crypto.ascii("yochat-file-lifecycle/v1") ++ Crypto.ascii(frame.action) ++ frame.sendId ++ frame.sourceDevicePub.bytes ++
      FileCrypto.u64(frame.revision) ++ FileCrypto.u64(frame.expiresAt) ++ FileCrypto.u64(frame.timestamp)

  /** Sealed chunk frame: `transferId 16 | index u32 | ciphertext`. */
  def chunkFrame(transferId: ByteVector, index: Int, ciphertext: ByteVector): ByteVector =
    transferId ++ FileCrypto.u32(index.toLong) ++ ciphertext

  def parseChunkFrame(value: ByteVector): Either[FileError, (ByteVector, Int, ByteVector)] =
    if value.size < 20L then Left(FileError.Protocol("chunk-frame"))
    else
      val transferId = value.take(16)
      val index      = ByteBuffer.wrap(value.slice(16, 20).toArray).order(ByteOrder.BIG_ENDIAN).getInt()
      if index < 0 then Left(FileError.Protocol("chunk-frame")) else Right((transferId, index, value.drop(20)))

  /** Sealed chunk plaintext: `leafHash 32 | proofCount u8 | proof hashes | chunk bytes`. */
  def encodeChunkPlaintext(leafHash: ByteVector, proof: Vector[ByteVector], chunk: ByteVector): ByteVector =
    var result = leafHash ++ ByteVector(proof.size.toByte)
    proof.foreach(value => result = result ++ value)
    result ++ chunk

  def decodeChunkPlaintext(value: ByteVector): Either[FileError, (ByteVector, Vector[ByteVector], ByteVector)] =
    if value.size < 33L then Left(FileError.Protocol("chunk-plaintext"))
    else
      val leafHash = value.take(32)
      val count    = value(32).toInt & 0xff
      if value.size < 33L + count.toLong * 32L then Left(FileError.Protocol("chunk-plaintext"))
      else
        val proof = Vector.tabulate(count)(index => value.slice(33L + index.toLong * 32L, 33L + (index + 1).toLong * 32L))
        Right((leafHash, proof, value.drop(33L + count.toLong * 32L)))

  // ---- JSON helpers -------------------------------------------------------------------------------------------

  private def field(value: Value, name: String): Option[Value] =
    value match
      case ujson.Obj(values) => values.collectFirst { case (key, current) if key == name => current }
      case _                 => None

  def string(value: Value, name: String): Either[FileError, String] =
    field(value, name) match
      case Some(ujson.Str(text)) => Right(text)
      case _                     => Left(FileError.Protocol(name))

  def long(value: Value, name: String): Either[FileError, Long] =
    field(value, name) match
      case Some(ujson.Num(number)) if number.isWhole && number >= 0 => Right(number.toLong)
      case Some(ujson.Str(text))                                    =>
        text.toLongOption.filter(_ >= 0L).toRight(FileError.Protocol(name))
      case _                                                        => Left(FileError.Protocol(name))

  def bool(value: Value, name: String): Either[FileError, Boolean] =
    field(value, name) match
      case Some(ujson.Bool(flag)) => Right(flag)
      case _                      => Left(FileError.Protocol(name))

  def int(value: Value, name: String): Either[FileError, Int] =
    long(value, name).flatMap(number => if number <= Int.MaxValue then Right(number.toInt) else Left(FileError.Protocol(name)))

  def hex(value: Value, name: String, expectedLength: Int): Either[FileError, ByteVector] =
    string(value, name).flatMap { text =>
      ByteVector.fromHex(text) match
        case Some(bytes) if expectedLength < 0 || bytes.size == expectedLength.toLong => Right(bytes)
        case _                                                                        => Left(FileError.Protocol(name))
    }

  private def publicKey(value: Value, name: String): Either[FileError, Ed25519Public] =
    hex(value, name, 32).flatMap(raw => Ed25519Public.from(raw).left.map(_ => FileError.Protocol(name)))

  private def signature(value: Value, name: String): Either[FileError, Signature] =
    hex(value, name, 64).flatMap(raw => Signature.from(raw).left.map(_ => FileError.Protocol(name)))

  def inner(seq: Long, messageType: String, fields: (String, Value)*): ByteVector =
    val values = scala.collection.mutable.LinkedHashMap[String, Value]("seq" -> ujson.Num(seq.toDouble), "type" -> ujson.Str(messageType))
    fields.foreach { case (key, value) => values.update(key, value) }
    Crypto.text(ujson.write(ujson.Obj.from(values.toSeq)))
