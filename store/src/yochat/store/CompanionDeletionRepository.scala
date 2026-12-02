package yochat.store

import cats.effect.IO
import org.typelevel.doobie.*
import org.typelevel.doobie.implicits.*
import scodec.bits.ByteVector

/** A2's pending deletion queue. A deletion request never touches `companion_messages.body` until the user confirms it on this device. */
private[store] object CompanionDeletionRepository:

  final case class Pending(conversationId: ByteVector, devicePub: ByteVector, seq: Long, receivedAt: Long)

  def record(runtime: StoreRuntime, conversationId: ByteVector, devicePub: ByteVector, seq: Long, now: Long): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"""INSERT INTO companion_deletions(conversation_id, device_pub, seq, received_at, state)
           |VALUES (${conversationId.toArray}, ${devicePub.toArray}, $seq, $now, 'pending')
           |ON CONFLICT(conversation_id, device_pub, seq) DO NOTHING
           |""".stripMargin.update.run.map(_ => ())
    }

  def listPending(runtime: StoreRuntime): IO[Either[StorageError, List[Pending]]] =
    runtime.run {
      sql"""SELECT conversation_id, device_pub, seq, received_at FROM companion_deletions
           |WHERE state = 'pending' ORDER BY received_at, seq
           |""".stripMargin
        .query[(Array[Byte], Array[Byte], Long, Long)]
        .to[List]
        .map(_.map { row =>
          Pending(ByteVector.view(row._1), ByteVector.view(row._2), row._3, row._4)
        })
    }

  def confirm(
    runtime: StoreRuntime,
    conversationId: ByteVector,
    devicePub: ByteVector,
    seq: Long
  ): IO[Either[StorageError, Boolean]] =
    settle(runtime, conversationId, devicePub, seq, "applied")

  def dismiss(
    runtime: StoreRuntime,
    conversationId: ByteVector,
    devicePub: ByteVector,
    seq: Long
  ): IO[Either[StorageError, Boolean]] =
    settle(runtime, conversationId, devicePub, seq, "dismissed")

  def confirmAll(runtime: StoreRuntime): IO[Either[StorageError, Int]] =
    runtime.run(sql"UPDATE companion_deletions SET state = 'applied' WHERE state = 'pending'".update.run)

  def dismissAll(runtime: StoreRuntime): IO[Either[StorageError, Int]] =
    runtime.run(sql"UPDATE companion_deletions SET state = 'dismissed' WHERE state = 'pending'".update.run)

  def isBlockedByTombstone(
    conversationId: ByteVector,
    devicePub: ByteVector,
    seq: Long
  ): ConnectionIO[Boolean] =
    sql"""SELECT count(*) FROM companion_deletions
         |WHERE conversation_id = ${conversationId.toArray} AND device_pub = ${devicePub.toArray} AND seq = $seq
         |""".stripMargin.query[Long].unique.map(_ > 0L)

  private def settle(
    runtime: StoreRuntime,
    conversationId: ByteVector,
    devicePub: ByteVector,
    seq: Long,
    state: String
  ): IO[Either[StorageError, Boolean]] =
    runtime.run {
      sql"""UPDATE companion_deletions SET state = $state
           |WHERE conversation_id = ${conversationId.toArray} AND device_pub = ${devicePub.toArray} AND seq = $seq
           |  AND state = 'pending'""".stripMargin.update.run.map(_ > 0)
    }
