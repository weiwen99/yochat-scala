package yochat.core

import scodec.bits.ByteVector

/** Signed group membership operations and the deterministic fold described in ADR-0018.
  *
  * The fold is pure: every member feeds the same set of verified ops in `(lamport, opId)` order and obtains the same member set, roles and
  * name. The server stores the op log; `groups` is only a cache of this result.
  */
enum GroupRole:
  case Owner, Admin, Member

object GroupRole:

  def code(value: GroupRole): Int =
    value match
      case GroupRole.Owner  => 1
      case GroupRole.Admin  => 2
      case GroupRole.Member => 3

  def fromCode(value: Int): Either[CoreError, GroupRole] =
    value match
      case 1 => Right(GroupRole.Owner)
      case 2 => Right(GroupRole.Admin)
      case 3 => Right(GroupRole.Member)
      case _ => Left(CoreError.InvalidEncoding)

enum GroupOpKind:
  case Create, Add, Remove, Leave, SetRole, Rename, Dissolve

object GroupOpKind:

  def code(value: GroupOpKind): Int =
    value match
      case GroupOpKind.Create   => 1
      case GroupOpKind.Add      => 2
      case GroupOpKind.Remove   => 3
      case GroupOpKind.Leave    => 4
      case GroupOpKind.SetRole  => 5
      case GroupOpKind.Rename   => 6
      case GroupOpKind.Dissolve => 7

  def fromCode(value: Int): Either[CoreError, GroupOpKind] =
    value match
      case 1 => Right(GroupOpKind.Create)
      case 2 => Right(GroupOpKind.Add)
      case 3 => Right(GroupOpKind.Remove)
      case 4 => Right(GroupOpKind.Leave)
      case 5 => Right(GroupOpKind.SetRole)
      case 6 => Right(GroupOpKind.Rename)
      case 7 => Right(GroupOpKind.Dissolve)
      case _ => Left(CoreError.InvalidEncoding)

enum GroupKind:
  case Chat, Snapshot, Invite, InviteAccept, InviteReject, ResendRequest

object GroupKind:

  def code(value: GroupKind): Int =
    value match
      case GroupKind.Chat          => 1
      case GroupKind.Snapshot      => 2
      case GroupKind.Invite        => 3
      case GroupKind.InviteAccept  => 4
      case GroupKind.InviteReject  => 5
      case GroupKind.ResendRequest => 6

  def fromCode(value: Int): Either[CoreError, GroupKind] =
    value match
      case 1 => Right(GroupKind.Chat)
      case 2 => Right(GroupKind.Snapshot)
      case 3 => Right(GroupKind.Invite)
      case 4 => Right(GroupKind.InviteAccept)
      case 5 => Right(GroupKind.InviteReject)
      case 6 => Right(GroupKind.ResendRequest)
      case _ => Left(CoreError.InvalidEncoding)

/** The target user's acceptance of an invite. `acceptSignature` is over `GroupOps.acceptPayload`. */
final case class GroupAddProof(inviteId: ByteVector, acceptSignature: Signature)

final case class GroupOp(
  groupId: ByteVector,
  opId: ByteVector,
  kind: GroupOpKind,
  authorUser: Ed25519Public,
  authorDevice: Ed25519Public,
  lamport: Long,
  targetUser: Option[Ed25519Public],
  role: Option[GroupRole],
  name: Option[String],
  proof: Option[GroupAddProof],
  signature: Signature
):

  override def toString: String = s"GroupOp(kind=$kind, lamport=$lamport)"

final case class GroupState(
  id: ByteVector,
  name: String,
  owner: Ed25519Public,
  members: Map[Ed25519Public, GroupRole],
  dissolved: Boolean
):

  def roleOf(user: Ed25519Public): Option[GroupRole] = members.get(user)

  def isMember(user: Ed25519Public): Boolean = members.contains(user)

  override def toString: String =
    s"GroupState(id=${id.toHex.take(8)}, members=${members.size}, dissolved=$dissolved)"

enum GroupEventKind:
  case Created, MemberAdded, MemberRemoved, MemberLeft, RoleChanged, Renamed, Dissolved

final case class GroupEvent(
  kind: GroupEventKind,
  actor: Ed25519Public,
  target: Option[Ed25519Public],
  role: Option[GroupRole],
  name: Option[String],
  lamport: Long
)

