package yochat.core

import scodec.bits.ByteVector

final case class GroupEnvelope(groupId: ByteVector, kind: GroupKind, authorSeq: Long):

  override def toString: String = s"GroupEnvelope(kind=$kind, authorSeq=$authorSeq)"
