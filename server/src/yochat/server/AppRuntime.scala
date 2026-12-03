package yochat.server

import java.security.SecureRandom
import java.time.Clock

import scala.concurrent.duration.*

import cats.effect.{Deferred, FiberIO, IO, Ref, Resource}
import cats.effect.std.Queue
import scodec.bits.ByteVector

import yochat.core.{
  ControlExtension,
  Crypto,
  Ed25519Public,
  Invitation,
  MessageKind,
  Nonce,
  RekeyAccept,
  RekeyId,
  RekeyRequest,
  RekeyRole,
  Reply,
  ReplyResult,
  SessionId,
  WireFrame,
  X25519KeyPair,
  X25519Private
}
import yochat.core.app.*
import yochat.store.Store
import yochat.transport.{ByteBudget, RelayClient, RelayPayload}

final private[server] class RuntimeError(message: String) extends RuntimeException(message)

private[server] enum RuntimeCommand:
  case App(event: AppEvent)
  case Send(messageId: Long, event: AppEvent, reply: Deferred[IO, Either[String, Long]])
  case Inbound(from: Ed25519Public, payload: RelayPayload, bytes: Long)
  case Connection(online: Boolean, nowMs: Long)

/** Single-writer runtime around the pure application kernel. Every inbound and effect completion is serialized through one bounded queue;
  * persistence and transport effects are executed in order before the next event is applied.
  */
