package yochat.core

import scodec.bits.ByteVector

/** The target user's acceptance of an invite. `acceptSignature` is over `GroupOps.acceptPayload`. */
final case class GroupAddProof(inviteId: ByteVector, acceptSignature: Signature)
