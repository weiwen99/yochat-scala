package yochat.server

import java.nio.file.Files

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import scodec.bits.ByteVector

import munit.FunSuite

import yochat.store.{
  CompanionMessageRecord,
  FileDirection,
  FileSendInsert,
  FileSendMeta,
  FileSendStatus,
  KeySource,
  MasterKeyProvider,
  MessageState,
  Store,
  StoreConfig
}

final class CompanionViewSpec extends FunSuite:

  test("companion view reads contacts, conversation and sealed projection without a peer session") {
    val directory = Files.createTempDirectory("yochat-companion-view-")
    val fixture   = ExecutorTestSupport.fixture()
    val user      = fixture.identity.user.publicKey
    try
      Store
        .openCompanion(
          StoreConfig.default(directory, KeySource.New(MasterKeyProvider.fixed(ExecutorTestSupport.master))),
          user
        )
        .use {
          case Left(error)  => IO.raiseError(new AssertionError(error.code))
          case Right(store) =>
            for
              _        <- store.insertContact(fixture.peerUser, ExecutorTestSupport.contactData(), 0L)
              _        <- store.createConversation(fixture.conversationId, fixture.peerUser, 0L)
              _        <- store.upsertCompanionMessage(
                            CompanionMessageRecord(
                              sourceId = 1L,
                              conversationId = fixture.conversationId,
                              authorPub = fixture.peerUser,
                              devicePub = fixture.peerDevice,
                              seq = 1L,
                              body = ByteVector.view("只读消息".getBytes("UTF-8")),
                              state = MessageState.Received,
                              createdAt = 1_000L,
                              syncSeq = 1L
                            )
                          )
              _        <- store.insertCompanionFileSend(
                            FileSendInsert(
                              ByteVector.fill(16)(7.toByte),
                              fixture.conversationId,
                              FileDirection.Inbound,
                              fixture.peerUser,
                              fixture.peerDevice,
                              FileSendStatus.Active,
                              99_999L,
                              0L,
                              1_000L,
                              FileSendMeta("只读文件.pdf", ByteVector.fill(32)(2.toByte), 512L, 262_144, 1, ByteVector.fill(32)(3.toByte), 0L, 512L, None, copy = false),
                              None
                            ),
                            1L
                          )
              snapshot <- CompanionView.load(store)
              stateJson <- snapshot match
                             case Left(error) => IO.raiseError(new AssertionError(error.code))
                             case Right(value) =>
                               CompanionView.stateJson(store, value, "127.0.0.1", 7654, online = true)
              messages <- CompanionView.messagesJson(store, fixture.conversationId, 10)
            yield
              val state = stateJson.fold(code => fail(code), identity)
              assertEquals(ujson.read(state).obj("unlocked").bool, true)
              assertEquals(ujson.read(state).obj("contacts").arr.size, 1)
              assertEquals(ujson.read(state).obj("conversations").arr.size, 1)
              assertEquals(ujson.read(state).obj("sessions").arr.size, 0)
              val body = messages.fold(error => fail(error.code), identity)
              assertEquals(ujson.read(body).arr.size, 1)
              assertEquals(ujson.read(body)(0).obj("body").str, "只读消息")
              assertEquals(ujson.read(body)(0).obj("file").obj("displayName").str, "只读文件.pdf")
              assertEquals(ujson.read(body)(0).obj("file").obj("readOnly").bool, true)
        }
        .unsafeRunSync()
    finally ExecutorTestSupport.deleteTree(directory)
  }
