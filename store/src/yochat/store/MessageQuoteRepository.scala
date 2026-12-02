package yochat.store

import cats.data.NonEmptyList
import cats.effect.IO
import org.typelevel.doobie.*
import org.typelevel.doobie.free.connection as FC
import org.typelevel.doobie.implicits.*
import scodec.bits.ByteVector

/** Local copy of a quoted excerpt. It is deliberately separate from `messages.body`: deleting the quoted message must be able to overwrite
  * every local copy of its text, and an excerpt inside an already-sealed wire cannot be rewritten.
  */
private[store] object MessageQuoteRepository:

  def upsert(
    runtime: StoreRuntime,
    replyMessageId: Long,
    quotedConversationId: ByteVector,
    quotedAuthorPub: ByteVector,
    quotedDevicePub: ByteVector,
    quotedSeq: Long,
    excerpt: String,
    createdAt: Long
  ): IO[Either[StorageError, Unit]] =
    if replyMessageId <= 0L || quotedAuthorPub.size != 32L || quotedDevicePub.size != 32L || quotedSeq <= 0L then
      IO.pure(Left(StorageError.InvalidArgument("quote")))
    else
      runtime.run {
        for
          nonce      <- FC.delay(StoreCrypto.randomNonceUnsafe())
          sealedBody <- fromEither(
                          StoreCrypto.seal(
                            runtime.keys.quoteKey,
                            nonce,
                            aad(replyMessageId, quotedConversationId, quotedAuthorPub, quotedDevicePub, quotedSeq),
                            ByteVector.view(excerpt.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                          )
                        )
          changed    <-
            sql"""INSERT INTO message_quotes(
                 |reply_message_id, quoted_conversation_id, quoted_author_pub, quoted_device_pub, quoted_seq, sealed_excerpt, created_at
                 |) VALUES ($replyMessageId, ${quotedConversationId.toArray}, ${quotedAuthorPub.toArray}, ${quotedDevicePub.toArray}, $quotedSeq, $sealedBody, $createdAt)
                 |ON CONFLICT(reply_message_id) DO UPDATE SET sealed_excerpt = excluded.sealed_excerpt
                 |""".stripMargin.update.run
          _          <- Sql.changed(changed)
        yield ()
      }

  def load(runtime: StoreRuntime, replyMessageId: Long): IO[Either[StorageError, Option[MessageQuoteRecord]]] =
    loadMany(runtime, Vector(replyMessageId)).map(_.map(_.get(replyMessageId)))

  def loadMany(
    runtime: StoreRuntime,
    replyMessageIds: Vector[Long]
  ): IO[Either[StorageError, Map[Long, MessageQuoteRecord]]] =
    if replyMessageIds.isEmpty then IO.pure(Right(Map.empty))
    else
      runtime.run {
        val in = Fragments.in(fr"reply_message_id", NonEmptyList.fromListUnsafe(replyMessageIds.toList))
        sql"""SELECT reply_message_id, quoted_conversation_id, quoted_author_pub, quoted_device_pub, quoted_seq, sealed_excerpt
             |FROM message_quotes WHERE $in
             |""".stripMargin
          .query[(Long, Array[Byte], Array[Byte], Array[Byte], Long, Array[Byte])]
          .to[List]
          .flatMap(rows =>
            rows.foldLeft(FC.pure[Map[Long, MessageQuoteRecord]](Map.empty)) { (acc, row) =>
              acc.flatMap { current =>
                open(runtime, row._1, ByteVector.view(row._2), ByteVector.view(row._3), ByteVector.view(row._4), row._5, row._6)
                  .map(record => current.updated(row._1, record))
              }
            }
          )
      }

  /** Overwrite every local excerpt that points at the deleted message. The row stays so the reply can render "原文已删除". */
  def clearTarget(
    runtime: StoreRuntime,
    quotedConversationId: ByteVector,
    quotedDevicePub: ByteVector,
    quotedSeq: Long
  ): IO[Either[StorageError, Int]] =
    runtime.run(clearTargetProgram(runtime, quotedConversationId, quotedDevicePub, quotedSeq))

  def clearTargetProgram(
    runtime: StoreRuntime,
    quotedConversationId: ByteVector,
    quotedDevicePub: ByteVector,
    quotedSeq: Long
  ): ConnectionIO[Int] =
    sql"""SELECT reply_message_id, quoted_author_pub FROM message_quotes
           |WHERE quoted_conversation_id = ${quotedConversationId.toArray}
           |  AND quoted_device_pub = ${quotedDevicePub.toArray} AND quoted_seq = $quotedSeq
           |""".stripMargin
      .query[(Long, Array[Byte])]
      .to[List]
      .flatMap(rows =>
        rows.foldLeft(FC.pure(0)) { (acc, row) =>
          acc.flatMap { total =>
            val id     = row._1
            val author = ByteVector.view(row._2)
            for
              nonce      <- FC.delay(StoreCrypto.randomNonceUnsafe())
              sealedBody <- fromEither(
                              StoreCrypto.seal(
                                runtime.keys.quoteKey,
                                nonce,
                                aad(id, quotedConversationId, author, quotedDevicePub, quotedSeq),
                                ByteVector.empty
                              )
                            )
              changed    <- sql"UPDATE message_quotes SET sealed_excerpt = $sealedBody WHERE reply_message_id = $id".update.run
            yield total + changed
          }
        }
      )

  private def open(
    runtime: StoreRuntime,
    replyMessageId: Long,
    quotedConversationId: ByteVector,
    quotedAuthorPub: ByteVector,
    quotedDevicePub: ByteVector,
    quotedSeq: Long,
    sealedBody: Array[Byte]
  ): ConnectionIO[MessageQuoteRecord] =
    for
      plain   <- fromEither(
                   StoreCrypto.open(
                     runtime.keys.quoteKey,
                     aad(replyMessageId, quotedConversationId, quotedAuthorPub, quotedDevicePub, quotedSeq),
                     sealedBody
                   )
                 )
      excerpt <- FC.delay(new String(plain.toArray, java.nio.charset.StandardCharsets.UTF_8))
    yield MessageQuoteRecord(replyMessageId, quotedConversationId, quotedAuthorPub, quotedDevicePub, quotedSeq, excerpt)

  private def fromEither[A](value: Either[StorageError, A]): ConnectionIO[A] =
    value match
      case Right(result) => FC.pure(result)
      case Left(error)   => FC.raiseError(new StoreAbort(error))

  private def aad(
    replyMessageId: Long,
    quotedConversationId: ByteVector,
    quotedAuthorPub: ByteVector,
    quotedDevicePub: ByteVector,
    quotedSeq: Long
  ): ByteVector =
    StoreCrypto.aad(
      "yochat-store/message-quote/v2",
      StoreCrypto.u64(replyMessageId),
      quotedConversationId,
      quotedAuthorPub,
      quotedDevicePub,
      StoreCrypto.u64(quotedSeq)
    )