final class AppRuntime private (
  identity: LocalIdentity,
  store: Store,
  stateRef: Ref[IO, AppState],
  queue: Queue[IO, RuntimeCommand],
  timers: TimerService,
  notifications: Queue[IO, Notification],
  random: RuntimeRandom,
  messageIds: Ref[IO, Long],
  fatal: Ref[IO, Option[AppExecutionError]],
  lastNotificationRef: Ref[IO, Option[Notification]],
  clock: Clock,
  loopFiber: FiberIO[Unit],
  inboundFiber: FiberIO[Unit],
  updatesFiber: FiberIO[Unit]
):

  def state: IO[AppState] = AppRuntime.readRef(stateRef)

  def lastNotification: IO[Option[Notification]] = AppRuntime.readRef(lastNotificationRef)

  def submit(event: AppEvent): IO[Boolean] =
    AppRuntime.readRef(fatal).flatMap {
      case Some(_) => IO.pure(false)
      case None    => queue.tryOffer(RuntimeCommand.App(event))
    }

  private def ensureReady: IO[Unit] =
    AppRuntime.readRef(fatal).flatMap {
      case Some(error) => IO.raiseError(new RuntimeError(s"runtime-fatal:${error.code}"))
      case None        => IO.unit
    }

  def setGroupBlock(groupId: ByteVector, user: Ed25519Public, blocked: Boolean): IO[Unit] =
    ensureReady *> queue.offer(RuntimeCommand.App(AppEvent.SetGroupBlock(groupId, user, blocked))).void

  def setGlobalGroupBlock(userPub: Ed25519Public, blocked: Boolean): IO[Unit] =
    ensureReady *> queue.offer(RuntimeCommand.App(AppEvent.SetGlobalGroupBlock(userPub, blocked))).void

  /** Ids of outbound messages still waiting for delivery in one group, so history deletion can cancel them first. */
  def groupOutgoing(groupId: ByteVector): IO[Vector[Long]] =
    AppRuntime
      .readRef(stateRef)
      .map(
        _.outgoing.values.filter(message => message.group.exists(_.groupId == groupId)).map(_.id).toVector
      )

  def cancelOutgoing(messageId: Long): IO[Unit] =
    ensureReady *> queue.offer(RuntimeCommand.App(AppEvent.DeleteOutgoing(messageId))).void

  /** Peer devices this runtime has a conversation with, so group fanout can pick the member's primary device. */
  def conversationsFor(userPub: Ed25519Public): IO[Vector[(Ed25519Public, ByteVector)]] =
    AppRuntime.readRef(stateRef).map {
      _.conversations.values
        .filter(_.peerUserPub == userPub)
        .map(conversation => (conversation.peerDevicePub, conversation.id))
        .toVector
    }

  def sendGroupMessage(
    conversationId: ByteVector,
    body: ByteVector,
    group: yochat.core.GroupEnvelope
  ): IO[Long] =
    submitSend(conversationId, body, s2bEnabled = false, None, None, Some(group))

  def sendMessage(
    conversationId: ByteVector,
    body: String,
    s2bEnabled: Boolean = false,
    quote: Option[yochat.core.QuoteRef] = None,
    file: Option[yochat.core.FileAttachment] = None,
    group: Option[yochat.core.GroupEnvelope] = None
  ): IO[Long] =
    submitSend(conversationId, Crypto.text(body), s2bEnabled, quote, file, group)

  /** One bounded submit path for every user send; callers only choose the body and the optional metadata. */
  private def submitSend(
    conversationId: ByteVector,
    body: ByteVector,
    s2bEnabled: Boolean,
    quote: Option[yochat.core.QuoteRef],
    file: Option[yochat.core.FileAttachment],
    group: Option[yochat.core.GroupEnvelope]
  ): IO[Long] =
    for
      _        <- ensureReady
      current  <- AppRuntime.readRef(stateRef)
      _        <- if current.outgoing.size >= AppLimits.MaxOutgoing then IO.raiseError(new RuntimeError("queue-full"))
                  else IO.unit
      _        <- if Application.canSend(current, conversationId) then IO.unit
                  else IO.raiseError(new RuntimeError("send-rejected"))
      id       <- messageIds.updateAndGet(AppRuntime.nextId)
      nonce    <- random.nonce
      event     = AppEvent.UserSend(id, conversationId, body, nonce, clock.millis(), s2bEnabled, quote, file, group)
      reply    <- Deferred[IO, Either[String, Long]]
      accepted <- queue.tryOffer(RuntimeCommand.Send(id, event, reply))
      _        <- if accepted then IO.unit else IO.raiseError(new RuntimeError("event-queue-full"))
      outcome  <- reply.get.timeoutTo(30.seconds, IO.pure(Left("send-timeout"))) // scalafix:ok DisableSyntax.no-unsafe-get
      _        <- outcome match
                    case Right(_)     => IO.unit
                    case Left(reason) => IO.raiseError(new RuntimeError(reason))
    yield id

  def createInvitation(
    channelLabel: String,
    channelAccount: String,
    expectedAccount: Option[String],
    ttlMs: Long,
    note: String
  ): IO[Invitation] =
    for
      _          <- ensureReady
      ephemeral  <- random.x25519
      ratchet    <- random.x25519
      now         = clock.millis()
      expires     = AppRuntime.saturatingAdd(now, ttlMs)
      invitation <- IO.fromEither(
                      Invitation
                        .create(
                          identity.user,
                          identity.device,
                          ephemeral.publicKey,
                          ratchet.publicKey,
                          channelLabel,
                          channelAccount,
                          expires,
                          note
                        )
                        .left
                        .map(error => new RuntimeError(error.toString))
                    )
      accepted   <- submit(
                      AppEvent.InvitationCreated(
                        invitation,
                        ephemeral.privateKey,
                        ratchet.privateKey,
                        expectedAccount,
                        now
                      )
                    )
      _          <- if accepted then IO.unit else IO.raiseError(new RuntimeError("event-queue-full"))
      visible    <- awaitState(_.invitations.contains(invitation.fields.ephPub.bytes), 5.seconds)
      _          <- if visible then IO.unit else IO.raiseError(new RuntimeError("invitation-not-visible"))
      persisted  <- awaitStoredInvitation(invitation.fields.ephPub.bytes, _ => true, 5.seconds)
      _          <- if persisted then IO.unit else IO.raiseError(new RuntimeError("invitation-not-persisted"))
    yield invitation

  def receiveInvitation(text: String, expectedAccount: Option[String]): IO[Invitation] =
    for
      _          <- ensureReady
      invitation <- IO.fromEither(Invitation.fromText(text).left.map(error => new RuntimeError(error.toString)))
      accepted   <- submit(AppEvent.InvitationReceived(invitation, expectedAccount, clock.millis()))
      _          <- if accepted then IO.unit else IO.raiseError(new RuntimeError("event-queue-full"))
      visible    <- awaitState(_.invitations.contains(invitation.fields.ephPub.bytes), 5.seconds)
      _          <- if visible then IO.unit else IO.raiseError(new RuntimeError("invitation-not-visible"))
      persisted  <- awaitStoredInvitation(invitation.fields.ephPub.bytes, _ => true, 5.seconds)
      _          <- if persisted then IO.unit else IO.raiseError(new RuntimeError("invitation-not-persisted"))
    yield invitation

  def acceptInvitation(
    invitationId: ByteVector,
    channelLabel: String,
    channelAccount: String,
    note: String
  ): IO[ReplyResult] =
    for
      _              <- ensureReady
      state          <- AppRuntime.readRef(stateRef)
      invitation     <- state.invitations.get(invitationId) match
                          case Some(value) => IO.pure(value)
                          case None        => IO.raiseError(new RuntimeError("invitation-not-found"))
      _              <- if invitation.lifecycle == InvitationLifecycle.AwaitingReply then IO.unit
                        else IO.raiseError(new RuntimeError("invitation-not-pending"))
      _              <- invitation.expectedAccount match
                          case Some(expected) if expected != invitation.invitation.fields.channelAccount =>
                            IO.raiseError(new RuntimeError("account-mismatch"))
                          case _                                                                         => IO.unit
      ephemeral      <- random.x25519
      ratchet0       <- random.x25519
      ratchet1       <- random.x25519
      nonce          <- random.nonce
      conversationId <- random.bytes(32)
      now             = clock.millis()
      result         <- IO.fromEither(
                          Reply
                            .create(
                              invitation.invitation,
                              identity.user,
                              identity.device,
                              ephemeral,
                              ratchet0,
                              ratchet1,
                              channelLabel,
                              channelAccount,
                              note,
                              nonce,
                              now
                            )
                            .left
                            .map(error => new RuntimeError(error.toString))
                        )
      accepted       <- submit(AppEvent.ReplyCreated(invitationId, conversationId, result, now))
      _              <- if accepted then IO.unit else IO.raiseError(new RuntimeError("event-queue-full"))
      visible        <- awaitState(
                          _.invitations.get(invitationId).forall(_.lifecycle != InvitationLifecycle.AwaitingReply),
                          5.seconds
                        )
      _              <- if visible then IO.unit else IO.raiseError(new RuntimeError("reply-not-visible"))
      persisted      <- awaitStoredInvitation(
                          invitationId,
                          data => data.state == yochat.store.InvitationState.PendingReply && data.replyText.contains(result.text),
                          5.seconds,
                          missingIsSuccess = true
                        )
      _              <- if persisted then IO.unit else IO.raiseError(new RuntimeError("reply-not-persisted"))
    yield result

  def startRekey(sessionId: SessionId): IO[Unit] =
    for
      _        <- ensureReady
      state    <- AppRuntime.readRef(stateRef)
      _        <- if state.sessions.contains(sessionId) then IO.unit else IO.raiseError(new RuntimeError("session-not-found"))
      r1       <- random.x25519
      id       <- random.rekeyId
      nonce    <- random.nonce
      accepted <- submit(AppEvent.StartRekey(sessionId, r1, id, nonce, clock.millis()))
      _        <- if accepted then IO.unit else IO.raiseError(new RuntimeError("event-queue-full"))
    yield ()

  def nextNotification: IO[Notification] = notifications.take

  def fatalError: IO[Option[AppExecutionError]] = AppRuntime.readRef(fatal)

  private def awaitStoredInvitation(
    invitationId: ByteVector,
    predicate: yochat.store.InvitationData => Boolean,
    timeout: FiniteDuration,
    missingIsSuccess: Boolean = false
  ): IO[Boolean] =
    def loop(remaining: Long): IO[Boolean] =
      store.loadInvitation(invitationId).flatMap {
        case Right(record) if predicate(record.data)                         => IO.pure(true)
        case Right(_) if remaining > 0L                                      => IO.sleep(10.millis) *> loop(remaining - 10L)
        case Right(_)                                                        => IO.pure(false)
        case Left(yochat.store.StorageError.NotFound(_)) if missingIsSuccess => IO.pure(true)
        case Left(yochat.store.StorageError.NotFound(_)) if remaining > 0L   =>
          IO.sleep(10.millis) *> loop(remaining - 10L)
        case Left(error)                                                     => IO.raiseError(new RuntimeError(s"store:${error.code}"))
      }
    loop(timeout.toMillis)

  def awaitState(predicate: AppState => Boolean, timeout: FiniteDuration): IO[Boolean] =
    def loop(remaining: Long): IO[Boolean] =
      AppRuntime.readRef(stateRef).flatMap { current =>
        if predicate(current) then IO.pure(true)
        else if remaining <= 0L then IO.pure(false)
        else IO.sleep(10.millis) *> loop(remaining - 10L)
      }
    loop(timeout.toMillis)

  def close: IO[Unit] =
    loopFiber.cancel *> inboundFiber.cancel *> updatesFiber.cancel *> timers.close

