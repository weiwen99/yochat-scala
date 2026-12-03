package yochat.core

import scodec.bits.ByteVector

final case class GroupState(
  id: ByteVector,
  name: String,
  owner: Ed25519Public,
  members: Map[Ed25519Public, GroupRole],
  dissolved: Boolean
):

  override def toString: String =
    s"GroupState(id=${id.toHex.take(8)}, members=${members.size}, dissolved=$dissolved)"
