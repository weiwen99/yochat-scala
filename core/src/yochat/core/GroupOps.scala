package yochat.core

import scodec.bits.ByteVector

/** Signed group membership operations and the deterministic fold described in ADR-0018.
  *
  * The fold is pure: every member feeds the same set of verified ops in `(lamport, opId)` order and obtains the same member set, roles and
  * name. The server stores the op log; `groups` is only a cache of this result.
  */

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
        inviteId  <- if raw.size == 80L then Right(raw.take(GroupControl.InviteIdLength)) else Left(CoreError.InvalidEncoding)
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
    foldTracked(ops)._1

  /** Fold plus the ids of structurally valid ops the fold deterministically ignored: an op from another group, a missing permission, the
    * non-terminal cap, a dissolved group, or a no-op such as leaving when not a member.
    */
  def foldTracked(ops: Iterable[GroupOp]): (Option[GroupState], Set[ByteVector]) =
    val result = canonicalOrder(ops).foldLeft(FoldAcc())((acc, op) => acc.applyOp(op))
    (result.state, result.ignored)

  def events(ops: Iterable[GroupOp]): Vector[GroupEvent] =
    canonicalOrder(ops).foldLeft(FoldAcc())((acc, op) => acc.applyOp(op)).events

  def acceptPayload(groupId: ByteVector, inviteId: ByteVector, user: Ed25519Public): ByteVector =
    CanonicalWriter().string(AcceptDomain).fixed(groupId).fixed(inviteId).fixed(user.bytes).result

  final private case class FoldAcc(
    state: Option[GroupState] = None,
    counted: Int = 0,
    events: Vector[GroupEvent] = Vector.empty,
    ignored: Set[ByteVector] = Set.empty
  ):

    private def ignore(op: GroupOp): FoldAcc = copy(ignored = ignored + op.opId)

    private def ignoreCounted(op: GroupOp): FoldAcc = copy(counted = counted + 1, ignored = ignored + op.opId)

    def applyOp(op: GroupOp): FoldAcc =
      state match
        case None                                      =>
          if op.kind == GroupOpKind.Create then
            val created = GroupState(op.groupId, op.name.getOrElse(""), op.authorUser, Map(op.authorUser -> GroupRole.Owner), dissolved = false)
            copy(
              state = Some(created),
              counted = 1,
              events = events :+ GroupEvent(GroupEventKind.Created, op.authorUser, None, None, op.name, op.lamport)
            )
          else ignore(op)
        case Some(current) if current.dissolved        => ignore(op)
        case Some(current) if op.groupId != current.id => ignore(op)
        case Some(current)                             =>
          op.kind match
            case GroupOpKind.Create | GroupOpKind.Leave | GroupOpKind.Remove | GroupOpKind.Dissolve =>
              terminalOrLeave(op, current)
            case GroupOpKind.Add                                                                    =>
              if counted >= MaxNonTerminalOps then ignoreCounted(op) else addOp(op, current)
            case GroupOpKind.SetRole                                                                =>
              if counted >= MaxNonTerminalOps then ignoreCounted(op) else roleOp(op, current)
            case GroupOpKind.Rename                                                                 =>
              if counted >= MaxNonTerminalOps then ignoreCounted(op) else renameOp(op, current)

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
        case _ => copy(counted = nextCount, ignored = ignored + op.opId)

    private def roleOp(op: GroupOp, current: GroupState): FoldAcc =
      val nextCount = counted + 1
      (op.targetUser, op.role) match
        case (Some(target), Some(role)) if op.authorUser == current.owner && target != current.owner && current.members.contains(target) =>
          copy(
            state = Some(current.copy(members = current.members.updated(target, role))),
            counted = nextCount,
            events = events :+ GroupEvent(GroupEventKind.RoleChanged, op.authorUser, Some(target), Some(role), None, op.lamport)
          )
        case _                                                                                                                           => copy(counted = nextCount, ignored = ignored + op.opId)

    private def renameOp(op: GroupOp, current: GroupState): FoldAcc =
      val nextCount = counted + 1
      op.name.filter(_.nonEmpty) match
        case Some(name) if canManage(op.authorUser, current) && validateName(name).isRight =>
          copy(
            state = Some(current.copy(name = name)),
            counted = nextCount,
            events = events :+ GroupEvent(GroupEventKind.Renamed, op.authorUser, None, None, Some(name), op.lamport)
          )
        case _                                                                             => copy(counted = nextCount, ignored = ignored + op.opId)

    private def terminalOrLeave(op: GroupOp, current: GroupState): FoldAcc =
      op.kind match
        case GroupOpKind.Remove   =>
          op.targetUser match
            case Some(target) if canManage(op.authorUser, current) && target != current.owner && current.members.contains(target) =>
              copy(
                state = Some(current.copy(members = current.members - target)),
                events = events :+ GroupEvent(GroupEventKind.MemberRemoved, op.authorUser, Some(target), None, None, op.lamport)
              )
            case _                                                                                                                => ignore(op)
        case GroupOpKind.Leave    =>
          if op.authorUser != current.owner && current.members.contains(op.authorUser) then
            copy(
              state = Some(current.copy(members = current.members - op.authorUser)),
              events = events :+ GroupEvent(GroupEventKind.MemberLeft, op.authorUser, Some(op.authorUser), None, None, op.lamport)
            )
          else ignore(op)
        case GroupOpKind.Dissolve =>
          if op.authorUser == current.owner then
            copy(
              state = Some(current.copy(dissolved = true)),
              events = events :+ GroupEvent(GroupEventKind.Dissolved, op.authorUser, None, None, None, op.lamport)
            )
          else ignore(op)
        case _                    => ignore(op)

    private def canManage(user: Ed25519Public, current: GroupState): Boolean =
      current.members.get(user) match
        case Some(GroupRole.Owner) | Some(GroupRole.Admin) => true
        case _                                             => false
