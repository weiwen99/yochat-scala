package yochat.files

import java.nio.file.{Files, Path}

import munit.FunSuite
import scodec.bits.ByteVector

import yochat.core.{Crypto, Ed25519KeyPair, Ed25519Private, Ed25519Public, FileDescriptor, Merkle}

class FileUnitSpec extends FunSuite:

  private def tempDir(): Path = Files.createTempDirectory("yochat-files-unit-")

  private def deleteTree(root: Path): Unit =
    if Files.exists(root) then
      val stream = Files.walk(root)
      try stream.sorted(java.util.Comparator.reverseOrder[Path]()).forEach(path => Files.deleteIfExists(path))
      finally stream.close()

  private def edPair(): Ed25519KeyPair =
    val generated = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val privateRaw = generated.getPrivate.getEncoded.takeRight(32)
    val publicRaw  = generated.getPublic.getEncoded.takeRight(32)
    Ed25519KeyPair(
      Ed25519Private.from(ByteVector.view(privateRaw)).fold(error => throw new AssertionError(error), identity),
      Ed25519Public.from(ByteVector.view(publicRaw)).fold(error => throw new AssertionError(error), identity)
    )

  test("share paths reject traversal and escaping symlinks") {
    val root = tempDir()
    try
      val inside = root.resolve("inside.txt")
      Files.writeString(inside, "hello")
      val outsideDir = tempDir()
      val outside    = outsideDir.resolve("secret.txt")
      Files.writeString(outside, "secret")
      val link = root.resolve("escape")
      Files.createSymbolicLink(link, outside)
      try
        assertEquals(FilePaths.registerRoot(root.toString).map(_.getFileName.toString), Right(root.getFileName.toString))
        assert(FilePaths.resolve(root.toRealPath(), "../secret.txt").isLeft)
        assert(FilePaths.resolve(root.toRealPath(), "escape").isLeft)
        assertEquals(FilePaths.resolve(root.toRealPath(), "inside.txt").map(_.getFileName.toString), Right("inside.txt"))
        val listing = FilePaths.list(root.toRealPath(), "", None, 10).fold(error => throw new AssertionError(error), identity)
        assertEquals(listing.entries.map(_.name), Vector("inside.txt"))
        assertEquals(listing.skippedSymlinks, 1)
      finally deleteTree(outsideDir)
    finally deleteTree(root)
  }

  test("hashFile produces the same leaves and root as Merkle") {
    val directory = tempDir()
    try
      val path = directory.resolve("a.bin")
      val data = Array.tabulate[Byte](FileDescriptor.ChunkSize + 17)(index => (index % 251).toByte)
      Files.write(path, data)
      val (contentId, size, leaves, root) = FilePaths.hashFile(path).fold(error => throw new AssertionError(error), identity)
      assertEquals(size, data.length.toLong)
      assertEquals(leaves.size, 2)
      assertEquals(root, Merkle.root(leaves))
      assertEquals(contentId, Crypto.sha256(ByteVector.view(data)).bytes)
    finally deleteTree(directory)
  }

  test("control and chunk AEAD bind the transfer and index") {
    val key      = Crypto.sha256(ByteVector.view("key".getBytes)).bytes
    val transfer = ByteVector.fill(16)(9.toByte)
    val key32    = yochat.core.Key32.from(key).fold(error => throw new AssertionError(error), identity)
    val sealedValue = FileCrypto.sealControl(key32, transfer, 1L, ByteVector.view("payload".getBytes)).fold(error => throw new AssertionError(error), identity)
    assertEquals(
      FileCrypto.openControl(key32, transfer, 1L, sealedValue._1, sealedValue._2).fold(error => throw new AssertionError(error), identity),
      ByteVector.view("payload".getBytes)
    )
    assert(FileCrypto.openControl(key32, transfer, 2L, sealedValue._1, sealedValue._2).isLeft)
    val chunkRoot = ByteVector.fill(32)(3.toByte)
    val chunk     = FileCrypto.sealChunk(key32, transfer, 7, chunkRoot, ByteVector.view("chunk".getBytes)).fold(error => throw new AssertionError(error), identity)
    assertEquals(FileCrypto.openChunk(key32, transfer, 7, chunkRoot, chunk).fold(error => throw new AssertionError(error), identity), ByteVector.view("chunk".getBytes))
    assert(FileCrypto.openChunk(key32, transfer, 8, chunkRoot, chunk).isLeft)
  }

  test("mirror leases verify only for the signed payload and lifetime") {
    val sourceUser  = edPair()
    val sourceDevice = edPair()
    val requesterUser = edPair()
    val requesterDevice = edPair()
    val contentId   = ByteVector.fill(32)(2.toByte)
    val lease = Lease
      .create(contentId, requesterUser.publicKey, requesterDevice.publicKey, sourceUser.publicKey, sourceDevice.publicKey, sourceDevice.privateKey, 1_000L, 500L)
      .fold(error => throw new AssertionError(error), identity)
    assert(Lease.verify(lease, 600L))
    assert(!Lease.verify(lease, 1_001L))
    val parsed = Lease.parse(lease.hex).fold(error => throw new AssertionError(error), identity)
    assertEquals(parsed.contentId, contentId)
    assert(Lease.verify(parsed, 600L))
    assert(!Lease.verify(parsed.copy(requesterDevicePub = sourceDevice.publicKey), 600L))
    assert(Lease.create(contentId, requesterUser.publicKey, requesterDevice.publicKey, sourceUser.publicKey, sourceDevice.publicKey, sourceDevice.privateKey, 500_001L, 500L).isLeft)
  }

  test("chunk plaintext round-trips leaf, proof and bytes") {
    val leaf  = ByteVector.fill(32)(1.toByte)
    val proof = Vector(ByteVector.fill(32)(2.toByte), ByteVector.fill(32)(3.toByte))
    val bytes = ByteVector.fill(100)(4.toByte)
    val encoded = FileControl.encodeChunkPlaintext(leaf, proof, bytes)
    assertEquals(FileControl.decodeChunkPlaintext(encoded), Right((leaf, proof, bytes)))
  }
