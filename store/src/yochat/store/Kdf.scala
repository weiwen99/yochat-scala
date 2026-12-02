package yochat.store

import java.nio.{ByteBuffer, CharBuffer}
import java.nio.charset.StandardCharsets

import scala.util.control.NonFatal

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import scodec.bits.ByteVector

import yochat.core.Key32

/** Argon2id parameters and derivation shared by `keystore.bin` and `recovery.bin`. The accepted range is fixed by ADR-0007: values outside it
  * must fail before any memory is allocated from a file header.
  */
private[store] object Kdf:

  final case class Params(memoryKiB: Int, iterations: Int, parallelism: Int)

  val DefaultParams: Params = Params(memoryKiB = 65_536, iterations = 3, parallelism = 1)

  def valid(params: Params): Boolean =
    params.memoryKiB >= 16 * 1024 && params.memoryKiB <= 256 * 1024 &&
      params.iterations >= 1 && params.iterations <= 10 &&
      params.parallelism >= 1 && params.parallelism <= 4

  def derive(passphrase: Array[Char], params: Params, salt: ByteVector): Either[StorageError, Key32] =
    if !valid(params) then Left(StorageError.UnlockFailed)
    else
      val output = new Array[Byte](32)
      try
        val builder   = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
          .withVersion(Argon2Parameters.ARGON2_VERSION_13)
          .withMemoryAsKB(params.memoryKiB)
          .withIterations(params.iterations)
          .withParallelism(params.parallelism)
          .withSalt(salt.toArray)
        val generator = new Argon2BytesGenerator()
        generator.init(builder.build())
        generator.generateBytes(passphraseBytes(passphrase), output)
        Key32.from(ByteVector.view(output)).left.map(_ => StorageError.UnlockFailed)
      catch case NonFatal(_) => Left(StorageError.UnlockFailed)

  def passphraseBytes(passphrase: Array[Char]): Array[Byte] =
    val buffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(passphrase))
    val out    = new Array[Byte](buffer.remaining())
    buffer.get(out)
    out

  def u32(value: Long): Array[Byte] =
    ByteBuffer.allocate(4).putInt(value.toInt).array()

  def u32(value: ByteVector, offset: Int): Either[StorageError, Long] =
    if offset < 0 || offset + 4 > value.size then Left(StorageError.InvalidEnvelope)
    else
      val number = ByteBuffer.wrap(value.slice(offset, offset + 4).toArray).getInt.toLong & 0xffffffffL
      Right(number)
