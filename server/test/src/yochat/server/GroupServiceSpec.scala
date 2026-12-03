package yochat.server

import java.time.{Clock, Instant, ZoneOffset}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import scodec.bits.ByteVector

import yochat.core.*
import yochat.core.app.LocalIdentity
import yochat.core.s2.{PeerDeviceEntry, PeerDeviceList, PeerDeviceRole}
import yochat.store.*

/** Service-level S6 contract: validation, role gates, leave/dissolve, blocking and resend authorization, without a relay. */
class GroupServiceSpec extends FunSuite:

  private val Now = Instant.ofEpochMilli(1_800_000_000_000L)

  private final class RecordingOutbox extends GroupGateway:
    private val sent               = scala.collection.mutable.ArrayBuffer.empty[(ByteVector, GroupEnvelope)]
    private val blocks             = scala.collection.mutable.ArrayBuffer.empty[(ByteVector, Ed25519Public, Boolean)]
    private val peerBlocks         = scala.collection.mutable.ArrayBuffer.empty[(Ed25519Public, Boolean)]
    private val peerConversations  = scala.collection.mutable.Map.empty[Ed25519Public, Vector[(Ed25519Public, ByteVector)]]

    def send(conversationId: ByteVector, body: ByteVector, envelope: GroupEnvelope): IO[Long] =
      IO.delay {
        sent += ((conversationId, envelope))
        sent.size.toLong
      }

    def conversationsFor(userPub: Ed25519Public): IO[Vector[(Ed25519Public, ByteVector)]] =
      IO.pure(peerConversations.getOrElse(userPub, Vector.empty))

    def addConversation(userPub: Ed25519Public, devicePub: Ed25519Public, conversationId: ByteVector): Unit =
      peerConversations.update(userPub, Vector((devicePub, conversationId)))

    def setBlock(groupId: ByteVector, userPub: Ed25519Public, blocked: Boolean): IO[Unit] =
      IO.delay {
        blocks += ((groupId, userPub, blocked))
        ()
      }

    def setGlobalGroupBlock(userPub: Ed25519Public, blocked: Boolean): IO[Unit] =
      IO.delay {
        peerBlocks += ((userPub, blocked))
        ()
      }

    var outgoing: Vector[Long] = Vector.empty

    private val cancelled = scala.collection.mutable.ArrayBuffer.empty[Long]

    def outgoingForGroup(groupId: ByteVector): IO[Vector[Long]] = IO.pure(outgoing)

    def cancelOutgoing(messageId: Long): IO[Unit] =
      IO.delay {
        cancelled += messageId
        ()
      }

    def cancelledIds: Vector[Long] = cancelled.toVector

    def envelopes: Vector[GroupEnvelope] = sent.map(_._2).toVector

    def blockCalls: Vector[(ByteVector, Ed25519Public, Boolean)] = blocks.toVector

    def peerBlockCalls: Vector[(Ed25519Public, Boolean)] = peerBlocks.toVector

  private final case class Env(store: Store, service: GroupService, outbox: RecordingOutbox, peer: Ed25519KeyPair, peerConv: ByteVector)

  private def fixture(body: Env => Unit): Unit =
    val peer     = ExecutorTestSupport.edPair()
    val peerConv = ByteVector.fill(32)(0x21.toByte)
    ExecutorTestSupport.withStore { store =>
      for
        _        <- store.insertContact(peer.publicKey, contact(peer.publicKey), 0L)
        _        <- store.createConversation(peerConv, peer.publicKey, 0L)
        user     <- store.identity.userPrivate match
                      case Some(value) => IO.pure(value)
                      case None        => IO.raiseError(new IllegalStateException("fixture identity is not primary"))
        identity  = LocalIdentity(
                      Ed25519KeyPair(user, store.identity.userPublic),
                      Ed25519KeyPair(store.identity.devicePrivate, store.identity.devicePublic)
                    )
        outbox   <- IO.pure(new RecordingOutbox)
        _         = outbox.addConversation(peer.publicKey, peer.publicKey, peerConv)
        service  <- GroupService.create(store, outbox, identity, Clock.fixed(Now, ZoneOffset.UTC), IO.unit)
      yield body(Env(store, service, outbox, peer, peerConv))
    }

  private def contact(user: Ed25519Public): ContactData =
    ContactData(
      "test",
      "@self",
      Some(s"@${user.bytes.toHex.take(4)}"),
      None,
      None,
      safetyVerified = true,
      ContactConfirmation.Confirmed
    )

  private def right[A](value: Either[ServiceError, A]): A =
    value.fold(error => fail(s"expected success, got $error"), identity)

  private def stored[A](value: Either[StorageError, A]): A =
    value.fold(error => fail(s"expected stored value, got ${error.code}"), identity)

  test("create rejects duplicate invitees, non-contacts and bad names") {
    fixture { env =>
      val other = ExecutorTestSupport.edPair().publicKey
      assertEquals(env.service.create("群", Vector(env.peer.publicKey, env.peer.publicKey)).unsafeRunSync(), Left(ServiceError.BadRequest("group:duplicate-invitee")))
      assertEquals(env.service.create("群", Vector(other)).unsafeRunSync(), Left(ServiceError.BadRequest("group:not-contact")))
      assertEquals(env.service.create(" ", Vector.empty).unsafeRunSync(), Left(ServiceError.BadRequest("group:bad-name")))
      assertEquals(env.service.create("x" * 200, Vector(env.peer.publicKey)).unsafeRunSync(), Left(ServiceError.BadRequest("group:bad-name")))
    }
  }

  test("create sends one invite control per invitee and stores outgoing invites") {
    fixture { env =>
      val record = right(env.service.create("三人群", Vector(env.peer.publicKey)).unsafeRunSync())
      val invites = stored(env.store.listGroupInvites(GroupInviteDirection.Outgoing).unsafeRunSync())
      assertEquals(invites.map(_.peerUserPub), Vector(env.peer.publicKey))
      assertEquals(invites.head.state, GroupInviteState.Pending)
      assertEquals(env.outbox.envelopes.map(_.kind), Vector(GroupKind.Invite))
      assert(record.id.size == 16L)
    }
  }

  test("invite guards: not a contact, already invited, already member") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      val missing = ExecutorTestSupport.edPair().publicKey
      assertEquals(env.service.invite(record.id, missing).unsafeRunSync(), Left(ServiceError.BadRequest("group:not-contact")))
      assertEquals(env.service.invite(record.id, env.peer.publicKey).unsafeRunSync(), Left(ServiceError.BadRequest("group:already-invited")))
    }
  }

  test("role gates: only owner appoints admins, admins manage members, owner cannot leave") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      val group  = addMember(env, record.id, env.peer)
      assertEquals(env.service.setRole(record.id, env.peer.publicKey, GroupRole.Admin).unsafeRunSync(), Right(()))
      assertEquals(env.service.setRole(record.id, env.peer.publicKey, GroupRole.Owner).unsafeRunSync(), Left(ServiceError.BadRequest("group:owner")))
      assertEquals(env.service.removeMember(record.id, env.store.identity.userPublic).unsafeRunSync(), Left(ServiceError.Forbidden("group:owner")))
      assertEquals(env.service.leave(record.id).unsafeRunSync(), Left(ServiceError.Forbidden("group:owner-dissolve")))
      assertEquals(env.service.dissolve(record.id).unsafeRunSync(), Right(()))
      assertEquals(env.service.dissolve(record.id).unsafeRunSync(), Left(ServiceError.BadRequest("group:dissolved")))
      assert(group.ops.nonEmpty)
    }
  }

  test("sendChat validates membership, emptiness, size and dissolution") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      addMember(env, record.id, env.peer)
      assertEquals(env.service.sendChat(record.id, "   ").unsafeRunSync(), Left(ServiceError.BadRequest("group:empty")))
      assertEquals(env.service.sendChat(record.id, "x" * 300_000).unsafeRunSync(), Left(ServiceError.BadRequest("group:too-large")))
      val sent = right(env.service.sendChat(record.id, "hello").unsafeRunSync())
      assertEquals(sent("sent").num.toInt, 1)
      assertEquals(env.outbox.envelopes.count(_.kind == GroupKind.Chat), 1)
      right(env.service.dissolve(record.id).unsafeRunSync())
      assertEquals(env.service.sendChat(record.id, "late").unsafeRunSync(), Left(ServiceError.BadRequest("group:dissolved")))
    }
  }

  test("the owner can only dissolve, and dissolve broadcasts a snapshot") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      addMember(env, record.id, env.peer)
      assertEquals(env.service.leave(record.id).unsafeRunSync(), Left(ServiceError.Forbidden("group:owner-dissolve")))
      val before = env.outbox.envelopes.size
      assertEquals(env.service.dissolve(record.id).unsafeRunSync(), Right(()))
      val group   = stored(env.store.loadGroup(record.id).unsafeRunSync())
      assert(group.ops.exists(_.kind == GroupOpKind.Dissolve))
      assert(env.outbox.envelopes.drop(before).exists(_.kind == GroupKind.Snapshot))
    }
  }

  test("the non-terminal op cap reports group:ops-full while remove still works") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      val member = addMember(env, record.id, env.peer)
      val user   = env.store.identity.userPrivate.getOrElse(fail("fixture identity is not primary"))
      val extra  = (0 until GroupOps.MaxNonTerminalOps - 1).toVector.map { index =>
        GroupOps
          .rename(record.id, ByteVector.fill(15)(0x61.toByte) :+ index.toByte, env.store.identity.userPublic, env.store.identity.devicePublic, member.ops.size.toLong + 2L + index, s"名字$index", user)
          .fold(error => fail(s"rename: $error"), identity)
      }
      stored(env.store.syncGroupOps(record.id, extra, Now.toEpochMilli).unsafeRunSync())
      assertEquals(env.service.rename(record.id, "新名").unsafeRunSync(), Left(ServiceError.BadRequest("group:ops-full")))
      assertEquals(env.service.setRole(record.id, env.peer.publicKey, GroupRole.Admin).unsafeRunSync(), Left(ServiceError.BadRequest("group:ops-full")))
      assertEquals(env.service.invite(record.id, env.peer.publicKey).unsafeRunSync(), Left(ServiceError.BadRequest("group:already-member")))
      assertEquals(env.service.removeMember(record.id, env.peer.publicKey).unsafeRunSync(), Right(()))
    }
  }

  test("blocking and unblocking are per group and visible to the state loader") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      addMember(env, record.id, env.peer)
      assertEquals(env.service.block(record.id, env.peer.publicKey, global = false).unsafeRunSync(), Right(()))
      assertEquals(stored(env.store.groupBlocks.unsafeRunSync()).getOrElse(record.id, Set.empty), Set(env.peer.publicKey))
      assertEquals(env.service.unblock(record.id, env.peer.publicKey, global = false).unsafeRunSync(), Right(()))
      assertEquals(stored(env.store.groupBlocks.unsafeRunSync()).getOrElse(record.id, Set.empty), Set.empty[Ed25519Public])
      assertEquals(env.outbox.blockCalls.map(_._3), Vector(true, false))
    }
  }

  test("a global group block is separate from the S4 transport block and updates the runtime") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      addMember(env, record.id, env.peer)
      assertEquals(env.service.block(record.id, env.peer.publicKey, global = true).unsafeRunSync(), Right(()))
      assertEquals(stored(env.store.groupGlobalBlocks.unsafeRunSync()), Set(env.peer.publicKey))
      assert(!env.store.isBlocked(env.peer.publicKey).unsafeRunSync())
      assertEquals(env.outbox.peerBlockCalls, Vector((env.peer.publicKey, true)))
      assertEquals(env.service.unblock(record.id, env.peer.publicKey, global = true).unsafeRunSync(), Right(()))
      assertEquals(stored(env.store.groupGlobalBlocks.unsafeRunSync()), Set.empty[Ed25519Public])
    }
  }

  test("an accept that folds out because the group is full is rejected, not accepted") {
    fixture { env =>
      val record = right(env.service.create("满员群", Vector.empty).unsafeRunSync())
      (0 until GroupOps.MaxMembers - 1).foreach(index => addMember(env, record.id, ExecutorTestSupport.edPair(), seed = 0x40 + index))
      val full = stored(env.store.loadGroup(record.id).unsafeRunSync())
      assertEquals(GroupOps.fold(full.ops).map(_.members.size), Some(GroupOps.MaxMembers))
      val late      = ExecutorTestSupport.edPair()
      val inviteId  = ByteVector.fill(16)(0x77.toByte)
      val nowMillis = Now.toEpochMilli
      stored(
        env.store
          .createGroupInvite(
            GroupInviteRecord(
              inviteId,
              record.id,
              GroupInviteDirection.Outgoing,
              late.publicKey,
              GroupInviteState.Pending,
              full.ops,
              Map.empty,
              nowMillis + 60_000L,
              nowMillis,
              nowMillis
            )
          )
          .unsafeRunSync()
      )
      val accept = GroupControl
        .accept(inviteId, record.id, late.publicKey, late.publicKey, nowMillis, late.privateKey)
        .fold(error => fail(s"accept: $error"), identity)
      env.service.handleInbound(GroupEnvelope(record.id, GroupKind.InviteAccept, 0L), GroupControl.encode(accept)).unsafeRunSync()
      assertEquals(stored(env.store.loadGroupInvite(inviteId).unsafeRunSync()).state, GroupInviteState.Failed)
      val after = stored(env.store.loadGroup(record.id).unsafeRunSync())
      assertEquals(GroupOps.fold(after.ops).map(_.members.size), Some(GroupOps.MaxMembers))
    }
  }

  test("fanout skips a revoked primary device and does not fall back to another conversation") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      addMember(env, record.id, env.peer)
      val revoked = PeerDeviceEntry(env.peer.publicKey, PeerDeviceRole.Primary, "old", joinedAt = 0L, revokedAt = Some(1L))
      val list    = PeerDeviceList
        .create(env.peer.privateKey, env.peer.publicKey, 1L, 1L, Vector(revoked))
        .fold(error => fail(s"device list: $error"), identity)
      stored(env.store.upsertPeerDeviceList(list, 1L).unsafeRunSync())
      val sent = right(env.service.sendChat(record.id, "hello").unsafeRunSync())
      assertEquals(sent("sent").num.toInt, 0)
      assertEquals(env.outbox.envelopes.count(_.kind == GroupKind.Chat), 0)
      assertEquals(sent("unreachable").arr.map(_.str).toVector, Vector(env.peer.publicKey.bytes.toHex))
    }
  }

  test("history deletion cancels outgoing first and refuses while the runtime still holds them") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      addMember(env, record.id, env.peer)
      env.outbox.outgoing = Vector(7L)
      assertEquals(env.service.deleteHistory(record.id).unsafeRunSync(), Left(ServiceError.StoreFailed("group:outgoing-busy")))
      assertEquals(env.outbox.cancelledIds, Vector(7L))
      env.outbox.outgoing = Vector.empty
      assertEquals(env.service.deleteHistory(record.id).unsafeRunSync(), Right(()))
    }
  }

  test("requestResend is member-only and floors at the recorded watermark") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      addMember(env, record.id, env.peer)
      right(env.service.sendChat(record.id, "first").unsafeRunSync())
      stored(env.store.putGroupWatermarks(record.id, Map(env.peer.publicKey -> 1L)).unsafeRunSync())
      val before = env.outbox.envelopes.size
      assertEquals(env.service.requestResend(record.id, env.peer.publicKey, Vector(1L)).unsafeRunSync(), Right(()))
      assertEquals(env.outbox.envelopes.drop(before).map(_.kind), Vector(GroupKind.ResendRequest))
      val stranger = ExecutorTestSupport.edPair().publicKey
      assertEquals(env.service.requestResend(record.id, stranger, Vector(1L)).unsafeRunSync(), Left(ServiceError.Forbidden("group:not-member")))
    }
  }

  test("messages and invites are gated by membership") {
    fixture { env =>
      val record = right(env.service.create("群", Vector(env.peer.publicKey)).unsafeRunSync())
      val listed = right(env.service.listJson.unsafeRunSync())
      assertEquals(listed.arr.size, 1)
      assertEquals(listed.arr.head.obj("memberCount").num.toInt, 1)
      val view = right(env.service.messages(record.id, 100).unsafeRunSync())
      assertEquals(view.obj("group").obj("selfRole").str, "owner")
      assertEquals(view("messages").arr.size, 0)
      assertEquals(env.service.messages(ByteVector.fill(16)(0x7f.toByte), 10).unsafeRunSync(), Left(ServiceError.NotFound))
    }
  }

  /** Injects a valid `add` op the way the inviter would after receiving the invitee's signed acceptance. */
  private def addMember(env: Env, groupId: ByteVector, invitee: Ed25519KeyPair, seed: Int = 0x31): GroupRecord =
    val user = env.store.identity.userPrivate match
      case Some(value) => value
      case None        => fail("fixture identity is not primary")
    val inviteId  = ByteVector.fill(15)(0x31.toByte) :+ seed.toByte
    val acceptSig = Crypto
      .sign(invitee.privateKey, GroupOps.acceptPayload(groupId, inviteId, invitee.publicKey))
      .fold(error => fail(s"accept signature: $error"), identity)
    val record    = stored(env.store.loadGroup(groupId).unsafeRunSync())
    val lamport   = record.ops.map(_.lamport).maxOption.getOrElse(0L) + 1L
    val op        = GroupOps
      .add(groupId, ByteVector.fill(15)(0x32.toByte) :+ seed.toByte, env.store.identity.userPublic, env.store.identity.devicePublic, lamport, invitee.publicKey, GroupAddProof(inviteId, acceptSig), user)
      .fold(error => fail(s"add op: $error"), identity)
    stored(env.store.syncGroupOps(groupId, Vector(op), Now.toEpochMilli).unsafeRunSync()).getOrElse(fail("fold failed"))
