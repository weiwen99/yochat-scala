package yochat.core

import scala.util.Random

import munit.FunSuite
import scodec.bits.ByteVector

class GroupOpsSpec extends FunSuite:

  private val A = TestKeys.ed25519()
  private val B = TestKeys.ed25519()
  private val C = TestKeys.ed25519()
  private val D = TestKeys.ed25519()

  private def groupId(seed: Int): ByteVector = ByteVector.fill(16)(seed.toByte)
  private def opId(seed: Int): ByteVector    = ByteVector.fill(16)(seed.toByte)

  private def reservedOp(id: Int): ByteVector = ByteVector.fill(15)(0x55.toByte) :+ id.toByte

  private def create(group: ByteVector, owner: Ed25519KeyPair, lamport: Long = 1L, name: String = "group"): GroupOp =
    GroupOps
      .create(group, opId(1), owner.publicKey, owner.publicKey, lamport, name, owner.privateKey)
      .fold(error => fail(s"create: $error"), identity)

  private def add(group: ByteVector, inviter: Ed25519KeyPair, target: Ed25519KeyPair, lamport: Long, seed: Int): GroupOp =
    val inviteId  = ByteVector.fill(16)(seed.toByte)
    val acceptSig = Crypto
      .sign(target.privateKey, GroupOps.acceptPayload(group, inviteId, target.publicKey))
      .fold(error => fail(s"accept: $error"), identity)
    GroupOps
      .add(
        group,
        opId(seed),
        inviter.publicKey,
        inviter.publicKey,
        lamport,
        target.publicKey,
        GroupAddProof(inviteId, acceptSig),
        inviter.privateKey
      )
      .fold(error => fail(s"add: $error"), identity)

  private def remove(group: ByteVector, actor: Ed25519KeyPair, target: Ed25519KeyPair, lamport: Long, seed: Int): GroupOp =
    GroupOps
      .remove(group, opId(seed), actor.publicKey, actor.publicKey, lamport, target.publicKey, actor.privateKey)
      .fold(error => fail(s"remove: $error"), identity)

  private def setRole(group: ByteVector, actor: Ed25519KeyPair, target: Ed25519KeyPair, role: GroupRole, lamport: Long, seed: Int): GroupOp =
    GroupOps
      .setRole(group, opId(seed), actor.publicKey, actor.publicKey, lamport, target.publicKey, role, actor.privateKey)
      .fold(error => fail(s"set-role: $error"), identity)

  private def rename(group: ByteVector, actor: Ed25519KeyPair, name: String, lamport: Long, seed: Int): GroupOp =
    GroupOps
      .rename(group, opId(seed), actor.publicKey, actor.publicKey, lamport, name, actor.privateKey)
      .fold(error => fail(s"rename: $error"), identity)

  test("create, add with proof, roles and removal follow ADR-0018") {
    val group = groupId(1)
    val ops = Vector(
      create(group, A),
      add(group, A, B, 2L, 2),
      add(group, A, C, 3L, 3),
      setRole(group, A, B, GroupRole.Admin, 4L, 4),
      remove(group, B, C, 5L, 5),
      remove(group, B, A, 6L, 6)
    )
    val state = GroupOps.fold(ops).getOrElse(fail("expected state"))
    assertEquals(state.owner, A.publicKey)
    assertEquals(state.members.get(B.publicKey), Some(GroupRole.Admin))
    assertEquals(state.members.get(C.publicKey), None)
    assertEquals(state.members.get(A.publicKey), Some(GroupRole.Owner))
  }

  test("add without a valid acceptance proof is ignored") {
    val group = groupId(2)
    val badProof = GroupAddProof(ByteVector.fill(16)(9), Signature.zero)
    val unsigned = GroupOps
      .add(group, opId(2), A.publicKey, A.publicKey, 2L, B.publicKey, badProof, A.privateKey)
      .fold(error => fail(s"add: $error"), identity)
    val state = GroupOps.fold(Vector(create(group, A), unsigned)).getOrElse(fail("expected state"))
    assertEquals(state.members.keySet, Set(A.publicKey))
  }

  test("only the owner can appoint admins; admins can remove plain members but not the owner") {
    val group = groupId(3)
    val base = Vector(create(group, A), add(group, A, B, 2L, 2), add(group, A, C, 3L, 3))
    val bAdmin = setRole(group, A, B, GroupRole.Admin, 4L, 4)
    val state = GroupOps.fold(base :+ bAdmin).getOrElse(fail("expected state"))
    assertEquals(state.members.get(B.publicKey), Some(GroupRole.Admin))
    assert(GroupOps.fold(base).exists(_.members.get(B.publicKey) == Some(GroupRole.Member)))
    val cTriesAdmin = setRole(group, C, C, GroupRole.Admin, 4L, 5)
    assertEquals(GroupOps.fold(base :+ cTriesAdmin).map(_.members.get(C.publicKey)), Some(Some(GroupRole.Member)))
  }

  test("the 256-op cap still allows leave, remove and dissolve") {
    val group = groupId(4)
    val members = Vector(create(group, A), add(group, A, B, 2L, 2))
    val renames = (0 until GroupOps.MaxNonTerminalOps).toVector.map(index => rename(group, A, s"n$index", 3L + index, 10 + index))
    val capped = members ++ renames
    val ignoredRename = rename(group, A, "after-cap", 10_000L, 9_999)
    val state = GroupOps.fold(capped :+ ignoredRename).getOrElse(fail("expected state"))
    assertNotEquals(state.name, "after-cap")
    val leave = GroupOps
      .leave(group, reservedOp(1), B.publicKey, B.publicKey, 10_001L, B.privateKey)
      .fold(error => fail(s"leave: $error"), identity)
    val afterLeave = GroupOps.fold(capped :+ ignoredRename :+ leave).getOrElse(fail("expected state"))
    assertEquals(afterLeave.members.get(B.publicKey), None)
    val dissolve = GroupOps
      .dissolve(group, reservedOp(2), A.publicKey, A.publicKey, 10_002L, A.privateKey)
      .fold(error => fail(s"dissolve: $error"), identity)
    assert(GroupOps.fold(capped :+ dissolve).exists(_.dissolved))
  }

  test("any merge order of the same ops converges to the same member set") {
    val group = groupId(5)
    val ops = Vector(
      create(group, A),
      add(group, A, B, 2L, 2),
      add(group, A, C, 3L, 3),
      setRole(group, A, B, GroupRole.Admin, 4L, 4),
      remove(group, B, C, 5L, 5),
      add(group, C, D, 6L, 6)
    )
    val reference = GroupOps.fold(ops).map(state => (state.members.keySet, state.members))
    assertEquals(reference.isDefined, true)
    (0 until 50).foreach { _ =>
      val shuffled = Random.shuffle(ops)
      assertEquals(GroupOps.fold(shuffled).map(state => (state.members.keySet, state.members)), reference)
    }
  }

  test("duplicated ops are folded once, so replayed snapshots are idempotent") {
    val group = groupId(8)
    val ops   = Vector(create(group, A), add(group, A, B, 2L, 2), rename(group, A, "renamed", 3L, 3))
    val once  = GroupOps.fold(ops)
    val twice = GroupOps.fold(ops ++ ops)
    assertEquals(twice.map(_.members), once.map(_.members))
    assertEquals(twice.map(_.name), once.map(_.name))
  }

  test("v5 group payload round-trips and rejects invalid group fields") {
    val group = GroupEnvelope(groupId(6), GroupKind.Chat, 3L)
    val binding = DataBinding("@a", "@b", "123456789012345678901234567890123456789")
    val payload = DataPayload(Some(binding), ByteVector.view("hi".getBytes("UTF-8")), group = Some(group))
    val encoded = DataPayload.encode(payload).fold(error => fail(s"encode: $error"), identity)
    assertEquals(encoded(0), 5.toByte)
    val decoded = DataPayload.decode(encoded).fold(error => fail(s"decode: $error"), identity)
    assertEquals(decoded.group, Some(group))
    assertEquals(decoded.binding, Some(binding))
    assert(DataPayload.decode(encoded.update(0, 4.toByte)).isLeft)
    val badSeq = DataPayload(None, ByteVector.empty, group = Some(group.copy(authorSeq = 0L)))
    assert(DataPayload.encode(badSeq).isLeft)
    val badId = DataPayload(None, ByteVector.empty, group = Some(group.copy(groupId = ByteVector.fill(15)(0))))
    assert(DataPayload.encode(badId).isLeft)
    val controlSeq = DataPayload(None, ByteVector.empty, group = Some(GroupEnvelope(groupId(6), GroupKind.Snapshot, 1L)))
    assert(DataPayload.encode(controlSeq).isLeft)
  }

  test("control payload without binding round-trips at a later seq") {
    val control = GroupEnvelope(groupId(9), GroupKind.Invite, 0L)
    val payload = DataPayload(None, ByteVector.view("ctl".getBytes("UTF-8")), group = Some(control))
    val encoded = DataPayload.encode(payload).fold(error => fail(s"encode: $error"), identity)
    assertEquals(DataPayload.decode(encoded).map(_.group), Right(Some(control)))
    assertEquals(DataPayload.decode(encoded).map(_.binding), Right(None))
  }

  test("group controls round-trip with signatures") {
    val group = groupId(7)
    val ops   = Vector(create(group, A))
    val invite = GroupControl
      .invite(ByteVector.fill(16)(1), group, A.publicKey, A.publicKey, 1000L, ops, Map(A.publicKey -> 5L), A.privateKey)
      .fold(error => fail(s"invite: $error"), identity)
    assertEquals(GroupControl.decode(GroupKind.Invite, GroupControl.encode(invite)), Right(invite))
    val accept = GroupControl
      .accept(ByteVector.fill(16)(1), group, B.publicKey, B.publicKey, 900L, B.privateKey)
      .fold(error => fail(s"accept: $error"), identity)
    assertEquals(GroupControl.decode(GroupKind.InviteAccept, GroupControl.encode(accept)), Right(accept))
    val snapshot = GroupControl
      .snapshot(group, A.publicKey, A.publicKey, ops, Map(A.publicKey -> 5L), A.privateKey)
      .fold(error => fail(s"snapshot: $error"), identity)
    assertEquals(GroupControl.decode(GroupKind.Snapshot, GroupControl.encode(snapshot)), Right(snapshot))
    val resend = GroupControl
      .resend(group, B.publicKey, B.publicKey, A.publicKey, Vector(3L, 4L), B.privateKey)
      .fold(error => fail(s"resend: $error"), identity)
    assertEquals(GroupControl.decode(GroupKind.ResendRequest, GroupControl.encode(resend)), Right(resend))
    val tampered = GroupControl.encode(invite).update(20, 0.toByte)
    assert(GroupControl.decode(GroupKind.Invite, tampered).isLeft)
  }

  test("fold ignores and reports ops that belong to another group") {
    val first  = groupId(11)
    val second = groupId(12)
    val foreign = add(second, A, B, 2L, 21)
    val (state, ignored) = GroupOps.foldTracked(Vector(create(first, A), foreign))
    assertEquals(state.map(_.id), Some(first))
    assertEquals(state.flatMap(_.members.get(B.publicKey)), None)
    assert(ignored.contains(foreign.opId))
  }

  test("foldTracked reports a no-op leave as ignored") {
    val group = groupId(13)
    val leave = GroupOps
      .leave(group, opId(22), B.publicKey, B.publicKey, 2L, B.privateKey)
      .fold(error => fail(s"leave: $error"), identity)
    val (state, ignored) = GroupOps.foldTracked(Vector(create(group, A), leave))
    assertEquals(state.map(_.members.keySet), Some(Set(A.publicKey)))
    assert(ignored.contains(leave.opId))
  }

  test("a control payload cannot smuggle an op from another group") {
    val group   = groupId(14)
    val foreign = add(groupId(15), A, B, 2L, 23)
    assert(GroupControl.snapshot(group, A.publicKey, A.publicKey, Vector(create(group, A), foreign), Map.empty, A.privateKey).isLeft)
    assert(GroupControl.invite(ByteVector.fill(16)(2), group, A.publicKey, A.publicKey, 1000L, Vector(foreign), Map.empty, A.privateKey).isLeft)
  }
