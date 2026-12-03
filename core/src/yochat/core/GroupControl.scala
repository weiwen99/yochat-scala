package yochat.core

import scodec.bits.ByteVector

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

  val MaxSeqs: Int        = 64
  val InviteIdLength: Int = 16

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
        if value.inviteId.size == InviteIdLength.toLong && value.ops.size <= GroupOps.MaxSnapshotOps &&
          value.watermarks.size <= GroupOps.MaxMembers && value.ops.forall(_.groupId == value.groupId)
        then Right(())
        else Left(CoreError.InvalidEncoding)
      case value: GroupControl.Snapshot =>
        if value.ops.size <= GroupOps.MaxSnapshotOps && value.watermarks.size <= GroupOps.MaxMembers &&
          value.ops.forall(_.groupId == value.groupId)
        then Right(())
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
      (inviteId, r2)              <- r1.fixed(InviteIdLength)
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
      (inviteId, r2)     <- r1.fixed(InviteIdLength)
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
