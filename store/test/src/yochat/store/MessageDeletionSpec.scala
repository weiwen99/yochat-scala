package yochat.store

import cats.effect.IO
import munit.FunSuite
import scodec.bits.ByteVector

class MessageDeletionSpec extends FunSuite:

  private val conversation = StoreTestSupport.conversationId()

  private def seed(store: Store, session: yochat.core.RatchetState, text: String, seq: Long, state: MessageState): IO[MessageRecord] =
    for
      _      <- store.insertContact(session.peerUserPub, StoreTestSupport.contact(), 0L)
      _      <- store.createConversation(conversation, session.peerUserPub, 0L)
      _      <- store.insertSession(session, 0L)
      result <- store.appendOutbound(
                  session,
                  seq,
                  0L,
                  conversation,
                  session.peerUserPub,
                  session.peerDevicePub,
                  seq,
                  StoreTestSupport.body(text),
                  StoreTestSupport.wire(session, seq),
                  state
                )
    yield result match
      case Right(value) => value.message
      case Left(error)  => throw new AssertionError(error.code)

  test("deleting a sent message wipes the body, keeps the identifier, and reports the undelivered boundary") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-delete-")
    val session   = StoreTestSupport.state(safetyVerified = false)
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          message <- seed(store, session, "Alpha secret", 1L, MessageState.Sent)
          outcome <- store.deleteMessage(conversation, message.id, propagate = true, expectedLockGeneration = 0L)
          recent  <- store.listRecentMessages(conversation, 10)
          search  <- store.searchMessages("Alpha", 10)
        yield
          val deleted = StoreTestSupport.right(outcome).getOrElse(throw new AssertionError("missing"))
          assertEquals(deleted.deleted, 1)
          assertEquals(deleted.undelivered, Vector(message.id))
          val record = StoreTestSupport.right(recent).head
          assertEquals(record.state, MessageState.Deleted)
          assertEquals(record.body, ByteVector.empty)
          assertEquals(StoreTestSupport.right(search).hits, Nil)
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("deleting the same message twice is idempotent") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-delete-sync-")
    val session   = StoreTestSupport.state(safetyVerified = false)
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          first  <- seed(store, session, "one", 1L, MessageState.Received)
          _      <- seed(store, session, "two", 2L, MessageState.Received)
          firstDelete  <- store.deleteMessage(conversation, first.id, propagate = true, expectedLockGeneration = 0L)
          secondDelete <- store.deleteMessage(conversation, first.id, propagate = true, expectedLockGeneration = 0L)
        yield
          assertEquals(StoreTestSupport.right(firstDelete).map(_.deleted), Some(1))
          assertEquals(StoreTestSupport.right(secondDelete), None)
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("deleting a quoted message overwrites the local excerpt") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-delete-quote-")
    val session   = StoreTestSupport.state(safetyVerified = false)
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          original <- seed(store, session, "original text", 1L, MessageState.Received)
          reply    <- seed(store, session, "reply", 2L, MessageState.Received)
          _        <- store.upsertQuote(
                        reply.id,
                        conversation,
                        original.authorPub.bytes,
                        original.devicePub.bytes,
                        original.seq,
                        "original text",
                        1L
                      )
          before   <- store.loadQuotes(Vector(reply.id))
          _        <- store.deleteMessage(conversation, original.id, propagate = true, expectedLockGeneration = 0L)
          after    <- store.loadQuotes(Vector(reply.id))
        yield
          assertEquals(StoreTestSupport.right(before).get(reply.id).map(_.excerpt), Some("original text"))
          assertEquals(StoreTestSupport.right(after).get(reply.id).map(_.excerpt), Some(""))
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("preview reports the count and time range of a conversation-level delete") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-delete-preview-")
    val session   = StoreTestSupport.state(safetyVerified = false)
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          _       <- seed(store, session, "one", 1L, MessageState.Received)
          _       <- seed(store, session, "two", 2L, MessageState.Received)
          preview <- store.previewMessageDeletion(conversation, None, None)
        yield
          val value = StoreTestSupport.right(preview)
          assertEquals(value.count, 2)
          assert(value.firstAt.isDefined && value.lastAt.isDefined)
      }
    finally StoreTestSupport.deleteTree(directory)
  }
