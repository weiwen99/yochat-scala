package yochat.server

import java.security.SecureRandom
import java.time.Clock

import scala.concurrent.duration.*

import cats.effect.IO
import scodec.bits.ByteVector
import ujson.Value

import yochat.core.{
  Crypto,
  DataPayload,
  Ed25519Public,
  GroupAddProof,
  GroupControl,
  GroupEnvelope,
  GroupEvent,
  GroupKind,
  GroupOp,
  GroupOps,
  GroupRole,
  GroupState
}
import yochat.core.app.LocalIdentity
import yochat.core.s2.PeerDeviceRole
import yochat.store.{GroupInviteDirection, GroupInviteRecord, GroupInviteState, GroupMessageRow, GroupRecord, MessageState, StorageError, Store}

/** S6 server-side group chat: membership log, invites, fanout, gaps and resend (ADR-0018/0019). */
final class GroupService private (
  store: Store,
  gateway: GroupGateway,
  identity: LocalIdentity,
  clock: Clock,
  onState: IO[Unit],
  mutex: cats.effect.std.Semaphore[IO]
):

  private val secureRandom = new SecureRandom()

  private def userPub: Ed25519Public   = identity.user.publicKey
  private def devicePub: Ed25519Public = identity.device.publicKey
  private def userPrivate              = identity.user.privateKey
  private def now: Long                = clock.millis()

  // ---- creation and invites -----------------------------------------------------------------------------------

  def create(name: String, invitees: Vector[Ed25519Public]): IO[Either[ServiceError, GroupRecord]] =
    for
      contacts <- store.listContacts.map(_.getOrElse(Nil))
      active    = contacts.filter(_.isActive).map(_.userPub).toSet
      distinct  = invitees.distinct
      result   <- if distinct.size != invitees.size then IO.pure(Left(ServiceError.BadRequest("group:duplicate-invitee")))
                  else if distinct.size + 1 > GroupOps.MaxMembers then IO.pure(Left(ServiceError.BadRequest("group:full")))
                  else if distinct.exists(member => !active.contains(member)) then IO.pure(Left(ServiceError.BadRequest("group:not-contact")))
                  else
                    GroupOps.validateName(name) match
                      case Left(_)      => IO.pure(Left(ServiceError.BadRequest("group:bad-name")))
                      case Right(clean) =>
                        val groupId = randomBytes(GroupOps.GroupIdLength)
                        val opId    = randomBytes(GroupOps.OpIdLength)
                        GroupOps.create(groupId, opId, userPub, devicePub, 1L, clean, userPrivate) match
                          case Left(_)       => IO.pure(Left(ServiceError.BadRequest("group:bad-name")))
                          case Right(create) =>
                            for
                              created <- store.createGroup(GroupRecord(groupId, clean, userPub, Vector.empty, 0L, false, now, now))
                              synced  <- created match
                                           case Left(error)  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                                           case Right(value) =>
                                             store
                                               .syncGroupOps(groupId, Vector(create), now)
                                               .flatMap {
                                                 case Left(error)      => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                                                 case Right(None)      => IO.pure(Left(ServiceError.StoreFailed("group-fold")))
                                                 case Right(Some(rec)) =>
                                                   distinct
                                                     .foldLeft(IO.pure[Either[ServiceError, Unit]](Right(()))) { (acc, invitee) =>
                                                       acc.flatMap {
                                                         case Left(error)  => IO.pure(Left(error))
                                                         case Right(value) =>
                                                           currentWatermarks(rec).flatMap {
                                                             case Left(error)  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                                                             case Right(marks) =>
                                                               inviteInternal(rec, invitee, rec.ops, marks).map(_.map(_ => value))
                                                           }
                                                       }
                                                     }
                                                     .map(_.map(_ => rec))
                                               }
                            yield synced
    yield result

  def invite(groupId: ByteVector, invitee: Ed25519Public): IO[Either[ServiceError, Unit]] =
    withGroup(groupId) { record =>
      fold(record) match
        case None        => IO.pure(Left(ServiceError.NotFound))
        case Some(state) =>
          if state.dissolved then IO.pure(Left(ServiceError.BadRequest("group:dissolved")))
          else if !canManage(userPub, state) then IO.pure(Left(ServiceError.Forbidden("group:not-manager")))
          else if state.members.contains(invitee) then IO.pure(Left(ServiceError.BadRequest("group:already-member")))
          else if state.members.size >= GroupOps.MaxMembers then IO.pure(Left(ServiceError.BadRequest("group:full")))
          else if opBudgetExhausted(record) then IO.pure(Left(ServiceError.BadRequest("group:ops-full")))
          else
            store.listContacts.flatMap { contacts =>
              val active = contacts.getOrElse(Nil).filter(_.isActive).map(_.userPub).toSet
              if !active.contains(invitee) then IO.pure(Left(ServiceError.BadRequest("group:not-contact")))
              else
                store.listGroupInvites(GroupInviteDirection.Outgoing).flatMap {
                  case Left(error)   => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                  case Right(values) =>
                    val pending = values
                      .exists(value => value.groupId == groupId && value.peerUserPub == invitee && value.state == GroupInviteState.Pending)
                    if pending then IO.pure(Left(ServiceError.BadRequest("group:already-invited")))
                    else
                      currentWatermarks(record).flatMap {
                        case Left(error)  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                        case Right(marks) => inviteInternal(record, invitee, record.ops, marks)
                      }
                }
            }
    }

  def acceptInvite(inviteId: ByteVector): IO[Either[ServiceError, Unit]] =
    store.loadGroupInvite(inviteId).flatMap {
      case Left(error)   => IO.pure[Either[ServiceError, Unit]](Left(ServiceError.StoreFailed(error.code)))
      case Right(invite) =>
        if invite.direction != GroupInviteDirection.Incoming then
          IO.pure[Either[ServiceError, Unit]](Left(ServiceError.BadRequest("group:not-incoming")))
        else if invite.state != GroupInviteState.Pending then
          IO.pure[Either[ServiceError, Unit]](Left(ServiceError.BadRequest("group:invite-closed")))
        else if invite.expiresAt <= now then
          store
            .updateGroupInviteState(inviteId, GroupInviteState.Expired, now)
            .map(_ => Left(ServiceError.BadRequest("group:invite-expired")): Either[ServiceError, Unit])
        else
          mutualContactCheck(invite.ops).flatMap {
            case Left(error)  => IO.pure[Either[ServiceError, Unit]](Left(error))
            case Right(value) =>
              GroupControl.accept(invite.inviteId, invite.groupId, userPub, devicePub, now, userPrivate) match
                case Left(_)        => IO.pure[Either[ServiceError, Unit]](Left(ServiceError.BadRequest("group:bad-invite")))
                case Right(control) =>
                  sendControl(invite.peerUserPub, invite.groupId, GroupKind.InviteAccept, GroupControl.encode(control)).flatMap {
                    case Left(_)      => IO.pure[Either[ServiceError, Unit]](Left(ServiceError.SendRefused("unreachable")))
                    case Right(value) =>
                      store
                        .updateGroupInviteState(inviteId, GroupInviteState.Accepted, now)
                        .map {
                          case Right(_)    => Right(())
                          case Left(error) => Left(ServiceError.StoreFailed(error.code))
                        }
                  }
          }
    }

  def rejectInvite(inviteId: ByteVector): IO[Either[ServiceError, Unit]] =
    store.loadGroupInvite(inviteId).flatMap {
      case Left(error)   => IO.pure[Either[ServiceError, Unit]](Left(ServiceError.StoreFailed(error.code)))
      case Right(invite) =>
        if invite.direction != GroupInviteDirection.Incoming || invite.state != GroupInviteState.Pending then
          IO.pure[Either[ServiceError, Unit]](Left(ServiceError.BadRequest("group:invite-closed")))
        else
          GroupControl.reject(invite.inviteId, invite.groupId, userPub, devicePub, now, userPrivate) match
            case Left(_)        => IO.pure[Either[ServiceError, Unit]](Left(ServiceError.BadRequest("group:bad-invite")))
            case Right(control) =>
              sendControl(invite.peerUserPub, invite.groupId, GroupKind.InviteReject, GroupControl.encode(control)).flatMap {
                case Left(_)      => IO.pure[Either[ServiceError, Unit]](Left(ServiceError.SendRefused("unreachable")))
                case Right(value) =>
                  store
                    .updateGroupInviteState(inviteId, GroupInviteState.Rejected, now)
                    .map {
                      case Right(_)    => Right(())
                      case Left(error) => Left(ServiceError.StoreFailed(error.code))
                    }
              }
    }

  private def inviteInternal(
    record: GroupRecord,
    invitee: Ed25519Public,
    ops: Vector[GroupOp],
    watermarks: Map[Ed25519Public, Long]
  ): IO[Either[ServiceError, Unit]] =
    val inviteId = randomBytes(GroupControl.InviteIdLength)
    val expires  = now + InviteTtlMs
    GroupControl.invite(inviteId, record.id, userPub, devicePub, expires, ops, watermarks, userPrivate) match
      case Left(_)        => IO.pure(Left(ServiceError.BadRequest("group:bad-invite")))
      case Right(control) =>
        store
          .createGroupInvite(
            GroupInviteRecord(
              inviteId,
              record.id,
              GroupInviteDirection.Outgoing,
              invitee,
              GroupInviteState.Pending,
              ops,
              watermarks,
              expires,
              now,
              now
            )
          )
          .flatMap {
            case Left(error)  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
            case Right(value) => sendControl(invitee, record.id, GroupKind.Invite, GroupControl.encode(control))
          }

  // ---- membership operations ----------------------------------------------------------------------------------

  def removeMember(groupId: ByteVector, target: Ed25519Public): IO[Either[ServiceError, Unit]] =
    mutate(groupId) { (record, state) =>
      if !canManage(userPub, state) then Left(ServiceError.Forbidden("group:not-manager"))
      else if target == state.owner then Left(ServiceError.Forbidden("group:owner"))
      else if !state.members.contains(target) then Left(ServiceError.BadRequest("group:not-member"))
      else
        GroupOps
          .remove(groupId, randomBytes(GroupOps.OpIdLength), userPub, devicePub, nextLamport(record), target, userPrivate)
          .left
          .map(_ => ServiceError.BadRequest("group:bad-op"))
    }

  def setRole(groupId: ByteVector, target: Ed25519Public, role: GroupRole): IO[Either[ServiceError, Unit]] =
    mutate(groupId) { (record, state) =>
      if userPub != state.owner then Left(ServiceError.Forbidden("group:owner-only"))
      else if target == state.owner then Left(ServiceError.Forbidden("group:owner"))
      else if !state.members.contains(target) then Left(ServiceError.BadRequest("group:not-member"))
      else if role == GroupRole.Owner then Left(ServiceError.BadRequest("group:owner"))
      else if opBudgetExhausted(record) then Left(ServiceError.BadRequest("group:ops-full"))
      else
        GroupOps
          .setRole(groupId, randomBytes(GroupOps.OpIdLength), userPub, devicePub, nextLamport(record), target, role, userPrivate)
          .left
          .map(_ => ServiceError.BadRequest("group:bad-op"))
    }

  def rename(groupId: ByteVector, name: String): IO[Either[ServiceError, Unit]] =
    mutate(groupId) { (record, state) =>
      if !canManage(userPub, state) then Left(ServiceError.Forbidden("group:not-manager"))
      else if opBudgetExhausted(record) then Left(ServiceError.BadRequest("group:ops-full"))
      else
        GroupOps.validateName(name) match
          case Left(_)  => Left(ServiceError.BadRequest("group:bad-name"))
          case Right(_) =>
            GroupOps
              .rename(groupId, randomBytes(GroupOps.OpIdLength), userPub, devicePub, nextLamport(record), name, userPrivate)
              .left
              .map(_ => ServiceError.BadRequest("group:bad-op"))
    }

  def leave(groupId: ByteVector): IO[Either[ServiceError, Unit]] =
    mutate(groupId) { (record, state) =>
      if userPub == state.owner then Left(ServiceError.Forbidden("group:owner-dissolve"))
      else
        GroupOps
          .leave(groupId, randomBytes(GroupOps.OpIdLength), userPub, devicePub, nextLamport(record), userPrivate)
          .left
          .map(_ => ServiceError.BadRequest("group:bad-op"))
    }

  def dissolve(groupId: ByteVector): IO[Either[ServiceError, Unit]] =
    mutate(groupId) { (record, state) =>
      if userPub != state.owner then Left(ServiceError.Forbidden("group:owner-only"))
      else
        GroupOps
          .dissolve(groupId, randomBytes(GroupOps.OpIdLength), userPub, devicePub, nextLamport(record), userPrivate)
          .left
          .map(_ => ServiceError.BadRequest("group:bad-op"))
    }

  private def mutate(groupId: ByteVector)(build: (GroupRecord, GroupState) => Either[ServiceError, GroupOp]): IO[Either[ServiceError, Unit]] =
    withGroup(groupId) { record =>
      fold(record) match
        case None        => IO.pure(Left(ServiceError.NotFound))
        case Some(state) =>
          if state.dissolved then IO.pure(Left(ServiceError.BadRequest("group:dissolved")))
          else if !state.members.contains(userPub) then IO.pure(Left(ServiceError.Forbidden("group:not-member")))
          else
            build(record, state) match
              case Left(error) => IO.pure(Left(error))
              case Right(op)   =>
                val before = state.members.keySet
                store.syncGroupOps(groupId, Vector(op), now).flatMap {
                  case Left(error)       => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                  case Right(None)       => IO.pure(Left(ServiceError.StoreFailed("group-fold")))
                  case Right(Some(next)) =>
                    val (nextState, ignored) = GroupOps.foldTracked(next.ops)
                    val after                = nextState.map(_.members.keySet).getOrElse(before)
                    recordJoinBaselines(groupId, before, after) *> broadcast(next, (before ++ after).toVector).map {
                      case Left(error) => Left(error)
                      case Right(_)    =>
                        if ignored.contains(op.opId) then Left(ServiceError.BadRequest("group:op-ignored")) else Right(())
                    }
                }
    }

  // ---- chat ---------------------------------------------------------------------------------------------------

  def sendChat(groupId: ByteVector, body: String): IO[Either[ServiceError, Value]] =
    withGroup(groupId) { record =>
      fold(record) match
        case None        => IO.pure(Left(ServiceError.NotFound))
        case Some(state) =>
          val bytes = Crypto.text(body)
          if state.dissolved then IO.pure(Left(ServiceError.BadRequest("group:dissolved")))
          else if !state.members.contains(userPub) then IO.pure(Left(ServiceError.Forbidden("group:not-member")))
          else if body.trim.isEmpty then IO.pure(Left(ServiceError.BadRequest("group:empty")))
          else if bytes.size > DataPayload.MaxBodyBytes.toLong then IO.pure(Left(ServiceError.BadRequest("group:too-large")))
          else
            store.groupNextAuthorSeq(groupId, userPub).flatMap {
              case Left(error) => IO.pure(Left(ServiceError.StoreFailed(error.code)))
              case Right(seq)  =>
                val recipients = state.members.keySet - userPub
                recipients.toVector
                  .foldLeft(IO.pure[Either[ServiceError, Vector[(Ed25519Public, Long)]]](Right(Vector.empty))) { (acc, member) =>
                    acc.flatMap {
                      case Left(error) => IO.pure(Left(error))
                      case Right(sent) =>
                        sendChatTo(groupId, member, bytes, seq).map {
                          case Left(_)   => Right(sent)
                          case Right(id) => Right(sent :+ (member -> id))
                        }
                    }
                  }
                  .map {
                    case Left(error) => Left(error)
                    case Right(sent) =>
                      val unreachable = recipients.toVector.filterNot(member => sent.exists(_._1 == member))
                      Right(
                        ujson.Obj(
                          "authorSeq"   -> ujson.Num(seq.toDouble),
                          "sent"        -> ujson.Num(sent.size),
                          "unreachable" -> ujson.Arr(unreachable.map(member => ujson.Str(member.bytes.toHex))*)
                        )
                      )
                  }
            }
    }

  private def sendChatTo(groupId: ByteVector, member: Ed25519Public, body: ByteVector, authorSeq: Long): IO[Either[String, Long]] =
    conversationFor(member).flatMap {
      case Left(error)       => IO.pure(Left(error.code))
      case Right(None)       => IO.pure(Left("unreachable"))
      case Right(Some(conv)) =>
        gateway
          .send(conv, body, GroupEnvelope(groupId, GroupKind.Chat, authorSeq))
          .attempt
          .map {
            case Right(id) => Right(id)
            case Left(_)   => Left("unreachable")
          }
    }

  // ---- inbound control handling -------------------------------------------------------------------------------

  def handleInbound(group: GroupEnvelope, body: ByteVector): IO[Unit] =
    mutex.permit.use(_ => handleInboundLocked(group, body))

  private def handleInboundLocked(group: GroupEnvelope, body: ByteVector): IO[Unit] =
    if group.kind == GroupKind.Chat then IO.unit
    else
      GroupControl.decode(group.kind, body) match
        case Left(_)        => IO.unit
        case Right(control) =>
          handleControl(group.groupId, control).attempt.void *> onState

  def reconcile(): IO[Unit] =
    store.listAllGroupMessageMeta.flatMap {
      case Left(_)      => IO.unit
      case Right(metas) =>
        metas.values.toVector
          .filter(_.kind != GroupKind.Chat)
          .foldLeft(IO.unit) { (acc, meta) =>
            acc *> store.messageById(meta.messageId).flatMap {
              case Right(Some(record)) =>
                GroupControl.decode(meta.kind, record.body) match
                  case Left(_)        => IO.unit
                  case Right(control) => handleControl(meta.groupId, control).attempt.void
              case _                   => IO.unit
            }
          }
    }

  private def handleControl(groupId: ByteVector, control: GroupControl): IO[Unit] =
    control match
      case value: GroupControl.Snapshot      => handleSnapshot(value)
      case value: GroupControl.Invite        => handleInvite(value)
      case value: GroupControl.Accept        => handleAccept(value)
      case value: GroupControl.Reject        => handleReject(value)
      case value: GroupControl.ResendRequest => handleResend(groupId, value)

  private def handleSnapshot(control: GroupControl.Snapshot): IO[Unit] =
    // A snapshot that carries the sender's own valid `leave` no longer lists the sender, so a plain membership check would reject exactly the
    // message that reports the leave.
    val senderLeft = control.ops.exists(op => op.kind == yochat.core.GroupOpKind.Leave && op.authorUser == control.senderUser)
    GroupOps.fold(control.ops) match
      case None                                                                      => IO.unit
      case Some(state) if !state.members.contains(control.senderUser) && !senderLeft => IO.unit
      case Some(_)                                                                   =>
        val before = store.loadGroup(control.groupId).map {
          case Right(record) => fold(record).map(_.members.keySet).getOrElse(Set.empty[Ed25519Public])
          case Left(_)       => Set.empty[Ed25519Public]
        }
        before.flatMap { previous =>
          store.syncGroupOps(control.groupId, control.ops, now).flatMap {
            case Right(Some(record)) =>
              val after = fold(record).map(_.members.keySet).getOrElse(previous)
              recordJoinBaselines(control.groupId, previous, after) *> {
                fold(record) match
                  case Some(current) if current.members.contains(userPub) =>
                    store.groupWatermarks(control.groupId).flatMap {
                      case Right(values) if values.isEmpty =>
                        val valid = control.watermarks.filter { case (member, _) => current.members.contains(member) }
                        store.putGroupWatermarks(control.groupId, valid).void
                      case _                               => IO.unit
                    }
                  case _                                                  => IO.unit
              }
            case _                   => IO.unit
          }
        }

  private def handleInvite(control: GroupControl.Invite): IO[Unit] =
    GroupOps.fold(control.ops) match
      case Some(state) if state.members.get(control.inviterUser).exists(role => role == GroupRole.Owner || role == GroupRole.Admin) =>
        store.loadGroupInvite(control.inviteId).flatMap {
          case Right(_) => IO.unit
          case Left(_)  =>
            store
              .createGroupInvite(
                GroupInviteRecord(
                  control.inviteId,
                  control.groupId,
                  GroupInviteDirection.Incoming,
                  control.inviterUser,
                  GroupInviteState.Pending,
                  control.ops,
                  control.watermarks,
                  control.expiresAt,
                  now,
                  now
                )
              )
              .void
        }
      case _                                                                                                                        => IO.unit

  private def handleAccept(control: GroupControl.Accept): IO[Unit] =
    store.loadGroupInvite(control.inviteId).flatMap {
      case Left(_)       => IO.unit
      case Right(invite)
          if invite.direction != GroupInviteDirection.Outgoing || invite.state != GroupInviteState.Pending ||
            invite.peerUserPub != control.user || invite.expiresAt <= now =>
        IO.unit
      case Right(invite) =>
        withGroup(invite.groupId) { record =>
          fold(record) match
            case Some(state) if state.members.contains(control.user) => IO.pure[Either[ServiceError, Unit]](Right(()))
            case Some(state) if canManage(userPub, state)            =>
              val proof = GroupAddProof(control.inviteId, control.signature)
              GroupOps.add(
                invite.groupId,
                randomBytes(GroupOps.OpIdLength),
                userPub,
                devicePub,
                nextLamport(record),
                control.user,
                proof,
                userPrivate
              ) match
                case Left(_)   => IO.pure[Either[ServiceError, Unit]](Left(ServiceError.BadRequest("group:bad-op")))
                case Right(op) =>
                  store
                    .syncGroupOps(invite.groupId, Vector(op), now)
                    .flatMap {
                      case Right(Some(next)) =>
                        val (nextState, ignored) = GroupOps.foldTracked(next.ops)
                        if ignored.contains(op.opId) || !nextState.exists(_.members.contains(control.user)) then
                          store.updateGroupInviteState(invite.inviteId, GroupInviteState.Failed, now).void
                        else
                          store.updateGroupInviteState(invite.inviteId, GroupInviteState.Accepted, now).void *>
                            recordJoinBaselines(invite.groupId, state.members.keySet, state.members.keySet + control.user) *>
                            broadcast(next, (state.members.keySet + control.user).toVector).void
                      case _                 => IO.unit
                    }
                    .as(Right(()): Either[ServiceError, Unit])
            case _                                                   => IO.pure[Either[ServiceError, Unit]](Right(()))
        }.void
    }

  private def handleReject(control: GroupControl.Reject): IO[Unit] =
    store.loadGroupInvite(control.inviteId).flatMap {
      case Right(invite) if invite.direction == GroupInviteDirection.Outgoing && invite.peerUserPub == control.user =>
        store.updateGroupInviteState(invite.inviteId, GroupInviteState.Rejected, now).void
      case _                                                                                                        => IO.unit
    }

  private def handleResend(groupId: ByteVector, control: GroupControl.ResendRequest): IO[Unit] =
    withGroup(groupId) { record =>
      fold(record) match
        case Some(state) if state.members.contains(control.requesterUser) && state.members.contains(userPub) =>
          store.groupJoinBaselines(groupId).flatMap {
            case Left(_)          => IO.pure(Right(()))
            case Right(baselines) =>
              val floor = baselines.getOrElse(control.requesterUser, 0L)
              val seqs  = control.seqs.filter(_ > floor).distinct
              if seqs.isEmpty then IO.pure(Right(()))
              else
                store.listGroupMessages(groupId, 1_000).flatMap {
                  case Left(_)     => IO.pure(Right(()))
                  case Right(rows) =>
                    val bySeq = rows
                      .filter(row => row.meta.authorPub == userPub && row.meta.kind == GroupKind.Chat && seqs.contains(row.meta.authorSeq))
                      .groupBy(_.meta.authorSeq)
                      .view
                      .mapValues(_.minBy(_.meta.messageId))
                      .toMap
                    seqs.foldLeft(IO.pure[Either[ServiceError, Unit]](Right(()))) { (acc, seq) =>
                      acc.flatMap {
                        case Left(error)  => IO.pure(Left(error))
                        case Right(value) =>
                          bySeq
                            .get(seq)
                            .fold(IO.pure[Either[ServiceError, Unit]](Right(value)))(row =>
                              sendChatTo(groupId, control.requesterUser, row.body, seq).void.map(_ => Right(value))
                            )
                      }
                    }
                }
          }
        case _                                                                                               => IO.pure(Right(()))
    }.void

  // ---- queries ------------------------------------------------------------------------------------------------

  def listJson: IO[Either[ServiceError, Value]] =
    store.listGroups.flatMap {
      case Left(error)   => IO.pure(Left(ServiceError.StoreFailed(error.code)))
      case Right(values) =>
        val visible = values.flatMap(record => fold(record).filter(_.members.contains(userPub)).map(state => (record, state)))
        visible
          .foldLeft(IO.pure[Either[ServiceError, Vector[Value]]](Right(Vector.empty))) { case (acc, (record, state)) =>
            acc.flatMap {
              case Left(error)  => IO.pure(Left(error))
              case Right(items) =>
                for
                  namesResult <- contactNames(state.members.keySet)
                  lastResult  <- store.listGroupMessages(record.id, 50)
                yield (namesResult, lastResult) match
                  case (Left(error), _)            => Left(ServiceError.StoreFailed(error.code))
                  case (_, Left(error))            => Left(ServiceError.StoreFailed(error.code))
                  case (Right(names), Right(last)) =>
                    val at = last.filter(_.meta.kind == GroupKind.Chat).map(_.meta.createdAt).maxOption.getOrElse(0L)
                    Right(
                      items :+ ujson.Obj(
                        "id"            -> record.id.toHex,
                        "name"          -> state.name,
                        "owner"         -> state.owner.bytes.toHex,
                        "selfRole"      -> state.members.get(userPub).map(roleName).getOrElse("none"),
                        "memberCount"   -> state.members.size,
                        "dissolved"     -> state.dissolved,
                        "lastMessageAt" -> ujson.Num(at.toDouble),
                        "members"       -> ujson.Arr(
                          state.members.toVector.map { case (member, role) =>
                            ujson.Obj(
                              "userPub"     -> member.bytes.toHex,
                              "role"        -> roleName(role),
                              "displayName" -> names.getOrElse(member, member.bytes.toHex.take(8))
                            )
                          }*
                        )
                      )
                    )
            }
          }
          .map(_.map(items => ujson.Arr(items*): Value))
    }

  def messages(groupId: ByteVector, limit: Int): IO[Either[ServiceError, Value]] =
    withGroup(groupId) { record =>
      fold(record) match
        case None                                            => IO.pure(Left(ServiceError.NotFound))
        case Some(state) if !state.members.contains(userPub) => IO.pure(Left(ServiceError.Forbidden("group:not-member")))
        case Some(state)                                     =>
          for
            rowsResult   <- store.listGroupMessages(groupId, math.min(math.max(limit, 1), 1_000))
            blocksResult <- store.groupBlocks
            globalResult <- store.groupGlobalBlocks
            marksResult  <- store.groupWatermarks(groupId)
            rendered     <- (rowsResult, blocksResult, globalResult, marksResult) match
                              case (Left(error), _, _, _)                                      => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                              case (_, Left(error), _, _)                                      => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                              case (_, _, Left(error), _)                                      => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                              case (_, _, _, Left(error))                                      => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                              case (Right(values), Right(blocks), Right(global), Right(marks)) =>
                                val chat = dedupe(values.filter(_.meta.kind == GroupKind.Chat))
                                contactNames(chat.map(_.meta.authorPub).toSet ++ state.members.keySet).map {
                                  case Left(error)  => Left(ServiceError.StoreFailed(error.code))
                                  case Right(names) =>
                                    val gaps =
                                      computeGaps(
                                        values,
                                        blocks.getOrElse(groupId, Set.empty) ++ global,
                                        marks
                                      )
                                    Right(
                                      ujson.Obj(
                                        "group"    -> groupJson(
                                          record,
                                          state,
                                          names,
                                          blocks.getOrElse(groupId, Set.empty),
                                          global
                                        ),
                                        "messages" -> ujson.Arr(chat.map(row => messageJson(row, names))*),
                                        "events"   -> ujson.Arr(GroupOps.events(record.ops).map(eventJson)*),
                                        "gaps"     -> ujson.Arr(gaps.map(gapJson)*)
                                      )
                                    ): Either[ServiceError, Value]
                                }
          yield rendered
    }

  /** Deletes this machine's copy of the group's messages. Ops, watermarks and the author clock stay, so sequences cannot rewind. Membership is
    * checked before anything is cancelled; pending outbound messages are cancelled and the runtime is given a bounded window to drop them, so a
    * late ACK cannot write to a deleted row.
    */
  def deleteHistory(groupId: ByteVector): IO[Either[ServiceError, Unit]] =
    withGroup(groupId) { record =>
      fold(record) match
        case Some(state) if state.members.contains(userPub) =>
          for
            ids     <- gateway.outgoingForGroup(groupId)
            _       <- ids.foldLeft(IO.unit)((acc, id) => acc *> gateway.cancelOutgoing(id))
            cleared <- awaitOutgoing(groupId, attempts = 40)
            result  <-
              if cleared then
                store.deleteGroupHistory(groupId).map {
                  case Left(error) => Left(ServiceError.StoreFailed(error.code))
                  case Right(_)    => Right(())
                }
              else IO.pure(Left(ServiceError.StoreFailed("group:outgoing-busy")))
          yield result
        case _                                              => IO.pure(Left(ServiceError.Forbidden("group:not-member")))
    }

  private def awaitOutgoing(groupId: ByteVector, attempts: Int): IO[Boolean] =
    gateway.outgoingForGroup(groupId).flatMap {
      case ids if ids.isEmpty => IO.pure(true)
      case _ if attempts <= 0 => IO.pure(false)
      case _                  => IO.sleep(50.millis) *> awaitOutgoing(groupId, attempts - 1)
    }

  def invites(): IO[Either[ServiceError, Value]] =
    store.listGroupInvites(GroupInviteDirection.Incoming).flatMap {
      case Left(error)   => IO.pure(Left(ServiceError.StoreFailed(error.code)))
      case Right(values) => IO.pure(Right(ujson.Arr(values.filter(_.state == GroupInviteState.Pending).map(inviteJson)*)))
    }

  def block(groupId: ByteVector, target: Ed25519Public, global: Boolean): IO[Either[ServiceError, Unit]] =
    if global then setGlobalBlock(groupId, target, blocked = true)
    else
      store.blockGroupPeer(groupId, target, now).flatMap {
        case Left(error) => IO.pure(Left(ServiceError.StoreFailed(error.code)))
        case Right(_)    => gateway.setBlock(groupId, target, blocked = true).as(Right(()))
      }

  def unblock(groupId: ByteVector, target: Ed25519Public, global: Boolean): IO[Either[ServiceError, Unit]] =
    if global then setGlobalBlock(groupId, target, blocked = false)
    else
      store.unblockGroupPeer(groupId, target).flatMap {
        case Left(error) => IO.pure(Left(ServiceError.StoreFailed(error.code)))
        case Right(_)    => gateway.setBlock(groupId, target, blocked = false).as(Right(()))
      }

  /** A group-global block is the dedicated `group_global_blocks` row (ADR-0020), not the S4 transport block, so the member's control messages
    * still arrive; the group only gates who may set it from a group context.
    */
  private def setGlobalBlock(groupId: ByteVector, target: Ed25519Public, blocked: Boolean): IO[Either[ServiceError, Unit]] =
    withGroup(groupId) { record =>
      fold(record) match
        case Some(state) if state.members.contains(userPub) =>
          val changed =
            if blocked then store.blockGlobalGroupPeer(target, now) else store.unblockGlobalGroupPeer(target)
          changed.flatMap {
            case Left(error) => IO.pure(Left(ServiceError.StoreFailed(error.code)))
            case Right(_)    => gateway.setGlobalGroupBlock(target, blocked).as(Right(()))
          }
        case _                                              => IO.pure(Left(ServiceError.Forbidden("group:not-member")))
    }

  def requestResend(groupId: ByteVector, author: Ed25519Public, seqs: Vector[Long]): IO[Either[ServiceError, Unit]] =
    withGroup(groupId) { record =>
      fold(record) match
        case Some(state) if state.members.contains(userPub) && state.members.contains(author) =>
          GroupControl.resend(groupId, userPub, devicePub, author, seqs, userPrivate) match
            case Left(_)        => IO.pure(Left(ServiceError.BadRequest("group:bad-resend")))
            case Right(control) => sendControl(author, groupId, GroupKind.ResendRequest, GroupControl.encode(control))
        case _                                                                                => IO.pure(Left(ServiceError.Forbidden("group:not-member")))
    }

  // ---- helpers ------------------------------------------------------------------------------------------------

  private def withGroup[A](groupId: ByteVector)(body: GroupRecord => IO[Either[ServiceError, A]]): IO[Either[ServiceError, A]] =
    store.loadGroup(groupId).flatMap {
      case Left(yochat.store.StorageError.NotFound(_)) => IO.pure(Left(ServiceError.NotFound))
      case Left(error)                                 => IO.pure(Left(ServiceError.StoreFailed(error.code)))
      case Right(record)                               => body(record)
    }

  private def fold(record: GroupRecord): Option[GroupState] = GroupOps.fold(record.ops)

  /** New members must not be able to fetch what this instance wrote before they joined, so remember its own author sequence at the moment each
    * membership add becomes visible. `INSERT OR IGNORE` keeps the earliest join for a re-added member.
    */
  private def recordJoinBaselines(groupId: ByteVector, before: Set[Ed25519Public], after: Set[Ed25519Public]): IO[Unit] =
    val joined = after -- before - userPub
    if joined.isEmpty then IO.unit
    else
      store.groupMaxAuthorSeq(groupId, userPub).flatMap {
        case Left(_)    => IO.unit
        case Right(seq) => store.putGroupJoinBaselines(groupId, joined.map(member => member -> seq).toMap).void
      }

  private def opBudgetExhausted(record: GroupRecord): Boolean =
    record.ops.count(op =>
      op.kind == yochat.core.GroupOpKind.Create || op.kind == yochat.core.GroupOpKind.Add ||
        op.kind == yochat.core.GroupOpKind.SetRole || op.kind == yochat.core.GroupOpKind.Rename
    ) >= GroupOps.MaxNonTerminalOps

  private def canManage(user: Ed25519Public, state: GroupState): Boolean =
    state.members.get(user).exists(role => role == GroupRole.Owner || role == GroupRole.Admin)

  private def nextLamport(record: GroupRecord): Long =
    record.ops.map(_.lamport).maxOption.getOrElse(0L) + 1L

  private def mutualContactCheck(ops: Vector[GroupOp]): IO[Either[ServiceError, Unit]] =
    GroupOps.fold(ops) match
      case None        => IO.pure(Left(ServiceError.BadRequest("group:bad-invite")))
      case Some(state) =>
        store.listContacts.map(_.getOrElse(Nil)).map { contacts =>
          val active  = contacts.filter(_.isActive).map(_.userPub).toSet
          val missing = state.members.keySet.filterNot(_ == userPub).filterNot(active.contains)
          if missing.isEmpty then Right(()) else Left(ServiceError.BadRequest("group:not-mutual-contact"))
        }

  private def broadcast(record: GroupRecord, recipients: Vector[Ed25519Public]): IO[Either[ServiceError, Unit]] =
    currentWatermarks(record).flatMap {
      case Left(error)  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
      case Right(marks) => broadcastWith(record, recipients, marks)
    }

  private def broadcastWith(
    record: GroupRecord,
    recipients: Vector[Ed25519Public],
    marks: Map[Ed25519Public, Long]
  ): IO[Either[ServiceError, Unit]] =
    GroupControl.snapshot(record.id, userPub, devicePub, record.ops, marks, userPrivate) match
      case Left(_)        => IO.pure(Left(ServiceError.BadRequest("group:bad-snapshot")))
      case Right(control) =>
        val bytes = GroupControl.encode(control)
        recipients.distinct.filterNot(_ == userPub).foldLeft(IO.pure[Either[ServiceError, Unit]](Right(()))) { (acc, member) =>
          acc.flatMap {
            case Left(error)  =>
              sendControl(member, record.id, GroupKind.Snapshot, bytes).map(_ => Left(error))
            case Right(value) => sendControl(member, record.id, GroupKind.Snapshot, bytes).map(_.map(_ => value))
          }
        }

  private def currentWatermarks(record: GroupRecord): IO[Either[StorageError, Map[Ed25519Public, Long]]] =
    store.listGroupAuthorSeqs(record.id).map {
      case Right(values) => Right(values.map { case ((author, _), seqs) => author -> seqs.maxOption.getOrElse(0L) })
      case Left(error)   => Left(error)
    }

  private def sendControl(to: Ed25519Public, groupId: ByteVector, kind: GroupKind, bytes: ByteVector): IO[Either[ServiceError, Unit]] =
    conversationFor(to).flatMap {
      case Left(error)       => IO.pure(Left(ServiceError.StoreFailed(error.code)))
      case Right(None)       => IO.pure(Left(ServiceError.SendRefused("unreachable")))
      case Right(Some(conv)) =>
        gateway
          .send(conv, bytes, GroupEnvelope(groupId, kind, 0L))
          .attempt
          .map {
            case Right(_) => Right(())
            case Left(_)  => Left(ServiceError.SendRefused("unreachable"))
          }
    }

  private def conversationFor(member: Ed25519Public): IO[Either[StorageError, Option[ByteVector]]] =
    for
      conversations <- gateway.conversationsFor(member)
      devices       <- store.loadPeerDeviceList(member)
    yield devices match
      case Right(list)                    =>
        val primary = list.entries.find(entry => entry.role == PeerDeviceRole.Primary && entry.revokedAt.isEmpty)
        Right(primary.flatMap(entry => conversations.find(_._1 == entry.devicePub).map(_._2)))
      case Left(StorageError.NotFound(_)) =>
        // No signed list: only an unambiguous single conversation may stand in for the contact's primary device.
        Right(conversations.distinct match
          case Vector(only) => Some(only._2)
          case _            => None)
      case Left(error)                    => Left(error)

  private def contactNames(users: Set[Ed25519Public]): IO[Either[StorageError, Map[Ed25519Public, String]]] =
    store.listContacts.map {
      case Right(values) =>
        Right(values.flatMap { record =>
          val name = record.data.alias.filter(_.nonEmpty).getOrElse(record.data.channelLabel)
          if users.contains(record.userPub) then Some(record.userPub -> name) else None
        }.toMap)
      case Left(error)   => Left(error)
    }

  private def dedupe(rows: Vector[GroupMessageRow]): Vector[GroupMessageRow] =
    rows
      .groupBy(row => (row.meta.authorPub, row.meta.authorSeq))
      .values
      .map { copies =>
        val chosen = copies.minBy(_.meta.messageId)
        chosen.copy(state = aggregateState(copies.map(_.state)))
      }
      .toVector
      .sortBy(row => (row.meta.createdAt, row.meta.messageId))

  /** ADR-0019 §7: one delivered copy means sent; only every copy failing shows a failure. */
  private def aggregateState(states: Vector[MessageState]): MessageState =
    if states.contains(MessageState.Delivered) then MessageState.Delivered
    else if states.contains(MessageState.Sent) then MessageState.Sent
    else if states.contains(MessageState.Pending) then MessageState.Pending
    else if states.nonEmpty && states.forall(_ == MessageState.Failed) then MessageState.Failed
    else states.headOption.getOrElse(MessageState.Pending)

  private def computeGaps(
    rows: Vector[GroupMessageRow],
    blocked: Set[Ed25519Public],
    baselines: Map[Ed25519Public, Long]
  ): Vector[(Ed25519Public, Ed25519Public, Vector[Long])] =
    rows
      .filter(row =>
        row.meta.direction == yochat.store.GroupMessageDirection.Inbound && !blocked.contains(
          row.meta.authorPub
        ) && row.meta.authorPub != userPub
      )
      .groupBy(row => (row.meta.authorPub, row.meta.devicePub))
      .toVector
      .flatMap { case ((author, device), values) =>
        val seqs  = values.map(_.meta.authorSeq).distinct.sorted
        val floor = baselines.get(author) match
          case Some(baseline) => baseline + 1L
          case None           => seqs.headOption.getOrElse(1L)
        val max   = seqs.lastOption.getOrElse(0L)
        val holes = (floor to max).filterNot(seqs.contains).toVector
        if holes.isEmpty then None else Some((author, device, holes))
      }

  private def groupJson(
    record: GroupRecord,
    state: GroupState,
    names: Map[Ed25519Public, String],
    blocked: Set[Ed25519Public],
    globalBlocked: Set[Ed25519Public]
  ): Value            =
    ujson.Obj(
      "id"            -> record.id.toHex,
      "name"          -> state.name,
      "owner"         -> state.owner.bytes.toHex,
      "dissolved"     -> state.dissolved,
      "members"       -> ujson.Arr(
        state.members.toVector
          .sortBy { case (user, role) => (GroupRole.code(role), user.bytes.toHex) }
          .map { case (member, role) =>
            ujson.Obj(
              "userPub"     -> member.bytes.toHex,
              "role"        -> roleName(role),
              "displayName" -> names.getOrElse(member, member.bytes.toHex.take(8))
            )
          }*
      ),
      "selfRole"      -> state.members.get(userPub).map(roleName).getOrElse("none"),
      "blocked"       -> ujson.Arr(blocked.toVector.sortBy(_.bytes.toHex).map(user => ujson.Str(user.bytes.toHex))*),
      "globalBlocked" -> ujson.Arr(globalBlocked.toVector.sortBy(_.bytes.toHex).map(user => ujson.Str(user.bytes.toHex))*)
    )

  private def messageJson(row: GroupMessageRow, names: Map[Ed25519Public, String]): Value =
    ujson.Obj(
      "messageId"  -> ujson.Num(row.meta.messageId.toDouble),
      "groupId"    -> row.meta.groupId.toHex,
      "author"     -> row.meta.authorPub.bytes.toHex,
      "authorName" -> names.getOrElse(row.meta.authorPub, row.meta.authorPub.bytes.toHex.take(8)),
      "device"     -> row.meta.devicePub.bytes.toHex,
      "authorSeq"  -> ujson.Num(row.meta.authorSeq.toDouble),
      "body"       -> new String(row.body.toArray, java.nio.charset.StandardCharsets.UTF_8),
      "state"      -> row.state.toString.toLowerCase(java.util.Locale.ROOT),
      "createdAt"  -> ujson.Num(row.meta.createdAt.toDouble),
      "mine"       -> (row.meta.authorPub == userPub)
    )

  private def eventJson(event: GroupEvent): Value =
    ujson.Obj(
      "kind"   -> event.kind.toString.toLowerCase(java.util.Locale.ROOT),
      "actor"  -> event.actor.bytes.toHex,
      "target" -> event.target.map(_.bytes.toHex).getOrElse(""),
      "role"   -> event.role.map(roleName).getOrElse(""),
      "name"   -> event.name.getOrElse(""),
      "at"     -> ujson.Num(event.lamport.toDouble)
    )

  private def gapJson(gap: (Ed25519Public, Ed25519Public, Vector[Long])): Value =
    ujson.Obj(
      "author" -> gap._1.bytes.toHex,
      "device" -> gap._2.bytes.toHex,
      "seqs"   -> ujson.Arr(gap._3.map(value => ujson.Num(value.toDouble))*),
      "count"  -> ujson.Num(gap._3.size.toDouble)
    )

  private def inviteJson(invite: GroupInviteRecord): Value =
    ujson.Obj(
      "inviteId"  -> invite.inviteId.toHex,
      "groupId"   -> invite.groupId.toHex,
      "inviter"   -> invite.peerUserPub.bytes.toHex,
      "expiresAt" -> ujson.Num(invite.expiresAt.toDouble),
      "state"     -> invite.state.toString.toLowerCase(java.util.Locale.ROOT)
    )

  private def roleName(role: GroupRole): String =
    role match
      case GroupRole.Owner  => "owner"
      case GroupRole.Admin  => "admin"
      case GroupRole.Member => "member"

  private def randomBytes(length: Int): ByteVector =
    val bytes = new Array[Byte](length)
    secureRandom.nextBytes(bytes)
    ByteVector.view(bytes)

  private val InviteTtlMs: Long = 7L * 24L * 60L * 60L * 1_000L

object GroupService:

  def create(store: Store, gateway: GroupGateway, identity: LocalIdentity, clock: Clock, onState: IO[Unit]): IO[GroupService] =
    cats.effect.std.Semaphore[IO](1).map(handler => new GroupService(store, gateway, identity, clock, onState, handler))