object AppRuntime:

  val MaxInboundQueueBytes: Long = 8L * 1024L * 1024L

  private[server] def readRef[A](ref: Ref[IO, A]): IO[A] =
    ref.get // scalafix:ok DisableSyntax.no-unsafe-get

  /** Publish a fatal condition through the same state callback the UI already subscribes to; otherwise the runtime stops before the next state
    * event and an open window keeps showing stale content.
    */
  private[server] def publishFatal(
    fatal: Ref[IO, Option[AppExecutionError]],
    stateRef: Ref[IO, AppState],
    onState: AppState => IO[Unit],
    error: AppExecutionError
  ): IO[Unit] =
    fatal.set(Some(error)) *> readRef(stateRef).flatMap(onState)

  private[server] def isDurable(effect: AppEffect): Boolean =
    effect match
      case _: AppEffect.PersistOutbound | _: AppEffect.PersistInbound | _: AppEffect.PersistInboundAndRetire | _: AppEffect.PersistContact |
          _: AppEffect.PersistSession | _: AppEffect.PersistSafetyVerified | _: AppEffect.PersistInvitation | _: AppEffect.PersistHandshake |
          _: AppEffect.PersistAttempt | _: AppEffect.PersistLockGeneration | _: AppEffect.DeleteInvitation | _: AppEffect.UpdateMessageState |
          _: AppEffect.PersistRebound =>
        true
      case _ => false

  def start(
    store: Store,
    relay: RelayClient,
    idleTimeoutMs: Long = 24L * 60L * 60L * 1_000L,
    queueCapacity: Int = 4_096,
    clock: Clock = Clock.systemUTC(),
    onState: AppState => IO[Unit] = _ => IO.unit,
    onGroupMessage: (yochat.core.GroupEnvelope, ByteVector) => IO[Unit] = (_, _) => IO.unit
  ): Resource[IO, AppRuntime] =
    Resource.make(create(store, relay, idleTimeoutMs, queueCapacity, clock, onState, None, onGroupMessage))(_.close)

  /** Test-only seam: start from an explicit state while keeping the real writer, store and transport. Production always starts from
    * `AppStateRestore`.
    */
  private[server] def startWithState(
    store: Store,
    relay: RelayClient,
    state: AppState,
    idleTimeoutMs: Long = 24L * 60L * 60L * 1_000L,
    queueCapacity: Int = 4_096,
    clock: Clock = Clock.systemUTC(),
    onState: AppState => IO[Unit] = _ => IO.unit,
    onGroupMessage: (yochat.core.GroupEnvelope, ByteVector) => IO[Unit] = (_, _) => IO.unit
  ): Resource[IO, AppRuntime] =
    Resource.make(create(store, relay, idleTimeoutMs, queueCapacity, clock, onState, Some(state), onGroupMessage))(_.close)

  private def create(
    store: Store,
    relay: RelayClient,
    idleTimeoutMs: Long,
    queueCapacity: Int,
    clock: Clock,
    onState: AppState => IO[Unit],
    initial: Option[AppState],
    onGroupMessage: (yochat.core.GroupEnvelope, ByteVector) => IO[Unit]
  ): IO[AppRuntime] =
    for
      state           <- initial match
                           case Some(value) => IO.pure(value)
                           case None        =>
                             for
                               restored <- AppStateRestore.load(store)
                               value    <- restored match
                                             case Left(error)   => IO.raiseError(new RuntimeError(s"restore-failed:${error.code}"))
                                             case Right(result) => IO.pure(result)
                               _        <- store.adoptLockGeneration(value.lock.value).flatMap {
                                             case Right(_)    => IO.unit
                                             case Left(error) => IO.raiseError(new RuntimeError(s"adopt-lock-failed:${error.code}"))
                                           }
                             yield value
      identity        <- state.identity match
                           case Some(value) => IO.pure(value)
                           case None        => IO.raiseError(new RuntimeError("identity-missing"))
      queue           <- Queue.bounded[IO, RuntimeCommand](math.max(16, queueCapacity))
      inboundBudget   <- ByteBudget.create(MaxInboundQueueBytes)
      stateRef        <- Ref.of[IO, AppState](state)
      fatal           <- Ref.of[IO, Option[AppExecutionError]](None)
      notifications   <- Queue.bounded[IO, Notification](64)
      messageIds      <- Ref.of[IO, Long](initialMessageId(state))
      timers          <- TimerService.create(queue, stateRef, clock)
      random           = new RuntimeRandom
      notificationRef <- Ref.of[IO, Option[Notification]](None)
      transport        = new RelayAppTransport(relay, store, stateRef, queue, notifications, notificationRef, clock, timers)
      executor         = new AppEffectExecutor(
                           store,
                           identity,
                           transport,
                           (message, _) => FanoutService.sendForMessageRecord(store, relay, message).start.void,
                           onGroupMessage
                         )
      loop            <- eventLoop(store, transport, queue, inboundBudget, stateRef, messageIds, random, executor, fatal, clock, onState).start
      inbound         <- relay.incoming
                           .flatMap(incoming =>
                             val bytes = RelayPayload.byteSize(incoming.payload)
                             inboundBudget.tryReserve(bytes).flatMap {
                               case false => IO.unit
                               case true  =>
                                 queue.tryOffer(RuntimeCommand.Inbound(incoming.from, incoming.payload, bytes)).flatMap {
                                   case true  => IO.unit
                                   case false => inboundBudget.release(bytes)
                                 }
                             }
                           )
                           .foreverM
                           .void
                           .start
      updates         <- relay.updates
                           .flatMap(online => queue.tryOffer(RuntimeCommand.Connection(online, clock.millis())).void)
                           .foreverM
                           .void
                           .start
      runtime          = new AppRuntime(
                           identity,
                           store,
                           stateRef,
                           queue,
                           timers,
                           notifications,
                           random,
                           messageIds,
                           fatal,
                           notificationRef,
                           clock,
                           loop,
                           inbound,
                           updates
                         )
      online          <- relay.isOnline
      _               <- queue.tryOffer(RuntimeCommand.Connection(online, clock.millis()))
      accepted        <- queue.tryOffer(RuntimeCommand.App(AppEvent.Unlock(identity, clock.millis(), idleTimeoutMs)))
      _               <- if accepted then IO.unit else IO.raiseError(new RuntimeError("event-queue-full"))
    yield runtime

  private def eventLoop(
    store: Store,
    transport: RelayAppTransport,
    queue: Queue[IO, RuntimeCommand],
    inboundBudget: ByteBudget,
    stateRef: Ref[IO, AppState],
    messageIds: Ref[IO, Long],
    random: RuntimeRandom,
    executor: AppEffectExecutor,
    fatal: Ref[IO, Option[AppExecutionError]],
    clock: Clock,
    onState: AppState => IO[Unit]
  ): IO[Unit] =
    AppRuntime.readRef(fatal).flatMap {
      case Some(_) => IO.unit
      case None    =>
        queue.take
          .flatMap { command =>
            val released = command match
              case RuntimeCommand.Inbound(_, _, bytes) => inboundBudget.release(bytes)
              case _                                   => IO.unit
            released *> handle(store, transport, command, queue, stateRef, messageIds, random, executor, fatal, clock, onState)
          }
          .attempt
          .flatMap {
            case Right(_)    => eventLoop(store, transport, queue, inboundBudget, stateRef, messageIds, random, executor, fatal, clock, onState)
            case Left(error) =>
              AppRuntime.publishFatal(
                fatal,
                stateRef,
                onState,
                AppExecutionError.Unsupported(s"runtime-loop:${error.getClass.getSimpleName}")
              )
          }
    }

  private def handle(
    store: Store,
    transport: RelayAppTransport,
    command: RuntimeCommand,
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    messageIds: Ref[IO, Long],
    random: RuntimeRandom,
    executor: AppEffectExecutor,
    fatal: Ref[IO, Option[AppExecutionError]],
    clock: Clock,
    onState: AppState => IO[Unit]
  ): IO[Unit] =
    command match
      case RuntimeCommand.Send(messageId, event, reply) =>
        applyEvent(transport, event, queue, stateRef, random, executor, fatal, clock, onState).attempt.flatMap {
          case Left(error) =>
            AppRuntime.publishFatal(
              fatal,
              stateRef,
              onState,
              AppExecutionError.Unsupported(s"runtime-send:${error.getClass.getSimpleName}")
            ) *> reply.complete(Left("runtime-send-failed")).void
          case Right(_)    =>
            for
              state      <- AppRuntime.readRef(stateRef)
              fatalError <- AppRuntime.readRef(fatal)
              outcome     = if state.outgoing.contains(messageId) then Right(messageId)
                            else if fatalError.isDefined then Left(fatalError.map(_.code).getOrElse("runtime-fatal"))
                            else if state.outgoing.size >= AppLimits.MaxOutgoing then Left("queue-full")
                            else Left("send-rejected")
              _          <- reply.complete(outcome)
            yield ()
        }
      case RuntimeCommand.App(event)                    =>
        val applied = event match
          case AppEvent.TimerFired(TimerId.Rekey(sessionId, RekeyTimerStage.Confirm), _, nowMs) =>
            random.nonce.flatMap(nonce =>
              applyEvent(
                transport,
                AppEvent.RekeyConfirmRetry(sessionId, nonce, nowMs),
                queue,
                stateRef,
                random,
                executor,
                fatal,
                clock,
                onState
              )
            )
          case AppEvent.TimerFiredAt(
                timer @ TimerId.Rekey(sessionId, RekeyTimerStage.Confirm),
                generation,
                nowMs,
                installationId
              ) =>
            AppRuntime.readRef(stateRef).flatMap { current =>
              if current.timerInstallations.get(timer).contains(installationId) then
                random.nonce.flatMap(nonce =>
                  applyEvent(
                    transport,
                    AppEvent.RekeyConfirmRetry(sessionId, nonce, clock.millis()),
                    queue,
                    stateRef,
                    random,
                    executor,
                    fatal,
                    clock,
                    onState
                  )
                )
              else
                applyEvent(
                  transport,
                  AppEvent.TimerFiredAt(timer, generation, nowMs, installationId),
                  queue,
                  stateRef,
                  random,
                  executor,
                  fatal,
                  clock,
                  onState
                )
            }
          case timerFired: AppEvent.TimerFiredAt                                                =>
            applyEvent(
              transport,
              timerFired.copy(nowMs = clock.millis()),
              queue,
              stateRef,
              random,
              executor,
              fatal,
              clock,
              onState
            )
          case _                                                                                =>
            applyEvent(transport, event, queue, stateRef, random, executor, fatal, clock, onState)
        applied *>
          (event match
            case AppEvent.Unlock(_, _, _) =>
              resumeGaps(queue, stateRef, random, clock) *> recoverRebinds(
                transport,
                queue,
                stateRef,
                random,
                executor,
                fatal,
                clock,
                onState
              ) *>
                recoverRetirements(transport, queue, stateRef, random, executor, fatal, clock, onState) *>
                recoverRekeys(transport, queue, stateRef, random, executor, fatal, clock, onState)
            case _                        => IO.unit)
      case RuntimeCommand.Connection(on, now)           =>
        applyEvent(transport, AppEvent.ConnectionChanged(on, now), queue, stateRef, random, executor, fatal, clock, onState) *>
          (if on then
             resumeGaps(queue, stateRef, random, clock) *> recoverRebinds(
               transport,
               queue,
               stateRef,
               random,
               executor,
               fatal,
               clock,
               onState
             ) *>
               recoverRetirements(transport, queue, stateRef, random, executor, fatal, clock, onState) *>
               recoverRekeys(transport, queue, stateRef, random, executor, fatal, clock, onState)
           else IO.unit)
      case RuntimeCommand.Inbound(from, payload, _)     =>
        translateInbound(store, from, payload, messageIds, random, stateRef, clock).flatMap {
          case None        => IO.unit
          case Some(event) => applyEvent(transport, event, queue, stateRef, random, executor, fatal, clock, onState)
        }

  private def applyEvent(
    transport: RelayAppTransport,
    event: AppEvent,
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    random: RuntimeRandom,
    executor: AppEffectExecutor,
    fatal: Ref[IO, Option[AppExecutionError]],
    clock: Clock,
    onState: AppState => IO[Unit],
    pumpOnSkip: Boolean = true
  ): IO[Unit] =
    AppRuntime.readRef(fatal).flatMap {
      case Some(_) => IO.unit
      case None    =>
        applyEventUnchecked(
          transport,
          event,
          queue,
          stateRef,
          random,
          executor,
          fatal,
          clock,
          onState,
          pumpOnSkip
        )
    }

  private def applyEventUnchecked(
    transport: RelayAppTransport,
    event: AppEvent,
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    random: RuntimeRandom,
    executor: AppEffectExecutor,
    fatal: Ref[IO, Option[AppExecutionError]],
    clock: Clock,
    onState: AppState => IO[Unit],
    pumpOnSkip: Boolean
  ): IO[Unit] =
    for
      current                                            <- AppRuntime.readRef(stateRef)
      (next, effects)                                     = Application.step(current, event)
      durable                                             = effects.filter(AppRuntime.isDurable)
      external                                            = effects.filterNot(AppRuntime.isDurable)
      (notificationEffects, externalWithoutNotifications) = external.partition {
                                                              case AppEffect.Notify(_) => true
                                                              case _                   => false
                                                            }
      notifications                                       = notificationEffects.collect { case AppEffect.Notify(value) => value }
      result                                             <- executor.executeAll(durable)
      _                                                  <- result match
                                                              case Left(error)    => AppRuntime.publishFatal(fatal, stateRef, onState, error)
                                                              case Right(skipped) =>
                                                                val skippedTimers = current.timers.keys
                                                                  .filter(timer => skipped.contains(timer.messageId))
                                                                  .toVector
                                                                val reconciled    =
                                                                  if skipped.isEmpty then next
                                                                  else
                                                                    skipped.foldLeft(current) { (state, messageId) =>
                                                                      state.copy(
                                                                        outgoing = state.outgoing - messageId,
                                                                        timers = state.timers -- skippedTimers,
                                                                        timerInstallations = state.timerInstallations -- skippedTimers
                                                                      )
                                                                    }
                                                                notifications.foldLeft(IO.unit)((acc, value) => acc *> transport.notify(value)) *>
                                                                  stateRef.set(reconciled) *> onState(reconciled) *>
                                                                  skippedTimers.foldLeft(IO.unit)((acc, timer) => acc *> transport.cancelTimer(timer)) *>
                                                                  feedPersisted(durable, transport, queue, stateRef, random, executor, fatal, clock, onState) *>
                                                                  (if skipped.isEmpty then
                                                                     executeExternal(externalWithoutNotifications, transport, queue, stateRef, random, executor, fatal, clock, onState)
                                                                   else
                                                                     applyEvent(
                                                                       transport,
                                                                       AppEvent.RecoverRetirements,
                                                                       queue,
                                                                       stateRef,
                                                                       random,
                                                                       executor,
                                                                       fatal,
                                                                       clock,
                                                                       onState
                                                                     ) *>
                                                                       (if pumpOnSkip then
                                                                          applyEvent(
                                                                            transport,
                                                                            AppEvent.Pump(clock.millis()),
                                                                            queue,
                                                                            stateRef,
                                                                            random,
                                                                            executor,
                                                                            fatal,
                                                                            clock,
                                                                            onState
                                                                          )
                                                                        else IO.unit))
    yield ()

  private def feedPersisted(
    effects: Vector[AppEffect],
    transport: RelayAppTransport,
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    random: RuntimeRandom,
    executor: AppEffectExecutor,
    fatal: Ref[IO, Option[AppExecutionError]],
    clock: Clock,
    onState: AppState => IO[Unit]
  ): IO[Unit] =
    effects.collect { case AppEffect.PersistOutbound(message, _) => message }.foldLeft(IO.unit) { (acc, message) =>
      acc *> applyEvent(
        transport,
        AppEvent.PersistOutboundSucceeded(message.id, message.generation, clock.millis()),
        queue,
        stateRef,
        random,
        executor,
        fatal,
        clock,
        onState
      )
    }

  private def executeExternal(
    effects: Vector[AppEffect],
    transport: RelayAppTransport,
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    random: RuntimeRandom,
    executor: AppEffectExecutor,
    fatal: Ref[IO, Option[AppExecutionError]],
    clock: Clock,
    onState: AppState => IO[Unit]
  ): IO[Unit] =
    effects.foldLeft(IO.unit) { (acc, effect) =>
      acc.flatMap { _ =>
        AppRuntime.readRef(fatal).flatMap {
          case Some(_) => IO.unit
          case None    =>
            effect match
              case AppEffect.Pump(nowMs)                                     =>
                applyEvent(transport, AppEvent.Pump(nowMs), queue, stateRef, random, executor, fatal, clock, onState)
              case AppEffect.SendWire(toDevice, messageId, generation, wire) =>
                transport
                  .sendWireResult(toDevice, messageId, generation, wire)
                  .flatMap(result => applyEvent(transport, result, queue, stateRef, random, executor, fatal, clock, onState))
              case AppEffect.SendReply(invitationId, toDevice, text)         =>
                transport
                  .sendReplyResult(invitationId, toDevice, text)
                  .flatMap(result => applyEvent(transport, result, queue, stateRef, random, executor, fatal, clock, onState))
              case AppEffect.StartRekey(sessionId)                           =>
                for
                  r1       <- random.x25519
                  id       <- random.rekeyId
                  nonce    <- random.nonce
                  accepted <- queue.tryOffer(
                                RuntimeCommand.App(AppEvent.StartRekey(sessionId, r1, id, nonce, clock.millis()))
                              )
                  _        <- if accepted then IO.unit
                              else
                                AppRuntime.publishFatal(
                                  fatal,
                                  stateRef,
                                  onState,
                                  AppExecutionError.Unsupported("rekey-queue-full")
                                )
                yield ()
              case AppEffect.RebindPending(oldSessionId, newSessionId)       =>
                def loop: IO[Unit] =
                  AppRuntime.readRef(stateRef).flatMap { current =>
                    current.outgoing.values
                      .filter(message =>
                        message.sessionId == oldSessionId &&
                          Set(OutgoingState.Persisting, OutgoingState.Sent, OutgoingState.Queued, OutgoingState.InFlight)
                            .contains(message.state)
                      )
                      .toVector
                      .sortBy(message => (message.seq, message.id))
                      .headOption match
                      case None        => IO.unit
                      case Some(value) =>
                        random.nonce.flatMap { nonce =>
                          applyEvent(
                            transport,
                            AppEvent.RebindOutgoing(value.id, newSessionId, nonce),
                            queue,
                            stateRef,
                            random,
                            executor,
                            fatal,
                            clock,
                            onState,
                            pumpOnSkip = false
                          ) *> AppRuntime.readRef(fatal).flatMap {
                            case Some(_) => IO.unit
                            case None    => loop
                          }
                        }
                  }
                loop *> IO.defer(
                  applyEvent(
                    transport,
                    AppEvent.Pump(clock.millis()),
                    queue,
                    stateRef,
                    random,
                    executor,
                    fatal,
                    clock,
                    onState
                  )
                )
              case AppEffect.Notify(notification)                            =>
                transport.notify(notification)
              case _                                                         =>
                executor.execute(effect).flatMap {
                  case Right(_)                                => IO.unit
                  case Left(AppExecutionError.TransportFailed) => IO.unit
                  case Left(error)                             => AppRuntime.publishFatal(fatal, stateRef, onState, error)
                }
        }
      }
    }

  private def recoverRebinds(
    transport: RelayAppTransport,
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    random: RuntimeRandom,
    executor: AppEffectExecutor,
    fatal: Ref[IO, Option[AppExecutionError]],
    clock: Clock,
    onState: AppState => IO[Unit]
  ): IO[Unit] =
    applyEvent(
      transport,
      AppEvent.RecoverRebinds,
      queue,
      stateRef,
      random,
      executor,
      fatal,
      clock,
      onState
    )

  private def recoverRetirements(
    transport: RelayAppTransport,
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    random: RuntimeRandom,
    executor: AppEffectExecutor,
    fatal: Ref[IO, Option[AppExecutionError]],
    clock: Clock,
    onState: AppState => IO[Unit]
  ): IO[Unit] =
    applyEvent(
      transport,
      AppEvent.RecoverRetirements,
      queue,
      stateRef,
      random,
      executor,
      fatal,
      clock,
      onState
    )

  private def recoverRekeys(
    transport: RelayAppTransport,
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    random: RuntimeRandom,
    executor: AppEffectExecutor,
    fatal: Ref[IO, Option[AppExecutionError]],
    clock: Clock,
    onState: AppState => IO[Unit]
  ): IO[Unit] =
    AppRuntime.readRef(stateRef).flatMap { state =>
      if !state.lock.isUnlocked then IO.unit
      else
        val pending = state.sessions.values.toVector
          .filter(session =>
            state.rekeyRetryMissed.contains(session.state.sessionId) ||
              session.state.rekey.exists(rekey =>
                rekey.role == yochat.core.RekeyRole.Initiator &&
                  rekey.phase == yochat.core.RekeyPhase.Accepted &&
                  rekey.newSessionId.exists(id => state.sessions.get(id).exists(_.state.phase == yochat.core.SessionPhase.Pending))
              )
          )
          .map(_.state.sessionId)
          .sortBy(_.bytes.toHex)
        pending.foldLeft(IO.unit) { (acc, oldSessionId) =>
          acc *> random.nonce.flatMap { nonce =>
            applyEvent(
              transport,
              AppEvent.RecoverRekey(oldSessionId, nonce, clock.millis()),
              queue,
              stateRef,
              random,
              executor,
              fatal,
              clock,
              onState
            )
          }
        }
    }

  private def resumeGaps(
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    random: RuntimeRandom,
    clock: Clock
  ): IO[Unit] =
    AppRuntime.readRef(stateRef).flatMap { state =>
      if state.connection != ConnectionState.Online || !state.lock.isUnlocked then IO.unit
      else
        val gaps = state.conversations.values.filter(_.gapRequested.isDefined).toVector.sortBy(_.id.toHex)
        gaps.foldLeft(IO.unit) { (acc, conversation) =>
          acc *> random.nonce.flatMap { nonce =>
            queue.tryOffer(RuntimeCommand.App(AppEvent.ResumeGap(conversation.id, nonce, clock.millis()))).void
          }
        }
    }

  private def translateInbound(
    store: Store,
    from: Ed25519Public,
    payload: RelayPayload,
    messageIds: Ref[IO, Long],
    random: RuntimeRandom,
    stateRef: Ref[IO, AppState],
    clock: Clock
  ): IO[Option[AppEvent]] =
    AppRuntime.readRef(stateRef).flatMap { state =>
      val now = clock.millis()
      payload match
        case RelayPayload.Wire(bytes)         =>
          WireFrame.parse(bytes) match
            case Left(_)      => IO.pure(None)
            case Right(frame) =>
              state.sessions.get(frame.header.sessionId) match
                case None        => IO.pure(None)
                case Some(value) =>
                  denied(store, state, value.state.peerUserPub).flatMap {
                    case true  => IO.pure(None)
                    case false =>
                      for
                        nonce <- random.nonce
                        newDh <- if value.state.dhPeer.contains(frame.header.dhPub) then IO.pure(None)
                                 else random.x25519.map(Some(_))
                        event <- frame.header.kind match
                                   case MessageKind.Data | MessageKind.DataAck | MessageKind.Gap =>
                                     messageIds
                                       .updateAndGet(nextId)
                                       .map(id => Some(AppEvent.InboundFrame(id, frame.header.sessionId, frame, newDh, nonce, now)))
                                   case MessageKind.RekeyConfirm                                 =>
                                     expectedControl(state, frame.header.sessionId, RekeyRole.Responder) match
                                       case None           => IO.pure(None)
                                       case Some(expected) =>
                                         IO.pure(
                                           Some(
                                             AppEvent.RekeyConfirmReceived(
                                               frame.header.sessionId,
                                               frame,
                                               expected,
                                               nonce,
                                               newDh,
                                               clock.millis()
                                             )
                                           )
                                         )
                                   case MessageKind.RekeyConfirmAck                              =>
                                     expectedControl(state, frame.header.sessionId, RekeyRole.Initiator) match
                                       case None           => IO.pure(None)
                                       case Some(expected) =>
                                         random.x25519
                                           .map(dh =>
                                             Some(AppEvent.RekeyAckReceived(frame.header.sessionId, frame, expected, dh, clock.millis()))
                                           )
                      yield event
                  }
        case RelayPayload.Reply(text)         => replyEvent(store, state, from, text, now, random)
        case RelayPayload.RekeyRequest(bytes) =>
          RekeyRequest.fromBytes(bytes) match
            case Left(_)        => IO.pure(None)
            case Right(request) =>
              state.sessions.get(request.sessionId) match
                case None        => IO.pure(None)
                case Some(value) =>
                  denied(store, state, value.state.peerUserPub).flatMap {
                    case true  => IO.pure(None)
                    case false =>
                      for
                        r2     <- random.x25519
                        r2Next <- random.x25519
                        nonce  <- random.nonce
                      yield Some(AppEvent.RekeyRequestReceived(request.sessionId, request, r2, r2Next, nonce, clock.millis()))
                  }
        case RelayPayload.RekeyAccept(bytes)  =>
          RekeyAccept.fromBytes(bytes) match
            case Left(_)       => IO.pure(None)
            case Right(accept) =>
              state.sessions.get(accept.sessionId) match
                case None        => IO.pure(None)
                case Some(value) =>
                  denied(store, state, value.state.peerUserPub).flatMap {
                    case true  => IO.pure(None)
                    case false => random.nonce.map(nonce => Some(AppEvent.RekeyAcceptReceived(accept.sessionId, accept, nonce, clock.millis())))
                  }
        case RelayPayload.DeviceSync(_)       => IO.pure(None)
        case RelayPayload.DeviceList(_)       => IO.pure(None)
        case RelayPayload.Fanout(_)           => IO.pure(None)
        case RelayPayload.FanoutAck(_)        => IO.pure(None)
        case RelayPayload.FileControl(_)      => IO.pure(None)
        case RelayPayload.FileChunk(_)        => IO.pure(None)
    }

  /** One admission predicate for every peer-derived entry: a blocked peer and a peer without an active contact are both denied. `Reply` uses
    * `blockedOnly` because it precedes the contact; `DeviceSync` is for own devices.
    */
  private[server] def denied(store: Store, state: AppState, userPub: Ed25519Public): IO[Boolean] =
    store.isBlocked(userPub).map(blocked => blocked || !state.contacts.contains(userPub))

  private[server] def blockedOnly(store: Store, userPub: Ed25519Public): IO[Boolean] =
    store.isBlocked(userPub)

  private[server] def deniedForSession(store: Store, stateRef: Ref[IO, AppState], sessionId: SessionId): IO[Boolean] =
    AppRuntime.readRef(stateRef).flatMap { state =>
      state.sessions.get(sessionId) match
        case None        => IO.pure(true)
        case Some(value) => denied(store, state, value.state.peerUserPub)
    }

  private[server] def invitationBlocked(store: Store, stateRef: Ref[IO, AppState], invitationId: ByteVector): IO[Boolean] =
    AppRuntime.readRef(stateRef).flatMap { state =>
      state.invitations.get(invitationId).map(_.invitation.fields.userPub) match
        case None          => IO.pure(false)
        case Some(userPub) => blockedOnly(store, userPub)
    }

  private def replyEvent(
    store: Store,
    state: AppState,
    from: Ed25519Public,
    text: String,
    now: Long,
    random: RuntimeRandom
  ): IO[Option[AppEvent]] =
    def tryInvitation(values: List[AppInvitation]): IO[Option[AppEvent]] =
      values match
        case Nil          => IO.pure(None)
        case head :: tail =>
          (head.ephemeralPrivate, head.ratchetPrivate) match
            case (Some(ephemeral), Some(ratchet)) =>
              val ratchetPair = X25519KeyPair(ratchet, head.invitation.fields.ratchetPub)
              Reply.accept(head.invitation, text, ephemeral, ratchetPair, now) match
                case Right(result) if result.fields.devicePub == from =>
                  blockedOnly(store, result.fields.userPub).flatMap {
                    case true  => IO.pure(None)
                    case false =>
                      random
                        .bytes(32)
                        .map(conversationId => Some(AppEvent.ReplyReceived(head.id, conversationId, result, head.expectedAccount, now)))
                  }
                case _                                                => tryInvitation(tail)
            case _                                => tryInvitation(tail)
    val candidates                                                       = state.invitations.valuesIterator
      .filter(invitation =>
        (invitation.lifecycle == InvitationLifecycle.Issued || invitation.lifecycle == InvitationLifecycle.AwaitingReply) &&
          invitation.ephemeralPrivate.isDefined && invitation.ratchetPrivate.isDefined
      )
      .toVector
      .sortBy(invitation => (invitation.expiresAt, invitation.id.toHex))
      .take(AppLimits.MaxReplyCandidates)
      .toList
    tryInvitation(candidates)

  private def expectedControl(state: AppState, newSessionId: SessionId, role: RekeyRole): Option[ControlExtension] =
    state.sessions.get(newSessionId).flatMap { newSession =>
      state.sessions.values
        .filter(_.conversationId == newSession.conversationId)
        .flatMap(_.state.rekey)
        .find(rekey => rekey.role == role && rekey.newSessionId.contains(newSessionId))
        .map(rekey => ControlExtension(rekey.epoch, rekey.id))
    }

  private def initialMessageId(state: AppState): Long =
    state.outgoing.keys.maxOption.fold(1L)(nextId)

  private def nextId(value: Long): Long =
    if value == Long.MaxValue then 1L else value + 1L

  private def saturatingAdd(left: Long, right: Long): Long =
    if right > 0L && left > Long.MaxValue - right then Long.MaxValue else left + right