object GroupOps:

  val GroupIdLength: Int     = 16
  val OpIdLength: Int        = 16
  val MaxNameBytes: Int      = 120
  val MaxMembers: Int        = 16
  val MaxNonTerminalOps: Int = 256

  /** Terminal ops (`remove`/`leave`/`dissolve`) stay available after the non-terminal cap, so a legal log can exceed it: one `create`, the
    * non-terminal cap, and at most one removal per other member plus one leave and one dissolve. Snapshots must carry the complete log or a
    * receiver cannot fold it, so this bound covers that worst case with headroom.
    */
  val MaxSnapshotOps: Int  = MaxNonTerminalOps + 2 * MaxMembers + 8
  val AcceptDomain: String = "yochat-group-accept-v1"

  val ZeroUser: Ed25519Public = Ed25519Public.trust(ByteVector.fill(32)(0))

  def newId(bytes: ByteVector): Either[CoreError, ByteVector] =
    if bytes.size == GroupIdLength.toLong then Right(bytes) else Left(CoreError.InvalidLength("group-id", GroupIdLength, bytes.size))

  def create(
    groupId: ByteVector,
    opId: ByteVector,
    author: Ed25519Public,
    authorDevice: Ed25519Public,
    lamport: Long,
    name: String,
    privateKey: Ed25519Private
  ): Either[CoreError, GroupOp] =
    for
      _     <- validateIds(groupId, opId)
      _     <- validateLamport(lamport)
      clean <- validateName(name)
      op    <- signed(
                 GroupOp(groupId, opId, GroupOpKind.Create, author, authorDevice, lamport, None, None, Some(clean), None, Signature.zero),
                 privateKey
               )
    yield op

  def add(
    groupId: ByteVector,
    opId: ByteVector,
    author: Ed25519Public,
    authorDevice: Ed25519Public,
    lamport: Long,
    target: Ed25519Public,
    proof: GroupAddProof,
    privateKey: Ed25519Private
  ): Either[CoreError, GroupOp] =
    for
      _  <- validateIds(groupId, opId)
      _  <- validateLamport(lamport)
      op <- signed(
              GroupOp(groupId, opId, GroupOpKind.Add, author, authorDevice, lamport, Some(target), None, None, Some(proof), Signature.zero),
              privateKey
            )
    yield op

  def remove(
    groupId: ByteVector,
    opId: ByteVector,
    author: Ed25519Public,
    authorDevice: Ed25519Public,
    lamport: Long,
    target: Ed25519Public,
    privateKey: Ed25519Private
  ): Either[CoreError, GroupOp] =
    simple(GroupOpKind.Remove, groupId, opId, author, authorDevice, lamport, Some(target), None, None, privateKey)

  def leave(
    groupId: ByteVector,
    opId: ByteVector,
    author: Ed25519Public,
    authorDevice: Ed25519Public,
    lamport: Long,
    privateKey: Ed25519Private
  ): Either[CoreError, GroupOp] =
    simple(GroupOpKind.Leave, groupId, opId, author, authorDevice, lamport, None, None, None, privateKey)

  def setRole(
    groupId: ByteVector,
    opId: ByteVector,
    author: Ed25519Public,
    authorDevice: Ed25519Public,
    lamport: Long,
    target: Ed25519Public,
    role: GroupRole,
    privateKey: Ed25519Private
  ): Either[CoreError, GroupOp] =
    if role == GroupRole.Owner then Left(CoreError.InvalidEncoding)
    else simple(GroupOpKind.SetRole, groupId, opId, author, authorDevice, lamport, Some(target), Some(role), None, privateKey)

  def rename(
    groupId: ByteVector,
    opId: ByteVector,
    author: Ed25519Public,
    authorDevice: Ed25519Public,
    lamport: Long,
    name: String,
    privateKey: Ed25519Private
  ): Either[CoreError, GroupOp] =
    for
      _     <- validateIds(groupId, opId)
      _     <- validateLamport(lamport)
      clean <- validateName(name)
      op    <- signed(
                 GroupOp(groupId, opId, GroupOpKind.Rename, author, authorDevice, lamport, None, None, Some(clean), None, Signature.zero),
                 privateKey
               )
    yield op

  def dissolve(
    groupId: ByteVector,
    opId: ByteVector,
    author: Ed25519Public,
    authorDevice: Ed25519Public,
    lamport: Long,
    privateKey: Ed25519Private
  ): Either[CoreError, GroupOp] =
    simple(GroupOpKind.Dissolve, groupId, opId, author, authorDevice, lamport, None, None, None, privateKey)

  private def simple(
    kind: GroupOpKind,
    groupId: ByteVector,
    opId: ByteVector,
    author: Ed25519Public,
    authorDevice: Ed25519Public,
    lamport: Long,
    target: Option[Ed25519Public],
    role: Option[GroupRole],
    name: Option[String],
    privateKey: Ed25519Private
  ): Either[CoreError, GroupOp] =
    for
      _  <- validateIds(groupId, opId)
      _  <- validateLamport(lamport)
      op <- signed(GroupOp(groupId, opId, kind, author, authorDevice, lamport, target, role, name, None, Signature.zero), privateKey)
    yield op

  private def signed(op: GroupOp, privateKey: Ed25519Private): Either[CoreError, GroupOp] =
    Crypto.sign(privateKey, signedBytes(op)).map(signature => op.copy(signature = signature))

  private def validateIds(groupId: ByteVector, opId: ByteVector): Either[CoreError, Unit] =
    if groupId.size == GroupIdLength.toLong && opId.size == OpIdLength.toLong then Right(())
    else Left(CoreError.InvalidEncoding)

  private def validateLamport(value: Long): Either[CoreError, Unit] =
    if value >= 1L then Right(()) else Left(CoreError.InvalidEncoding)

  def validateName(value: String): Either[CoreError, String] =
    val bytes = Crypto.text(value)
    if bytes.isEmpty || bytes.size > MaxNameBytes.toLong then Left(CoreError.InvalidLength("group-name", MaxNameBytes, bytes.size))
    else if value.trim.isEmpty then Left(CoreError.InvalidEncoding)
    else if value.exists(character => Character.isISOControl(character)) then Left(CoreError.InvalidEncoding)
    else Right(value)

  /** Canonical bytes signed by the op author. */
  def signedBytes(op: GroupOp): ByteVector =
    val writer = CanonicalWriter()
      .u8(1)
      .u8(GroupOpKind.code(op.kind))
      .fixed(op.groupId)
      .fixed(op.opId)
      .fixed(op.authorUser.bytes)
      .fixed(op.authorDevice.bytes)
      .u64(op.lamport)
      .fixed(op.targetUser.map(_.bytes).getOrElse(ByteVector.fill(32)(0)))
      .u8(op.role.map(GroupRole.code).getOrElse(0))
      .string(op.name.getOrElse(""))
    op.proof match
      case None        => writer.u32(0)
      case Some(value) => writer.u32(80).fixed(value.inviteId).fixed(value.acceptSignature.bytes)
    writer.result

  def encode(op: GroupOp): ByteVector =
    signedBytes(op) ++ op.signature.bytes

  def decode(bytes: ByteVector): Either[CoreError, GroupOp] =
    for
      (version, r1)       <- CanonicalReader(bytes).u8
      _                   <- if version == 1 then Right(()) else Left(CoreError.InvalidVersion(version))
      (kindCode, r2)      <- r1.u8
      kind                <- GroupOpKind.fromCode(kindCode)
      (groupId, r3)       <- r2.fixed(GroupIdLength)
      (opId, r4)          <- r3.fixed(OpIdLength)
      (authorRaw, r5)     <- r4.fixed(32)
      author              <- Ed25519Public.from(authorRaw)
      (deviceRaw, r6)     <- r5.fixed(32)
      device              <- Ed25519Public.from(deviceRaw)
      (lamport, r7)       <- r6.u64
      (targetRaw, r8)     <- r7.fixed(32)
      target              <- if targetRaw.toArray.forall(_ == 0.toByte) then Right(None) else Ed25519Public.from(targetRaw).map(Some(_))
      (roleCode, r9)      <- r8.u8
      role                <- if roleCode == 0 then Right(None) else GroupRole.fromCode(roleCode).map(Some(_))
      (name, r10)         <- r9.string(MaxNameBytes)
      (proofRaw, r11)     <- r10.bytes(80)
      proof               <- decodeProof(proofRaw)
      (signatureRaw, r12) <- r11.fixed(Signature.Length)
      signature           <- Signature.from(signatureRaw)
      _                   <- r12.finish
      op                   = GroupOp(groupId, opId, kind, author, device, lamport, target, role, if name.isEmpty then None else Some(name), proof, signature)
      _                   <- if validShape(op) then Right(()) else Left(CoreError.InvalidEncoding)
    yield op

  private def decodeProof(raw: ByteVector): Either[CoreError, Option[GroupAddProof]] =
    if raw.isEmpty then Right(None)
    else
      for
        inviteId  <- if raw.size == 80L then Right(raw.take(16)) else Left(CoreError.InvalidEncoding)
        signature <- Signature.from(raw.drop(16))
      yield Some(GroupAddProof(inviteId, signature))

  private def validShape(op: GroupOp): Boolean =
    op.kind match
      case GroupOpKind.Create   => op.targetUser.isEmpty && op.role.isEmpty && op.name.exists(_.nonEmpty) && op.proof.isEmpty
      case GroupOpKind.Add      => op.targetUser.isDefined && op.proof.isDefined && op.name.isEmpty && op.role.isEmpty
      case GroupOpKind.Remove   => op.targetUser.isDefined && op.proof.isEmpty && op.name.isEmpty && op.role.isEmpty
      case GroupOpKind.Leave    => op.targetUser.isEmpty && op.proof.isEmpty && op.name.isEmpty && op.role.isEmpty
      case GroupOpKind.SetRole  => op.targetUser.isDefined && op.role.exists(_ != GroupRole.Owner) && op.proof.isEmpty && op.name.isEmpty
      case GroupOpKind.Rename   => op.targetUser.isEmpty && op.role.isEmpty && op.name.exists(_.nonEmpty) && op.proof.isEmpty
      case GroupOpKind.Dissolve => op.targetUser.isEmpty && op.role.isEmpty && op.proof.isEmpty && op.name.isEmpty

  def verify(op: GroupOp): Boolean =
    Crypto.verify(op.authorUser, signedBytes(op), op.signature)

  def canonicalOrder(ops: Iterable[GroupOp]): Vector[GroupOp] =
    ops.toVector
      .filter(verify)
      .groupBy(_.opId.toHex)
      .values
      .map(_.head)
      .toVector
      .sortBy(op => (op.lamport, op.opId.toHex))

  /** Deterministic fold. Returns `None` until a valid `create` is present. */
  def fold(ops: Iterable[GroupOp]): Option[GroupState] =
    canonicalOrder(ops).foldLeft(FoldAcc())((acc, op) => acc.applyOp(op)).state

  def events(ops: Iterable[GroupOp]): Vector[GroupEvent] =
    canonicalOrder(ops).foldLeft(FoldAcc())((acc, op) => acc.applyOp(op)).events

  def acceptPayload(groupId: ByteVector, inviteId: ByteVector, user: Ed25519Public): ByteVector =
    CanonicalWriter().string(AcceptDomain).fixed(groupId).fixed(inviteId).fixed(user.bytes).result

  final private case class FoldAcc(
    state: Option[GroupState] = None,
    counted: Int = 0,
    events: Vector[GroupEvent] = Vector.empty
  ):

    def applyOp(op: GroupOp): FoldAcc =
      state match
        case None                               =>
          if op.kind == GroupOpKind.Create then
            val created = GroupState(op.groupId, op.name.getOrElse(""), op.authorUser, Map(op.authorUser -> GroupRole.Owner), dissolved = false)
            copy(
              state = Some(created),
              counted = 1,
              events = events :+ GroupEvent(GroupEventKind.Created, op.authorUser, None, None, op.name, op.lamport)
            )
          else this
        case Some(current) if current.dissolved => this
        case Some(current)                      =>
          op.kind match
            case GroupOpKind.Create | GroupOpKind.Leave | GroupOpKind.Remove | GroupOpKind.Dissolve =>
              terminalOrLeave(op, current)
            case GroupOpKind.Add                                                                    =>
              if counted >= MaxNonTerminalOps then copy(counted = counted + 1) else addOp(op, current)
            case GroupOpKind.SetRole                                                                =>
              if counted >= MaxNonTerminalOps then copy(counted = counted + 1) else roleOp(op, current)
            case GroupOpKind.Rename                                                                 =>
              if counted >= MaxNonTerminalOps then copy(counted = counted + 1) else renameOp(op, current)

    private def addOp(op: GroupOp, current: GroupState): FoldAcc =
      val nextCount = counted + 1
      (op.targetUser, op.proof) match
        case (Some(target), Some(proof))
            if canManage(op.authorUser, current) && !current.members.contains(target) &&
              current.members.size < MaxMembers &&
              Crypto.verify(target, acceptPayload(op.groupId, proof.inviteId, target), proof.acceptSignature) =>
          copy(
            state = Some(current.copy(members = current.members.updated(target, GroupRole.Member))),
            counted = nextCount,
            events = events :+ GroupEvent(GroupEventKind.MemberAdded, op.authorUser, Some(target), Some(GroupRole.Member), None, op.lamport)
          )
        case _ => copy(counted = nextCount)

    private def roleOp(op: GroupOp, current: GroupState): FoldAcc =
      val nextCount = counted + 1
      (op.targetUser, op.role) match
        case (Some(target), Some(role)) if op.authorUser == current.owner && target != current.owner && current.members.contains(target) =>
          copy(
            state = Some(current.copy(members = current.members.updated(target, role))),
            counted = nextCount,
            events = events :+ GroupEvent(GroupEventKind.RoleChanged, op.authorUser, Some(target), Some(role), None, op.lamport)
          )
        case _                                                                                                                           => copy(counted = nextCount)

    private def renameOp(op: GroupOp, current: GroupState): FoldAcc =
      val nextCount = counted + 1
      op.name.filter(_.nonEmpty) match
        case Some(name) if canManage(op.authorUser, current) && validateName(name).isRight =>
          copy(
            state = Some(current.copy(name = name)),
            counted = nextCount,
            events = events :+ GroupEvent(GroupEventKind.Renamed, op.authorUser, None, None, Some(name), op.lamport)
          )
        case _                                                                             => copy(counted = nextCount)

    private def terminalOrLeave(op: GroupOp, current: GroupState): FoldAcc =
      op.kind match
        case GroupOpKind.Remove   =>
          op.targetUser match
            case Some(target) if canManage(op.authorUser, current) && target != current.owner && current.members.contains(target) =>
              copy(
                state = Some(current.copy(members = current.members - target)),
                events = events :+ GroupEvent(GroupEventKind.MemberRemoved, op.authorUser, Some(target), None, None, op.lamport)
              )
            case _                                                                                                                => this
        case GroupOpKind.Leave    =>
          if op.authorUser != current.owner && current.members.contains(op.authorUser) then
            copy(
              state = Some(current.copy(members = current.members - op.authorUser)),
              events = events :+ GroupEvent(GroupEventKind.MemberLeft, op.authorUser, Some(op.authorUser), None, None, op.lamport)
            )
          else this
        case GroupOpKind.Dissolve =>
          if op.authorUser == current.owner then
            copy(
              state = Some(current.copy(dissolved = true)),
              events = events :+ GroupEvent(GroupEventKind.Dissolved, op.authorUser, None, None, None, op.lamport)
            )
          else this
        case _                    => this

    private def canManage(user: Ed25519Public, current: GroupState): Boolean =
      current.members.get(user) match
        case Some(GroupRole.Owner) | Some(GroupRole.Admin) => true
        case _                                             => false

