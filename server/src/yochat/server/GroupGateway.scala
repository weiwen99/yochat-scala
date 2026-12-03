package yochat.server

import cats.effect.IO
import scodec.bits.ByteVector

import yochat.core.{Ed25519Public, GroupEnvelope}

/** The runtime capabilities group chat needs: send one encrypted body over a 1:1 conversation, resolve a member's conversation by device, and
  * keep the in-memory block sets in sync. Production wires [[AppRuntime]]; tests use a fake.
  */
trait GroupGateway:

  def send(conversationId: ByteVector, body: ByteVector, envelope: GroupEnvelope): IO[Long]

  /** Conversations with one peer user, keyed by the peer device each conversation was opened with. */
  def conversationsFor(userPub: Ed25519Public): IO[Vector[(Ed25519Public, ByteVector)]]

  def setBlock(groupId: ByteVector, userPub: Ed25519Public, blocked: Boolean): IO[Unit]

  def setGlobalGroupBlock(userPub: Ed25519Public, blocked: Boolean): IO[Unit]

  /** Outbound message ids for one group that still have retries or timers attached. */
  def outgoingForGroup(groupId: ByteVector): IO[Vector[Long]]

  def cancelOutgoing(messageId: Long): IO[Unit]
