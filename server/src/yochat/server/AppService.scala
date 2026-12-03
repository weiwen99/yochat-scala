package yochat.server

import java.nio.file.{Files, Path}
import java.security.SecureRandom
import java.time.Clock
import java.util.{Arrays, Base64}

import scala.concurrent.duration.*

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import scodec.bits.ByteVector
import ujson.Value

import yochat.core.{Crypto, Ed25519Public, Key32, SessionId}
import yochat.core.app.{AppEvent, AppLimits, AppState}
import yochat.core.s2.{JoinManifest, LogicalKey, OrderStamp}
import yochat.store.{KeySource, MessageRecord, RecoveryPhrase, Store, StoreConfig, StorePaths}
import yochat.transport.RelayClient

final case class ServiceConfig(
  port: Int,
  dataDir: Path,
  relayHost: String,
  relayPort: Int,
  idleTimeoutMs: Long
)

enum ServiceError:
  case Locked
  case UnlockFailed
  case WeakPassphrase
  case AlreadyUnlocked
  case SessionUnavailable
  case NotFound
  case Forbidden(reason: String)
  case SendRefused(reason: String)
  case BadRequest(message: String)
  case StoreFailed(detail: String)
  case RuntimeFailed(detail: String)

  def code: String =
    this match
      case Locked                => "locked"
      case UnlockFailed          => "unlock-failed"
      case WeakPassphrase        => "weak-passphrase"
      case AlreadyUnlocked       => "already-unlocked"
      case SessionUnavailable    => "session-unavailable"
      case NotFound              => "not-found"
      case Forbidden(reason)     => s"forbidden:$reason"
      case SendRefused(reason)   => s"send-refused:$reason"
      case BadRequest(message)   => s"bad-request:$message"
      case StoreFailed(detail)   => s"store-failed:$detail"
      case RuntimeFailed(detail) => s"runtime-failed:$detail"

final private[server] case class Running(
  store: Store,
  runtime: AppRuntime,
  relay: RelayClient,
  pairing: DevicePairingService,
  scheduler: DeviceSyncScheduler,
  files: Option[yochat.files.FileService],
  groups: Option[GroupService],
  release: IO[Unit]
):

  def close: IO[Unit] = scheduler.close *> runtime.close *> relay.close *> release

