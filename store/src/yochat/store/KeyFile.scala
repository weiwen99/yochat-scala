package yochat.store

import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.security.SecureRandom

import cats.effect.IO
import scodec.bits.ByteVector

import yochat.core.{Crypto, Key32, Nonce}

/** `keystore.bin`: Argon2id-wrapped master secret. The header is authenticated but contains no plaintext secret. */
object KeyFile:

  final case class Params(memoryKiB: Int, iterations: Int, parallelism: Int)

  val DefaultParams: Params = Params(memoryKiB = 65_536, iterations = 3, parallelism = 1)

  private val Magic        = Crypto.ascii("YCKS")
  private val Version      = 1
  private val KdfArgon2id  = 1
  private val SaltLength   = 16
  private val HeaderLength = 34
  private val FileLength   = 94
  private val AadDomain    = "yochat-store/keystore/v1"
  private val Random       = new SecureRandom()

  final private case class Parsed(
    params: Params,
    salt: ByteVector,
    nonce: Nonce,
    ciphertext: ByteVector,
    aad: ByteVector
  )

  def isPresent(path: Path): Boolean = SecureFiles.exists(path)

  def create(path: Path, passphrase: Array[Char]): IO[Either[StorageError, MasterKey]] =
    MasterKey.random.flatMap(master => createWith(path, passphrase, master))

  /** Wrap an existing master (used by recovery restore, which must not mint a second instance root). */
  def createWith(path: Path, passphrase: Array[Char], master: MasterKey): IO[Either[StorageError, MasterKey]] =
    if isPresent(path) then IO.pure(Left(StorageError.WriteConflict))
    else
      IO.delay {
        val salt   = randomBytes(SaltLength)
        val nonce  = StoreCrypto.randomNonceUnsafe()
        val params = DefaultParams
        val header = headerBytes(params, salt)
        val aad    = StoreCrypto.aad(AadDomain, header)
        val key    = derive(passphrase, params, salt)
        key.flatMap { kek =>
          Crypto.aeadSeal(kek, nonce, aad, master.bytes).left.map(_ => StorageError.StorageFailure).map { ciphertext =>
            val file = header ++ nonce.bytes ++ ciphertext
            (file, master)
          }
        }
      }.flatMap {
        case Left(error)  => IO.pure(Left(error))
        case Right(value) =>
          SecureFiles.writePrivate(path, value._1.toArray).attempt.map {
            case Right(_) => Right(value._2)
            case Left(_)  => Left(StorageError.StorageFailure)
          }
      }

  def unlock(path: Path, passphrase: Array[Char]): IO[Either[StorageError, MasterKey]] =
    SecureFiles.read(path).attempt.flatMap {
      case Left(_)      => IO.pure(Left(StorageError.UnlockFailed))
      case Right(bytes) =>
        IO.delay {
          for
            parsed <- parse(bytes)
            key    <- derive(passphrase, parsed.params, parsed.salt)
            plain  <- Crypto.aeadOpen(key, parsed.nonce, parsed.aad, parsed.ciphertext).left.map(_ => StorageError.UnlockFailed)
            master <- MasterKey.from(plain)
          yield master
        }.attempt
          .map {
            case Right(value) => value
            case Left(_)      => Left(StorageError.UnlockFailed)
          }
    }

  private def parse(bytes: Array[Byte]): Either[StorageError, Parsed] =
    val value = ByteVector.view(bytes)
    if value.size != FileLength.toLong then Left(StorageError.UnlockFailed)
    else if !value.take(4).equals(Magic) then Left(StorageError.UnlockFailed)
    else if value(4).toInt != Version || value(5).toInt != KdfArgon2id then Left(StorageError.UnlockFailed)
    else
      for
        memory      <- u32(value, 6)
        iterations  <- u32(value, 10)
        parallelism <- u32(value, 14)
        _           <- checkBounds(memory, iterations, parallelism)
        params      <- validate(Params(memory.toInt, iterations.toInt, parallelism.toInt))
        salt         = value.slice(18, 34)
        nonce       <- Nonce.from(value.slice(34, 46)).left.map(_ => StorageError.UnlockFailed)
        header       = value.take(HeaderLength)
        aad          = StoreCrypto.aad(AadDomain, header)
      yield Parsed(params, salt, nonce, value.drop(46), aad)

  private def checkBounds(memory: Long, iterations: Long, parallelism: Long): Either[StorageError, Unit] =
    val valid = memory <= Int.MaxValue.toLong && iterations <= Int.MaxValue.toLong && parallelism <= Int.MaxValue.toLong
    if valid then Right(()) else Left(StorageError.UnlockFailed)

  private def validate(params: Params): Either[StorageError, Params] =
    if Kdf.valid(Kdf.Params(params.memoryKiB, params.iterations, params.parallelism)) then Right(params)
    else Left(StorageError.UnlockFailed)

  private def derive(passphrase: Array[Char], params: Params, salt: ByteVector): Either[StorageError, Key32] =
    Kdf.derive(passphrase, Kdf.Params(params.memoryKiB, params.iterations, params.parallelism), salt)

  private def headerBytes(params: Params, salt: ByteVector): ByteVector =
    val out = new ByteArrayOutputStream(HeaderLength)
    out.write(Magic.toArray)
    out.write(Version)
    out.write(KdfArgon2id)
    out.write(u32(params.memoryKiB))
    out.write(u32(params.iterations))
    out.write(u32(params.parallelism))
    out.write(salt.toArray)
    ByteVector.view(out.toByteArray)

  private def randomBytes(length: Int): ByteVector =
    val bytes = new Array[Byte](length)
    Random.nextBytes(bytes)
    ByteVector.view(bytes)

  private def u32(value: Long): Array[Byte] = Kdf.u32(value)

  private def u32(value: ByteVector, offset: Int): Either[StorageError, Long] =
    Kdf.u32(value, offset).left.map(_ => StorageError.UnlockFailed)
