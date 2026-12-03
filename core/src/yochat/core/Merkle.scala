package yochat.core

// Bottom-up tree construction uses bounded mutable buffers.
// scalafix:off DisableSyntax.var
// scalafix:off DisableSyntax.while

import scodec.bits.ByteVector

/** Binary Merkle tree over file chunk hashes (ADR-0017). Leaves are `SHA-256(chunk)`. Parents are `SHA-256(left || right)`; an odd node at any
  * level is promoted unchanged, never duplicated. The empty tree root is `SHA-256(empty)`.
  *
  * Proof order is determined only by the leaf index and the level size: from the leaf level up, an even index with a right sibling consumes a
  * right sibling, an odd index consumes a left sibling, and a trailing odd node consumes nothing.
  */
object Merkle:

  def leafHash(chunk: ByteVector): ByteVector = Crypto.sha256(chunk).bytes

  def root(leaves: Vector[ByteVector]): ByteVector =
    if leaves.isEmpty then Crypto.sha256(ByteVector.empty).bytes
    else reduce(leaves)

  def proof(leaves: Vector[ByteVector], index: Int): Vector[ByteVector] =
    if leaves.isEmpty || index < 0 || index >= leaves.size then Vector.empty
    else
      var level  = leaves
      var idx    = index
      val result = Vector.newBuilder[ByteVector]
      while level.size > 1 do
        if idx % 2 == 0 && idx + 1 < level.size then result += level(idx + 1)
        else if idx % 2 == 1 then result += level(idx - 1)
        level = parents(level)
        idx = idx / 2
      result.result()

  def verify(leaf: ByteVector, index: Int, leafCount: Int, proof: Vector[ByteVector], expectedRoot: ByteVector): Boolean =
    if leafCount <= 0 || index < 0 || index >= leafCount then false
    else
      var hash  = leaf
      var idx   = index
      var count = leafCount
      var used  = 0
      var valid = true
      while valid && count > 1 do
        if idx % 2 == 0 && idx + 1 < count then
          if used >= proof.size then valid = false
          else
            hash = Crypto.sha256(hash, proof(used)).bytes
            used += 1
        else if idx % 2 == 1 then
          if used >= proof.size then valid = false
          else
            hash = Crypto.sha256(proof(used), hash).bytes
            used += 1
        idx = idx / 2
        count = (count + 1) / 2
      valid && used == proof.size && Crypto.constantTimeEqual(hash, expectedRoot)

  private def reduce(level: Vector[ByteVector]): ByteVector =
    var current = level
    while current.size > 1 do current = parents(current)
    current.head

  private def parents(level: Vector[ByteVector]): Vector[ByteVector] =
    val builder = Vector.newBuilder[ByteVector]
    var index   = 0
    while index < level.size do
      if index + 1 < level.size then builder += Crypto.sha256(level(index), level(index + 1)).bytes
      else builder += level(index)
      index += 2
    builder.result()
