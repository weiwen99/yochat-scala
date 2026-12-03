package yochat.core

import scodec.bits.ByteVector

final case class GroupOp(
  groupId: ByteVector,
  opId: ByteVector,
  kind: GroupOpKind,
  authorUser: Ed25519Public,
  authorDevice: Ed25519Public,
  lamport: Long,
  targetUser: Option[Ed25519Public],
  role: Option[GroupRole],
  name: Option[String],
  proof: Option[GroupAddProof],
  signature: Signature
):

  override def toString: String = s"GroupOp(kind=$kind, lamport=$lamport)"