final private[server] class RuntimeRandom:
  private val random = new SecureRandom()

  def bytes(length: Int): IO[ByteVector] =
    IO.blocking {
      val value = new Array[Byte](length)
      random.nextBytes(value)
      ByteVector.view(value)
    }

  def nonce: IO[Nonce] =
    bytes(Nonce.Length).flatMap(value => IO.fromEither(Nonce.from(value).left.map(error => new RuntimeError(error.toString))))

  def x25519: IO[X25519KeyPair] =
    bytes(32)
      .flatMap(value => IO.fromEither(X25519Private.from(value).left.map(error => new RuntimeError(error.toString))))
      .flatMap(seed => IO.fromEither(X25519KeyPair.fromSeed(seed).left.map(error => new RuntimeError(error.toString))))

  def rekeyId: IO[RekeyId] =
    bytes(RekeyId.Length).flatMap(value => IO.fromEither(RekeyId.from(value).left.map(error => new RuntimeError(error.toString))))

final private[server] class TimerService private (
  queue: Queue[IO, RuntimeCommand],
  stateRef: Ref[IO, AppState],
  clock: Clock,
  fibers: Ref[IO, Map[TimerId, (Long, Long, Long, FiberIO[Unit])]],
  tokens: Ref[IO, Long]
):

  def start(timer: TimerId, deadlineMs: Long, installationId: Long): IO[Unit] =
    for
      generation <- generationFor(timer)
      token      <- tokens.updateAndGet(value => if value == Long.MaxValue then 1L else value + 1L)
      previous   <- fibers.modify(values => (values.removed(timer), values.get(timer).map(_._4)))
      _          <- previous.fold(IO.unit)(_.cancel)
      delay       = math.max(0L, deadlineMs - clock.millis())
      gate       <- cats.effect.Deferred[IO, FiberIO[Unit]]
      fire        = gate.get.flatMap(_ => IO.sleep(delay.millis)) // scalafix:ok DisableSyntax.no-unsafe-get
      fiber      <- (
                      fire *>
                        fibers
                          .modify(values =>
                            values.get(timer) match
                              case Some((current, _, _, _)) if current == token => (values.removed(timer), true)
                              case _                                            => (values, false)
                          )
                          .flatMap(shouldFire =>
                            if shouldFire then
                              queue
                                .offer(
                                  RuntimeCommand.App(AppEvent.TimerFiredAt(timer, generation, clock.millis(), installationId))
                                )
                                .void
                            else IO.unit
                          )
                    ).start
      _          <- fibers.update(_.updated(timer, (token, deadlineMs, installationId, fiber)))
      _          <- gate.complete(fiber).void
    yield ()

  private[server] def activeCount: IO[Int] = AppRuntime.readRef(fibers).map(_.size)

  def cancel(timer: TimerId): IO[Unit] =
    fibers.modify(values => (values.removed(timer), values.get(timer).map(_._4))).flatMap {
      case None        => IO.unit
      case Some(fiber) => fiber.cancel
    }

  def close: IO[Unit] =
    AppRuntime
      .readRef(fibers)
      .flatMap(_.values.toVector.foldLeft(IO.unit) { case (acc, (_, _, _, fiber)) => acc *> fiber.cancel })
      .guarantee(fibers.set(Map.empty))

  private def generationFor(timer: TimerId): IO[Long] =
    timer match
      case TimerId.Message(_, messageId)                         => AppRuntime.readRef(stateRef).map(_.outgoing.get(messageId).fold(0L)(_.generation))
      case TimerId.Reply(_) | TimerId.Rekey(_, _) | TimerId.Idle => IO.pure(0L)