final class AppService private (
  val config: ServiceConfig,
  hub: EventHub,
  sessionRef: Ref[IO, Option[Running]],
  mutex: Semaphore[IO],
  clock: Clock
):

  def isUnlocked: IO[Boolean] = AppService.readRef(sessionRef).map(_.isDefined)

  def instanceExists: IO[Boolean] =
    IO.blocking {
      val paths = StorePaths.under(config.dataDir)
      Files.isRegularFile(paths.database) &&
      Files.isRegularFile(paths.identityFile) &&
      Files.isRegularFile(paths.keyFile)
    }

  def unlock(passphrase: Array[Char]): IO[Either[ServiceError, AppState]] =
    unlockWith(KeySource.KeyFile(passphrase), passphrase, allowCreate = true)

  def unlockWithRecoveryPhrase(phrase: Array[Char]): IO[Either[ServiceError, AppState]] =
    unlockWith(KeySource.RecoveryPhrase(phrase), phrase, allowCreate = false)

  private def unlockWith(
    source: KeySource,
    secret: Array[Char],
    allowCreate: Boolean
  ): IO[Either[ServiceError, AppState]] =
    mutex.permit
      .use { _ =>
        AppService.readRef(sessionRef).flatMap {
          case Some(_) => IO.pure(Left(ServiceError.AlreadyUnlocked))
          case None    =>
            instanceExists.flatMap { existing =>
              if allowCreate && !existing && secret.length < AppService.MinPassphraseLength then IO.pure(Left(ServiceError.WeakPassphrase))
              else
                open(source).flatMap {
                  case Left(error)    => IO.pure(Left(error))
                  case Right(running) => adopt(running)
                }
            }
        }
      }
      .guarantee(IO.delay(Arrays.fill(secret, '\u0000')).void)

  def lock: IO[Unit] =
    mutex.permit.use { _ =>
      sessionRef.getAndSet(None).flatMap {
        case None        => IO.unit
        case Some(value) =>
          value.runtime.submit(AppEvent.Lock) *>
            value.runtime.awaitState(!_.lock.isUnlocked, 2.seconds).attempt.void *>
            value.close *> IO.delay(hub.publish("state"))
      }
    }

  def state: IO[Either[ServiceError, AppState]] =
    withRunning(_.runtime.state)

  def fatal: IO[Either[ServiceError, Option[AppExecutionError]]] =
    withRunning(_.runtime.fatalError)

  def stateJson: IO[Either[ServiceError, Value]] =
    withRunningEither { running =>
      unlockedState(running).flatMap {
        case Left(error)  => IO.pure(Left(error))
        case Right(state) =>
          for
            fatal        <- running.runtime.fatalError
            online       <- running.relay.isOnline
            notification <- running.runtime.lastNotification
            json         <- ApiJson.state(config, running.store, state, online, fatal, notification)
            result       <- json match
                              case Left(error)  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                              case Right(value) =>
                                augmentChatGroups(value, running).flatMap {
                                  case Left(error)     => IO.pure(Left(error))
                                  case Right(rendered) => augmentRecovery(rendered, running.store).map(Right(_))
                                }
          yield result
      }
    }

  def sessionJson: IO[Value] =
    AppService
      .readRef(sessionRef)
      .flatMap {
        case None        =>
          instanceExists.flatMap { exists =>
            IO.delay(yochat.store.RecoveryFile.isPresent(StorePaths.under(config.dataDir).recoveryFile)).map { present =>
              val base = ApiJson.locked(exists, config)
              base.obj("recoveryFilePresent") = present
              base
            }
          }
        case Some(value) =>
          value.runtime.state.flatMap {
            case appState if !appState.lock.isUnlocked => instanceExists.map(exists => ApiJson.locked(exists, config))
            case appState                              =>
              for
                fatal        <- value.runtime.fatalError
                online       <- value.relay.isOnline
                notification <- value.runtime.lastNotification
                json         <- ApiJson.state(config, value.store, appState, online, fatal, notification)
                rendered     <- json match
                                  case Right(result) =>
                                    augmentChatGroups(result, value).flatMap {
                                      case Left(error)     => IO.pure(ApiJson.error(error))
                                      case Right(rendered) => augmentRecovery(rendered, value.store)
                                    }
                                  case Left(error)   => IO.pure(ApiJson.error(ServiceError.StoreFailed(error.code)))
              yield rendered
          }
      }
      .handleErrorWith(error => IO.pure(ApiJson.error(ServiceError.RuntimeFailed(error.getClass.getSimpleName))))

  def deleteMessage(
    conversationId: ByteVector,
    messageId: Long,
    propagate: Boolean
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.store.lockGeneration.flatMap {
        case Left(error)       => IO.pure(Left(ServiceError.StoreFailed(error.code)))
        case Right(generation) =>
          running.store.deleteMessage(conversationId, messageId, propagate, generation).flatMap {
            case Left(error)        => IO.pure(Left(ServiceError.StoreFailed(error.code)))
            case Right(None)        => IO.pure(Left(ServiceError.NotFound))
            case Right(Some(value)) =>
              val revokeFile =
                if propagate then
                  running.store.loadFileSendByMessage(messageId).flatMap {
                    case Right(Some(send)) if send.direction == yochat.store.FileDirection.Outbound =>
                      running.files match
                        case Some(files) => files.revokeSend(send.peerUserPub, send.peerDevicePub, send.sendId).void
                        case None        => IO.unit
                    case _                                                                          => IO.unit
                  }
                else IO.unit
              revokeFile *>
                value.undelivered
                  .foldLeft(IO.pure[Either[ServiceError, Int]](Right(0))) { (acc, id) =>
                    acc.flatMap {
                      case Left(error)  => IO.pure(Left(error))
                      case Right(total) => running.runtime.submit(yochat.core.app.AppEvent.DeleteOutgoing(id)).map(_ => Right(total + 1))
                    }
                  }
                  .map { cancelled =>
                    cancelled.map(_ =>
                      ujson.Obj(
                        "deleted"   -> value.deleted,
                        "boundary"  -> (if value.undelivered.nonEmpty then "undelivered" else "none"),
                        "cancelled" -> value.undelivered.size
                      )
                    )
                  }
          }
      }
    }

  def deleteMessageRange(
    conversationId: ByteVector,
    afterMs: Option[Long],
    beforeMs: Option[Long],
    propagate: Boolean
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.store.lockGeneration.flatMap {
        case Left(error)       => IO.pure(Left(ServiceError.StoreFailed(error.code)))
        case Right(generation) =>
          running.store.deleteMessageRange(conversationId, afterMs, beforeMs, propagate, generation).flatMap {
            case Left(error)  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
            case Right(value) =>
              value.undelivered
                .foldLeft(IO.pure[Either[ServiceError, Int]](Right(0))) { (acc, id) =>
                  acc.flatMap {
                    case Left(error)  => IO.pure(Left(error))
                    case Right(total) => running.runtime.submit(yochat.core.app.AppEvent.DeleteOutgoing(id)).map(_ => Right(total + 1))
                  }
                }
                .map { cancelled =>
                  cancelled.map(_ =>
                    ujson.Obj(
                      "deleted"   -> value.deleted,
                      "boundary"  -> (if value.undelivered.nonEmpty then "undelivered-with-range" else "none"),
                      "cancelled" -> value.undelivered.size
                    )
                  )
                }
          }
      }
    }

  def previewMessageDeletion(
    conversationId: ByteVector,
    afterMs: Option[Long],
    beforeMs: Option[Long]
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.store.previewMessageDeletion(conversationId, afterMs, beforeMs).map {
        case Left(error)  => Left(ServiceError.StoreFailed(error.code))
        case Right(value) =>
          Right(
            ujson.Obj(
              "count"   -> value.count,
              "firstAt" -> value.firstAt.map(t => ujson.Num(t.toDouble)).getOrElse(ujson.Null),
              "lastAt"  -> value.lastAt.map(t => ujson.Num(t.toDouble)).getOrElse(ujson.Null)
            )
          )
      }
    }

  def pendingCompanionDeletions: IO[Either[ServiceError, Value]] =
    withRunningEither { running =>
      running.store.pendingCompanionDeletions.map {
        case Left(error)   => Left(ServiceError.StoreFailed(error.code))
        case Right(values) =>
          Right(
            ujson.Obj(
              "pending" -> ujson.Arr(values.map { entry =>
                ujson.Obj(
                  "conversationId" -> entry.conversationId.toHex,
                  "devicePub"      -> entry.devicePub.toHex,
                  "seq"            -> entry.seq,
                  "receivedAt"     -> entry.receivedAt
                )
              }*)
            )
          )
      }
    }

  def confirmCompanionDeletion(
    conversationId: ByteVector,
    devicePub: ByteVector,
    seq: Long,
    all: Boolean
  ): IO[Either[ServiceError, Value]] =
    withRunningEither { running =>
      val action =
        if all then running.store.confirmAllCompanionDeletions.map(_.map(_ => 0))
        else running.store.confirmCompanionDeletion(conversationId, devicePub, seq).map(_.map(value => if value then 1 else 0))
      action.map {
        case Left(error)  => Left(ServiceError.StoreFailed(error.code))
        case Right(count) => Right(ujson.Obj("applied" -> count))
      }
    }

  def dismissCompanionDeletion(
    conversationId: ByteVector,
    devicePub: ByteVector,
    seq: Long,
    all: Boolean
  ): IO[Either[ServiceError, Value]] =
    withRunningEither { running =>
      val action =
        if all then running.store.dismissAllCompanionDeletions.map(_.map(_ => 0))
        else running.store.dismissCompanionDeletion(conversationId, devicePub, seq).map(_.map(value => if value then 1 else 0))
      action.map {
        case Left(error)  => Left(ServiceError.StoreFailed(error.code))
        case Right(count) => Right(ujson.Obj("dismissed" -> count))
      }
    }

  def groupsJson: IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.store.listContactGroups.map {
        case Left(error)    => Left(ServiceError.StoreFailed(error.code))
        case Right(records) =>
          Right(
            ujson.Obj(
              "groups" -> ujson.Arr(records.map { group =>
                ujson.Obj(
                  "id"      -> group.id.toHex,
                  "name"    -> group.name,
                  "version" -> group.version,
                  "members" -> ujson.Arr(group.members.map(member => ujson.Str(member.bytes.toHex))*)
                )
              }*)
            )
          )
      }
    }

  def createGroup(name: String): IO[Either[ServiceError, Value]] =
    withLockGeneration { (running, generation) =>
      running.store.createContactGroup(name, clock.millis(), generation).map {
        case Left(error)  => Left(ServiceError.StoreFailed(error.code))
        case Right(group) => Right(groupJson(group))
      }
    }

  def renameGroup(id: ByteVector, name: String): IO[Either[ServiceError, Value]] =
    withLockGeneration { (running, generation) =>
      running.store.renameContactGroup(id, name, clock.millis(), generation).map {
        case Left(error)  => Left(ServiceError.StoreFailed(error.code))
        case Right(group) => Right(groupJson(group))
      }
    }

  def deleteGroup(id: ByteVector): IO[Either[ServiceError, Value]] =
    withLockGeneration { (running, generation) =>
      running.store.deleteContactGroup(id, clock.millis(), generation).map {
        case Left(error) => Left(ServiceError.StoreFailed(error.code))
        case Right(_)    => Right(ujson.Obj("deleted" -> true))
      }
    }

  def addGroupMember(id: ByteVector, user: ByteVector): IO[Either[ServiceError, Value]] =
    withLockGeneration { (running, generation) =>
      yochat.core.Ed25519Public.from(user) match
        case Left(_)    => IO.pure(Left(ServiceError.BadRequest("public-key")))
        case Right(pub) =>
          running.store.addContactGroupMember(id, pub, clock.millis(), generation).map {
            case Left(error) => Left(ServiceError.StoreFailed(error.code))
            case Right(_)    => Right(ujson.Obj("member" -> true))
          }
    }

  def removeGroupMember(id: ByteVector, user: ByteVector): IO[Either[ServiceError, Value]] =
    withLockGeneration { (running, generation) =>
      yochat.core.Ed25519Public.from(user) match
        case Left(_)    => IO.pure(Left(ServiceError.BadRequest("public-key")))
        case Right(pub) =>
          running.store.removeContactGroupMember(id, pub, clock.millis(), generation).map {
            case Left(error) => Left(ServiceError.StoreFailed(error.code))
            case Right(_)    => Right(ujson.Obj("member" -> false))
          }
    }

  // ---- S6 chat groups -----------------------------------------------------------------------------------------

  private def withChatGroup[A](action: GroupService => IO[Either[ServiceError, A]]): IO[Either[ServiceError, A]] =
    withUnlockedEither { running =>
      running.groups match
        case Some(groups) => action(groups)
        case None         => IO.pure(Left(ServiceError.BadRequest("group-face-unavailable")))
    }

  def chatGroupsJson: IO[Either[ServiceError, Value]] =
    withChatGroup(_.listJson)

  def chatGroupInvitesJson: IO[Either[ServiceError, Value]] =
    withChatGroup(_.invites())

  def createChatGroup(name: String, members: Vector[yochat.core.Ed25519Public]): IO[Either[ServiceError, Value]] =
    withChatGroup(_.create(name, members).map(_.map(record => ujson.Obj("id" -> record.id.toHex, "name" -> record.name))))

  def sendChatGroupMessage(groupId: ByteVector, body: String): IO[Either[ServiceError, Value]] =
    withChatGroup(_.sendChat(groupId, body))

  def chatGroupMessages(groupId: ByteVector, limit: Int): IO[Either[ServiceError, Value]] =
    withChatGroup(_.messages(groupId, limit))

  def inviteChatGroupMember(groupId: ByteVector, user: yochat.core.Ed25519Public): IO[Either[ServiceError, Value]] =
    withChatGroup(_.invite(groupId, user).map(_.map(_ => ujson.Obj("invited" -> true))))

  def acceptChatGroupInvite(inviteId: ByteVector): IO[Either[ServiceError, Value]] =
    withChatGroup(_.acceptInvite(inviteId).map(_.map(_ => ujson.Obj("accepted" -> true))))

  def rejectChatGroupInvite(inviteId: ByteVector): IO[Either[ServiceError, Value]] =
    withChatGroup(_.rejectInvite(inviteId).map(_.map(_ => ujson.Obj("rejected" -> true))))

  def removeChatGroupMember(groupId: ByteVector, user: yochat.core.Ed25519Public): IO[Either[ServiceError, Value]] =
    withChatGroup(_.removeMember(groupId, user).map(_.map(_ => ujson.Obj("removed" -> true))))

  def setChatGroupRole(groupId: ByteVector, user: yochat.core.Ed25519Public, role: String): IO[Either[ServiceError, Value]] =
    role match
      case "admin"  => withChatGroup(_.setRole(groupId, user, yochat.core.GroupRole.Admin).map(_.map(_ => ujson.Obj("role" -> role))))
      case "member" => withChatGroup(_.setRole(groupId, user, yochat.core.GroupRole.Member).map(_.map(_ => ujson.Obj("role" -> role))))
      case _        => IO.pure(Left(ServiceError.BadRequest("group:bad-role")))

  def renameChatGroup(groupId: ByteVector, name: String): IO[Either[ServiceError, Value]] =
    withChatGroup(_.rename(groupId, name).map(_.map(_ => ujson.Obj("renamed" -> true))))

  def leaveChatGroup(groupId: ByteVector): IO[Either[ServiceError, Value]] =
    withChatGroup(_.leave(groupId).map(_.map(_ => ujson.Obj("left" -> true))))

  def dissolveChatGroup(groupId: ByteVector): IO[Either[ServiceError, Value]] =
    withChatGroup(_.dissolve(groupId).map(_.map(_ => ujson.Obj("dissolved" -> true))))

  def blockChatGroupMember(groupId: ByteVector, user: yochat.core.Ed25519Public, scope: String): IO[Either[ServiceError, Value]] =
    blockScope(scope) match
      case Left(error)        => IO.pure(Left(error))
      case Right(globalBlock) => withChatGroup(_.block(groupId, user, globalBlock).map(_.map(_ => ujson.Obj("blocked" -> true))))

  def unblockChatGroupMember(groupId: ByteVector, user: yochat.core.Ed25519Public, scope: String): IO[Either[ServiceError, Value]] =
    blockScope(scope) match
      case Left(error)        => IO.pure(Left(error))
      case Right(globalBlock) => withChatGroup(_.unblock(groupId, user, globalBlock).map(_.map(_ => ujson.Obj("blocked" -> false))))

  private def blockScope(scope: String): Either[ServiceError, Boolean] =
    scope match
      case "" | "group" => Right(false)
      case "global"     => Right(true)
      case _            => Left(ServiceError.BadRequest("group:bad-scope"))

  def deleteChatGroupHistory(groupId: ByteVector): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.groups match
        case None         => IO.pure(Left(ServiceError.BadRequest("group-face-unavailable")))
        case Some(groups) =>
          for
            outgoing <- running.runtime.groupOutgoing(groupId)
            _        <- outgoing.foldLeft(IO.unit) { (acc, id) =>
                          acc *> running.runtime.submit(AppEvent.DeleteOutgoing(id)).void
                        }
            clear    <- awaitGroupOutgoing(running, groupId, attempts = 40)
            result   <- if clear then groups.deleteHistory(groupId).map(_.map(_ => ujson.Obj("deleted" -> true)))
                        else IO.pure(Left(ServiceError.StoreFailed("group:outgoing-busy")))
          yield result
    }

  /** History deletion removes rows that pending retries and late ACKs still refer to; wait briefly for the runtime to cancel them. */
  private def awaitGroupOutgoing(running: Running, groupId: ByteVector, attempts: Int): IO[Boolean] =
    running.runtime.groupOutgoing(groupId).flatMap {
      case ids if ids.isEmpty => IO.pure(true)
      case _ if attempts <= 0 => IO.pure(false)
      case _                  => IO.sleep(50.millis) *> awaitGroupOutgoing(running, groupId, attempts - 1)
    }

  def requestChatGroupResend(
    groupId: ByteVector,
    author: yochat.core.Ed25519Public,
    seqs: Vector[Long]
  ): IO[Either[ServiceError, Value]] =
    withChatGroup(_.requestResend(groupId, author, seqs).map(_.map(_ => ujson.Obj("requested" -> seqs.size))))

  private def augmentChatGroups(value: Value, running: Running): IO[Either[ServiceError, Value]] =
    running.groups match
      case None         =>
        IO.delay {
          value.obj("chatGroups") = ujson.Arr()
          value.obj("groupInvites") = ujson.Arr()
          Right(value)
        }
      case Some(groups) =>
        for
          list    <- groups.listJson
          invites <- groups.invites()
        yield (list, invites) match
          case (Left(error), _)                       => Left(error)
          case (_, Left(error))                       => Left(error)
          case (Right(groupsJson), Right(inviteJson)) =>
            value.obj("chatGroups") = groupsJson
            value.obj("groupInvites") = inviteJson
            Right(value)

  private def groupJson(group: yochat.store.ContactGroupRecord): Value =
    ujson.Obj(
      "id"      -> group.id.toHex,
      "name"    -> group.name,
      "version" -> group.version,
      "members" -> ujson.Arr(group.members.map(member => ujson.Str(member.bytes.toHex))*)
    )

  private def withLockGeneration[A](
    action: (Running, Long) => IO[Either[ServiceError, A]]
  ): IO[Either[ServiceError, A]] =
    withUnlockedEither { running =>
      running.store.lockGeneration.flatMap {
        case Left(error)       => IO.pure(Left(ServiceError.StoreFailed(error.code)))
        case Right(generation) => action(running, generation)
      }
    }

  private def augmentRecovery(value: Value, store: yochat.store.Store): IO[Value] =
    for
      ack      <- store.recoveryAck
      file     <- store.recoveryFilePresent
      restored <- store.recoveryRestored
    yield
      value.obj("recoveryPending") = !ack.getOrElse(false)
      value.obj("recoveryFilePresent") = file
      value.obj("recoveryRestored") = restored.getOrElse(false)
      value

  def search(query: String, limit: Int): IO[Either[ServiceError, Value]] =
    val trimmed = query.trim
    if trimmed.length < 2 || trimmed.length > yochat.store.SearchLimits.MaxNeedle then IO.pure(Left(ServiceError.BadRequest("query")))
    else if limit < 1 || limit > yochat.store.SearchLimits.Results then IO.pure(Left(ServiceError.BadRequest("limit")))
    else
      withUnlockedEither { running =>
        unlockedState(running).flatMap {
          case Left(error)  => IO.pure(Left(error))
          case Right(state) =>
            for
              outcome <- running.store.searchMessages(trimmed, limit)
              result  <- outcome match
                           case Left(error)  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                           case Right(found) =>
                             val localUser = running.store.identity.userPublic.bytes
                             val convIds   = found.hits.map(_.conversationId).distinct
                             val orders    = convIds
                               .foldLeft(
                                 IO.pure[Either[ServiceError, Map[ByteVector, Map[LogicalKey, OrderStamp]]]](
                                   Right(Map.empty)
                                 )
                               ) { (acc, conversationId) =>
                                 acc.flatMap {
                                   case Left(error)   => IO.pure(Left(error))
                                   case Right(values) =>
                                     running.store.listMessageOrders(conversationId).map {
                                       case Left(error)    => Left(ServiceError.StoreFailed(error.code))
                                       case Right(entries) => Right(values.updated(conversationId, entries.toMap))
                                     }
                                 }
                               }
                             orders.map(_.map { orderMap =>
                               // Same visibility as the conversation view: an active conversation, the
                               // visible cursor, and GBNV dependencies satisfied (a buffered out-of-order
                               // message must not be searchable before it is displayable).
                               val kept   = found.copy(hits = found.hits.filter { record =>
                                 ApiJson.searchable(
                                   record,
                                   state.conversations.get(record.conversationId),
                                   orderMap.getOrElse(record.conversationId, Map.empty),
                                   localUser
                                 )
                               })
                               ujson.Obj(
                                 "results"   -> ApiJson.searchResults(kept, trimmed, state, localUser),
                                 "scanned"   -> found.scanned,
                                 "truncated" -> found.truncated
                               )
                             })
            yield result
        }
      }

  def messages(conversationId: ByteVector, limit: Int): IO[Either[ServiceError, List[MessageRecord]]] =
    withRunningEither { running =>
      unlockedState(running).flatMap {
        case Left(error) => IO.pure(Left(error))
        case Right(_)    =>
          running.store
            .listRecentMessages(conversationId, limit)
            .map(_.left.map(error => ServiceError.StoreFailed(error.code)))
      }
    }

  def messagesJson(conversationId: ByteVector, limit: Int): IO[Either[ServiceError, Value]] =
    withRunningEither { running =>
      unlockedState(running).flatMap {
        case Left(error)  => IO.pure(Left(error))
        case Right(state) =>
          for
            records <- running.store.listRecentMessages(conversationId, math.min(1_000, limit + AppLimits.MaxBuffered))
            orders  <- running.store.listMessageOrders(conversationId)
            quotes  <- records match
                         case Left(error)   => IO.pure(Left(error))
                         case Right(values) => running.store.loadQuotes(values.map(_.id).toVector)
            files   <- running.store.listFileSendsForConversation(conversationId)
          yield (records, orders, quotes, files) match
            case (Left(error), _, _, _)                                                  => Left(ServiceError.StoreFailed(error.code))
            case (_, Left(error), _, _)                                                  => Left(ServiceError.StoreFailed(error.code))
            case (_, _, Left(error), _)                                                  => Left(ServiceError.StoreFailed(error.code))
            case (_, _, _, Left(error))                                                  => Left(ServiceError.StoreFailed(error.code))
            case (Right(values), Right(orderValues), Right(quoteMap), Right(fileValues)) =>
              val localUser    = running.store.identity.userPublic.bytes
              val conversation = state.conversations.get(conversationId)
              val visible      = values.filter(record =>
                record.authorPub.bytes == localUser ||
                  conversation.exists(value => ApiJson.visible(record, value, localUser))
              )
              val ready        = ApiJson.ready(visible, orderValues.toMap)
              val fileMap      = fileValues.map(send => send.messageId -> send).toMap
              Right(ApiJson.messages(ApiJson.ordered(ready, orderValues.toMap).takeRight(limit), localUser, quoteMap, fileMap))
      }
    }

  def createInvitation(
    channelLabel: String,
    channelAccount: String,
    expectedAccount: Option[String],
    ttlMs: Long,
    note: String
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.runtime
        .createInvitation(channelLabel, channelAccount, expectedAccount, ttlMs, note)
        .map(invitation => Right(ApiJson.invitation(invitation)))
        .handleErrorWith(error => IO.pure(Left(ServiceError.BadRequest(error.getClass.getSimpleName))))
    }

  def receiveInvitation(text: String, expectedAccount: Option[String]): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.runtime
        .receiveInvitation(text, expectedAccount)
        .map(invitation => Right(ApiJson.invitation(invitation)))
        .handleErrorWith(error => IO.pure(Left(ServiceError.BadRequest(error.getClass.getSimpleName))))
    }

  def acceptInvitation(
    invitationId: ByteVector,
    channelLabel: String,
    channelAccount: String,
    note: String
  ): IO[Either[ServiceError, Value]] =
    mutex.permit.use { _ =>
      withUnlockedEither { running =>
        running.runtime
          .acceptInvitation(invitationId, channelLabel, channelAccount, note)
          .map(result => Right(ujson.Obj("replyText" -> result.text, "invitationId" -> invitationId.toHex)))
          .handleErrorWith(error => IO.pure(Left(ServiceError.BadRequest(error.getClass.getSimpleName))))
      }
    }

  def rejectInvitation(invitationId: ByteVector): IO[Either[ServiceError, Unit]] =
    withUnlockedEither { running =>
      running.runtime.submit(AppEvent.RejectInvitation(invitationId)).map {
        case true  => Right(())
        case false => Left(ServiceError.SessionUnavailable)
      }
    }

  def setAlias(user: ByteVector, alias: Option[String]): IO[Either[ServiceError, Unit]] =
    AppService.publicKey(user).flatMap {
      case Left(error)    => IO.pure(Left(error))
      case Right(userPub) =>
        withUnlockedEither { running =>
          running.runtime.submit(AppEvent.SetContactAlias(userPub, alias)).map {
            case true  => Right(())
            case false => Left(ServiceError.SessionUnavailable)
          }
        }
    }

  def blockContact(user: ByteVector): IO[Either[ServiceError, Boolean]] =
    AppService.publicKey(user).flatMap {
      case Left(error)    => IO.pure(Left(error))
      case Right(userPub) =>
        withUnlockedEither { running =>
          for
            lock   <- running.store.lockGeneration
            result <- lock match
                        case Left(error)  => IO.pure[Either[ServiceError, Boolean]](Left(ServiceError.StoreFailed(error.code)))
                        case Right(value) =>
                          running.store.blockPeer(userPub, value).map(_.left.map(error => ServiceError.StoreFailed(error.code)))
            _      <- result match
                        case Right(_) => IO.delay(hub.publish("state")) *> running.scheduler.notifyChange
                        case Left(_)  => IO.unit
          yield result
        }
    }

  def unblockContact(user: ByteVector): IO[Either[ServiceError, Boolean]] =
    AppService.publicKey(user).flatMap {
      case Left(error)    => IO.pure(Left(error))
      case Right(userPub) =>
        withUnlockedEither { running =>
          for
            lock   <- running.store.lockGeneration
            result <- lock match
                        case Left(error)  => IO.pure[Either[ServiceError, Boolean]](Left(ServiceError.StoreFailed(error.code)))
                        case Right(value) =>
                          running.store.unblockPeer(userPub, value).map(_.left.map(error => ServiceError.StoreFailed(error.code)))
            _      <- result match
                        case Right(_) => IO.delay(hub.publish("state")) *> running.scheduler.notifyChange
                        case Left(_)  => IO.unit
          yield result
        }
    }

  def setNote(user: ByteVector, note: Option[String]): IO[Either[ServiceError, Unit]] =
    AppService.publicKey(user).flatMap {
      case Left(error)    => IO.pure(Left(error))
      case Right(userPub) =>
        withUnlockedEither { running =>
          running.runtime.submit(AppEvent.SetContactNote(userPub, note)).map {
            case true  => Right(())
            case false => Left(ServiceError.SessionUnavailable)
          }
        }
    }

  def deleteContact(user: ByteVector, deleteHistory: Boolean): IO[Either[ServiceError, Boolean]] =
    AppService.publicKey(user).flatMap {
      case Left(error)    => IO.pure(Left(error))
      case Right(userPub) =>
        withUnlockedEither { running =>
          for
            loaded <- running.store.loadContact(userPub)
            state  <- running.runtime.state
            locked <- running.store.isBlocked(userPub)
            lock   <- running.store.lockGeneration
            result <- (loaded, lock) match
                        case (Left(error), _)                  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                        case (_, Left(error))                  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                        case (Right(record), Right(lockValue)) =>
                          val conversation = state.conversations.values.find(_.peerUserPub == userPub).map(_.id).getOrElse(ByteVector.empty)
                          running.store.deleteRelationship(userPub, record.version, deleteHistory, lockValue).flatMap {
                            case Left(error) => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                            case Right(_)    =>
                              running.runtime
                                .submit(AppEvent.ContactDeleted(userPub, conversation, keepHistory = !deleteHistory))
                                .map {
                                  case true  => Right(())
                                  case false => Left(ServiceError.SessionUnavailable)
                                }
                          }
          yield result.map(_ => locked).left.map(identity)
        }
    }

  def verifySafety(user: ByteVector): IO[Either[ServiceError, Unit]] =
    AppService.publicKey(user).flatMap {
      case Left(error)    => IO.pure(Left(error))
      case Right(userPub) =>
        withUnlockedEither { running =>
          running.runtime.submit(AppEvent.SafetyVerified(userPub, clock.millis())).map {
            case true  => Right(())
            case false => Left(ServiceError.SessionUnavailable)
          }
        }
    }

  def sendMessage(
    conversationId: ByteVector,
    body: String,
    quoteMessageId: Option[Long] = None
  ): IO[Either[ServiceError, Long]] =
    withUnlockedEither { running =>
      val quote: IO[Either[ServiceError, Option[yochat.core.QuoteRef]]] =
        quoteMessageId match
          case None     => IO.pure(Right(None))
          case Some(id) =>
            running.store.messageById(id).map {
              case Left(error)                                                    => Left(ServiceError.StoreFailed(error.code))
              case Right(None)                                                    => Left(ServiceError.NotFound)
              case Right(Some(record)) if record.conversationId != conversationId =>
                Left(ServiceError.BadRequest("quote-conversation"))
              case Right(Some(record))                                            =>
                Right(Some(yochat.core.QuoteRef(record.authorPub, record.devicePub, record.seq, excerptOf(record.body))))
            }
      quote
        .flatMap {
          case Left(error)  => IO.pure(Left(error))
          case Right(value) =>
            s2bForConversation(running.store, conversationId)
              .flatMap { s2b =>
                running.runtime
                  .sendMessage(conversationId, body, s2b, value)
                  .map(id => Right(id))
              }
        }
        .handleErrorWith {
          case error: RuntimeError =>
            error.getMessage match
              case "queue-full" | "send-timeout" => IO.pure(Left(ServiceError.SendRefused(error.getMessage)))
              case "send-rejected"               => IO.pure(Left(ServiceError.BadRequest("send-rejected")))
              case reason                        => IO.pure(Left(ServiceError.RuntimeFailed(reason)))
          case error               =>
            IO.pure(Left(ServiceError.RuntimeFailed(error.getClass.getSimpleName)))
        }
    }

  // ---- S5 file transfer ----------------------------------------------------------------------------------------

  private def withFileService[A](running: Running)(body: yochat.files.FileService => IO[A]): IO[A] =
    running.files match
      case Some(files) => body(files)
      case None        => IO.raiseError(new RuntimeError("file-face-unavailable"))

  def sendFile(
    conversationId: ByteVector,
    path: String,
    copy: Boolean,
    expiryDays: Long,
    caption: String
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      (for
        files        <- IO.fromOption(running.files)(new RuntimeError("file-face-unavailable"))
        conversation <- running.store.loadConversation(conversationId).flatMap {
                          case Right(value) => IO.pure(value)
                          case Left(error)  => IO.raiseError(new RuntimeError(error.code))
                        }
        peerDevice   <- running.store.peerDeviceFor(conversation.peerUserPub).flatMap {
                          case Right(Some(value)) => IO.pure(value)
                          case _                  => IO.raiseError(new RuntimeError("peer-device-unavailable"))
                        }
        prepared     <- files
                          .prepareSend(
                            yochat.files.SendRequest(
                              conversationId,
                              conversation.peerUserPub,
                              peerDevice,
                              java.nio.file.Path.of(path),
                              copy,
                              clock.millis() + math.max(1L, math.min(expiryDays, 30L)) * 24L * 60L * 60L * 1000L,
                              None
                            )
                          )
                          .flatMap {
                            case Right(value) => IO.pure(value)
                            case Left(error)  => IO.raiseError(new RuntimeError(s"file:${error.code}"))
                          }
        s2b          <- s2bForConversation(running.store, conversationId)
        messageId    <- running.runtime.sendMessage(
                          conversationId,
                          caption,
                          s2b,
                          None,
                          Some(
                            yochat.core.FileAttachment(
                              prepared.descriptor,
                              prepared.insert.meta.sourcePath,
                              prepared.insert.meta.sourceMtime,
                              prepared.insert.meta.sourceSize,
                              Some(prepared.leaves)
                            )
                          )
                        )
      yield ujson.Obj("messageId" -> messageId, "sendId" -> prepared.descriptor.sendId.toHex)).attempt.map {
        case Right(value)              => Right(value)
        case Left(error: RuntimeError) =>
          error.getMessage match
            case reason if reason.startsWith("file:") => Left(ServiceError.BadRequest(reason))
            case "file-face-unavailable"              => Left(ServiceError.BadRequest("file-face-unavailable"))
            case "peer-device-unavailable"            => Left(ServiceError.BadRequest("peer-device-unavailable"))
            case reason                               => Left(ServiceError.RuntimeFailed(reason))
        case Left(_)                   => Left(ServiceError.RuntimeFailed("file-send"))
      }
    }

  def revokeFileSend(messageId: Long): IO[Either[ServiceError, Unit]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        running.store.loadFileSendByMessage(messageId).flatMap {
          case Left(error)       => IO.pure(Left(ServiceError.StoreFailed(error.code)))
          case Right(None)       => IO.pure(Left(ServiceError.NotFound))
          case Right(Some(send)) =>
            files.revokeSend(send.peerUserPub, send.peerDevicePub, send.sendId).map(mapFileError)
        }
      }
    }

  def extendFileSend(messageId: Long, expiryDays: Long): IO[Either[ServiceError, Unit]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        running.store.loadFileSendByMessage(messageId).flatMap {
          case Left(error)       => IO.pure(Left(ServiceError.StoreFailed(error.code)))
          case Right(None)       => IO.pure(Left(ServiceError.NotFound))
          case Right(Some(send)) =>
            val expiresAt = clock.millis() + math.max(1L, math.min(expiryDays, 30L)) * 24L * 60L * 60L * 1000L
            files.extendSend(send.peerUserPub, send.peerDevicePub, send.sendId, expiresAt).map(mapFileError)
        }
      }
    }

  def registerShare(
    path: String,
    displayName: Option[String],
    kind: String,
    grants: Vector[(String, String)],
    expiresAt: Option[Long]
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        val kindValue = kind match
          case "file" => yochat.store.FileShareKind.File
          case "dir"  => yochat.store.FileShareKind.Directory
          case _      => yochat.store.FileShareKind.Directory
        files
          .registerShare(
            yochat.files.RegisterShareRequest(
              path,
              displayName,
              kindValue,
              grants.map { case (scope, id) => yochat.files.ShareGrantInput(scope, id) },
              expiresAt
            )
          )
          .map(_.left.map(fileError).map(record => ujson.Obj("shareId" -> record.shareId.toHex)))
      }
    }

  def saveUpload(bytes: Array[Byte], name: String): IO[Either[ServiceError, Value]] =
    if bytes.isEmpty then IO.pure(Left(ServiceError.BadRequest("upload-empty")))
    else
      IO.blocking {
        val directory = config.dataDir.resolve("uploads")
        java.nio.file.Files.createDirectories(directory)
        val safeName  = yochat.core.DisplayName.sanitize(name)
        val target    = directory.resolve(s"${yochat.files.FileCrypto.randomBytes(8).toHex}-$safeName")
        java.nio.file.Files.write(target, bytes)
        ujson.Obj("path" -> target.toString, "size" -> bytes.length.toLong)
      }.attempt
        .map {
          case Right(value) => Right(value)
          case Left(_)      => Left(ServiceError.RuntimeFailed("upload"))
        }

  def fileSharesJson: IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        files.localShares.map(_.left.map(fileError).map(shares => ujson.Arr(shares.map(shareJson)*)))
      }
    }

  def revokeFileShare(shareId: ByteVector): IO[Either[ServiceError, Unit]] =
    withUnlockedEither { running =>
      withFileService(running)(files => files.revokeShare(shareId).map(mapFileError))
    }

  def browseShares(peerUser: ByteVector): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        for
          user   <- yochat.core.Ed25519Public.from(peerUser) match
                      case Right(value) => IO.pure(value)
                      case Left(_)      => IO.raiseError(new RuntimeError("peer-user"))
          device <- running.store.peerDeviceFor(user).flatMap {
                      case Right(Some(value)) => IO.pure(value)
                      case _                  => IO.raiseError(new RuntimeError("peer-device-unavailable"))
                    }
          result <- files.browseShares(user, device)
        yield result.left
          .map(fileError)
          .map(values =>
            ujson.Arr(
              values.map(value =>
                ujson.Obj(
                  "shareId"     -> value.shareId,
                  "displayName" -> value.displayName,
                  "isDir"       -> value.isDirectory,
                  "size"        -> value.size.map(size => ujson.Num(size.toDouble)).getOrElse(ujson.Null),
                  "expiresAt"   -> value.expiresAt.map(value => ujson.Num(value.toDouble)).getOrElse(ujson.Null)
                )
              )*
            )
          )
      }
    }

  def browseDirectory(
    peerUser: ByteVector,
    shareId: ByteVector,
    relative: String,
    cursor: Option[String]
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        for
          user   <- yochat.core.Ed25519Public.from(peerUser) match
                      case Right(value) => IO.pure(value)
                      case Left(_)      => IO.raiseError(new RuntimeError("peer-user"))
          device <- running.store.peerDeviceFor(user).flatMap {
                      case Right(Some(value)) => IO.pure(value)
                      case _                  => IO.raiseError(new RuntimeError("peer-device-unavailable"))
                    }
          result <- files.browseDirectory(user, device, shareId, relative, cursor)
        yield result.left
          .map(fileError)
          .map(view =>
            ujson.Obj(
              "entries" -> ujson
                .Arr(view.entries.map(entry => ujson.Obj("name" -> entry.name, "isDir" -> entry.isDirectory, "size" -> entry.size))*),
              "next"    -> view.next.map(ujson.Str(_)).getOrElse(ujson.Null),
              "skipped" -> view.skippedSymlinks
            )
          )
      }
    }

  def startFileDownload(messageId: Long, downloadId: Option[ByteVector]): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        running.store.loadFileSendByMessage(messageId).flatMap {
          case Left(error)       => IO.pure(Left(ServiceError.StoreFailed(error.code)))
          case Right(None)       => IO.pure(Left(ServiceError.NotFound))
          case Right(Some(send)) =>
            val id         = downloadId.getOrElse(yochat.files.FileCrypto.randomBytes(16))
            val descriptor = yochat.core.FileDescriptor(
              send.sendId,
              send.meta.contentId,
              send.meta.size,
              send.meta.chunkSize,
              send.meta.chunkCount,
              send.meta.chunkRoot,
              send.expiresAt,
              send.peerDevicePub,
              send.meta.copy,
              send.meta.displayName
            )
            files
              .startDownloadSend(send.peerUserPub, send.peerDevicePub, descriptor, id)
              .map(_.left.map(fileError).map(_ => ujson.Obj("downloadId" -> id.toHex)))
        }
      }
    }

  def startShareDownload(
    peerUser: ByteVector,
    shareId: ByteVector,
    relative: String,
    expectedContentId: Option[ByteVector],
    downloadId: Option[ByteVector]
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        for
          user   <- yochat.core.Ed25519Public.from(peerUser) match
                      case Right(value) => IO.pure(value)
                      case Left(_)      => IO.raiseError(new RuntimeError("peer-user"))
          device <- running.store.peerDeviceFor(user).flatMap {
                      case Right(Some(value)) => IO.pure(value)
                      case _                  => IO.raiseError(new RuntimeError("peer-device-unavailable"))
                    }
          id      = downloadId.getOrElse(yochat.files.FileCrypto.randomBytes(16))
          result <- files.startDownloadShare(user, device, shareId, relative, expectedContentId, id)
        yield result.left.map(fileError).map(_ => ujson.Obj("downloadId" -> id.toHex))
      }
    }

  def fileDownloadsJson: IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        files.downloadViews.map(values =>
          Right(
            ujson.Arr(
              values.map(view =>
                ujson.Obj(
                  "downloadId"     -> view.downloadId,
                  "contentId"      -> view.contentId,
                  "displayName"    -> view.displayName,
                  "size"           -> view.size,
                  "receivedChunks" -> view.receivedChunks,
                  "chunkCount"     -> view.chunkCount,
                  "bytes"          -> view.bytes,
                  "state"          -> view.state,
                  "error"          -> view.error.map(ujson.Str(_)).getOrElse(ujson.Null),
                  "sources"        -> view.sources,
                  "path"           -> view.path.map(ujson.Str(_)).getOrElse(ujson.Null)
                )
              )*
            )
          )
        )
      }
    }

  def cancelFileDownload(downloadId: ByteVector): IO[Either[ServiceError, Unit]] =
    withUnlockedEither { running =>
      withFileService(running)(files => files.cancelDownload(downloadId).map(mapFileError))
    }

  def registerMirror(downloadId: ByteVector): IO[Either[ServiceError, Unit]] =
    withUnlockedEither { running =>
      withFileService(running)(files => files.registerMirrorForDownload(downloadId).map(mapFileError))
    }

  def mirrorConsentsJson: IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        files.mirrorConsents.map(values =>
          Right(
            ujson.Arr(
              values.map(value =>
                ujson.Obj(
                  "id"              -> value.id,
                  "contentTag"      -> value.contentTag,
                  "requesterUser"   -> value.requesterUser,
                  "requesterDevice" -> value.requesterDevice,
                  "displayName"     -> value.displayName,
                  "size"            -> value.size
                )
              )*
            )
          )
        )
      }
    }

  def answerMirrorConsent(id: String, decision: String): IO[Either[ServiceError, Unit]] =
    withUnlockedEither { running =>
      withFileService(running)(files => files.answerConsent(id, decision).map(mapFileError))
    }

  def fileStatsJson: IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        for
          stats  <- files.stats
          active <- files.activeTransfers
        yield Right(
          ujson.Obj(
            "rejected"        -> stats.rejected,
            "queued"          -> stats.queued,
            "activeTransfers" -> ujson.Arr(
              active.map(item =>
                ujson.Obj(
                  "transferId"   -> item.transferId,
                  "peerUser"     -> item.peerUser,
                  "peerDevice"   -> item.peerDevice,
                  "bytes"        -> item.bytes,
                  "rate"         -> item.rate,
                  "relativePath" -> item.relativePath,
                  "startedAt"    -> item.startedAt,
                  "network"      -> "经中继 · 请求方地址不可见"
                )
              )*
            )
          )
        )
      }
    }

  def transferRecordsJson(
    contentTag: Option[ByteVector],
    peerUser: Option[ByteVector],
    from: Option[Long],
    to: Option[Long],
    limit: Int
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        val user = peerUser.flatMap(value => yochat.core.Ed25519Public.from(value).toOption)
        files
          .listRecords(contentTag, user, from, to, limit)
          .map(
            _.left
              .map(fileError)
              .map(records =>
                ujson.Arr(
                  records.map(record =>
                    ujson.Obj(
                      "id"         -> record.id,
                      "direction"  -> record.direction.toString,
                      "kind"       -> record.kind.toString,
                      "peerUser"   -> record.peerUserPub.bytes.toHex,
                      "peerDevice" -> record.peerDevicePub.bytes.toHex,
                      "startedAt"  -> record.startedAt,
                      "endedAt"    -> record.endedAt.map(value => ujson.Num(value.toDouble)).getOrElse(ujson.Null),
                      "bytes"      -> record.bytes,
                      "outcome"    -> record.outcome.toString,
                      "error"      -> record.errorCode.map(ujson.Str(_)).getOrElse(ujson.Null)
                    )
                  )*
                )
              )
          )
      }
    }

  def transferSummaryJson(
    contentTag: Option[ByteVector],
    peerUser: Option[ByteVector],
    from: Option[Long],
    to: Option[Long]
  ): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        val user = peerUser.flatMap(value => yochat.core.Ed25519Public.from(value).toOption)
        files
          .summarize(contentTag, user, from, to)
          .map(
            _.left
              .map(fileError)
              .map(summary =>
                ujson.Obj(
                  "downloads"         -> summary.downloads,
                  "uniqueDownloaders" -> summary.uniqueDownloaders,
                  "successes"         -> summary.successes,
                  "uniqueSuccessful"  -> summary.uniqueSuccessful,
                  "browses"           -> summary.browses,
                  "uniqueBrowsers"    -> summary.uniqueBrowsers
                )
              )
          )
      }
    }

  def deleteTransferRecords(from: Option[Long], to: Option[Long]): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      withFileService(running) { files =>
        files.deleteRecords(from, to).map(_.left.map(fileError).map(deleted => ujson.Obj("deleted" -> deleted)))
      }
    }

  private def shareJson(share: yochat.store.FileShareRecord): Value =
    ujson.Obj(
      "shareId"     -> share.shareId.toHex,
      "displayName" -> share.meta.displayName,
      "kind"        -> (if share.meta.kind == yochat.store.FileShareKind.Directory then "dir" else "file"),
      "status"      -> share.status.toString,
      "size"        -> share.meta.size.map(value => ujson.Num(value.toDouble)).getOrElse(ujson.Null),
      "expiresAt"   -> share.expiresAt.map(value => ujson.Num(value.toDouble)).getOrElse(ujson.Null)
    )

  private def fileError(error: yochat.files.FileError): ServiceError =
    error match
      case yochat.files.FileError.NotFound => ServiceError.NotFound
      case _                               => ServiceError.BadRequest(error.code)

  private def mapFileError(value: Either[yochat.files.FileError, Unit]): Either[ServiceError, Unit] =
    value.left.map(fileError)

  private def excerptOf(body: ByteVector): String =
    val text                                                               = new String(body.toArray, java.nio.charset.StandardCharsets.UTF_8)
    val codePoints                                                         = text.codePoints().toArray
    def loop(index: Int, used: Int, builder: StringBuilder): StringBuilder =
      if index >= codePoints.length || used >= yochat.core.DataPayload.MaxExcerptBytes then builder
      else
        val piece = new String(Character.toChars(codePoints(index)))
        val size  = piece.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
        if used + size <= yochat.core.DataPayload.MaxExcerptBytes then loop(index + 1, used + size, builder.append(piece))
        else builder
    loop(0, 0, new StringBuilder()).toString

  def startRekey(sessionId: ByteVector): IO[Either[ServiceError, Unit]] =
    SessionId.from(sessionId) match
      case Left(_)      => IO.pure(Left(ServiceError.BadRequest("session-id")))
      case Right(value) =>
        withUnlockedEither { running =>
          running.runtime
            .startRekey(value)
            .map(_ => Right(()))
            .handleErrorWith(error => IO.pure(Left(ServiceError.BadRequest(error.getClass.getSimpleName))))
        }

  def createPairingInvite(ttlMs: Long): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.pairing
        .createInvite(clock.millis(), ttlMs)
        .map {
          case Left(error) => Left(ServiceError.BadRequest(error))
          case Right(code) => Right(ujson.Obj("code" -> code))
        }
    }

  def inspectPairing(requestCode: String): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.pairing
        .inspect(requestCode, clock.millis())
        .map(_.left.map(ServiceError.BadRequest.apply))
    }

  def confirmPairing(requestCode: String, confirmation: String): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.pairing
        .confirm(requestCode, confirmation, clock.millis())
        .flatMap {
          case Left(error) => IO.pure(Left(ServiceError.BadRequest(error)))
          case Right(code) => running.scheduler.publishDeviceList.start.as(Right(ujson.Obj("authCode" -> code)))
        }
    }

  def contactDevicesJson(userRaw: String): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      ByteVector.fromHex(userRaw).flatMap(Ed25519Public.from(_).toOption) match
        case None       => IO.pure(Left(ServiceError.BadRequest("user")))
        case Some(user) =>
          PeerDeviceListService.devicesFor(running.store, user).map {
            case Left(error)    => Left(ServiceError.BadRequest(error))
            case Right(entries) =>
              Right(
                ujson.Obj(
                  "devices" -> ujson.Arr(entries.map { entry =>
                    ujson.Obj(
                      "devicePub" -> entry.devicePub.bytes.toHex,
                      "role"      -> (if entry.role == yochat.core.s2.PeerDeviceRole.Primary then "primary" else "companion"),
                      "name"      -> entry.name,
                      "joinedAt"  -> entry.joinedAt,
                      "revokedAt" -> entry.revokedAt.map(value => ujson.Num(value.toDouble)).getOrElse(ujson.Null)
                    )
                  }*)
                )
              )
          }
    }

  def devicesJson: IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.pairing.listDevicesJson.map {
        case Left(error)  => Left(ServiceError.BadRequest(error))
        case Right(value) => Right(ujson.Obj("devices" -> value))
      }
    }

  def syncDevice(deviceRaw: String): IO[Either[ServiceError, Unit]] =
    withUnlockedEither { running =>
      ByteVector.fromHex(deviceRaw).flatMap(Ed25519Public.from(_).toOption) match
        case None         => IO.pure(Left(ServiceError.BadRequest("device")))
        case Some(device) =>
          for
            loaded <- running.store.loadDevice(device)
            synced <- running.store.loadDeviceSync(device)
            result <- (loaded, synced) match
                        case (Left(error), _)             => IO.pure(Left(ServiceError.BadRequest(error.code)))
                        case (_, Left(error))             => IO.pure(Left(ServiceError.BadRequest(error.code)))
                        case (Right(record), Right(sync)) =>
                          (Key32.from(sync.syncRoot), JoinManifest.fromCanonical(record.joinManifest)) match
                            case (Left(_), _)                   => IO.pure(Left(ServiceError.BadRequest("sync-root")))
                            case (_, Left(_))                   => IO.pure(Left(ServiceError.BadRequest("join-manifest")))
                            case (Right(root), Right(manifest)) =>
                              DeviceSyncService
                                .create(
                                  running.store,
                                  running.relay,
                                  device,
                                  Crypto.sha256(record.authorization).bytes,
                                  root,
                                  sync.lastAckedSyncSeq,
                                  sync.lastBatchSeq,
                                  sync.lastBatchHash,
                                  manifest
                                )
                                .flatMap(_.sendSnapshot)
                                .map(_.left.map(ServiceError.BadRequest.apply))
          yield result
    }

  def revokeDevice(deviceRaw: String): IO[Either[ServiceError, Unit]] =
    withUnlockedEither { running =>
      running.pairing.revoke(deviceRaw).flatMap {
        case Left(error) => IO.pure(Left(ServiceError.BadRequest(error)))
        case Right(_)    => running.scheduler.publishDeviceList.start.as(Right(()))
      }
    }

  private def s2bForConversation(store: Store, conversationId: ByteVector): IO[Boolean] =
    store.s2bSeen.flatMap {
      case Left(_)      => IO.pure(false)
      case Right(false) => IO.pure(false)
      case Right(true)  =>
        store.loadConversation(conversationId).flatMap {
          case Left(_)             => IO.pure(false)
          case Right(conversation) =>
            store.loadPeerDeviceList(conversation.peerUserPub).map {
              case Right(list) => (list.features & yochat.core.s2.PeerDeviceList.FeatureS2b) != 0L
              case Left(_)     => false
            }
        }
    }

  def close: IO[Unit] = lock

  private def open(source: KeySource): IO[Either[ServiceError, Running]] =
    val storeConfig = StoreConfig.default(config.dataDir, source)
    Store.open(storeConfig).allocated.flatMap {
      case (Left(yochat.store.StorageError.UnlockFailed), releaseStore) =>
        releaseStore.as(Left(ServiceError.UnlockFailed))
      case (Left(error), releaseStore)                                  => releaseStore.as(Left(ServiceError.StoreFailed(error.code)))
      case (Right(store), releaseStore)                                 => startRunning(store, releaseStore)
    }

  private def startRunning(store: yochat.store.Store, releaseStore: IO[Unit]): IO[Either[ServiceError, Running]] =
    RelayClient.connect(config.relayHost, config.relayPort, store.identity.devicePublic).allocated.flatMap { case (relay, releaseRelay) =>
      (for
        pairing                       <- DevicePairingService.create(store)
        scheduler                     <- DeviceSyncScheduler.create(store, relay, IO.delay(hub.publish("state")))
        groupRef                      <- Ref.of[IO, Option[GroupService]](None)
        runtime                       <- AppRuntime
                                           .start(
                                             store,
                                             relay,
                                             idleTimeoutMs = config.idleTimeoutMs,
                                             onState = _ => IO.delay(hub.publish("state")) *> scheduler.notifyChange,
                                             onGroupMessage = (group, body) =>
                                               AppService
                                                 .readRef(groupRef)
                                                 .flatMap(_.fold(IO.unit)(_.handleInbound(group, body)))
                                                 .attempt
                                                 .void
                                                 .start
                                                 .void
                                           )
                                           .allocated
        (runtimeValue, releaseRuntime) = runtime
        files                         <- startFileService(store, relay).allocated
        (filesValue, releaseFiles)     = files
        groups                        <- startGroupService(store, runtimeValue)
        _                             <- groups.fold(IO.unit)(service => groupRef.set(Some(service)) *> service.reconcile())
        running                        =
          Running(
            store,
            runtimeValue,
            relay,
            pairing,
            scheduler,
            filesValue,
            groups,
            releaseRuntime *> releaseFiles *> releaseRelay *> releaseStore
          )
        result                        <- running.runtime.state.attempt.flatMap {
                                           case Right(_)    => IO.pure(Right(running))
                                           case Left(error) => running.close.as(Left(ServiceError.RuntimeFailed(error.getClass.getSimpleName)))
                                         }
      yield result)
        .handleErrorWith(error => releaseRelay *> releaseStore *> IO.pure(Left(ServiceError.RuntimeFailed(error.getClass.getSimpleName))))
    }

  private def startGroupService(store: Store, runtime: AppRuntime): IO[Option[GroupService]] =
    if store.identity.role != yochat.store.IdentityRole.Primary then IO.pure(None)
    else
      store.identity.userPrivate match
        case None              => IO.pure(None)
        case Some(userPrivate) =>
          val identity = yochat.core.app.LocalIdentity(
            yochat.core.Ed25519KeyPair(userPrivate, store.identity.userPublic),
            yochat.core.Ed25519KeyPair(store.identity.devicePrivate, store.identity.devicePublic)
          )
          val gateway  = new GroupGateway:
            def send(conversationId: ByteVector, body: ByteVector, envelope: yochat.core.GroupEnvelope): IO[Long] =
              runtime.sendGroupMessage(conversationId, body, envelope)

            def setBlock(groupId: ByteVector, userPub: yochat.core.Ed25519Public, blocked: Boolean): IO[Unit] =
              runtime.setGroupBlock(groupId, userPub, blocked)

            def conversationsFor(userPub: yochat.core.Ed25519Public): IO[Vector[(yochat.core.Ed25519Public, ByteVector)]] =
              runtime.conversationsFor(userPub)

            def setGlobalGroupBlock(userPub: yochat.core.Ed25519Public, blocked: Boolean): IO[Unit] =
              runtime.setGlobalGroupBlock(userPub, blocked)
          GroupService.create(store, gateway, identity, clock, IO.delay(hub.publish("state"))).map(Some(_))

  private def startFileService(
    store: Store,
    relay: RelayClient
  ): Resource[IO, Option[yochat.files.FileService]] =
    if store.identity.role != yochat.store.IdentityRole.Primary then Resource.pure(None)
    else
      store.identity.userPrivate match
        case None              => Resource.pure(None)
        case Some(userPrivate) =>
          val identity = yochat.core.app.LocalIdentity(
            yochat.core.Ed25519KeyPair(userPrivate, store.identity.userPublic),
            yochat.core.Ed25519KeyPair(store.identity.devicePrivate, store.identity.devicePublic)
          )
          yochat.files.FileService
            .create(store, relay, identity, config.dataDir, clock, _ => IO.delay(hub.publish("files")))
            .map(Some(_))

  private def adopt(running: Running): IO[Either[ServiceError, AppState]] =
    sessionRef.set(Some(running)) *>
      running.runtime.awaitState(_.lock.isUnlocked, AppService.UnlockWait).attempt.flatMap {
        case Right(true) =>
          running.runtime.state.attempt.flatMap {
            case Right(state) => IO.pure(Right(state))
            case Left(error)  =>
              sessionRef.set(None) *> running.close.as(Left(ServiceError.RuntimeFailed(error.getClass.getSimpleName)))
          }
        case _           =>
          sessionRef.set(None) *> running.close.as(Left(ServiceError.SessionUnavailable))
      }

  def recoveryStatus: IO[Value] =
    instanceExists.flatMap { exists =>
      IO.delay(yochat.store.RecoveryFile.isPresent(StorePaths.under(config.dataDir).recoveryFile)).map { present =>
        ujson.Obj("instanceExists" -> exists, "recoveryFilePresent" -> present)
      }
    }

  def createRecovery: IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.store.recoveryFilePresent.flatMap { present =>
        running.store.recoveryAck.flatMap { ack =>
          if present && ack.getOrElse(false) then IO.pure(Left(ServiceError.BadRequest("already-exists")))
          else
            for
              words     <- RecoveryPhrase.generate
              positions <- IO.delay {
                             val all    = new SecureRandom()
                             val buffer = scala.collection.mutable.ArrayBuffer.from(0 until RecoveryPhrase.WordCount)
                             val picked = (0 until 3).map { _ =>
                               val index = all.nextInt(buffer.length)
                               buffer.remove(index)
                             }
                             picked.sorted.toVector
                           }
              now       <- IO.realTime.map(_.toMillis)
              _         <- running.store.writeRecoveryChallenge(Store.RecoveryChallenge(positions, now, 0))
              created   <- running.store.createRecoveryFile(words)
              result    <- created match
                             case Left(error) =>
                               running.store.clearRecoveryChallenge.as(Left(ServiceError.StoreFailed(error.code)))
                             case Right(_)    =>
                               IO.pure(
                                 Right(
                                   ujson.Obj(
                                     "words"     -> ujson.Arr(words.map(ujson.Str.apply)*),
                                     "positions" -> ujson.Arr(positions.map(value => ujson.Num(value.toDouble))*)
                                   )
                                 )
                               )
            yield result
        }
      }
    }

  def confirmRecovery(words: Vector[String]): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.store.recoveryChallenge.flatMap {
        case Left(error)            => IO.pure(Left(ServiceError.StoreFailed(error.code)))
        case Right(None)            => IO.pure(Left(ServiceError.BadRequest("no-challenge")))
        case Right(Some(challenge)) =>
          val normalized = words.map(RecoveryPhrase.normalize).filter(_.nonEmpty)
          val expired    = IO.realTime.map(now => now.toMillis - challenge.createdAtMs > AppService.ChallengeTtlMs)
          expired.flatMap { isExpired =>
            if isExpired || challenge.attempts >= AppService.ChallengeAttempts then
              running.store.clearRecoveryChallenge.as(Left(ServiceError.BadRequest("challenge-expired")))
            else if normalized.size != challenge.positions.size then
              running.store
                .writeRecoveryChallenge(challenge.copy(attempts = challenge.attempts + 1))
                .as(
                  Left(ServiceError.BadRequest("recovery-words"))
                )
            else
              running.store.revealRecoveryPhrase.flatMap {
                case Left(error)   => IO.pure(Left(ServiceError.StoreFailed(error.code)))
                case Right(phrase) =>
                  val expected = challenge.positions.map(index => phrase(index))
                  if expected == normalized then
                    running.store.markRecoveryAck *> running.store.clearRecoveryChallenge.as(
                      Right(ujson.Obj("confirmed" -> true))
                    )
                  else
                    running.store
                      .writeRecoveryChallenge(challenge.copy(attempts = challenge.attempts + 1))
                      .as(
                        Left(ServiceError.BadRequest("recovery-words"))
                      )
              }
          }
      }
    }

  def ackRecovery(passphrase: Array[Char]): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.store.verifyPassphrase(passphrase).flatMap {
        case Left(yochat.store.StorageError.UnlockFailed) => IO.pure(Left(ServiceError.UnlockFailed))
        case Left(error)                                  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
        case Right(false)                                 => IO.pure(Left(ServiceError.UnlockFailed))
        case Right(true)                                  =>
          running.store.recoveryFilePresent.flatMap { present =>
            if !present then IO.pure(Left(ServiceError.BadRequest("no-recovery-file")))
            else running.store.markRecoveryAck.as(Right(ujson.Obj("acknowledged" -> true)))
          }
      }
    }.guarantee(IO.delay(Arrays.fill(passphrase, '\u0000')).void)

  def revealRecovery(passphrase: Array[Char]): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.store.verifyPassphrase(passphrase).flatMap {
        case Left(yochat.store.StorageError.UnlockFailed) => IO.pure(Left(ServiceError.UnlockFailed))
        case Left(error)                                  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
        case Right(false)                                 => IO.pure(Left(ServiceError.UnlockFailed))
        case Right(true)                                  =>
          running.store.revealRecoveryPhrase.map {
            case Left(error)  => Left(ServiceError.StoreFailed(error.code))
            case Right(words) => Right(ujson.Obj("words" -> ujson.Arr(words.map(ujson.Str.apply)*)))
          }
      }
    }.guarantee(IO.delay(Arrays.fill(passphrase, '\u0000')).void)

  def exportRecoveryFile(passphrase: Array[Char]): IO[Either[ServiceError, Value]] =
    withUnlockedEither { running =>
      running.store.verifyPassphrase(passphrase).flatMap {
        case Left(yochat.store.StorageError.UnlockFailed) => IO.pure(Left(ServiceError.UnlockFailed))
        case Left(error)                                  => IO.pure(Left(ServiceError.StoreFailed(error.code)))
        case Right(false)                                 => IO.pure(Left(ServiceError.UnlockFailed))
        case Right(true)                                  =>
          running.store.recoveryFileBytes.map {
            case Left(error)  => Left(ServiceError.StoreFailed(error.code))
            case Right(bytes) => Right(ujson.Obj("recoveryFile" -> Base64.getEncoder.encodeToString(bytes.toArray)))
          }
      }
    }.guarantee(IO.delay(Arrays.fill(passphrase, '\u0000')).void)

  def importRecoveryFile(encoded: String): IO[Either[ServiceError, Value]] =
    instanceExists.flatMap { exists =>
      if exists then IO.pure(Left(ServiceError.BadRequest("instance-exists")))
      else
        IO.delay {
          try Right(ByteVector.view(Base64.getDecoder.decode(encoded)))
          catch case _: IllegalArgumentException => Left(ServiceError.BadRequest("recovery-file"))
        }.flatMap {
          case Left(error)  => IO.pure(Left(error))
          case Right(bytes) =>
            yochat.store.RecoveryFile.writeBytes(StorePaths.under(config.dataDir).recoveryFile, bytes).map {
              case Left(error) => Left(ServiceError.StoreFailed(error.code))
              case Right(_)    => Right(ujson.Obj("imported" -> true))
            }
        }
    }

  def restoreInstance(
    phrase: String,
    newPassphrase: String,
    recoveryFile: Option[String]
  ): IO[Either[ServiceError, Value]] =
    val words = RecoveryPhrase.normalize(phrase).split(" ").toVector.filter(_.nonEmpty)
    if newPassphraseValid(newPassphrase) then
      RecoveryPhrase.decode(phrase) match
        case Left(_)  => IO.pure(Left(ServiceError.BadRequest("recovery-phrase")))
        case Right(_) =>
          val blob = recoveryFile match
            case None        => Right(None)
            case Some(value) =>
              try Right(Some(ByteVector.view(Base64.getDecoder.decode(value))))
              catch case _: IllegalArgumentException => Left(ServiceError.BadRequest("recovery-file"))
          blob match
            case Left(error)  => IO.pure(Left(error))
            case Right(bytes) =>
              mutex.permit.use { _ =>
                AppService.readRef(sessionRef).flatMap {
                  case Some(_) => IO.pure(Left(ServiceError.AlreadyUnlocked))
                  case None    =>
                    instanceExists.flatMap { exists =>
                      if exists then IO.pure(Left(ServiceError.BadRequest("instance-exists")))
                      else
                        val config0 = StoreConfig.default(config.dataDir, KeySource.KeyFile(newPassphrase.toCharArray))
                        Store.restore(config0, words, newPassphrase.toCharArray, bytes).allocated.flatMap {
                          case (Left(error), release)  => release.as(Left(ServiceError.StoreFailed(error.code)))
                          case (Right(store), release) =>
                            store.markRecoveryAck *> startRunning(store, release).flatMap {
                              case Left(error)    => release.as(Left(error))
                              case Right(running) =>
                                adopt(running).map {
                                  case Left(error)  => Left(error)
                                  case Right(state) =>
                                    Right(
                                      ujson.Obj("restored" -> true, "userId" -> state.identity.map(_.user.publicKey.bytes.toHex).getOrElse(""))
                                    )
                                }
                            }
                        }
                    }
                }
              }
    else IO.pure(Left(ServiceError.WeakPassphrase))

  def resetInstance(confirmation: String): IO[Either[ServiceError, Value]] =
    if confirmation != AppService.ResetConfirmation then IO.pure(Left(ServiceError.BadRequest("confirmation")))
    else
      mutex.permit.use { _ =>
        AppService.readRef(sessionRef).flatMap {
          case Some(_) => IO.pure(Left(ServiceError.AlreadyUnlocked))
          case None    =>
            IO.realTime.flatMap { now =>
              Store.resetInstance(config.dataDir, now.toMillis).map {
                case Left(error) => Left(ServiceError.StoreFailed(error.code))
                case Right(path) => Right(ujson.Obj("resetTo" -> path.toString))
              }
            }
        }
      }

  private def newPassphraseValid(value: String): Boolean =
    value.length >= AppService.MinPassphraseLength

  private def unlockedState(running: Running): IO[Either[ServiceError, AppState]] =
    running.runtime.state.map(state => if state.lock.isUnlocked then Right(state) else Left(ServiceError.Locked))

  private def withUnlockedEither[A](action: Running => IO[Either[ServiceError, A]]): IO[Either[ServiceError, A]] =
    withRunningEither { running =>
      unlockedState(running).flatMap {
        case Left(error) => IO.pure(Left(error))
        case Right(_)    => action(running)
      }
    }

  private def withRunning[A](action: Running => IO[A]): IO[Either[ServiceError, A]] =
    AppService.readRef(sessionRef).flatMap {
      case None        => IO.pure(Left(ServiceError.Locked))
      case Some(value) => action(value).map(Right(_))
    }

  private def withRunningEither[A](action: Running => IO[Either[ServiceError, A]]): IO[Either[ServiceError, A]] =
    AppService.readRef(sessionRef).flatMap {
      case None        => IO.pure(Left(ServiceError.Locked))
      case Some(value) => action(value)
    }

object AppService:

  private val MinPassphraseLength: Int   = 8
  private val UnlockWait: FiniteDuration = 5.seconds
  val ChallengeTtlMs: Long               = 30L * 60L * 1000L
  val ChallengeAttempts: Int             = 5
  val ResetConfirmation: String          = "重新开始"

  def create(config: ServiceConfig, hub: EventHub, clock: Clock = Clock.systemUTC()): IO[AppService] =
    for
      session <- Ref.of[IO, Option[Running]](None)
      mutex   <- Semaphore[IO](1)
    yield new AppService(config, hub, session, mutex, clock)

  private def readRef[A](ref: Ref[IO, A]): IO[A] =
    ref.get // scalafix:ok DisableSyntax.no-unsafe-get

  private def publicKey(raw: ByteVector): IO[Either[ServiceError, yochat.core.Ed25519Public]] =
    yochat.core.Ed25519Public.from(raw) match
      case Right(value) => IO.pure(Right(value))
      case Left(_)      => IO.pure(Left(ServiceError.BadRequest("public-key")))
