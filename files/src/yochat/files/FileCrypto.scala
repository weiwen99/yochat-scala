package yochat.files

import java.nio.{ByteBuffer, ByteOrder}
import java.security.SecureRandom

import scodec.bits.ByteVector

import yochat.core.{Crypto, Key32, Nonce}

/** Wire-level primitives for the S5 device-to-device file protocol (ADR-0017 §2). */
object FileCrypto:

  private val Random = new SecureRandom()

  val ControlInfo: String = "yochat-file-control-v1"
  val ChunkInfo: String   = "yochat-file-chunk-v1"

  def randomBytes(length: Int): ByteVector =
    val bytes = new Array[Byte](length)
    Random.nextBytes(bytes)
    ByteVector.view(bytes)

  def controlNonce: Nonce = Nonce.from(randomBytes(12)).fold(_ => throw new IllegalStateException("nonce"), identity)

  /** Deterministic chunk nonce: `0u32 | index u64`. The chunk key is unique per transfer, so an index is encrypted once. */
  def chunkNonce(index: Int): Nonce =
    val buffer = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
    buffer.putInt(0)
    buffer.putLong(index.toLong)
    Nonce.from(ByteVector.view(buffer.array())).fold(_ => throw new IllegalStateException("nonce"), identity)

  def handshakeKeys(
    shared: Key32,
    transferId: ByteVector,
    requesterDevice: ByteVector,
    providerDevice: ByteVector
  ): Either[FileError, (Key32, Key32)] =
    val salt = transferId ++ requesterDevice ++ providerDevice
    for
      control <- Crypto.hkdf32(shared.bytes, salt, Crypto.ascii(ControlInfo)).left.map(_ => FileError.Protocol("kdf"))
      chunk   <- Crypto.hkdf32(shared.bytes, salt, Crypto.ascii(ChunkInfo)).left.map(_ => FileError.Protocol("kdf"))
    yield (control, chunk)

  def sealControl(key: Key32, transferId: ByteVector, seq: Long, plaintext: ByteVector): Either[FileError, (Nonce, ByteVector)] =
    val nonce = controlNonce
    Crypto
      .aeadSeal(key, nonce, controlAad(transferId, seq), plaintext)
      .left
      .map(_ => FileError.Protocol("seal"))
      .map(bytes => (nonce, bytes))

  def openControl(
    key: Key32,
    transferId: ByteVector,
    seq: Long,
    nonce: Nonce,
    ciphertext: ByteVector
  ): Either[FileError, ByteVector] =
    Crypto.aeadOpen(key, nonce, controlAad(transferId, seq), ciphertext).left.map(_ => FileError.Protocol("open"))

  def sealChunk(
    key: Key32,
    transferId: ByteVector,
    index: Int,
    chunkRoot: ByteVector,
    plaintext: ByteVector
  ): Either[FileError, ByteVector] =
    Crypto.aeadSeal(key, chunkNonce(index), chunkAad(transferId, index, chunkRoot), plaintext).left.map(_ => FileError.Protocol("seal-chunk"))

  def openChunk(
    key: Key32,
    transferId: ByteVector,
    index: Int,
    chunkRoot: ByteVector,
    ciphertext: ByteVector
  ): Either[FileError, ByteVector] =
    Crypto.aeadOpen(key, chunkNonce(index), chunkAad(transferId, index, chunkRoot), ciphertext).left.map(_ => FileError.Protocol("open-chunk"))

  def u32(value: Long): ByteVector = ByteVector.view(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value.toInt).array())

  def u64(value: Long): ByteVector = ByteVector.view(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value).array())

  private def controlAad(transferId: ByteVector, seq: Long): ByteVector =
    Crypto.ascii("yochat-file-control-frame/v1") ++ transferId ++ u64(seq)

  private def chunkAad(transferId: ByteVector, index: Int, chunkRoot: ByteVector): ByteVector =
    Crypto.ascii("yochat-file-chunk-frame/v1") ++ transferId ++ u32(index.toLong) ++ chunkRoot
