package yochat.store

import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.security.SecureRandom

import cats.effect.IO
import scodec.bits.ByteVector

import yochat.core.{Crypto, Ed25519Private, Ed25519Public, Key32, Nonce}

/** `recovery.bin`: the recoverable form of the instance root key and the user identity (ADR-0007 2026-12-02 revision).
  *
  * Layout: header(34) | envelopeA(master under KDF(phrase)) | envelopeR(user keys under KDF(phrase)) | u32(lenB) | envelopeB(phrase under
  * identityKey). Header parameters are range-checked before Argon2 allocates memory.
  */
object RecoveryFile:

  val Magic: String       = "YCRP"
  private val Version     = 1
  private val KdfArgon2id = 1
  private val SaltLength  = 16
  private val HeaderBase  = 4 + 1 + 1 + 4 + 4 + 4 + SaltLength
  private val EnvelopeA   = StoreCrypto.EnvelopeHeader + 32 + StoreCrypto.TagLength
  private val EnvelopeR   = StoreCrypto.EnvelopeHeader + 64 + StoreCrypto.TagLength
  private val Random      = new SecureRandom()

  private val MasterDomain  = "yochat-store/recovery-master/v1"
  private val RestoreDomain = "yochat-store/recovery-restore/v1"
  private val ViewDomain    = "yochat-store/recovery-view/v1"

  final case class Header(bytes: ByteVector, params: Kdf.Params, salt: ByteVector)

  def isPresent(path: Path): Boolean = SecureFiles.exists(path)

  def create(
    path: Path,
    phrase: Vector[String],
    master: MasterKey,
    userPrivate: Ed25519Private,
    userPublic: Ed25519Public,
    identityKey: Key32
  ): IO[Either[StorageError, Unit]] =
    IO.delay(build(phrase, master, userPrivate, userPublic, identityKey)).flatMap {
      case Left(error)  => IO.pure(Left(error))
      case Right(bytes) =>
        SecureFiles.writePrivate(path, bytes.toArray).attempt.map {
          case Right(_) => Right(())
          case Left(_)  => Left(StorageError.StorageFailure)
        }
    }

  def unlockWithPhrase(path: Path, phrase: Vector[String]): IO[Either[StorageError, MasterKey]] =
    openMaster(path, phrase)

  def restoreKeys(path: Path, phrase: Vector[String]): IO[Either[StorageError, (Ed25519Private, Ed25519Public)]] =
    SecureFiles.read(path).attempt.flatMap {
      case Left(_)      => IO.pure(Left(StorageError.NotFound("recovery")))
      case Right(bytes) =>
        IO.delay {
          for
            parsed     <- parse(bytes)
            key        <- Kdf.derive(recoveryPassphrase(phrase), parsed.params, parsed.salt)
            plain      <- StoreCrypto.open(key, StoreCrypto.aad(RestoreDomain, parsed.header), parsed.envelopeR.toArray)
            privateKey <- Ed25519Private.from(plain.take(32)).left.map(_ => StorageError.InvalidEnvelope)
            publicKey  <- Ed25519Public.from(plain.drop(32)).left.map(_ => StorageError.InvalidEnvelope)
          yield (privateKey, publicKey)
        }.attempt
          .map {
            case Right(value) => value.left.map(_ => StorageError.UnlockFailed): Either[StorageError, (Ed25519Private, Ed25519Public)]
            case Left(_)      => Left(StorageError.UnlockFailed)
          }
    }

  def revealPhrase(path: Path, identityKey: Key32): IO[Either[StorageError, Vector[String]]] =
    SecureFiles.read(path).attempt.flatMap {
      case Left(_)      => IO.pure(Left(StorageError.NotFound("recovery")))
      case Right(bytes) =>
        IO.delay {
          for
            parsed <- parse(bytes)
            plain  <- StoreCrypto.open(identityKey, StoreCrypto.aad(ViewDomain, ByteVector(Version.toByte)), parsed.envelopeB.toArray)
            text   <- CoreText.decode(plain)
            words   = RecoveryPhrase.normalize(text).split(" ").toVector.filter(_.nonEmpty)
            _      <- if words.size == RecoveryPhrase.WordCount then Right(()) else Left(StorageError.InvalidEnvelope)
          yield words
        }.attempt
          .map {
            case Right(value) => value.left.map(_ => StorageError.UnlockFailed): Either[StorageError, Vector[String]]
            case Left(_)      => Left(StorageError.UnlockFailed)
          }
    }

  def readBytes(path: Path): IO[Either[StorageError, ByteVector]] =
    SecureFiles.read(path).attempt.map {
      case Right(bytes) => Right(ByteVector.view(bytes))
      case Left(_)      => Left(StorageError.NotFound("recovery"))
    }

  def writeBytes(path: Path, bytes: ByteVector): IO[Either[StorageError, Unit]] =
    if bytes.isEmpty || bytes.size > 4096L then IO.pure(Left(StorageError.InvalidArgument("recovery_file")))
    else
      SecureFiles.writePrivate(path, bytes.toArray).attempt.map {
        case Right(_) => Right(())
        case Left(_)  => Left(StorageError.StorageFailure)
      }

  private def openMaster(path: Path, phrase: Vector[String]): IO[Either[StorageError, MasterKey]] =
    SecureFiles.read(path).attempt.flatMap {
      case Left(_)      => IO.pure(Left(StorageError.NotFound("recovery")))
      case Right(bytes) =>
        IO.delay {
          for
            parsed <- parse(bytes)
            key    <- Kdf.derive(recoveryPassphrase(phrase), parsed.params, parsed.salt)
            plain  <- StoreCrypto.open(key, StoreCrypto.aad(MasterDomain, parsed.header), parsed.envelopeA.toArray)
            master <- MasterKey.from(plain)
          yield master
        }.attempt
          .map {
            case Right(value) => value.left.map(_ => StorageError.UnlockFailed): Either[StorageError, MasterKey]
            case Left(_)      => Left(StorageError.UnlockFailed)
          }
    }

  private def build(
    phrase: Vector[String],
    master: MasterKey,
    userPrivate: Ed25519Private,
    userPublic: Ed25519Public,
    identityKey: Key32
  ): Either[StorageError, ByteVector] =
    if phrase.size != RecoveryPhrase.WordCount then Left(StorageError.InvalidArgument("recovery_phrase"))
    else
      val params = Kdf.DefaultParams
      val salt   = randomBytes(SaltLength)
      val header = headerBytes(params, salt)
      for
        masterKey <- Kdf.derive(recoveryPassphrase(phrase), params, salt)
        envA      <- StoreCrypto.seal(masterKey, randomNonce(), StoreCrypto.aad(MasterDomain, header), master.bytes)
        envR      <- StoreCrypto.seal(
                       masterKey,
                       randomNonce(),
                       StoreCrypto.aad(RestoreDomain, header),
                       userPrivate.bytes ++ userPublic.bytes
                     )
        phraseText = ByteVector.view(RecoveryPhrase.normalize(phrase.mkString(" ")).getBytes(java.nio.charset.StandardCharsets.UTF_8))
        envB      <- StoreCrypto.seal(
                       identityKey,
                       randomNonce(),
                       StoreCrypto.aad(ViewDomain, ByteVector(Version.toByte)),
                       phraseText
                     )
      yield
        val out = new ByteArrayOutputStream()
        out.write(header.toArray)
        out.write(envA)
        out.write(envR)
        out.write(Kdf.u32(envB.length))
        out.write(envB)
        ByteVector.view(out.toByteArray)

  private def parse(bytes: Array[Byte]): Either[StorageError, Parsed] =
    val value = ByteVector.view(bytes)
    if value.size < (HeaderBase + EnvelopeA + EnvelopeR + 4 + 32).toLong then Left(StorageError.InvalidEnvelope)
    else if !value.take(4).equals(Crypto.ascii(Magic)) then Left(StorageError.InvalidEnvelope)
    else if value(4).toInt != Version || value(5).toInt != KdfArgon2id then Left(StorageError.InvalidEnvelope)
    else
      for
        memory      <- Kdf.u32(value, 6)
        iterations  <- Kdf.u32(value, 10)
        parallelism <- Kdf.u32(value, 14)
        params      <- bounds(memory, iterations, parallelism)
        header       = value.take(HeaderBase)
        salt         = value.slice(18, 34)
        envAStart    = HeaderBase
        envRStart    = envAStart + EnvelopeA
        lengthStart  = envRStart + EnvelopeR
        lengthB     <- Kdf.u32(value, lengthStart)
        envBStart    = lengthStart + 4
        _           <- if lengthB >= (StoreCrypto.EnvelopeHeader + StoreCrypto.TagLength).toLong &&
                         envBStart + lengthB == value.size
                       then Right(())
                       else Left(StorageError.InvalidEnvelope)
      yield Parsed(
        params,
        salt,
        header,
        value.slice(envAStart, envRStart),
        value.slice(envRStart, lengthStart),
        value.slice(envBStart, envBStart + lengthB)
      )

  private def bounds(memory: Long, iterations: Long, parallelism: Long): Either[StorageError, Kdf.Params] =
    if memory > Int.MaxValue || iterations > Int.MaxValue || parallelism > Int.MaxValue then Left(StorageError.UnlockFailed)
    else
      val params = Kdf.Params(memory.toInt, iterations.toInt, parallelism.toInt)
      if Kdf.valid(params) then Right(params) else Left(StorageError.UnlockFailed)

  private def headerBytes(params: Kdf.Params, salt: ByteVector): ByteVector =
    val out = new ByteArrayOutputStream(HeaderBase)
    out.write(Crypto.ascii(Magic).toArray)
    out.write(Version)
    out.write(KdfArgon2id)
    out.write(Kdf.u32(params.memoryKiB))
    out.write(Kdf.u32(params.iterations))
    out.write(Kdf.u32(params.parallelism))
    out.write(salt.toArray)
    ByteVector.view(out.toByteArray)

  private def recoveryPassphrase(phrase: Vector[String]): Array[Char] =
    RecoveryPhrase.normalize(phrase.mkString(" ")).toCharArray

  private def randomBytes(length: Int): ByteVector =
    val bytes = new Array[Byte](length)
    Random.nextBytes(bytes)
    ByteVector.view(bytes)

  private def randomNonce(): Nonce = StoreCrypto.randomNonceUnsafe()

  final private case class Parsed(
    params: Kdf.Params,
    salt: ByteVector,
    header: ByteVector,
    envelopeA: ByteVector,
    envelopeR: ByteVector,
    envelopeB: ByteVector
  )

  /** UTF-8 decode that fails closed instead of replacing malformed bytes. */
  private object CoreText:

    def decode(value: ByteVector): Either[StorageError, String] =
      val decoder = java.nio.charset.StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
      try Right(decoder.decode(java.nio.ByteBuffer.wrap(value.toArray)).toString)
      catch case _: java.nio.charset.CharacterCodingException => Left(StorageError.InvalidEnvelope)