/** Group control bodies carried inside `DataPayload` v5. Each is signed by the sender's user key; the server verifies before acting. */
enum GroupControl:

  case Invite(
    inviteId: ByteVector,
    groupId: ByteVector,
    inviterUser: Ed25519Public,
    inviterDevice: Ed25519Public,
    expiresAt: Long,
    ops: Vector[GroupOp],
    watermarks: Map[Ed25519Public, Long],
    signature: Signature
  )

  case Snapshot(
    groupId: ByteVector,
    senderUser: Ed25519Public,
    senderDevice: Ed25519Public,
    ops: Vector[GroupOp],
    watermarks: Map[Ed25519Public, Long],
    signature: Signature
  )

  case Accept(
    inviteId: ByteVector,
    groupId: ByteVector,
    user: Ed25519Public,
    device: Ed25519Public,
    acceptedAt: Long,
    signature: Signature
  )

  case Reject(
    inviteId: ByteVector,
    groupId: ByteVector,
    user: Ed25519Public,
    device: Ed25519Public,
    acceptedAt: Long,
    signature: Signature
  )

  case ResendRequest(
    groupId: ByteVector,
    requesterUser: Ed25519Public,
    requesterDevice: Ed25519Public,
    authorUser: Ed25519Public,
    seqs: Vector[Long],
    signature: Signature
  )

