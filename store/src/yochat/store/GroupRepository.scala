package yochat.store

import cats.effect.IO
import cats.syntax.all.*
import org.typelevel.doobie.*
import org.typelevel.doobie.free.connection as FC
import org.typelevel.doobie.implicits.*
import scodec.bits.ByteVector

import yochat.core.{Crypto, Ed25519Public, GroupKind, GroupOp, GroupOps}

/** S6 group-chat rows (ADR-0018 §7, ADR-0019 §9). Names, op bodies and invite snapshots are sealed with [[StoreKeys.chatGroupKey]]; group ids,
  * member public keys, sequence numbers and states stay in clear for routing and ordering.
  */
private[store] object GroupRepository:

  private val MaxOpsPerGroup = 512
  private val MaxWatermarks  = 64

  // ---- groups ------------------------------------------------------------------------------------------------

  def createGroup(runtime: StoreRuntime, record: GroupRecord): ConnectionIO[Unit] =
    for
      sealedName <- sealName(runtime, record)
      changed    <-
        sql"""INSERT INTO groups(id, owner_pub, sealed_name, version, dissolved, created_at, updated_at)
             |VALUES (${record.id.toArray}, ${record.owner.bytes.toArray}, $sealedName, ${record.version}, ${if record.dissolved then 1 else 0},
             |        ${record.createdAt}, ${record.updatedAt})""".stripMargin.update.run
      _          <- if changed == 1 then FC.unit else Sql.abort(StorageError.StorageFailure)
    yield ()

  def loadGroup(runtime: StoreRuntime, id: ByteVector): IO[Either[StorageError, GroupRecord]] =
    runtime.run {
      rowGroup(id).flatMap {
        case None        => Sql.abort(StorageError.NotFound("group"))
        case Some(value) => decodeGroup(runtime, value)
      }
    }

  def listGroups(runtime: StoreRuntime): IO[Either[StorageError, Vector[GroupRecord]]] =
    runtime.run {
      sql"""SELECT id, owner_pub, sealed_name, version, dissolved, created_at, updated_at
           |FROM groups ORDER BY created_at, id""".stripMargin
        .query[GroupRow]
        .to[List]
        .flatMap(rows => rows.traverse(decodeGroup(runtime, _)).map(_.toVector))
    }

  def appendOp(runtime: StoreRuntime, op: GroupOp, now: Long): IO[Either[StorageError, Boolean]] =
    runtime.run {
      val aad = StoreCrypto.aad("yochat-store/group-op/v1", op.groupId, op.opId)
      FC.delay(StoreCrypto.randomNonceUnsafe()).flatMap { nonce =>
        fromEither(StoreCrypto.seal(runtime.keys.chatGroupKey, nonce, aad, GroupOps.encode(op))).flatMap { sealedOp =>
          sql"""INSERT OR IGNORE INTO group_ops(group_id, op_id, author_pub, lamport, sealed_op, created_at)
               |VALUES (${op.groupId.toArray}, ${op.opId.toArray}, ${op.authorUser.bytes.toArray}, ${op.lamport}, $sealedOp, $now)""".stripMargin.update.run
            .map(_ == 1)
        }
      }
    }

  def listOps(runtime: StoreRuntime, groupId: ByteVector): IO[Either[StorageError, Vector[GroupOp]]] =
    runtime.run(loadOpsProgram(runtime, groupId))

  /** Merge ops and persist the folded snapshot. Returns the folded record, or None when no valid `create` exists. */
  def syncOps(runtime: StoreRuntime, groupId: ByteVector, incoming: Vector[GroupOp], now: Long): IO[Either[StorageError, Option[GroupRecord]]] =
    // ADR-0018 §2.8: an op for another group is ignored, never stored under this group's id.
    incoming
      .filter(_.groupId == groupId)
      .foldLeft(IO.pure[Either[StorageError, Unit]](Right(()))) { (acc, op) =>
        acc.flatMap {
          case Left(error)  => IO.pure(Left(error))
          case Right(value) => appendOp(runtime, op, now).map(_.map(_ => value))
        }
      }
      .flatMap { appended =>
        appended match
          case Left(error)  => IO.pure(Left(error))
          case Right(value) =>
            for
              loaded <- listOps(runtime, groupId)
              result <- loaded match
                          case Left(error) => IO.pure(Left(error))
                          case Right(ops)  =>
                            GroupOps.fold(ops) match
                              case None        => IO.pure(Right(None))
                              case Some(state) =>
                                val record = GroupRecord(
                                  id = state.id,
                                  name = state.name,
                                  owner = state.owner,
                                  ops = ops,
                                  version = ops.size.toLong,
                                  dissolved = state.dissolved,
                                  createdAt = now,
                                  updatedAt = now
                                )
                                upsertSnapshot(runtime, record).map(_.map(_ => Some(record)))
            yield result
      }

  private def upsertSnapshot(runtime: StoreRuntime, record: GroupRecord): IO[Either[StorageError, Unit]] =
    val program =
      for
        sealedName <- sealName(runtime, record)
        remaining  <-
          sql"""UPDATE groups SET sealed_name = $sealedName, version = ${record.version}, dissolved = ${if record.dissolved then 1 else 0},
               |  updated_at = ${record.updatedAt}
               |WHERE id = ${record.id.toArray}""".stripMargin.update.run
        _          <-
          if remaining == 1 then FC.unit
          else sql"""INSERT INTO groups(id, owner_pub, sealed_name, version, dissolved, created_at, updated_at)
                 |VALUES (${record.id.toArray}, ${record.owner.bytes.toArray}, $sealedName, ${record.version},
                 |        ${if record.dissolved then 1 else 0}, ${record.createdAt}, ${record.updatedAt})""".stripMargin.update.run.void
      yield ()
    runtime.run(program)

  // ---- author sequence and watermarks ------------------------------------------------------------------------

  def nextAuthorSeq(runtime: StoreRuntime, groupId: ByteVector, user: Ed25519Public): IO[Either[StorageError, Long]] =
    runtime.run {
      sql"""INSERT INTO group_author_clock(group_id, user_pub, next_seq)
           |VALUES (${groupId.toArray}, ${user.bytes.toArray}, 1)
           |ON CONFLICT(group_id, user_pub) DO UPDATE SET next_seq = next_seq + 1
           |RETURNING next_seq""".stripMargin.query[Long].unique
    }

  def readWatermarks(runtime: StoreRuntime, groupId: ByteVector): IO[Either[StorageError, Map[Ed25519Public, Long]]] =
    runtime.run {
      sql"SELECT user_pub, baseline_seq FROM group_watermarks WHERE group_id = ${groupId.toArray}".stripMargin
        .query[(Array[Byte], Long)]
        .to[List]
        .flatMap(rows =>
          rows.traverse { case (raw, seq) =>
            fromEither(Ed25519Public.from(ByteVector.view(raw)).left.map(_ => StorageError.InvalidEnvelope)).map(_ -> seq)
          }
        )
        .map(_.toMap)
    }

  def writeWatermarks(groupId: ByteVector, values: Map[Ed25519Public, Long]): ConnectionIO[Unit] =
    values.toVector.foldLeft(FC.unit) { case (acc, (user, seq)) =>
      acc.flatMap(_ =>
        sql"""INSERT INTO group_watermarks(group_id, user_pub, baseline_seq) VALUES (${groupId.toArray}, ${user.bytes.toArray}, $seq)
             |ON CONFLICT(group_id, user_pub) DO UPDATE SET baseline_seq = excluded.baseline_seq""".stripMargin.update.run.void
      )
    }

  def watermarks(runtime: StoreRuntime, groupId: ByteVector, values: Map[Ed25519Public, Long]): IO[Either[StorageError, Unit]] =
    runtime.run(writeWatermarks(groupId, values))

  /** Highest author sequence this instance has used in the group, i.e. what a member joining now must not be able to fetch later. */
  def maxAuthorSeq(runtime: StoreRuntime, groupId: ByteVector, user: Ed25519Public): IO[Either[StorageError, Long]] =
    runtime.run {
      sql"SELECT next_seq FROM group_author_clock WHERE group_id = ${groupId.toArray} AND user_pub = ${user.bytes.toArray}".stripMargin
        .query[Long]
        .option
        .map(_.getOrElse(0L))
    }

  def writeJoinBaselines(groupId: ByteVector, values: Map[Ed25519Public, Long]): ConnectionIO[Unit] =
    values.toVector.foldLeft(FC.unit) { case (acc, (member, seq)) =>
      acc.flatMap(_ => sql"""INSERT OR IGNORE INTO group_join_baselines(group_id, member_pub, self_seq)
             |VALUES (${groupId.toArray}, ${member.bytes.toArray}, $seq)""".stripMargin.update.run.void)
    }

  def readJoinBaselines(runtime: StoreRuntime, groupId: ByteVector): IO[Either[StorageError, Map[Ed25519Public, Long]]] =
    runtime.run {
      sql"SELECT member_pub, self_seq FROM group_join_baselines WHERE group_id = ${groupId.toArray}".stripMargin
        .query[(Array[Byte], Long)]
        .to[List]
        .flatMap(rows =>
          rows.traverse { case (raw, seq) =>
            fromEither(Ed25519Public.from(ByteVector.view(raw)).left.map(_ => StorageError.InvalidEnvelope)).map(_ -> seq)
          }
        )
        .map(_.toMap)
    }

  // ---- group messages ----------------------------------------------------------------------------------------

  /** Claim an inbound logical message. Returns the existing message id when the `(group, author, device, seq)` was already stored. */
  def claimInbound(
    insert: GroupMessageInsert,
    messageId: Long,
    now: Long,
    author: Ed25519Public,
    device: Ed25519Public
  ): ConnectionIO[Option[Long]] =
    sql"""INSERT OR IGNORE INTO group_received(group_id, author_pub, device_pub, author_seq, message_id, received_at)
         |VALUES (${insert.groupId.toArray}, ${author.bytes.toArray}, ${device.bytes.toArray}, ${insert.authorSeq}, $messageId, $now)""".stripMargin.update.run
      .flatMap { changed =>
        if changed == 1 then FC.pure(None)
        else
          sql"""SELECT message_id FROM group_received
               |WHERE group_id = ${insert.groupId.toArray} AND author_pub = ${author.bytes.toArray}
               |  AND device_pub = ${device.bytes.toArray} AND author_seq = ${insert.authorSeq}""".stripMargin
            .query[Long]
            .option
            .map(_.orElse(Some(messageId)))
      }

  def insertMessageMeta(
    insert: GroupMessageInsert,
    messageId: Long,
    now: Long,
    author: Ed25519Public,
    device: Ed25519Public
  ): ConnectionIO[Unit] =
    sql"""INSERT INTO group_messages(message_id, group_id, author_pub, device_pub, author_seq, kind, direction, created_at)
         |VALUES ($messageId, ${insert.groupId.toArray}, ${author.bytes.toArray}, ${device.bytes.toArray}, ${insert.authorSeq},
         |        ${GroupKind.code(insert.kind)}, ${GroupMessageDirection.code(insert.direction)}, $now)""".stripMargin.update.run.void

  def deleteMessageRow(messageId: Long): ConnectionIO[Unit] =
    sql"DELETE FROM messages WHERE id = $messageId".update.run.void

  def loadMessageMeta(runtime: StoreRuntime, messageId: Long): IO[Either[StorageError, Option[GroupMessageMeta]]] =
    runtime.run {
      sql"""SELECT message_id, group_id, author_pub, device_pub, author_seq, kind, direction, created_at
           |FROM group_messages WHERE message_id = $messageId""".stripMargin
        .query[MessageMetaRow]
        .option
        .flatMap(_.traverse(decodeMeta))
    }

  def listAllMessageMeta(runtime: StoreRuntime): IO[Either[StorageError, Map[Long, GroupMessageMeta]]] =
    runtime.run(listAllMessageMetaProgram)

  private[store] def listAllMessageMetaProgram: ConnectionIO[Map[Long, GroupMessageMeta]] =
    sql"""SELECT message_id, group_id, author_pub, device_pub, author_seq, kind, direction, created_at
         |FROM group_messages""".stripMargin
      .query[MessageMetaRow]
      .to[List]
      .flatMap(rows => rows.traverse(decodeMeta).map(_.map(meta => meta.messageId -> meta).toMap))

  def listGroupMessages(runtime: StoreRuntime, groupId: ByteVector, limit: Int): IO[Either[StorageError, Vector[GroupMessageRow]]] =
    runtime.run {
      sql"""SELECT m.id, m.conversation_id, m.session_id, m.author_pub, m.device_pub, m.seq, m.body, m.wire, m.state, m.created_at, m.attempts,
           |       g.author_seq, g.kind, g.direction
           |FROM messages m JOIN group_messages g ON g.message_id = m.id
           |WHERE g.group_id = ${groupId.toArray} AND m.state != ${MessageState.code(MessageState.Deleted)}
           |ORDER BY m.created_at DESC, m.id DESC LIMIT $limit""".stripMargin
        .query[GroupMessageJoinRow]
        .to[List]
        .flatMap(rows => rows.traverse(decodeGroupMessage(runtime, groupId, _)).map(_.toVector))
    }

  /** Removes this machine's message rows for one group. Ops, watermarks, join baselines, the author clock and the `group_received` dedupe keys
    * stay: sequences cannot rewind, membership survives, and a re-delivered frame is still recognised as already seen (ADR-0019 §9).
    */
  def deleteHistory(runtime: StoreRuntime, groupId: ByteVector): IO[Either[StorageError, Unit]] =
    runtime.run {
      val group = groupId.toArray
      sql"DELETE FROM messages WHERE id IN (SELECT message_id FROM group_messages WHERE group_id = $group)".stripMargin.update.run *>
        sql"DELETE FROM group_messages WHERE group_id = $group".stripMargin.update.run.void
    }

  /** Every stored author sequence, inbound and outbound: a snapshot watermark must tell a new member what the author had already written, or
    * pre-join messages become resendable.
    */
  def listAuthorSeqs(runtime: StoreRuntime, groupId: ByteVector): IO[Either[StorageError, Map[(Ed25519Public, Ed25519Public), Vector[Long]]]] =
    runtime.run {
      sql"""SELECT author_pub, device_pub, author_seq FROM group_messages
           |WHERE group_id = ${groupId.toArray}
           |ORDER BY author_pub, device_pub, author_seq""".stripMargin
        .query[(Array[Byte], Array[Byte], Long)]
        .to[List]
        .flatMap(rows =>
          rows.traverse { case (authorRaw, deviceRaw, seq) =>
            for
              author <- fromEither(Ed25519Public.from(ByteVector.view(authorRaw)).left.map(_ => StorageError.InvalidEnvelope))
              device <- fromEither(Ed25519Public.from(ByteVector.view(deviceRaw)).left.map(_ => StorageError.InvalidEnvelope))
            yield ((author, device), seq)
          }
        )
        .map(_.groupMap(_._1)(_._2).view.mapValues(_.toVector).toMap)
    }

  // ---- invites -----------------------------------------------------------------------------------------------

  def createInvite(runtime: StoreRuntime, record: GroupInviteRecord): IO[Either[StorageError, Unit]] =
    runtime.run {
      val aad = inviteAad(record)
      FC.delay(StoreCrypto.randomNonceUnsafe()).flatMap { nonce =>
        fromEither(StoreCrypto.seal(runtime.keys.chatGroupKey, nonce, aad, inviteMeta(record))).flatMap { sealedMeta =>
          sql"""INSERT INTO group_invites(invite_id, group_id, direction, peer_user_pub, state, sealed_meta, created_at, updated_at)
               |VALUES (${record.inviteId.toArray}, ${record.groupId.toArray}, ${GroupInviteDirection.code(record.direction)},
               |        ${record.peerUserPub.bytes.toArray}, ${GroupInviteState.code(
                record.state
              )}, $sealedMeta, ${record.createdAt}, ${record.updatedAt})""".stripMargin.update.run
            .map(_ == 1)
            .flatMap(if _ then FC.unit else Sql.abort(StorageError.StorageFailure))
        }
      }
    }

  def loadInvite(runtime: StoreRuntime, inviteId: ByteVector): IO[Either[StorageError, GroupInviteRecord]] =
    runtime.run {
      inviteRow(inviteId).flatMap {
        case None        => Sql.abort(StorageError.NotFound("group-invite"))
        case Some(value) => decodeInvite(runtime, value)
      }
    }

  def listInvites(runtime: StoreRuntime, direction: GroupInviteDirection): IO[Either[StorageError, Vector[GroupInviteRecord]]] =
    runtime.run {
      sql"""SELECT invite_id, group_id, direction, peer_user_pub, state, sealed_meta, created_at, updated_at
           |FROM group_invites WHERE direction = ${GroupInviteDirection.code(direction)} ORDER BY created_at DESC""".stripMargin
        .query[InviteRow]
        .to[List]
        .flatMap(rows => rows.traverse(decodeInvite(runtime, _)).map(_.toVector))
    }

  def updateInviteState(runtime: StoreRuntime, inviteId: ByteVector, state: GroupInviteState, now: Long): IO[Either[StorageError, Boolean]] =
    runtime.run {
      sql"UPDATE group_invites SET state = ${GroupInviteState.code(state)}, updated_at = $now WHERE invite_id = ${inviteId.toArray}".stripMargin.update.run
        .map(_ == 1)
    }

  // ---- blocks ------------------------------------------------------------------------------------------------

  def block(runtime: StoreRuntime, groupId: ByteVector, user: Ed25519Public, now: Long): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"""INSERT OR IGNORE INTO group_blocks(group_id, user_pub, created_at) VALUES (${groupId.toArray}, ${user.bytes.toArray}, $now)""".stripMargin.update.run.void
    }

  def unblock(runtime: StoreRuntime, groupId: ByteVector, user: Ed25519Public): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"DELETE FROM group_blocks WHERE group_id = ${groupId.toArray} AND user_pub = ${user.bytes.toArray}".stripMargin.update.run.void
    }

  def blockGlobal(runtime: StoreRuntime, user: Ed25519Public, now: Long): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"""INSERT OR IGNORE INTO group_global_blocks(user_pub, created_at) VALUES (${user.bytes.toArray}, $now)""".stripMargin.update.run.void
    }

  def unblockGlobal(runtime: StoreRuntime, user: Ed25519Public): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"DELETE FROM group_global_blocks WHERE user_pub = ${user.bytes.toArray}".stripMargin.update.run.void
    }

  def listGlobalBlocks(runtime: StoreRuntime): IO[Either[StorageError, Set[Ed25519Public]]] =
    runtime.run {
      sql"SELECT user_pub FROM group_global_blocks".stripMargin
        .query[Array[Byte]]
        .to[List]
        .flatMap(rows =>
          rows
            .traverse(raw => fromEither(Ed25519Public.from(ByteVector.view(raw)).left.map(_ => StorageError.InvalidEnvelope)))
            .map(_.toSet)
        )
    }

  def listBlocks(runtime: StoreRuntime): IO[Either[StorageError, Map[ByteVector, Set[Ed25519Public]]]] =
    runtime.run {
      sql"SELECT group_id, user_pub FROM group_blocks".stripMargin
        .query[(Array[Byte], Array[Byte])]
        .to[List]
        .flatMap(rows =>
          rows.traverse { case (groupRaw, userRaw) =>
            fromEither(Ed25519Public.from(ByteVector.view(userRaw)).left.map(_ => StorageError.InvalidEnvelope))
              .map(user => (ByteVector.view(groupRaw), user))
          }
        )
        .map(_.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap)
    }

  // ---- codecs ------------------------------------------------------------------------------------------------

  private def sealName(runtime: StoreRuntime, record: GroupRecord): ConnectionIO[Array[Byte]] =
    FC.delay(StoreCrypto.randomNonceUnsafe()).flatMap { nonce =>
      val aad = StoreCrypto.aad("yochat-store/group-name/v1", record.id)
      fromEither(StoreCrypto.seal(runtime.keys.chatGroupKey, nonce, aad, Crypto.text(record.name)))
    }

  private def decodeGroup(runtime: StoreRuntime, row: GroupRow): ConnectionIO[GroupRecord] =
    for
      owner <- fromEither(Ed25519Public.from(ByteVector.view(row.ownerPub)).left.map(_ => StorageError.InvalidEnvelope))
      aad    = StoreCrypto.aad("yochat-store/group-name/v1", ByteVector.view(row.id))
      name  <- fromEither(StoreCrypto.open(runtime.keys.chatGroupKey, aad, row.sealedName)).flatMap(raw => fromEither(decodeUtf8(raw)))
      ops   <- loadOpsProgram(runtime, ByteVector.view(row.id))
    yield GroupRecord(
      ByteVector.view(row.id),
      name,
      owner,
      ops,
      row.version,
      row.dissolved == 1,
      row.createdAt,
      row.updatedAt
    )

  private def loadOpsProgram(runtime: StoreRuntime, groupId: ByteVector): ConnectionIO[Vector[GroupOp]] =
    sql"SELECT op_id, sealed_op FROM group_ops WHERE group_id = ${groupId.toArray} ORDER BY lamport, op_id".stripMargin
      .query[(Array[Byte], Array[Byte])]
      .to[List]
      .flatMap(rows =>
        rows.traverse { case (opIdRaw, sealedOp) =>
          val aad = StoreCrypto.aad("yochat-store/group-op/v1", groupId, ByteVector.view(opIdRaw))
          fromEither(StoreCrypto.open(runtime.keys.chatGroupKey, aad, sealedOp))
            .flatMap(raw => fromEither(GroupOps.decode(raw).left.map(_ => StorageError.InvalidEnvelope)))
        }
      )
      .map(_.toVector)

  private def decodeMeta(row: MessageMetaRow): ConnectionIO[GroupMessageMeta] =
    for
      author    <- fromEither(Ed25519Public.from(ByteVector.view(row.authorPub)).left.map(_ => StorageError.InvalidEnvelope))
      device    <- fromEither(Ed25519Public.from(ByteVector.view(row.devicePub)).left.map(_ => StorageError.InvalidEnvelope))
      kind      <- fromEither(GroupKind.fromCode(row.kind).left.map(_ => StorageError.InvalidEnvelope))
      direction <- fromEither(GroupMessageDirection.fromCode(row.direction).left.map(_ => StorageError.InvalidEnvelope))
    yield GroupMessageMeta(row.messageId, ByteVector.view(row.groupId), author, device, row.authorSeq, kind, direction, row.createdAt)

  private def decodeGroupMessage(runtime: StoreRuntime, groupId: ByteVector, row: GroupMessageJoinRow): ConnectionIO[GroupMessageRow] =
    for
      author  <- fromEither(Ed25519Public.from(ByteVector.view(row.authorPub)).left.map(_ => StorageError.InvalidEnvelope))
      device  <- fromEither(Ed25519Public.from(ByteVector.view(row.devicePub)).left.map(_ => StorageError.InvalidEnvelope))
      kind    <- fromEither(GroupKind.fromCode(row.kind).left.map(_ => StorageError.InvalidEnvelope))
      dir     <- fromEither(GroupMessageDirection.fromCode(row.direction).left.map(_ => StorageError.InvalidEnvelope))
      state   <- fromEither(MessageState.fromCode(row.state).left.map(_ => StorageError.InvalidEnvelope))
      session <- fromEither(yochat.core.SessionId.from(ByteVector.view(row.sessionId)).left.map(_ => StorageError.InvalidEnvelope))
      body    <- fromEither(
                   StoreCrypto.open(
                     runtime.keys.messageKey(session),
                     StoreCrypto.messageAad(
                       ByteVector.view(row.conversationId),
                       session.bytes,
                       author.bytes,
                       device.bytes,
                       row.seq,
                       StoreCrypto.wireHash(ByteVector.view(row.wire))
                     ),
                     row.body
                   )
                 )
    yield GroupMessageRow(
      GroupMessageMeta(row.id, groupId, author, device, row.authorSeq, kind, dir, row.createdAt),
      body,
      state
    )

  private def inviteMeta(record: GroupInviteRecord): ByteVector =
    val writer = CodecWriter().u8(1).u64(record.expiresAt).u32(record.ops.size.toLong)
    record.ops.foreach(op => writer.bytes(GroupOps.encode(op)))
    writer.u32(record.watermarks.size.toLong)
    record.watermarks.toVector.sortBy(_._1.bytes.toHex).foreach { case (user, seq) => writer.fixed(user.bytes).u64(seq) }
    writer.result

  private def decodeInviteMeta(bytes: ByteVector): Either[StorageError, (Vector[GroupOp], Map[Ed25519Public, Long], Long)] =
    val reader = CodecReader(bytes)
    for
      (version, r1)   <- reader.u8
      _               <- if version == 1 then Right(()) else Left(StorageError.InvalidEnvelope)
      (expiresAt, r2) <- r1.u64
      (opCount, r3)   <- r2.u32
      _               <- if opCount <= MaxOpsPerGroup.toLong then Right(()) else Left(StorageError.InvalidEnvelope)
      (ops, r4)       <- readOps(r3, opCount.toInt)
      (markCount, r5) <- r4.u32
      _               <- if markCount <= MaxWatermarks.toLong then Right(()) else Left(StorageError.InvalidEnvelope)
      (marks, r6)     <- readWatermarks(r5, markCount.toInt)
      _               <- r6.finish
    yield (ops, marks, expiresAt)

  private def readOps(reader: CodecReader, count: Int): Either[StorageError, (Vector[GroupOp], CodecReader)] =
    (0 until count).foldLeft[Either[StorageError, (Vector[GroupOp], CodecReader)]](Right((Vector.empty, reader))) { case (acc, _) =>
      acc.flatMap { case (values, current) =>
        current.bytes(2_048).flatMap { case (raw, next) =>
          GroupOps.decode(raw).left.map(_ => StorageError.InvalidEnvelope).map(op => (values :+ op, next))
        }
      }
    }

  private def readWatermarks(reader: CodecReader, count: Int): Either[StorageError, (Map[Ed25519Public, Long], CodecReader)] =
    (0 until count).foldLeft[Either[StorageError, (Map[Ed25519Public, Long], CodecReader)]](Right((Map.empty, reader))) { case (acc, _) =>
      acc.flatMap { case (values, current) =>
        for
          (raw, r1) <- current.fixed(32)
          user      <- Ed25519Public.from(raw).left.map(_ => StorageError.InvalidEnvelope)
          (seq, r2) <- r1.u64
        yield (values.updated(user, seq), r2)
      }
    }

  private def inviteAad(record: GroupInviteRecord): ByteVector =
    StoreCrypto.aad(
      "yochat-store/group-invite/v1",
      record.inviteId,
      ByteVector(GroupInviteDirection.code(record.direction).toByte)
    )

  private def decodeUtf8(raw: ByteVector): Either[StorageError, String] =
    Right(new String(raw.toArray, java.nio.charset.StandardCharsets.UTF_8))

  private def inviteRow(inviteId: ByteVector): ConnectionIO[Option[InviteRow]] =
    sql"""SELECT invite_id, group_id, direction, peer_user_pub, state, sealed_meta, created_at, updated_at
         |FROM group_invites WHERE invite_id = ${inviteId.toArray}""".stripMargin
      .query[InviteRow]
      .option

  private def decodeInvite(runtime: StoreRuntime, row: InviteRow): ConnectionIO[GroupInviteRecord] =
    for
      direction <- fromEither(GroupInviteDirection.fromCode(row.direction).left.map(_ => StorageError.InvalidEnvelope))
      peer      <- fromEither(Ed25519Public.from(ByteVector.view(row.peerUserPub)).left.map(_ => StorageError.InvalidEnvelope))
      state     <- fromEither(GroupInviteState.fromCode(row.state).left.map(_ => StorageError.InvalidEnvelope))
      opened    <- fromEither(
                     StoreCrypto.open(
                       runtime.keys.chatGroupKey,
                       StoreCrypto.aad(
                         "yochat-store/group-invite/v1",
                         ByteVector.view(row.inviteId),
                         ByteVector(direction match
                           case GroupInviteDirection.Incoming => 1.toByte
                           case GroupInviteDirection.Outgoing => 2.toByte)
                       ),
                       row.sealedMeta
                     )
                   )
      decoded   <- fromEither(decodeInviteMeta(opened))
    yield GroupInviteRecord(
      ByteVector.view(row.inviteId),
      ByteVector.view(row.groupId),
      direction,
      peer,
      state,
      decoded._1,
      decoded._2,
      decoded._3,
      row.createdAt,
      row.updatedAt
    )

  private def rowGroup(id: ByteVector): ConnectionIO[Option[GroupRow]] =
    sql"""SELECT id, owner_pub, sealed_name, version, dissolved, created_at, updated_at
         |FROM groups WHERE id = ${id.toArray}""".stripMargin
      .query[GroupRow]
      .option

  private def fromEither[A](value: Either[StorageError, A]): ConnectionIO[A] =
    value match
      case Right(result) => FC.pure(result)
      case Left(error)   => Sql.abort(error)

  final private case class GroupRow(
    id: Array[Byte],
    ownerPub: Array[Byte],
    sealedName: Array[Byte],
    version: Long,
    dissolved: Int,
    createdAt: Long,
    updatedAt: Long
  )

  final private case class InviteRow(
    inviteId: Array[Byte],
    groupId: Array[Byte],
    direction: Int,
    peerUserPub: Array[Byte],
    state: Int,
    sealedMeta: Array[Byte],
    createdAt: Long,
    updatedAt: Long
  )

  final private case class MessageMetaRow(
    messageId: Long,
    groupId: Array[Byte],
    authorPub: Array[Byte],
    devicePub: Array[Byte],
    authorSeq: Long,
    kind: Int,
    direction: Int,
    createdAt: Long
  )

  final private case class GroupMessageJoinRow(
    id: Long,
    conversationId: Array[Byte],
    sessionId: Array[Byte],
    authorPub: Array[Byte],
    devicePub: Array[Byte],
    seq: Long,
    body: Array[Byte],
    wire: Array[Byte],
    state: Int,
    createdAt: Long,
    attempts: Int,
    authorSeq: Long,
    kind: Int,
    direction: Int
  )
