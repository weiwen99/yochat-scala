package yochat.store

import java.nio.file.Files

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import scodec.bits.ByteVector

final class RecoverySpec extends FunSuite:

  private val zeroEntropy = ByteVector.fill(32)(0.toByte)

  test("BIP-39 24-word vector round-trips and the checksum is enforced") {
    val words = StoreTestSupport.right(RecoveryPhrase.encode(zeroEntropy))
    assertEquals(words.size, 24)
    assertEquals(words.dropRight(1).toSet, Set("abandon"))
    assertEquals(words.last, "art")
    assertEquals(StoreTestSupport.right(RecoveryPhrase.decode(words.mkString(" "))), zeroEntropy)
    val broken = (words.dropRight(1) :+ "zoo").mkString(" ")
    assert(StoreTestSupport.left(RecoveryPhrase.decode(broken)) == StorageError.InvalidArgument("recovery_checksum"))
    assert(StoreTestSupport.left(RecoveryPhrase.decode("abandon abandon")) == StorageError.InvalidArgument("recovery_phrase"))
  }

  test("recovery file unlocks the same master, reveals the phrase, and carries the user key") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-recovery-file-")
    try
      val words        = RecoveryPhrase.generate.unsafeRunSync()
      val master       = MasterKey.random.unsafeRunSync()
      val identity     = IdentityFile.generate.unsafeRunSync()
      val identityKey  = StoreTestSupport.key32()
      val path         = directory.resolve("recovery.bin")
      val userPrivate  = identity.userPrivate.getOrElse(throw new AssertionError("user key"))
      StoreTestSupport.right(
        RecoveryFile.create(path, words, master, userPrivate, identity.userPublic, identityKey).unsafeRunSync()
      )
      assertEquals(StoreTestSupport.right(RecoveryFile.unlockWithPhrase(path, words).unsafeRunSync()).bytes, master.bytes)
      assertEquals(StoreTestSupport.right(RecoveryFile.revealPhrase(path, identityKey).unsafeRunSync()), words)
      val restored = StoreTestSupport.right(RecoveryFile.restoreKeys(path, words).unsafeRunSync())
      assertEquals(restored._1.bytes, userPrivate.bytes)
      assertEquals(restored._2, identity.userPublic)
      val wrong = words.updated(0, if words.head == "abandon" then "ability" else "abandon")
      assertEquals(StoreTestSupport.left(RecoveryFile.unlockWithPhrase(path, wrong).unsafeRunSync()), StorageError.UnlockFailed)
      assertEquals(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path)), "rw-------")
    finally StoreTestSupport.deleteTree(directory)
  }

  test("recovery header parameters outside the accepted range fail before Argon2") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-recovery-bounds-")
    try
      val words       = RecoveryPhrase.generate.unsafeRunSync()
      val master      = MasterKey.random.unsafeRunSync()
      val identity    = IdentityFile.generate.unsafeRunSync()
      val path        = directory.resolve("recovery.bin")
      StoreTestSupport.right(
        RecoveryFile
          .create(path, words, master, identity.userPrivate.get, identity.userPublic, StoreTestSupport.key32())
          .unsafeRunSync()
      )
      val tampered = Files.readAllBytes(path)
      java.util.Arrays.fill(tampered, 6, 10, 0xff.toByte)
      Files.write(path, tampered)
      assertEquals(StoreTestSupport.left(RecoveryFile.unlockWithPhrase(path, words).unsafeRunSync()), StorageError.UnlockFailed)
    finally StoreTestSupport.deleteTree(directory)
  }

  test("store opens with a recovery phrase, and restore mints a new device key and a new master") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-recovery-store-")
    val restored  = StoreTestSupport.temporaryDirectory("yochat-recovery-restored-")
    try
      val (words, userPublic, devicePublic) = StoreTestSupport.withKeyFileStore(directory) { store =>
        for
          generated <- RecoveryPhrase.generate
          _         <- store.createRecoveryFile(generated)
          _         <- store.markRecoveryAck
        yield (generated, store.identity.userPublic, store.identity.devicePublic)
      }
      val reopened = Store
        .open(
          StoreConfig.default(
            directory,
            KeySource.RecoveryPhrase(RecoveryPhrase.normalize(words.mkString(" ")).toCharArray)
          )
        )
        .use {
          case Left(error)  => IO.raiseError(new AssertionError(error.code))
          case Right(store) => IO.pure(store.identity.userPublic)
        }
        .unsafeRunSync()
      assertEquals(reopened, userPublic)

      Files.copy(StorePaths.under(directory).recoveryFile, StorePaths.under(restored).recoveryFile)
      val restoredIdentity = Store
        .restore(
          StoreConfig.default(restored, KeySource.KeyFile("new passphrase ok".toCharArray)),
          words,
          "new passphrase ok".toCharArray,
          None
        )
        .use {
          case Left(error)  => IO.raiseError(new AssertionError(error.code))
          case Right(store) => IO.pure(store.identity)
        }
        .unsafeRunSync()
      assertEquals(restoredIdentity.userPublic, userPublic)
      assertNotEquals(restoredIdentity.devicePublic, devicePublic)
      assert(RecoveryFile.isPresent(StorePaths.under(restored).recoveryFile))
    finally
      StoreTestSupport.deleteTree(directory)
      StoreTestSupport.deleteTree(restored)
  }

  test("reset moves artifacts aside instead of deleting them") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-recovery-reset-")
    try
      StoreTestSupport.withKeyFileStore(directory) { store =>
        for
          words <- RecoveryPhrase.generate
          _     <- store.createRecoveryFile(words)
        yield ()
      }
      val target = StoreTestSupport.right(Store.resetInstance(directory, 42L).unsafeRunSync())
      assert(Files.exists(target.resolve("data.db")))
      assert(Files.exists(target.resolve("identity.bin")))
      assert(Files.exists(target.resolve("keystore.bin")))
      assert(Files.exists(target.resolve("recovery.bin")))
      assert(!Files.exists(StorePaths.under(directory).database))
    finally StoreTestSupport.deleteTree(directory)
  }
