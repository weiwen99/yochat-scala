package yochat.store

import java.security.KeyPairGenerator

import munit.FunSuite
import scodec.bits.ByteVector

import yochat.core.*

class GroupStoreSpec extends FunSuite:

  private val A = Ed25519Public.from(ByteVector.fill(32)(1.toByte)).fold(error => throw new AssertionError(error), identity)
  private val B = Ed25519Public.from(ByteVector.fill(32)(2.toByte)).fold(error => throw new AssertionError(error), identity)
  private val groupId = ByteVector.fill(16)(3.toByte)

  private def createOp(name: String): GroupOp =
    val generated = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val publicKey = Ed25519Public
      .from(ByteVector.view(generated.getPublic.getEncoded).drop(12))
      .fold(error => throw new AssertionError(error), identity)
    val privateKey = Ed25519Private
      .from(ByteVector.view(generated.getPrivate.getEncoded).drop(16))
      .fold(error => throw new AssertionError(error), identity)
    GroupOps
      .create(groupId, ByteVector.fill(16)(5.toByte), publicKey, publicKey, 1L, name, privateKey)
      .fold(error => throw new AssertionError(error), identity)

  test("groups, ops, invites, blocks, clocks and watermarks round-trip") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-groups-")
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          created <- store.createGroup(GroupRecord(groupId, "群名", A, Vector.empty, 0L, false, 10L, 10L))
          op       = createOp("群名")
          appended <- store.syncGroupOps(groupId, Vector(op), 11L)
          loaded   <- store.loadGroup(groupId)
          listed   <- store.listGroups
          seq1     <- store.groupNextAuthorSeq(groupId, A)
          seq2     <- store.groupNextAuthorSeq(groupId, A)
          marks    <- store.putGroupWatermarks(groupId, Map(A -> 7L))
          readMark <- store.groupWatermarks(groupId)
          blocked  <- store.blockGroupPeer(groupId, B, 12L)
          blocks   <- store.groupBlocks
          unblock  <- store.unblockGroupPeer(groupId, B)
          blocks2  <- store.groupBlocks
          invite    = GroupInviteRecord(
                        ByteVector.fill(16)(6.toByte), groupId, GroupInviteDirection.Outgoing, B, GroupInviteState.Pending,
                        Vector(op), Map(A -> 7L), 99_999L, 13L, 13L
                      )
          inv       <- store.createGroupInvite(invite)
          loadedInv <- store.loadGroupInvite(invite.inviteId)
          updated   <- store.updateGroupInviteState(invite.inviteId, GroupInviteState.Accepted, 14L)
          outgoing  <- store.listGroupInvites(GroupInviteDirection.Outgoing)
          inserted  <- store.groupMessageMeta(77L)
        yield
          assert(created.isRight)
          assert(StoreTestSupport.right(appended).exists(_.ops.exists(_.kind == GroupOpKind.Create)))
          assertEquals(StoreTestSupport.right(loaded).name, "群名")
          assertEquals(StoreTestSupport.right(loaded).ops.map(_.kind), Vector(GroupOpKind.Create))
          assertEquals(StoreTestSupport.right(listed).size, 1)
          assertEquals(StoreTestSupport.right(seq1), 1L)
          assertEquals(StoreTestSupport.right(seq2), 2L)
          assert(marks.isRight)
          assertEquals(StoreTestSupport.right(readMark).get(A), Some(7L))
          assert(blocked.isRight)
          assertEquals(StoreTestSupport.right(blocks).getOrElse(groupId, Set.empty), Set(B))
          assert(unblock.isRight)
          assertEquals(StoreTestSupport.right(blocks2).getOrElse(groupId, Set.empty), Set.empty)
          assert(inv.isRight)
          assertEquals(StoreTestSupport.right(loadedInv).state, GroupInviteState.Pending)
          assertEquals(StoreTestSupport.right(loadedInv).ops.size, 1)
          assert(StoreTestSupport.right(updated))
          assertEquals(StoreTestSupport.right(outgoing).head.state, GroupInviteState.Accepted)
          assertEquals(StoreTestSupport.right(inserted), None)
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("group-tagged messages never appear in one-to-one listings, search or deletion") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-group-isolation-")
    try
      StoreTestSupport.withStore(directory) { store =>
        val session     = StoreTestSupport.state(safetyVerified = false)
        val conversation = StoreTestSupport.conversationId(9)
        val insert      = GroupMessageInsert(groupId, GroupKind.Chat, 1L, GroupMessageDirection.Outbound)
        for
          _        <- store.insertContact(session.peerUserPub, StoreTestSupport.contact(), 0L)
          _        <- store.createConversation(conversation, session.peerUserPub, 0L)
          created  <- store.insertSession(session, 0L)
          appended <- store.appendOutbound(
                        session,
                        StoreTestSupport.right(created).version,
                        0L,
                        conversation,
                        session.peerUserPub,
                        session.peerDevicePub,
                        1L,
                        StoreTestSupport.body("group-only-text"),
                        StoreTestSupport.wire(session, 1L),
                        MessageState.Sent,
                        0,
                        None,
                        None,
                        Some(insert)
                      )
          recent   <- store.listRecentMessages(conversation, 10)
          listed   <- store.listMessages(conversation, session.peerUserPub, 10)
          found    <- store.searchMessages("group-only-text", 10)
          listedG  <- store.listGroupMessages(groupId, 10)
          deleted  <- store.deleteMessageRange(conversation, None, None, propagate = false, 0L)
          recent2  <- store.listRecentMessages(conversation, 10)
          inbound1 <- store.appendInbound(
                        session,
                        StoreTestSupport.right(appended).session.version,
                        0L,
                        conversation,
                        session.peerUserPub,
                        session.peerDevicePub,
                        2L,
                        StoreTestSupport.body("inbound-group"),
                        StoreTestSupport.wire(session, 2L),
                        None,
                        None,
                        Some(insert.copy(authorSeq = 2L, direction = GroupMessageDirection.Inbound))
                      )
          inbound2 <- store.appendInbound(
                        session,
                        StoreTestSupport.right(inbound1).session.version,
                        0L,
                        conversation,
                        session.peerUserPub,
                        session.peerDevicePub,
                        3L,
                        StoreTestSupport.body("inbound-group"),
                        StoreTestSupport.wire(session, 3L),
                        None,
                        None,
                        Some(insert.copy(authorSeq = 2L, direction = GroupMessageDirection.Inbound))
                      )
          inbound3 <- store.listGroupMessages(groupId, 10)
        yield
          appended.left.foreach(error => fail(s"append failed: ${error.code}"))
          assertEquals(StoreTestSupport.right(recent), Nil)
          assertEquals(StoreTestSupport.right(listed), Nil)
          assertEquals(StoreTestSupport.right(found).hits, Nil)
          assertEquals(StoreTestSupport.right(listedG).map(_.meta.authorSeq), Vector(1L))
          assertEquals(StoreTestSupport.right(deleted).deleted, 0)
          assertEquals(StoreTestSupport.right(recent2), Nil)
          assert(inbound1.isRight)
          assert(inbound2.isRight)
          assertEquals(StoreTestSupport.right(inbound1).message.id, StoreTestSupport.right(inbound2).message.id)
          assertEquals(StoreTestSupport.right(inbound3).map(_.meta.authorSeq).sorted, Vector(1L, 2L))
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("join baselines keep the earliest observation and author clocks report the last used sequence") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-group-baselines-")
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          _      <- store.createGroup(GroupRecord(groupId, "群", A, Vector.empty, 0L, false, 10L, 10L))
          empty  <- store.groupMaxAuthorSeq(groupId, A)
          seq1   <- store.groupNextAuthorSeq(groupId, A)
          seq2   <- store.groupNextAuthorSeq(groupId, A)
          max    <- store.groupMaxAuthorSeq(groupId, A)
          first  <- store.putGroupJoinBaselines(groupId, Map(B -> 1L))
          second <- store.putGroupJoinBaselines(groupId, Map(B -> 9L, A -> 4L))
          read   <- store.groupJoinBaselines(groupId)
        yield
          assertEquals(StoreTestSupport.right(empty), 0L)
          assertEquals(StoreTestSupport.right(seq1), 1L)
          assertEquals(StoreTestSupport.right(seq2), 2L)
          assertEquals(StoreTestSupport.right(max), 2L)
          assert(first.isRight)
          assert(second.isRight)
          assertEquals(StoreTestSupport.right(read), Map(B -> 1L, A -> 4L))
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("re-syncing the same op set is idempotent") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-group-resync-")
    try
      StoreTestSupport.withStore(directory) { store =>
        val owner = StoreTestSupport.edPair()
        val op    = GroupOps
          .create(groupId, ByteVector.fill(16)(5.toByte), owner.publicKey, owner.publicKey, 1L, "群名", owner.privateKey)
          .fold(error => throw new AssertionError(error), identity)
        for
          _     <- store.createGroup(GroupRecord(groupId, "群名", owner.publicKey, Vector.empty, 0L, false, 10L, 10L))
          first <- store.syncGroupOps(groupId, Vector(op), 11L)
          again <- store.syncGroupOps(groupId, Vector(op), 12L)
          ops   <- store.loadGroup(groupId)
        yield
          assertEquals(StoreTestSupport.right(first).map(_.ops.size), Some(1))
          assertEquals(StoreTestSupport.right(again).map(_.ops.size), Some(1))
          assertEquals(StoreTestSupport.right(ops).ops.size, 1)
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("inbound group message claims deduplicate the logical author sequence") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-group-claims-")
    try
      StoreTestSupport.withStore(directory) { store =>
        val insert = GroupMessageInsert(groupId, GroupKind.Chat, 1L, GroupMessageDirection.Inbound)
        store.groupMessageMeta(100L).flatMap { _ =>
          store.claimGroupInbound(insert, 100L, 20L, A, B).flatMap { first =>
            store.claimGroupInbound(insert, 101L, 21L, A, B).map { second =>
              assertEquals(StoreTestSupport.right(first), None)
              assertEquals(StoreTestSupport.right(second), Some(100L))
            }
          }
        }
      }
    finally StoreTestSupport.deleteTree(directory)
  }