object GroupControl:

  val MaxSeqs: Int = 64

  def invite(
    inviteId: ByteVector,
    groupId: ByteVector,
    inviter: Ed25519Public,
    inviterDevice: Ed25519Public,
    expiresAt: Long,
    ops: Vector[GroupOp],
    watermarks: Map[Ed25519Public, Long],
    privateKey: Ed25519Private
  ): Either[CoreError, GroupControl.Invite] =
    val control: GroupControl.Invite =
      GroupControl.Invite(inviteId, groupId, inviter, inviterDevice, expiresAt, ops, watermarks, Signature.zero)
    for
      _         <- validateControl(control)
      signature <- Crypto.sign(privateKey, inviteBytes(control))
    yield control.copy(signature = signature)

  def snapshot(
    groupId: ByteVector,
    sender: Ed25519Public,
    senderDevice: Ed25519Public,
    ops: Vector[GroupOp],
    watermarks: Map[Ed25519Public, Long],
    privateKey: Ed25519Private
  ): Either[CoreError, GroupControl.Snapshot] =
    val control: GroupControl.Snapshot = GroupControl.Snapshot(groupId, sender, senderDevice, ops, watermarks, Signature.zero)
    for
      _         <- validateControl(control)
      signature <- Crypto.sign(privateKey, snapshotBytes(control))
    yield control.copy(signature = signature)

  def accept(
    inviteId: ByteVector,
    groupId: ByteVector,
    user: Ed25519Public,
    device: Ed25519Public,
    acceptedAt: Long,
    privateKey: Ed25519Private
  ): Either[CoreError, GroupControl.Accept] =
    Crypto
      .sign(privateKey, GroupOps.acceptPayload(groupId, inviteId, user))
      .map(signature => GroupControl.Accept(inviteId, groupId, user, device, acceptedAt, signature))

  def reject(
    inviteId: ByteVector,
    groupId: ByteVector,
    user: Ed25519Public,
    device: Ed25519Public,
    acceptedAt: Long,
    privateKey: Ed25519Private
  ): Either[CoreError, GroupControl.Reject] =
    Crypto
      .sign(privateKey, GroupOps.acceptPayload(groupId, inviteId, user))
      .map(signature => GroupControl.Reject(inviteId, groupId, user, device, acceptedAt, signature))

  def resend(
    groupId: ByteVector,
    requester: Ed25519Public,
    requesterDevice: Ed25519Public,
    author: Ed25519Public,
    seqs: Vector[Long],
    privateKey: Ed25519Private
  ): Either[CoreError, GroupControl.ResendRequest] =
    if seqs.isEmpty || seqs.size > MaxSeqs then Left(CoreError.InvalidLength("resend-seqs", MaxSeqs, seqs.size.toLong))
    else
      val control: GroupControl.ResendRequest =
        GroupControl.ResendRequest(groupId, requester, requesterDevice, author, seqs.distinct.sorted, Signature.zero)
      Crypto.sign(privateKey, resendBytes(control)).map(signature => control.copy(signature = signature))

  def encode(control: GroupControl): ByteVector =
    control match
      case value: GroupControl.Invite        => inviteBytes(value) ++ value.signature.bytes
      case value: GroupControl.Snapshot      => snapshotBytes(value) ++ value.signature.bytes
      case value: GroupControl.Accept        => acceptBytes(value) ++ value.signature.bytes
      case value: GroupControl.Reject        => acceptBytes(value) ++ value.signature.bytes
      case value: GroupControl.ResendRequest => resendBytes(value) ++ value.signature.bytes

  def decode(kind: GroupKind, bytes: ByteVector): Either[CoreError, GroupControl] =
    kind match
      case GroupKind.Invite        => decodeInvite(bytes)
      case GroupKind.Snapshot      => decodeSnapshot(bytes)
      case GroupKind.InviteAccept  => decodeAccept(bytes, accept = true)
      case GroupKind.InviteReject  => decodeAccept(bytes, accept = false)
      case GroupKind.ResendRequest => decodeResend(bytes)
      case GroupKind.Chat          => Left(CoreError.InvalidEncoding)

  def verify(control: GroupControl): Boolean =
    control match
      case value: GroupControl.Invite        => Crypto.verify(value.inviterUser, inviteBytes(value), value.signature)
      case value: GroupControl.Snapshot      => Crypto.verify(value.senderUser, snapshotBytes(value), value.signature)
      case value: GroupControl.Accept        =>
        Crypto.verify(value.user, GroupOps.acceptPayload(value.groupId, value.inviteId, value.user), value.signature)
      case value: GroupControl.Reject        =>
        Crypto.verify(value.user, GroupOps.acceptPayload(value.groupId, value.inviteId, value.user), value.signature)
      case value: GroupControl.ResendRequest => Crypto.verify(value.requesterUser, resendBytes(value), value.signature)

  private def validateControl(control: GroupControl): Either[CoreError, Unit] =
    control match
      case value: GroupControl.Invite   =>
        if value.inviteId.size == 16L && value.ops.size <= GroupOps.MaxSnapshotOps && value.watermarks.size <= GroupOps.MaxMembers then
          Right(())
        else Left(CoreError.InvalidEncoding)
      case value: GroupControl.Snapshot =>
        if value.ops.size <= GroupOps.MaxSnapshotOps && value.watermarks.size <= GroupOps.MaxMembers then Right(())
        else Left(CoreError.InvalidEncoding)
      case _                            => Right(())

  private def inviteBytes(value: GroupControl.Invite): ByteVector =
    val writer = CanonicalWriter()
      .u8(1)
      .fixed(value.inviteId)
      .fixed(value.groupId)
      .fixed(value.inviterUser.bytes)
      .fixed(value.inviterDevice.bytes)
      .u64(value.expiresAt)
    writeOps(writer, value.ops)
    writeWatermarks(writer, value.watermarks)
    writer.result

  private def snapshotBytes(value: GroupControl.Snapshot): ByteVector =
    val writer = CanonicalWriter()
      .u8(1)
      .fixed(value.groupId)
      .fixed(value.senderUser.bytes)
      .fixed(value.senderDevice.bytes)
    writeOps(writer, value.ops)
    writeWatermarks(writer, value.watermarks)
    writer.result

  private def acceptBytes(value: GroupControl.Accept | GroupControl.Reject): ByteVector =
    val writer = CanonicalWriter().u8(1)
    value match
      case item: GroupControl.Accept =>
        writer.fixed(item.inviteId).fixed(item.groupId).fixed(item.user.bytes).fixed(item.device.bytes).u64(item.acceptedAt)
      case item: GroupControl.Reject =>
        writer.fixed(item.inviteId).fixed(item.groupId).fixed(item.user.bytes).fixed(item.device.bytes).u64(item.acceptedAt)
    writer.result

  private def resendBytes(value: GroupControl.ResendRequest): ByteVector =
    val writer = CanonicalWriter()
      .u8(1)
      .fixed(value.groupId)
      .fixed(value.requesterUser.bytes)
      .fixed(value.requesterDevice.bytes)
      .fixed(value.authorUser.bytes)
      .u32(value.seqs.size)
    value.seqs.foreach(seq => writer.u64(seq))
    writer.result

  private def writeOps(writer: CanonicalWriter, ops: Vector[GroupOp]): Unit =
    writer.u32(ops.size)
    ops.foreach(op => writer.bytes(GroupOps.encode(op)))

  private def writeWatermarks(writer: CanonicalWriter, watermarks: Map[Ed25519Public, Long]): Unit =
    writer.u32(watermarks.size)
    watermarks.toVector.sortBy(_._1.bytes.toHex).foreach { case (user, seq) =>
      writer.fixed(user.bytes).u64(seq)
    }

  private def decodeInvite(bytes: ByteVector): Either[CoreError, GroupControl.Invite] =
    for
      (version, r1)               <- CanonicalReader(bytes).u8
      _                           <- if version == 1 then Right(()) else Left(CoreError.InvalidVersion(version))
      (inviteId, r2)              <- r1.fixed(16)
      (groupId, r3)               <- r2.fixed(GroupOps.GroupIdLength)
      (userRaw, r4)               <- r3.fixed(32)
      user                        <- Ed25519Public.from(userRaw)
      (deviceRaw, r5)             <- r4.fixed(32)
      device                      <- Ed25519Public.from(deviceRaw)
      (expiresAt, r6)             <- r5.u64
      (ops, r7)                   <- decodeOps(r6)
      (watermarks, r8)            <- decodeWatermarks(r7)
      (signatureRaw, r9)          <- r8.fixed(Signature.Length)
      signature                   <- Signature.from(signatureRaw)
      _                           <- r9.finish
      control: GroupControl.Invite = GroupControl.Invite(inviteId, groupId, user, device, expiresAt, ops, watermarks, signature)
      _                           <- if verify(control) then Right(()) else Left(CoreError.InvalidEncoding)
    yield control

  private def decodeSnapshot(bytes: ByteVector): Either[CoreError, GroupControl.Snapshot] =
    for
      (version, r1)                 <- CanonicalReader(bytes).u8
      _                             <- if version == 1 then Right(()) else Left(CoreError.InvalidVersion(version))
      (groupId, r2)                 <- r1.fixed(GroupOps.GroupIdLength)
      (userRaw, r3)                 <- r2.fixed(32)
      user                          <- Ed25519Public.from(userRaw)
      (deviceRaw, r4)               <- r3.fixed(32)
      device                        <- Ed25519Public.from(deviceRaw)
      (ops, r5)                     <- decodeOps(r4)
      (watermarks, r6)              <- decodeWatermarks(r5)
      (signatureRaw, r7)            <- r6.fixed(Signature.Length)
      signature                     <- Signature.from(signatureRaw)
      _                             <- r7.finish
      control: GroupControl.Snapshot = GroupControl.Snapshot(groupId, user, device, ops, watermarks, signature)
      _                             <- if verify(control) then Right(()) else Left(CoreError.InvalidEncoding)
    yield control

  private def decodeAccept(bytes: ByteVector, accept: Boolean): Either[CoreError, GroupControl] =
    for
      (version, r1)      <- CanonicalReader(bytes).u8
      _                  <- if version == 1 then Right(()) else Left(CoreError.InvalidVersion(version))
      (inviteId, r2)     <- r1.fixed(16)
      (groupId, r3)      <- r2.fixed(GroupOps.GroupIdLength)
      (userRaw, r4)      <- r3.fixed(32)
      user               <- Ed25519Public.from(userRaw)
      (deviceRaw, r5)    <- r4.fixed(32)
      device             <- Ed25519Public.from(deviceRaw)
      (acceptedAt, r6)   <- r5.u64
      (signatureRaw, r7) <- r6.fixed(Signature.Length)
      signature          <- Signature.from(signatureRaw)
      _                  <- r7.finish
      control             =
        if accept then GroupControl.Accept(inviteId, groupId, user, device, acceptedAt, signature)
        else GroupControl.Reject(inviteId, groupId, user, device, acceptedAt, signature)
      _                  <- if verify(control) then Right(()) else Left(CoreError.InvalidEncoding)
    yield control

  private def decodeResend(bytes: ByteVector): Either[CoreError, GroupControl.ResendRequest] =
    for
      (version, r1)                      <- CanonicalReader(bytes).u8
      _                                  <- if version == 1 then Right(()) else Left(CoreError.InvalidVersion(version))
      (groupId, r2)                      <- r1.fixed(GroupOps.GroupIdLength)
      (userRaw, r3)                      <- r2.fixed(32)
      user                               <- Ed25519Public.from(userRaw)
      (deviceRaw, r4)                    <- r3.fixed(32)
      device                             <- Ed25519Public.from(deviceRaw)
      (authorRaw, r5)                    <- r4.fixed(32)
      author                             <- Ed25519Public.from(authorRaw)
      (count, r6)                        <- r5.u32
      _                                  <- if count < 1L || count > MaxSeqs.toLong then Left(CoreError.InvalidEncoding) else Right(())
      (seqs, r7)                         <- readSeqs(r6, count.toInt)
      (signatureRaw, r8)                 <- r7.fixed(Signature.Length)
      signature                          <- Signature.from(signatureRaw)
      _                                  <- r8.finish
      control: GroupControl.ResendRequest = GroupControl.ResendRequest(groupId, user, device, author, seqs, signature)
      _                                  <- if verify(control) then Right(()) else Left(CoreError.InvalidEncoding)
    yield control

  private def decodeOps(reader: CanonicalReader): Either[CoreError, (Vector[GroupOp], CanonicalReader)] =
    reader.u32.flatMap { case (count, afterCount) =>
      if count > GroupOps.MaxSnapshotOps.toLong then Left(CoreError.InvalidEncoding)
      else
        (0 until count.toInt).foldLeft[Either[CoreError, (Vector[GroupOp], CanonicalReader)]](Right((Vector.empty, afterCount))) {
          case (acc, _) =>
            acc.flatMap { case (values, current) =>
              current.bytes(2_048).flatMap { case (raw, next) =>
                GroupOps.decode(raw).map(op => (values :+ op, next))
              }
            }
        }
    }

  private def decodeWatermarks(reader: CanonicalReader): Either[CoreError, (Map[Ed25519Public, Long], CanonicalReader)] =
    reader.u32.flatMap { case (count, afterCount) =>
      if count > GroupOps.MaxMembers.toLong then Left(CoreError.InvalidEncoding)
      else
        (0 until count.toInt).foldLeft[Either[CoreError, (Map[Ed25519Public, Long], CanonicalReader)]](Right((Map.empty, afterCount))) {
          case (acc, _) =>
            acc.flatMap { case (values, current) =>
              for
                (raw, r1) <- current.fixed(32)
                user      <- Ed25519Public.from(raw)
                (seq, r2) <- r1.u64
              yield (values.updated(user, seq), r2)
            }
        }
    }

  private def readSeqs(reader: CanonicalReader, count: Int): Either[CoreError, (Vector[Long], CanonicalReader)] =
    (0 until count).foldLeft[Either[CoreError, (Vector[Long], CanonicalReader)]](Right((Vector.empty, reader))) { case (acc, _) =>
      acc.flatMap { case (values, current) =>
        current.u64.map { case (seq, next) => (values :+ seq, next) }
      }
    }
