package yochat.core

import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets

import scodec.bits.ByteVector

/** The file descriptor carried inside a `DataPayload` v4 (ADR-0017 §1). All fields are fixed length except the sanitized display name. */
final case class FileDescriptor(
  sendId: ByteVector,
  contentId: ByteVector,
  size: Long,
  chunkSize: Int,
  chunkCount: Int,
  chunkRoot: ByteVector,
  expiresAt: Long,
  sourceDevicePub: Ed25519Public,
  copy: Boolean,
  displayName: String
):

  override def toString: String =
    s"FileDescriptor(send=${sendId.toHex.take(8)}, size=$size, chunks=$chunkCount, copy=$copy)"

object FileDescriptor:

  val IdLength: Int            = 16
  val HashLength: Int          = 32
  val ChunkSize: Int           = 262_144
  val MaxSize: Long            = 8L * 1024L * 1024L * 1024L
  val MaxChunkCount: Int       = 32_768
  val MaxDisplayNameBytes: Int = DisplayName.MaxBytes
  val FlagCopy: Int            = 1

  def chunkCountFor(size: Long): Int =
    if size <= 0L then 0 else ((size + ChunkSize - 1) / ChunkSize).toInt

  def validate(value: FileDescriptor): Either[CoreError, FileDescriptor] =
    for
      _       <- if value.sendId.size == IdLength.toLong then Right(()) else Left(CoreError.InvalidLength("send_id", IdLength, value.sendId.size))
      _       <- if value.contentId.size == HashLength.toLong then Right(())
                 else Left(CoreError.InvalidLength("content_id", HashLength, value.contentId.size))
      _       <- if value.chunkRoot.size == HashLength.toLong then Right(())
                 else Left(CoreError.InvalidLength("chunk_root", HashLength, value.chunkRoot.size))
      _       <- if value.size >= 0L && value.size <= MaxSize then Right(())
                 else Left(CoreError.InvalidEncoding)
      _       <- if value.chunkSize == ChunkSize then Right(())
                 else Left(CoreError.InvalidLength("chunk_size", ChunkSize, value.chunkSize.toLong))
      expected = chunkCountFor(value.size)
      _       <- if value.chunkCount == expected && value.chunkCount <= MaxChunkCount then Right(())
                 else Left(CoreError.InvalidEncoding)
      _       <- if value.expiresAt >= 0L then Right(()) else Left(CoreError.InvalidEncoding)
      _       <- DisplayName.validate(value.displayName)
    yield value

  def encode(value: FileDescriptor): Either[CoreError, ByteVector] =
    validate(value).map { valid =>
      val name = valid.displayName.getBytes(StandardCharsets.UTF_8)
      val out  = ByteBuffer
        .allocate(IdLength + HashLength + 8 + 4 + 4 + HashLength + 8 + 32 + 1 + 4 + name.length)
        .order(ByteOrder.BIG_ENDIAN)
      out.put(valid.sendId.toArray)
      out.put(valid.contentId.toArray)
      out.putLong(valid.size)
      out.putInt(valid.chunkSize)
      out.putInt(valid.chunkCount)
      out.put(valid.chunkRoot.toArray)
      out.putLong(valid.expiresAt)
      out.put(valid.sourceDevicePub.bytes.toArray)
      out.put((if valid.copy then FlagCopy else 0).toByte)
      out.putInt(name.length)
      out.put(name)
      ByteVector.view(out.array())
    }

  /** Reads one descriptor from the head of `bytes`; returns the descriptor and the remaining bytes. */
  def decode(bytes: ByteVector): Either[CoreError, (FileDescriptor, ByteVector)] =
    val fixedLength = IdLength + HashLength + 8 + 4 + 4 + HashLength + 8 + 32 + 1 + 4
    if bytes.size < fixedLength.toLong then Left(CoreError.InvalidEncoding)
    else
      val buffer     = ByteBuffer.wrap(bytes.take(fixedLength.toLong).toArray).order(ByteOrder.BIG_ENDIAN)
      val sendId     = ByteVector.view(new Array[Byte](IdLength).tap(array => buffer.get(array)))
      val contentId  = ByteVector.view(new Array[Byte](HashLength).tap(array => buffer.get(array)))
      val size       = buffer.getLong()
      val chunkSize  = buffer.getInt()
      val chunkCount = buffer.getInt()
      val chunkRoot  = ByteVector.view(new Array[Byte](HashLength).tap(array => buffer.get(array)))
      val expiresAt  = buffer.getLong()
      val sourceRaw  = ByteVector.view(new Array[Byte](32).tap(array => buffer.get(array)))
      val flags      = buffer.get().toInt & 0xff
      val nameLength = buffer.getInt()
      if nameLength < 0 || nameLength > MaxDisplayNameBytes then Left(CoreError.InvalidEncoding)
      else if (flags & ~FlagCopy) != 0 then Left(CoreError.InvalidEncoding)
      else if bytes.size < fixedLength.toLong + nameLength.toLong then Left(CoreError.InvalidEncoding)
      else
        val rawName   = bytes.slice(fixedLength.toLong, fixedLength.toLong + nameLength.toLong)
        val name      = new String(rawName.toArray, StandardCharsets.UTF_8)
        val reencoded = ByteVector.view(name.getBytes(StandardCharsets.UTF_8))
        for
          _         <- if Crypto.constantTimeEqual(rawName, reencoded) then Right(()) else Left(CoreError.InvalidEncoding)
          source    <- Ed25519Public.from(sourceRaw)
          descriptor =
            FileDescriptor(sendId, contentId, size, chunkSize, chunkCount, chunkRoot, expiresAt, source, (flags & FlagCopy) != 0, name)
          validated <- validate(descriptor)
        yield (validated, bytes.drop(fixedLength.toLong + nameLength.toLong))

  extension [A](value: A)

    private def tap(action: A => Unit): A =
      action(value)
      value

/** A file descriptor plus the local metadata needed to persist the send row with the message. Paths stay local and never enter a frame. */
final case class FileAttachment(
  descriptor: FileDescriptor,
  sourcePath: Option[String],
  sourceMtime: Long,
  sourceSize: Long,
  leaves: Option[Vector[ByteVector]] = None
):

  override def toString: String = s"FileAttachment($descriptor)"
