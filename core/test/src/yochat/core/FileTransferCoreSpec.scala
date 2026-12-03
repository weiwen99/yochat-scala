package yochat.core

import scodec.bits.ByteVector

class FileTransferCoreSpec extends munit.FunSuite:

  private def bytes(value: Int, size: Int = 1_024): ByteVector = ByteVector.fill(size)(value.toByte)

  test("merkle proofs verify for every leaf and reject a tampered leaf") {
    for count <- Vector(0, 1, 2, 3, 5, 8, 33) do
      val leaves = Vector.tabulate(count)(index => Merkle.leafHash(bytes(index)))
      val root   = Merkle.root(leaves)
      for index <- 0 until count do
        val proof = Merkle.proof(leaves, index)
        assert(Merkle.verify(leaves(index), index, count, proof, root), s"count=$count index=$index")
        assert(!Merkle.verify(Merkle.leafHash(bytes(index + 100)), index, count, proof, root), s"tampered count=$count index=$index")
  }

  test("empty merkle root is SHA-256(empty)") {
    assertEquals(Merkle.root(Vector.empty), Crypto.sha256(ByteVector.empty).bytes)
  }

  test("display names keep only safe characters and bounded UTF-8") {
    assertEquals(DisplayName.sanitize("../etc/passwd"), "etcpasswd")
    assertEquals(DisplayName.sanitize("报告.2026.pdf"), "报告.2026.pdf")
    assertEquals(DisplayName.sanitize("CON"), "_CON")
    assertEquals(DisplayName.sanitize("..."), "file")
    assert(DisplayName.sanitize("汉" * 100).getBytes("UTF-8").length <= DisplayName.MaxBytes)
    assert(DisplayName.validate("a/b").isLeft)
    assert(DisplayName.validate("..").isLeft)
    assert(DisplayName.validate("ok.txt").isRight)
  }

  test("DataPayload v4 round-trips a file descriptor with quote and order") {
    val descriptor = FileDescriptor(
      ByteVector.fill(16)(1.toByte),
      ByteVector.fill(32)(2.toByte),
      600_000L,
      FileDescriptor.ChunkSize,
      3,
      ByteVector.fill(32)(3.toByte),
      1_800_000L,
      Ed25519Public.from(ByteVector.fill(32)(4.toByte)).fold(error => throw new AssertionError(error), identity),
      copy = true,
      "report.pdf"
    )
    val quote = QuoteRef(
      Ed25519Public.from(ByteVector.fill(32)(5.toByte)).fold(error => throw new AssertionError(error), identity),
      Ed25519Public.from(ByteVector.fill(32)(6.toByte)).fold(error => throw new AssertionError(error), identity),
      9L,
      "引用"
    )
    val payload = DataPayload(None, ByteVector.view("说明".getBytes("UTF-8")), None, Some(quote), Some(descriptor))
    val encoded = DataPayload.encode(payload).fold(error => throw new AssertionError(error), identity)
    val decoded = DataPayload.decode(encoded).fold(error => throw new AssertionError(error), identity)
    assertEquals(decoded.file, Some(descriptor))
    assertEquals(decoded.quote, Some(quote))
    assertEquals(decoded.body, payload.body)
    assertEquals(decoded.binding, None)
  }

  test("DataPayload v4 round-trips a first frame with binding and no quote") {
    val descriptor = FileDescriptor(
      ByteVector.fill(16)(1.toByte),
      ByteVector.fill(32)(2.toByte),
      1_048_909L,
      262_144,
      5,
      ByteVector.fill(32)(3.toByte),
      1_800_000L,
      Ed25519Public.from(ByteVector.fill(32)(4.toByte)).fold(error => throw new AssertionError(error), identity),
      copy = false,
      "report.bin"
    )
    val binding = DataBinding("@A", "@B", "1" * 39)
    assert(FileDescriptor.encode(descriptor).isRight, s"descriptor encode: ${FileDescriptor.encode(descriptor)}")
    assert(Text.normalize("@A", "sender").isRight, s"text @A: ${Text.normalize("@A", "sender")}")
    assert(Text.normalize(binding.safetyDigits, "digits").isRight, "text digits")
    assert(DataPayload.encode(DataPayload(Some(binding), ByteVector.view("x".getBytes("UTF-8")))).isRight, s"binding encode: ${DataPayload.encode(DataPayload(Some(binding), ByteVector.view("x".getBytes("UTF-8"))))}")
    val payload = DataPayload(Some(binding), ByteVector.view("报告".getBytes("UTF-8")), None, None, Some(descriptor))
    val encoded = DataPayload.encode(payload).fold(error => throw new AssertionError(error), identity)
    val decoded = DataPayload.decode(encoded).fold(error => throw new AssertionError(error), identity)
    assertEquals(decoded.file, Some(descriptor))
    assertEquals(decoded.binding, Some(binding))
    assertEquals(decoded.quote, None)
  }

  test("DataPayload rejects a v4 frame without a file flag") {
    val encoded = ByteVector(4.toByte, 0.toByte) ++ Crypto.text("x")
    assert(DataPayload.decode(encoded).isLeft)
  }

  test("file descriptor validation rejects bad chunk counts and names") {
    val base = FileDescriptor(
      ByteVector.fill(16)(1.toByte),
      ByteVector.fill(32)(2.toByte),
      1L,
      FileDescriptor.ChunkSize,
      1,
      ByteVector.fill(32)(3.toByte),
      1L,
      Ed25519Public.from(ByteVector.fill(32)(4.toByte)).fold(error => throw new AssertionError(error), identity),
      copy = false,
      "ok.txt"
    )
    assert(FileDescriptor.validate(base).isRight)
    assert(FileDescriptor.validate(base.copy(chunkCount = 2)).isLeft)
    assert(FileDescriptor.validate(base.copy(displayName = "../x")).isLeft)
  }
