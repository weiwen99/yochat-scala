package yochat.store

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

import scala.jdk.CollectionConverters.*

import cats.effect.IO
import scodec.bits.ByteVector

import yochat.core.Crypto

/** BIP-0039 English mnemonic with 24 words (256-bit entropy + 8-bit checksum). The word list is vendored at `store/resources/bip39-english.txt`
  * from the BIP-0039 reference list (SHA-256 2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda). Only the 24-word form is
  * accepted: recovery phrases in YoChat always carry a full user key's worth of entropy.
  */
object RecoveryPhrase:

  val WordCount: Int       = 24
  val EntropyBytes: Int    = 32
  private val BitsPerWord  = 11
  private val ChecksumBits = 8
  private val Random       = new SecureRandom()

  def generate: IO[Vector[String]] =
    IO.delay {
      val entropy = new Array[Byte](EntropyBytes)
      Random.nextBytes(entropy)
      encode(ByteVector.view(entropy)).fold(
        _ => throw new IllegalStateException("bip39 encode"),
        identity
      )
    }

  /** Collapse ASCII whitespace and lowercase. Non-ASCII input fails word lookup instead of being normalized into a different phrase. */
  def normalize(raw: String): String =
    raw.trim.toLowerCase.split("\\s+").filter(_.nonEmpty).mkString(" ")

  def decode(raw: String): Either[StorageError, ByteVector] =
    val words = normalize(raw).split(" ").toVector.filter(_.nonEmpty)
    if words.size != WordCount then Left(StorageError.InvalidArgument("recovery_phrase"))
    else
      val index   = wordIndex
      val indices = words.map(word => index.getOrElse(word, -1))
      if indices.exists(_ < 0) then Left(StorageError.InvalidArgument("recovery_phrase"))
      else
        val full       = indices.foldLeft(BigInt(0)) { (acc, value) =>
          (acc << BitsPerWord) | BigInt(value)
        }
        val entropy    = (full >> ChecksumBits).toByteArray
        val checksum   = (full & BigInt(0xff)).toInt
        val normalized = padTo32(entropy)
        val expected   = Crypto.sha256(ByteVector.view(normalized)).bytes(0).toInt & 0xff
        if checksum == expected then Right(ByteVector.view(normalized)) else Left(StorageError.InvalidArgument("recovery_checksum"))

  def encode(entropy: ByteVector): Either[StorageError, Vector[String]] =
    if entropy.size != EntropyBytes.toLong then Left(StorageError.InvalidArgument("recovery_entropy"))
    else
      val checksum = Crypto.sha256(entropy).bytes(0).toInt & 0xff
      val full     = (BigInt(1, entropy.toArray) << ChecksumBits) | BigInt(checksum)
      val words    = wordList
      Right(
        (0 until WordCount).toVector.map { position =>
          val shift = BitsPerWord * (WordCount - 1 - position)
          words(((full >> shift) & BigInt(0x7ff)).toInt)
        }
      )

  private def padTo32(bytes: Array[Byte]): Array[Byte] =
    if bytes.length == EntropyBytes then bytes
    else if bytes.length > EntropyBytes then bytes.drop(bytes.length - EntropyBytes)
    else Array.fill[Byte](EntropyBytes - bytes.length)(0) ++ bytes

  private lazy val wordList: Vector[String] =
    val stream = Option(getClass.getResourceAsStream("/bip39-english.txt"))
      .getOrElse(throw new IllegalStateException("bip39 word list missing"))
    val reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))
    try
      val words = reader.lines().iterator().asScala.toVector.map(_.trim).filter(_.nonEmpty)
      if words.size != 2048 then throw new IllegalStateException("bip39 word list size")
      words
    finally reader.close()

  private lazy val wordIndex: Map[String, Int] = wordList.zipWithIndex.toMap