private[server] object TimerService:

  def create(
    queue: Queue[IO, RuntimeCommand],
    stateRef: Ref[IO, AppState],
    clock: Clock
  ): IO[TimerService] =
    for
      fibers <- Ref.of[IO, Map[TimerId, (Long, Long, Long, FiberIO[Unit])]](Map.empty)
      tokens <- Ref.of[IO, Long](0L)
    yield new TimerService(queue, stateRef, clock, fibers, tokens)

final private[server] class RelayAppTransport(
  relay: RelayClient,
  store: Store,
  stateRef: Ref[IO, AppState],
  queue: Queue[IO, RuntimeCommand],
  notifications: Queue[IO, Notification],
  lastNotification: Ref[IO, Option[Notification]],
  clock: Clock,
  timers: TimerService
) extends AppTransport:

  def sendWire(toDevice: Ed25519Public, messageId: Long, generation: Long, wire: WireFrame): IO[Unit] =
    sendWireResult(toDevice, messageId, generation, wire).flatMap(feedback)

  def sendWireResult(toDevice: Ed25519Public, messageId: Long, generation: Long, wire: WireFrame): IO[AppEvent] =
    AppRuntime.deniedForSession(store, stateRef, wire.header.sessionId).flatMap {
      case true  => IO.pure(AppEvent.SendFailed(messageId, generation, clock.millis()))
      case false =>
        relay.send(toDevice, RelayPayload.Wire(wire.bytes)).attempt.map {
          case Right(_) => AppEvent.SendSucceeded(messageId, generation)
          case Left(_)  => AppEvent.SendFailed(messageId, generation, clock.millis())
        }
    }

  def sendAck(sessionId: SessionId, toDevice: Ed25519Public, frame: WireFrame): IO[Unit] =
    AppRuntime.deniedForSession(store, stateRef, sessionId).flatMap {
      case true  => IO.unit
      case false => relay.send(toDevice, RelayPayload.Wire(frame.bytes))
    }

  def sendGap(sessionId: SessionId, toDevice: Ed25519Public, frame: WireFrame): IO[Unit] =
    AppRuntime.deniedForSession(store, stateRef, sessionId).flatMap {
      case true  => IO.unit
      case false => relay.send(toDevice, RelayPayload.Wire(frame.bytes))
    }

  def sendReply(invitationId: ByteVector, toDevice: Ed25519Public, text: String): IO[Unit] =
    AppRuntime.invitationBlocked(store, stateRef, invitationId).flatMap {
      case true  => IO.unit
      case false => relay.send(toDevice, RelayPayload.Reply(text))
    }

  def sendReplyResult(invitationId: ByteVector, toDevice: Ed25519Public, text: String): IO[AppEvent] =
    def send: IO[AppEvent] =
      relay.send(toDevice, RelayPayload.Reply(text)).attempt.map {
        case Right(_) => AppEvent.ReplySent(invitationId)
        case Left(_)  => AppEvent.ReplySendFailed(invitationId, clock.millis())
      }
    AppRuntime.invitationBlocked(store, stateRef, invitationId).flatMap {
      case true  => IO.pure(AppEvent.ReplySendFailed(invitationId, clock.millis()))
      case false => send
    }

  def sendRekeyRequest(sessionId: SessionId, toDevice: Ed25519Public, request: RekeyRequest): IO[Unit] =
    AppRuntime.deniedForSession(store, stateRef, sessionId).flatMap {
      case true  => IO.unit
      case false => relay.send(toDevice, RelayPayload.RekeyRequest(request.canonical))
    }

  def sendRekeyAccept(sessionId: SessionId, toDevice: Ed25519Public, accept: RekeyAccept): IO[Unit] =
    AppRuntime.deniedForSession(store, stateRef, sessionId).flatMap {
      case true  => IO.unit
      case false => relay.send(toDevice, RelayPayload.RekeyAccept(accept.canonical))
    }

  def sendRekeyConfirm(newSessionId: SessionId, toDevice: Ed25519Public, frame: WireFrame): IO[Unit] =
    AppRuntime.deniedForSession(store, stateRef, newSessionId).flatMap {
      case true  => IO.unit
      case false => relay.send(toDevice, RelayPayload.Wire(frame.bytes))
    }

  def sendRekeyConfirmAck(newSessionId: SessionId, toDevice: Ed25519Public, frame: WireFrame): IO[Unit] =
    AppRuntime.deniedForSession(store, stateRef, newSessionId).flatMap {
      case true  => IO.unit
      case false => relay.send(toDevice, RelayPayload.Wire(frame.bytes))
    }

  def startTimer(timer: TimerId, deadlineMs: Long, installationId: Long): IO[Unit] =
    timers.start(timer, deadlineMs, installationId)

  def cancelTimer(timer: TimerId): IO[Unit] =
    timers.cancel(timer)

  def notify(notification: Notification): IO[Unit] =
    lastNotification.set(Some(notification)) *> notifications.tryOffer(notification).void

  private def feedback(event: AppEvent): IO[Unit] =
    queue.tryOffer(RuntimeCommand.App(event)).void
