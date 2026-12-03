package yochat.core.app

import scodec.bits.ByteVector

import yochat.core.*
import yochat.core.s2.OrderStamp

/** Pure S1 application kernel. Time, random values, keys, and persistence results enter as events. */
object Application:

  def canSend(state: AppState, conversationId: ByteVector): Boolean =
    state.lock.isUnlocked &&
      state.identity.isDefined &&
      activeSession(state, conversationId).exists(session => state.contacts.get(session.state.peerUserPub).exists(relationshipUsable))

  def step(state: AppState, event: AppEvent): (AppState, Vector[AppEffect]) =
    val (next, effects) =
      if !state.lock.isUnlocked && requiresUnlocked(event) then (state, Vector.empty)
      else stepRaw(state, event)
    armTimerEffects(next, effects)

  private def stepRaw(state: AppState, event: AppEvent): (AppState, Vector[AppEffect]) =
    event match
      case AppEvent.Unlock(identity, nowMs, idleTimeoutMs)                                                  =>
        val deadline                = saturatingAdd(nowMs, math.max(0L, idleTimeoutMs))
        val current                 = state.lock.value
        val outgoing                = state.outgoing.map { case (id, value) => id -> value.copy(generation = current) }
        val next                    = state.copy(
          identity = Some(identity),
          lock = LockState.Unlocked(current),
          idleDeadline = Some(deadline),
          outgoing = outgoing
        )
        val (pumped, pumpedEffects) = pump(next, nowMs)
        val missedRetries           =
          if pumped.connection == ConnectionState.Offline then
            pumped.sessions.values.toVector
              .filter(session =>
                session.state.rekey.exists(rekey =>
                  rekey.role == RekeyRole.Initiator &&
                    rekey.phase == RekeyPhase.Accepted &&
                    rekey.newSessionId.exists(id => pumped.sessions.get(id).exists(_.state.phase == SessionPhase.Pending))
                )
              )
              .map(_.state.sessionId)
              .toSet
          else Set.empty[SessionId]
        val resumed                 = pumped.copy(rekeyRetryMissed = pumped.rekeyRetryMissed ++ missedRetries)
        val timerEffects            = idleTimers(resumed) ++ replyTimers(resumed, nowMs) ++ rekeyTimers(resumed)
        (
          resumed.copy(timers = resumed.timers ++ startedTimers(timerEffects)),
          pumpedEffects ++ timerEffects
        )
      case AppEvent.Lock                                                                                    =>
        lock(state)
      case AppEvent.IdleTimeout(nowMs)                                                                      =>
        state.idleDeadline match
          case Some(deadline) if nowMs >= deadline => lock(state)
          case _                                   => (state, Vector.empty)
      case AppEvent.UserSend(messageId, conversationId, body, nonce, nowMs, s2bEnabled, quote, file, group) =>
        if state.outgoing.size >= AppLimits.MaxOutgoing then (state, Vector(AppEffect.Notify(Notification.QueueFull)))
        else
          (for
            identity   <- state.identity
            generation <- unlockedGeneration(state)
            session    <- activeSession(state, conversationId)
            contact    <- state.contacts.get(session.state.peerUserPub)
            if relationshipUsable(contact)
            clock       = state.order.getOrElse(conversationId, OrderClock())
            stamp       =
              if s2bEnabled then
                OrderStamp
                  .create(
                    {
                      val next = if clock.lamport == Long.MaxValue then Long.MaxValue else math.max(clock.lamport + 1L, session.nextSeq)
                      next
                    },
                    clock.seen.toVector.map { case (device, seq) => yochat.core.s2.OrderDependency(device, seq) }
                  )
                  .toOption
              else None
            envelope   <- outboundPayload(identity, contact, body, session.nextSeq, stamp, quote, file, group)
            encrypted  <-
              Ratchet
                .encryptUser(session.state, identity.device.publicKey, identity.device.privateKey, session.nextSeq, nonce, envelope)
                .toOption
          yield
            val (nextRatchet, wire) = encrypted
            val outgoing            = OutgoingMessage(
              id = messageId,
              conversationId = conversationId,
              sessionId = session.state.sessionId,
              authorPub = identity.user.publicKey,
              devicePub = identity.device.publicKey,
              peerDevicePub = session.state.peerDevicePub,
              seq = session.nextSeq,
              body = body,
              wire = wire,
              generation = generation,
              state = OutgoingState.Persisting,
              attempts = 0,
              order = stamp,
              quote = quote,
              file = file,
              group = group
            )
            val nextSession         = session.copy(state = nextRatchet, nextSeq = session.nextSeq + 1L)
            val nextClock           = stamp.fold(clock)(value => clock.observe(value, identity.device.publicKey, session.nextSeq))
            val nextState           = state.copy(
              sessions = state.sessions.updated(nextSession.state.sessionId, nextSession),
              outgoing = state.outgoing.updated(messageId, outgoing),
              order = state.order.updated(conversationId, nextClock)
            )
            (nextState, Vector(AppEffect.PersistOutbound(outgoing, nextSession)))
          ).getOrElse((state, Vector.empty))
      case AppEvent.PersistOutboundSucceeded(messageId, generation, nowMs)                                  =>
        matchOutgoing(state, messageId, generation, Set(OutgoingState.Persisting)) match
          case None        => (state, Vector.empty)
          case Some(value) =>
            val queued = value.copy(state = OutgoingState.Queued)
            pump(state.copy(outgoing = state.outgoing.updated(messageId, queued)), nowMs)
      case AppEvent.PersistOutboundFailed(messageId, generation, _)                                         =>
        matchOutgoing(state, messageId, generation, Set(OutgoingState.Persisting)) match
          case None        => (state, Vector.empty)
          case Some(value) =>
            val failed = value.copy(state = OutgoingState.Failed)
            (
              trimFailed(state.copy(outgoing = state.outgoing.updated(messageId, failed))),
              Vector(AppEffect.Notify(Notification.MessageFailed))
            )
      case AppEvent.RecoverRebinds                                                                          =>
        if !state.lock.isUnlocked then (state, Vector.empty)
        else
          val (next, effects) = state.sessions.values.toVector
            .filter(session => session.state.phase != SessionPhase.Active && hasRebindableOutgoing(state, session.state.sessionId))
            .foldLeft((state, Vector.empty[AppEffect])) { case ((current, effects), old) =>
              val successor = old.state.rekey
                .flatMap(_.newSessionId)
                .flatMap(id => current.sessions.find { case (sessionId, _) => sessionId == id }.map(_._2))
              successor match
                case Some(active)
                    if active.state.phase == SessionPhase.Active &&
                      isDirectPredecessor(current, old.state.sessionId, active.state.sessionId) =>
                  (current, effects :+ AppEffect.RebindPending(old.state.sessionId, active.state.sessionId))
                case Some(pending)
                    if (pending.state.phase == SessionPhase.Pending || pending.state.phase == SessionPhase.ReadOnly) &&
                      !chainReachesMissing(current, pending.state.sessionId) =>
                  (current, effects)
                case _ =>
                  val failed = current.outgoing.values
                    .filter(_.sessionId == old.state.sessionId)
                    .toVector
                    .sortBy(_.id)
                  val next   = failed.foldLeft(current) { (value, message) =>
                    value.copy(outgoing = value.outgoing.updated(message.id, message.copy(state = OutgoingState.Failed)))
                  }
                  (
                    trimFailed(next),
                    effects ++ failed.flatMap(message =>
                      Vector(
                        AppEffect.UpdateMessageState(
                          message.conversationId,
                          message.sessionId,
                          message.authorPub,
                          message.devicePub,
                          message.seq,
                          MessageTransition.Failed
                        ),
                        AppEffect.Notify(Notification.MessageFailed)
                      )
                    )
                  )
            }
          (next, effects)
      case AppEvent.RecoverRetirements                                                                      =>
        if !state.lock.isUnlocked then (state, Vector.empty)
        else
          val candidates = state.sessions.values.toVector
            .filter(_.state.phase == SessionPhase.Active)
            .flatMap(active => retirementCandidates(state, active))
            .distinct
          if candidates.isEmpty then (state, Vector.empty)
          else
            val removed                 = candidates.foldLeft(state)((current, id) => current.copy(sessions = current.sessions - id))
            val (next, ancestorEffects) = failAncestorMessages(removed, candidates)
            val timers                  = candidates.flatMap(id =>
              Vector(
                TimerId.Rekey(id, RekeyTimerStage.Initiator),
                TimerId.Rekey(id, RekeyTimerStage.Responder),
                TimerId.Rekey(id, RekeyTimerStage.Confirm)
              )
            )
            val retirement              = candidates.map(id => id -> retirementReason(state, id))
            (
              next.copy(
                timers = timers.foldLeft(next.timers)((current, timer) => current - timer),
                timerInstallations = timers.foldLeft(next.timerInstallations)((current, timer) => current - timer)
              ),
              Vector(AppEffect.PersistHandshake(None, None, Vector.empty, None, None, retirement, Vector.empty)) ++
                timers.map(AppEffect.CancelTimer.apply) ++ ancestorEffects
            )
      case AppEvent.Pump(nowMs)                                                                             =>
        if !state.lock.isUnlocked then (state, Vector.empty) else pump(state, nowMs)
      case AppEvent.RecoverRekey(oldSessionId, nonce, nowMs)                                                =>
        if !state.lock.isUnlocked || state.connection != ConnectionState.Online then (state, Vector.empty)
        else if state.timers.keys.exists {
            case TimerId.Rekey(sessionId, RekeyTimerStage.Confirm)   => sessionId == oldSessionId
            case TimerId.Rekey(sessionId, RekeyTimerStage.Initiator) => sessionId == oldSessionId
            case _                                                   => false
          } && !state.rekeyRetryMissed.contains(oldSessionId)
        then (state, Vector.empty)
        else
          val confirmTimer = TimerId.Rekey(oldSessionId, RekeyTimerStage.Confirm)
          state.sessions.get(oldSessionId).flatMap(_.state.rekey) match
            case Some(rekey) if nowMs >= deadlineOf(rekey)                                              =>
              abortRekey(
                state.copy(timers = state.timers.updated(confirmTimer, nowMs)),
                oldSessionId,
                RekeyTimerStage.Confirm,
                confirmTimer,
                nowMs
              )
            case Some(rekey) if rekey.role == RekeyRole.Initiator && rekey.phase == RekeyPhase.Accepted =>
              (for
                identity <- state.identity
                newId    <- rekey.newSessionId
                pending  <- state.sessions.get(newId)
                if pending.state.phase == SessionPhase.Pending
                confirm  <- Rekey
                              .confirm(
                                pending.state,
                                identity.device.publicKey,
                                identity.device.privateKey,
                                ControlExtension(rekey.epoch, rekey.id),
                                nonce
                              )
                              .toOption
                deadline  = retryDeadline(rekey, nowMs)
                updated   = pending.copy(state = confirm.state)
              yield (
                state.copy(
                  sessions = state.sessions.updated(newId, updated),
                  timers = state.timers.updated(confirmTimer, deadline),
                  rekeyRetryMissed = state.rekeyRetryMissed - oldSessionId
                ),
                Vector(
                  AppEffect.PersistHandshake(None, None, Vector(updated), None, None, Vector.empty, Vector.empty),
                  AppEffect.SendRekeyConfirm(newId, updated.state.peerDevicePub, confirm.frame),
                  AppEffect.StartTimer(confirmTimer, deadline)
                )
              )).getOrElse((state, Vector.empty))
            case _                                                                                      => (state, Vector.empty)
      case AppEvent.RekeyConfirmRetry(oldSessionId, nonce, nowMs)                                           =>
        val armedConfirm = TimerId.Rekey(oldSessionId, RekeyTimerStage.Confirm)
        if !state.timers.contains(armedConfirm) then (state, Vector.empty)
        else if !state.lock.isUnlocked then (state.copy(timers = state.timers - armedConfirm), Vector.empty)
        else if state.connection != ConnectionState.Online then
          state.sessions.get(oldSessionId).flatMap(_.state.rekey) match
            case Some(rekey) if rekey.role == RekeyRole.Initiator && rekey.phase == RekeyPhase.Accepted && nowMs >= deadlineOf(rekey) =>
              abortRekey(state, oldSessionId, RekeyTimerStage.Confirm, armedConfirm, nowMs)
            case Some(rekey) if rekey.role == RekeyRole.Initiator && rekey.phase == RekeyPhase.Accepted                               =>
              val deadline = retryDeadline(rekey, nowMs)
              (
                state.copy(
                  timers = state.timers.updated(armedConfirm, deadline),
                  rekeyRetryMissed = state.rekeyRetryMissed + oldSessionId
                ),
                Vector(AppEffect.StartTimer(armedConfirm, deadline))
              )
            case _                                                                                                                    => (state.copy(timers = state.timers - armedConfirm), Vector.empty)
        else
          state.sessions.get(oldSessionId).flatMap(_.state.rekey) match
            case Some(rekey) if rekey.role == RekeyRole.Initiator && rekey.phase == RekeyPhase.Accepted && nowMs >= deadlineOf(rekey) =>
              abortRekey(state, oldSessionId, RekeyTimerStage.Confirm, armedConfirm, nowMs)
            case Some(rekey) if rekey.role == RekeyRole.Initiator && rekey.phase == RekeyPhase.Accepted                               =>
              (for
                identity <- state.identity
                newId    <- rekey.newSessionId
                pending  <- state.sessions.get(newId)
                if pending.state.phase == SessionPhase.Pending
                confirm  <- Rekey
                              .confirm(
                                pending.state,
                                identity.device.publicKey,
                                identity.device.privateKey,
                                ControlExtension(rekey.epoch, rekey.id),
                                nonce
                              )
                              .toOption
                deadline  = retryDeadline(rekey, nowMs)
                updated   = pending.copy(state = confirm.state)
              yield (
                state.copy(
                  sessions = state.sessions.updated(newId, updated),
                  timers = state.timers.updated(armedConfirm, deadline),
                  rekeyRetryMissed = state.rekeyRetryMissed - oldSessionId
                ),
                Vector(
                  AppEffect.PersistHandshake(None, None, Vector(updated), None, None, Vector.empty, Vector.empty),
                  AppEffect.SendRekeyConfirm(newId, updated.state.peerDevicePub, confirm.frame),
                  AppEffect.StartTimer(armedConfirm, deadline)
                )
              )).getOrElse((state, Vector.empty))
            case _                                                                                                                    => (state, Vector.empty)
      case AppEvent.RebindOutgoing(messageId, newSessionId, nonce)                                          =>
        if !state.lock.isUnlocked then (state, Vector.empty)
        else
          (for
            identity  <- state.identity
            message   <- state.outgoing.get(messageId)
            if Set(OutgoingState.Persisting, OutgoingState.Sent, OutgoingState.Queued, OutgoingState.InFlight).contains(message.state)
            session   <- state.sessions.get(newSessionId)
            if session.state.phase == SessionPhase.Active && session.bindingEstablished
            if isDirectPredecessor(state, message.sessionId, newSessionId)
            contact   <- state.contacts.get(session.state.peerUserPub)
            if relationshipUsable(contact)
            envelope  <- outboundPayload(identity, contact, message.body, message.seq, message.order, message.quote, message.file)
            encrypted <-
              Ratchet.encryptUser(session.state, identity.device.publicKey, identity.device.privateKey, message.seq, nonce, envelope).toOption
          yield
            val (nextRatchet, wire)              = encrypted
            val rebound                          = message.copy(
              sessionId = newSessionId,
              peerDevicePub = session.state.peerDevicePub,
              seq = message.seq,
              wire = wire,
              state = OutgoingState.Queued,
              attempts = 0
            )
            val nextSession                      = session.copy(state = nextRatchet, nextSeq = math.max(session.nextSeq, message.seq + 1L))
            val staleTimers                      = Vector(TimerId(TimerKind.Delivery, messageId), TimerId(TimerKind.Retry, messageId))
            val next                             = state.copy(
              sessions = state.sessions.updated(newSessionId, nextSession),
              outgoing = state.outgoing.updated(messageId, rebound),
              timers = staleTimers.foldLeft(state.timers)((current, timer) => current - timer),
              timerInstallations = staleTimers.foldLeft(state.timerInstallations)((current, timer) => current - timer)
            )
            val ackReady                         = state.sessions.get(message.sessionId).flatMap(_.state.rekey) match
              case Some(rekey) if rekey.role == RekeyRole.Initiator => rekey.ackReceived
              case _                                                => true
            val retireOld                        = ackReady && !session.retireOldOnFirstData && !hasRebindableOutgoing(next, message.sessionId)
            val retiredState                     =
              if retireOld then
                next.copy(
                  sessions = next.sessions - message.sessionId,
                  timers = next.timers - TimerId.Rekey(message.sessionId, RekeyTimerStage.Initiator) -
                    TimerId.Rekey(message.sessionId, RekeyTimerStage.Responder) -
                    TimerId.Rekey(message.sessionId, RekeyTimerStage.Confirm)
                )
              else next
            val retirement                       =
              if retireOld then
                Vector(
                  AppEffect.PersistHandshake(
                    None,
                    None,
                    Vector.empty,
                    None,
                    None,
                    Vector(message.sessionId -> retirementReason(state, message.sessionId)),
                    Vector.empty
                  )
                )
              else Vector.empty
            val (withAncestors, ancestorEffects) =
              if retireOld then failAncestorMessages(retiredState, Vector(message.sessionId)) else (retiredState, Vector.empty)
            val cancellations                    = staleTimers.filter(state.timers.contains).map(AppEffect.CancelTimer.apply)
            (
              withAncestors,
              Vector(AppEffect.PersistRebound(rebound, nextSession, message.sessionId, message.seq, -1L)) ++ retirement ++
                ancestorEffects ++ cancellations
            )
          ).getOrElse(
            state.outgoing.get(messageId) match
              case Some(message) => failRebind(state, message)
              case None          => (state, Vector.empty)
          )
      case AppEvent.DeleteOutgoing(messageId)                                                               =>
        state.outgoing.get(messageId) match
          case None        => (state, Vector.empty)
          case Some(value) =>
            val cancelled = state.timers.keys
              .filter(timer =>
                timer match
                  case TimerId.Message(_, id) => id == messageId
                  case _                      => false
              )
              .toVector
            (
              state.copy(outgoing = state.outgoing - messageId, timers = state.timers -- cancelled),
              cancelled.map(AppEffect.CancelTimer.apply)
            )
      case AppEvent.SendSucceeded(messageId, generation)                                                    =>
        if state.connection != ConnectionState.Online || !state.lock.isUnlocked then (state, Vector.empty)
        else
          matchOutgoing(state, messageId, generation, Set(OutgoingState.InFlight, OutgoingState.Queued, OutgoingState.Sent)) match
            case None        => (state, Vector.empty)
            case Some(value) =>
              (
                state.copy(outgoing = state.outgoing.updated(messageId, value.copy(state = OutgoingState.Sent))),
                Vector(
                  AppEffect.UpdateMessageState(
                    value.conversationId,
                    value.sessionId,
                    value.authorPub,
                    value.devicePub,
                    value.seq,
                    MessageTransition.Sent
                  )
                )
              )
      case AppEvent.SendFailed(messageId, generation, nowMs)                                                =>
        if state.connection != ConnectionState.Online || !state.lock.isUnlocked then (state, Vector.empty)
        else
          matchOutgoing(state, messageId, generation, Set(OutgoingState.InFlight, OutgoingState.Queued, OutgoingState.Sent)) match
            case None        => (state, Vector.empty)
            case Some(value) =>
              val (next, effects) = retryOrFail(state, value, nowMs)
              val (pumped, more)  = pump(next, nowMs)
              (pumped, effects ++ more)
      case AppEvent.TimerFired(timer, generation, nowMs)                                                    =>
        timerFired(state, timer, generation, nowMs)
      case AppEvent.TimerFiredAt(timer, generation, nowMs, installationId)                                  =>
        if !state.timerInstallations.get(timer).contains(installationId) then (state, Vector.empty)
        else timerFired(state, timer, generation, nowMs)
      case AppEvent.ConnectionChanged(online, nowMs)                                                        =>
        if !online then
          if state.connection == ConnectionState.Offline then (state, Vector.empty)
          else
            val cancelled = state.timers.keys.toVector.filterNot(_.isRekey).map(AppEffect.CancelTimer.apply)
            val idle      = idleTimers(state)
            val queued    = state.outgoing.map { case (id, value) =>
              val nextState =
                value.state match
                  case OutgoingState.InFlight | OutgoingState.Sent => OutgoingState.Queued
                  case other                                       => other
              id -> value.copy(state = nextState)
            }
            (
              state.copy(
                connection = ConnectionState.Offline,
                timers = startedTimers(idle) ++ state.timers.filter { case (timer, _) => timer.isRekey },
                timerInstallations = state.timerInstallations.filter { case (timer, _) => timer.isRekey },
                outgoing = queued
              ),
              cancelled ++ idle
            )
        else if state.connection == ConnectionState.Online then (state, Vector.empty)
        else
          val (pumped, pumpedEffects) = pump(state.copy(connection = ConnectionState.Online), nowMs)
          val timers                  = idleTimers(pumped) ++ replyTimers(pumped, nowMs) ++ rekeyTimers(pumped)
          (
            pumped.copy(timers = pumped.timers ++ startedTimers(timers)),
            pumpedEffects ++ timers
          )
      case AppEvent.InboundFrame(messageId, sessionId, frame, newDh, responseNonce, nowMs)                  =>
        if !state.lock.isUnlocked then (state, Vector.empty)
        else
          state.sessions.get(sessionId) match
            case None        => (state, Vector.empty)
            case Some(value) =>
              state.conversations.get(value.conversationId) match
                case None               => (state, Vector.empty)
                case Some(conversation) =>
                  val key           = MessageKey(value.state.peerUserPub, frame.header.devicePub, frame.header.seq)
                  val expected      = conversation.nextSeq.getOrElse(value.state.peerUserPub, 1L)
                  val seqSeen       =
                    frame.header.kind == MessageKind.Data &&
                      (frame.header.seq < expected || conversation.seen.contains(key))
                  val effectiveSeen = if value.retireOldOnFirstData && frame.header.kind == MessageKind.Data then false else seqSeen
                  Ratchet.decrypt(value.state, frame, effectiveSeen, newDh) match
                    case Left(error) if error.error == CoreError.DuplicateSeq && frame.header.kind == MessageKind.Data =>
                      val duplicate                  = value.copy(state = error.state)
                      val (finalSession, ackEffects) =
                        controlResponse(state, sessionId, duplicate, conversation, None, responseNonce)
                      val persist                    = if finalSession != value then Vector(AppEffect.PersistSession(finalSession)) else Vector.empty
                      (state.copy(sessions = state.sessions.updated(sessionId, finalSession)), persist ++ ackEffects)
                    case Left(error)                                                                                   =>
                      receiveFailure(state, sessionId, value, error)
                    case Right(result)                                                                                 =>
                      receiveSuccess(state, messageId, sessionId, value, conversation, frame, result, responseNonce, nowMs)
      case AppEvent.SafetyVerified(userPub, _)                                                              =>
        state.contacts.get(userPub) match
          case None          => (state, Vector.empty)
          case Some(contact) =>
            val verified = contact.copy(safetyVerified = true)
            val sessions = state.sessions.values.filter(_.state.peerUserPub == userPub).toVector
            val updated  = sessions.map(session => session.copy(state = session.state.copy(safetyVerified = true)))
            val next     = state.copy(
              contacts = state.contacts.updated(userPub, verified),
              sessions = updated.foldLeft(state.sessions)((map, session) => map.updated(session.state.sessionId, session))
            )
            (next, Vector(AppEffect.PersistSafetyVerified(userPub, verified = true)))
      case AppEvent.SetContactAlias(userPub, alias)                                                         =>
        state.contacts.get(userPub) match
          case None          => (state, Vector.empty)
          case Some(contact) =>
            val normalized = alias.flatMap(value => Text.normalize(value.trim, "contact_alias").toOption).filter(_.nonEmpty)
            val updated    = contact.copy(alias = normalized)
            (state.copy(contacts = state.contacts.updated(userPub, updated)), Vector(AppEffect.PersistContact(updated)))
      case AppEvent.SetGroupBlock(groupId, userPub, blocked)                                                =>
        val current = state.groupBlocks.getOrElse(groupId, Set.empty)
        val next    = if blocked then current + userPub else current - userPub
        (
          state.copy(groupBlocks = if next.isEmpty then state.groupBlocks - groupId else state.groupBlocks.updated(groupId, next)),
          Vector.empty
        )
      case AppEvent.SetGlobalGroupBlock(userPub, blocked)                                                   =>
        val next = if blocked then state.globalGroupBlocks + userPub else state.globalGroupBlocks - userPub
        (state.copy(globalGroupBlocks = next), Vector.empty)
      case AppEvent.SetContactNote(userPub, note)                                                           =>
        state.contacts.get(userPub) match
          case None          => (state, Vector.empty)
          case Some(contact) =>
            val normalized = note.flatMap(value => Text.normalize(value.trim, "contact_note").toOption).filter(_.nonEmpty)
            val updated    = contact.copy(note = normalized)
            (state.copy(contacts = state.contacts.updated(userPub, updated)), Vector(AppEffect.PersistContact(updated)))
      case AppEvent.ContactDeleted(userPub, conversationId, keepHistory)                                    =>
        val sessions      =
          if keepHistory then state.sessions
          else state.sessions.filter { case (_, session) => session.state.peerUserPub != userPub }
        val conversations = if keepHistory then state.conversations else state.conversations - conversationId
        val outgoing      =
          if keepHistory then state.outgoing else state.outgoing.filterNot { case (_, message) => message.conversationId == conversationId }
        val order         = if keepHistory then state.order else state.order - conversationId
        val invitations   = state.invitations.filterNot { case (_, invitation) =>
          invitation.ephemeralPrivate.isEmpty && invitation.invitation.fields.userPub == userPub
        }
        (
          state.copy(
            contacts = state.contacts - userPub,
            sessions = sessions,
            conversations = conversations,
            outgoing = outgoing,
            order = order,
            invitations = invitations,
            lateArrival = state.lateArrival.filterNot(_.conversationId == conversationId)
          ),
          Vector.empty
        )
      case AppEvent.InvitationCreated(invitation, ephemeralPrivate, ratchetPrivate, expectedAccount, _)     =>
        val id     = invitation.fields.ephPub.bytes
        val record = AppInvitation(
          id,
          invitation,
          Some(ephemeralPrivate),
          Some(ratchetPrivate),
          expectedAccount,
          InvitationLifecycle.Issued,
          invitation.fields.expiresAt
        )
        val next   = state.copy(invitations = state.invitations.updated(id, record))
        (next, Vector(AppEffect.PersistInvitation(record)))
      case AppEvent.InvitationReceived(invitation, expectedAccount, _)                                      =>
        val id     = invitation.fields.ephPub.bytes
        val record = AppInvitation(
          id,
          invitation,
          None,
          None,
          expectedAccount,
          InvitationLifecycle.AwaitingReply,
          invitation.fields.expiresAt
        )
        val next   = state.copy(invitations = state.invitations.updated(id, record))
        (next, Vector(AppEffect.PersistInvitation(record)))
      case AppEvent.ReplyCreated(invitationId, conversationId, result, nowMs)                               =>
        state.invitations.get(invitationId) match
          case None                                                                                                            => (state, Vector.empty)
          case Some(invitation) if nowMs > invitation.expiresAt                                                                =>
            val expired = invitation.copy(lifecycle = InvitationLifecycle.Expired)
            (state.copy(invitations = state.invitations.updated(invitationId, expired)), Vector(AppEffect.PersistInvitation(expired)))
          case Some(_) if state.contacts.contains(result.state.peerUserPub) && state.sessions.contains(result.state.sessionId) =>
            (state, Vector.empty)
          case Some(_) if state.contacts.contains(result.state.peerUserPub)                                                    =>
            val peer    = result.state.peerUserPub
            val blocked = state.contacts(peer).copy(confirmation = ContactConfirmation.AccountMismatch)
            (state.copy(contacts = state.contacts.updated(peer, blocked)), Vector(AppEffect.PersistContact(blocked)))
          case Some(invitation)                                                                                                =>
            val peer         = result.state.peerUserPub
            val contact      = AppContact(
              userPub = peer,
              devicePub = result.state.peerDevicePub,
              channelLabel = invitation.invitation.fields.channelLabel,
              channelAccount = result.fields.channelAccount,
              peerChannelAccount = Some(invitation.invitation.fields.channelAccount),
              safetyVerified = false,
              confirmation = ContactConfirmation.Confirmed
            )
            val session      = AppSession(result.state, conversationId, 1L)
            val conversation = state.conversations
              .get(conversationId)
              .getOrElse(Conversation(conversationId, peer, session.state.peerDevicePub, Map.empty, Set.empty, Map.empty))
            val pendingReply = invitation.copy(
              lifecycle = InvitationLifecycle.PendingReply,
              replyText = Some(result.text),
              replyAttempts = 0
            )
            val next         = state.copy(
              contacts = state.contacts.updated(peer, contact),
              sessions = state.sessions.updated(session.state.sessionId, session),
              conversations = state.conversations.updated(conversationId, conversation),
              invitations = state.invitations.updated(invitationId, pendingReply)
            )
            (
              next,
              Vector(
                AppEffect.PersistHandshake(
                  Some(contact),
                  Some(conversation),
                  Vector(session),
                  Some(pendingReply),
                  None,
                  Vector.empty,
                  Vector.empty
                ),
                AppEffect.SendReply(invitationId, invitation.invitation.fields.devicePub, result.text)
              )
            )
      case AppEvent.ReplyReceived(invitationId, conversationId, result, expectedAccount, nowMs)             =>
        if !state.lock.isUnlocked then (state, Vector.empty)
        else
          state.invitations.get(invitationId) match
            case None                                                                                                         => (state, Vector.empty)
            case Some(invitation) if nowMs > invitation.expiresAt                                                             =>
              val expired = invitation.copy(lifecycle = InvitationLifecycle.Expired)
              (state.copy(invitations = state.invitations.updated(invitationId, expired)), Vector(AppEffect.PersistInvitation(expired)))
            case Some(_) if state.contacts.contains(result.fields.userPub) && state.sessions.contains(result.state.sessionId) =>
              (state, Vector.empty)
            case Some(_) if state.contacts.contains(result.fields.userPub)                                                    =>
              val peer    = result.fields.userPub
              val blocked = state.contacts(peer).copy(confirmation = ContactConfirmation.AccountMismatch)
              (state.copy(contacts = state.contacts.updated(peer, blocked)), Vector(AppEffect.PersistContact(blocked)))
            case Some(invitation)                                                                                             =>
              val mismatch     = expectedAccount.exists(account => Reply.matchesAccount(result, account).isLeft)
              val peer         = result.fields.userPub
              val contact      = AppContact(
                userPub = peer,
                devicePub = result.fields.devicePub,
                channelLabel = invitation.invitation.fields.channelLabel,
                channelAccount = invitation.invitation.fields.channelAccount,
                peerChannelAccount = Some(result.fields.channelAccount),
                safetyVerified = false,
                confirmation = if mismatch then ContactConfirmation.AccountMismatch else ContactConfirmation.Pending
              )
              val session      = AppSession(result.state, conversationId, 1L)
              val conversation = state.conversations
                .get(conversationId)
                .getOrElse(Conversation(conversationId, peer, session.state.peerDevicePub, Map.empty, Set.empty, Map.empty))
              val next         = state.copy(
                contacts = state.contacts.updated(peer, contact),
                sessions = state.sessions.updated(session.state.sessionId, session),
                conversations = state.conversations.updated(conversationId, conversation),
                invitations = state.invitations - invitationId
              )
              (
                next,
                Vector(
                  AppEffect.PersistHandshake(
                    Some(contact),
                    Some(conversation),
                    Vector(session),
                    None,
                    Some(invitationId),
                    Vector.empty,
                    Vector.empty
                  )
                )
              )
      case AppEvent.ReplySent(invitationId)                                                                 =>
        state.invitations.get(invitationId).filter(_.lifecycle == InvitationLifecycle.PendingReply) match
          case None    => (state, Vector.empty)
          case Some(_) =>
            (
              state.copy(invitations = state.invitations - invitationId, timers = state.timers - TimerId.Reply(invitationId)),
              Vector(AppEffect.CancelTimer(TimerId.Reply(invitationId)), AppEffect.DeleteInvitation(invitationId))
            )
      case AppEvent.ReplySendFailed(invitationId, nowMs)                                                    =>
        state.invitations.get(invitationId).filter(_.lifecycle == InvitationLifecycle.PendingReply) match
          case None             => (state, Vector.empty)
          case Some(invitation) =>
            val attempts = math.min(invitation.replyAttempts + 1, AppLimits.MaxReplyAttempts)
            val updated  = invitation.copy(replyAttempts = attempts)
            val next     = state.copy(invitations = state.invitations.updated(invitationId, updated))
            if attempts >= AppLimits.MaxReplyAttempts then
              (
                next.copy(timers = next.timers - TimerId.Reply(invitationId)),
                Vector(AppEffect.PersistInvitation(updated), AppEffect.Notify(Notification.MessageFailed))
              )
            else
              val deadline = saturatingAdd(nowMs, AppLimits.ReplyRetryMs)
              (
                next.copy(timers = next.timers.updated(TimerId.Reply(invitationId), deadline)),
                Vector(AppEffect.PersistInvitation(updated), AppEffect.StartTimer(TimerId.Reply(invitationId), deadline))
              )
      case AppEvent.ResumeGap(conversationId, nonce, _)                                                     =>
        if state.connection != ConnectionState.Online || !state.lock.isUnlocked then (state, Vector.empty)
        else
          state.conversations.get(conversationId).flatMap(conversation => conversation.gapRequested.map(gap => (conversation, gap))) match
            case None                      => (state, Vector.empty)
            case Some((conversation, gap)) =>
              activeSession(state, conversationId) match
                case None          => (state, Vector.empty)
                case Some(session) =>
                  val (sessionId, finalSession, effects) =
                    controlResponse(state, session.state.sessionId, session, conversation, Some(gap), nonce) match
                      case (updated, values) => (updated.state.sessionId, updated, values)
                  (
                    state.copy(
                      sessions = state.sessions.updated(sessionId, finalSession),
                      conversations = state.conversations.updated(conversationId, conversation.copy(gapRequested = None))
                    ),
                    AppEffect.PersistSession(finalSession) +: effects
                  )
      case AppEvent.RejectInvitation(invitationId)                                                          =>
        (
          state.copy(invitations = state.invitations - invitationId, timers = state.timers - TimerId.Reply(invitationId)),
          Vector(AppEffect.CancelTimer(TimerId.Reply(invitationId)), AppEffect.DeleteInvitation(invitationId))
        )
      case AppEvent.StartRekey(sessionId, r1, rekeyId, nonce, nowMs)                                        =>
        state.identity match
          case None                                    => (state, Vector.empty)
          case Some(identity) if state.lock.isUnlocked =>
            val withinWindow = nowMs - state.rekeyWindowStartedAtMs < AppLimits.RekeyWindowMs
            val attempts     = if withinWindow then state.rekeyWindowAttempts else 0
            val windowStart  = if withinWindow then state.rekeyWindowStartedAtMs else nowMs
            if withinWindow && attempts >= AppLimits.MaxRekeyWindowAttempts then (state, Vector(AppEffect.Notify(Notification.RekeyFailed)))
            else
              state.sessions.get(sessionId) match
                case None        => (state, Vector.empty)
                case Some(value) =>
                  Rekey.start(value.state, identity.device.publicKey, identity.device.privateKey, r1, rekeyId, nonce, nowMs) match
                    case Left(_)      =>
                      (
                        state.copy(rekeyWindowStartedAtMs = windowStart, rekeyWindowAttempts = attempts + 1),
                        Vector(AppEffect.Notify(Notification.RekeyFailed))
                      )
                    case Right(start) =>
                      val startedState = start.state.rekey match
                        case Some(pending) =>
                          start.state.copy(rekey = Some(pending.copy(deadlineMs = saturatingAdd(nowMs, AppLimits.RekeyTimeoutMs))))
                        case None          => start.state
                      val updated      = value.copy(state = startedState)
                      val deadline     = updated.state.rekey.fold(saturatingAdd(nowMs, AppLimits.RekeyTimeoutMs))(rekey => deadlineOf(rekey))
                      val timer        = TimerId.Rekey(sessionId, RekeyTimerStage.Initiator)
                      val next         = state.copy(
                        sessions = state.sessions.updated(sessionId, updated),
                        timers = state.timers.updated(timer, deadline),
                        rekeyWindowStartedAtMs = windowStart,
                        rekeyWindowAttempts = attempts + 1
                      )
                      (
                        next,
                        Vector(
                          AppEffect.PersistHandshake(None, None, Vector(updated), None, None, Vector.empty, Vector.empty),
                          AppEffect.SendRekeyRequest(sessionId, value.state.peerDevicePub, start.request),
                          AppEffect.StartTimer(timer, deadline)
                        )
                      )
          case Some(_)                                 => (state, Vector.empty)
      case AppEvent.RekeyRequestReceived(sessionId, request, r2, r2Next, nonce, nowMs)                      =>
        state.identity match
          case None                                    => (state, Vector.empty)
          case Some(identity) if state.lock.isUnlocked =>
            state.sessions.get(sessionId) match
              case None                                                                                                                => (state, Vector.empty)
              case Some(value) if value.state.rekeyCooldownUntilMs > nowMs                                                             =>
                (state, Vector(AppEffect.Notify(Notification.RekeyFailed)))
              case Some(value) if nowMs > 0L && value.state.rekey.exists(rekey => rekey.deadlineMs <= 0L || nowMs >= rekey.deadlineMs) =>
                val timer = TimerId.Rekey(sessionId, RekeyTimerStage.Responder)
                abortRekey(armedTimer(state, timer, nowMs), sessionId, RekeyTimerStage.Responder, timer, nowMs)
              case Some(value)                                                                                                         =>
                Rekey.respond(value.state, request, identity.device.publicKey, identity.device.privateKey, r2, r2Next, nonce) match
                  case Left(_)       => (state, Vector(AppEffect.Notify(Notification.RekeyFailed)))
                  case Right(result) =>
                    val respondedState = result.state.rekey match
                      case Some(pending) =>
                        val deadline =
                          if pending.deadlineMs > 0L then pending.deadlineMs
                          else saturatingAdd(nowMs, AppLimits.RekeyTimeoutMs)
                        result.state.copy(rekey = Some(pending.copy(deadlineMs = deadline)))
                      case None          => result.state
                    val oldSession     = value.copy(state = respondedState)
                    val newSession     =
                      result.newSession.map(state =>
                        AppSession(
                          state,
                          value.conversationId,
                          value.nextSeq,
                          retireOldOnFirstData = true,
                          bindingEstablished = value.bindingEstablished
                        )
                      )
                    val sessions       = newSession.fold(state.sessions.updated(sessionId, oldSession))(session =>
                      state.sessions.updated(sessionId, oldSession).updated(session.state.sessionId, session)
                    )
                    val deadline       =
                      oldSession.state.rekey.fold(saturatingAdd(nowMs, AppLimits.RekeyTimeoutMs))(rekey => deadlineOf(rekey))
                    val timer          = TimerId.Rekey(sessionId, RekeyTimerStage.Responder)
                    val effects        = Vector(
                      AppEffect
                        .PersistHandshake(None, None, Vector(oldSession) ++ newSession.toVector, None, None, Vector.empty, Vector.empty),
                      AppEffect.SendRekeyAccept(sessionId, value.state.peerDevicePub, result.accept),
                      AppEffect.StartTimer(timer, deadline)
                    )
                    (state.copy(sessions = sessions, timers = state.timers.updated(timer, deadline)), effects)
          case Some(_)                                 => (state, Vector.empty)
      case AppEvent.RekeyAcceptReceived(sessionId, accept, confirmNonce, nowMs)                             =>
        state.identity match
          case None                                    => (state, Vector.empty)
          case Some(identity) if state.lock.isUnlocked =>
            state.sessions.get(sessionId) match
              case None        => (state, Vector.empty)
              case Some(value) =>
                Rekey.complete(value.state, accept) match
                  case Left(_)         => (state, Vector(AppEffect.Notify(Notification.RekeyFailed)))
                  case Right(complete) =>
                    complete.state.rekey match
                      case None          => (state, Vector(AppEffect.Notify(Notification.RekeyFailed)))
                      case Some(pending) =>
                        val requestTimer = TimerId.Rekey(sessionId, RekeyTimerStage.Initiator)
                        val expiry       = deadlineOf(pending)
                        if nowMs >= expiry then
                          val armed =
                            if state.timers.contains(requestTimer) then state
                            else state.copy(timers = state.timers.updated(requestTimer, nowMs))
                          abortRekey(armed, sessionId, RekeyTimerStage.Initiator, requestTimer, nowMs)
                        else
                          val control = ControlExtension(pending.epoch, pending.id)
                          Rekey.confirm(complete.newSession, identity.device.publicKey, identity.device.privateKey, control, confirmNonce) match
                            case Left(_)        => (state, Vector(AppEffect.Notify(Notification.RekeyFailed)))
                            case Right(confirm) =>
                              val oldSession = value.copy(state = complete.state)
                              val newSession = AppSession(
                                confirm.state,
                                value.conversationId,
                                value.nextSeq,
                                bindingEstablished = value.bindingEstablished
                              )
                              val deadline   = retryDeadline(pending, nowMs)
                              val timer      = TimerId.Rekey(sessionId, RekeyTimerStage.Confirm)
                              val next       = state.copy(
                                sessions = state.sessions.updated(sessionId, oldSession).updated(newSession.state.sessionId, newSession),
                                timers = (state.timers - requestTimer).updated(timer, deadline)
                              )
                              (
                                next,
                                Vector(
                                  AppEffect
                                    .PersistHandshake(None, None, Vector(oldSession, newSession), None, None, Vector.empty, Vector.empty),
                                  AppEffect.CancelTimer(requestTimer),
                                  AppEffect.SendRekeyConfirm(newSession.state.sessionId, newSession.state.peerDevicePub, confirm.frame),
                                  AppEffect.StartTimer(timer, deadline)
                                )
                              )
          case Some(_)                                 => (state, Vector.empty)
      case AppEvent.RekeyConfirmReceived(newSessionId, frame, expected, responseNonce, newDh, nowMs)        =>
        state.identity match
          case None                                    => (state, Vector.empty)
          case Some(identity) if state.lock.isUnlocked =>
            state.sessions.get(newSessionId) match
              case None        => (state, Vector.empty)
              case Some(value)
                  if nowMs > 0L && value.state.phase != SessionPhase.Active && expiredRekey(state, newSessionId, nowMs).isDefined =>
                expiredRekey(state, newSessionId, nowMs) match
                  case Some((oldId, timer)) =>
                    abortRekey(armedTimer(state, timer, nowMs), oldId, RekeyTimerStage.Responder, timer, nowMs)
                  case None                 => (state, Vector.empty)
              case Some(value) =>
                Rekey.acceptConfirm(
                  value.state,
                  frame,
                  expected,
                  identity.device.publicKey,
                  identity.device.privateKey,
                  responseNonce,
                  newDh
                ) match
                  case Left(_)       => (state, Vector(AppEffect.Notify(Notification.RekeyFailed)))
                  case Right(result) =>
                    val active = value.copy(state = result.state, retireOldOnFirstData = true)
                    val next   = state.copy(sessions = state.sessions.updated(newSessionId, active))
                    val timer  = rekeyTimerForNew(state, newSessionId, RekeyTimerStage.Responder)
                    val oldIds = state.sessions.values
                      .filter(session => session.state.rekey.exists(_.newSessionId.contains(newSessionId)))
                      .map(_.state.sessionId)
                      .toVector
                    (
                      next.copy(timers = timer.fold(next.timers)(next.timers - _)),
                      Vector(
                        AppEffect.PersistHandshake(None, None, Vector(active), None, None, Vector.empty, Vector.empty),
                        AppEffect.SendRekeyConfirmAck(newSessionId, value.state.peerDevicePub, result.frame)
                      ) ++ timer.map(AppEffect.CancelTimer.apply).toVector ++
                        oldIds.map(id => AppEffect.RebindPending(id, newSessionId))
                    )
          case Some(_)                                 => (state, Vector.empty)
      case AppEvent.RekeyAckReceived(newSessionId, frame, expected, newDh, nowMs)                           =>
        if !state.lock.isUnlocked then (state, Vector.empty)
        else
          state.sessions.get(newSessionId) match
            case None                                                                                                                    => (state, Vector.empty)
            case Some(value) if value.state.phase == SessionPhase.ReadOnly                                                               =>
              (state, Vector.empty)
            case Some(value) if nowMs > 0L && expiredRekey(state, newSessionId, nowMs).isDefined && !ackReceivedFor(state, newSessionId) =>
              if value.state.phase == SessionPhase.Active then (state, Vector.empty)
              else
                expiredRekey(state, newSessionId, nowMs) match
                  case Some((oldId, timer)) =>
                    abortRekey(armedTimer(state, timer, nowMs), oldId, RekeyTimerStage.Initiator, timer, nowMs)
                  case None                 => (state, Vector.empty)
            case Some(value)                                                                                                             =>
              Rekey.acceptAck(value.state, frame, expected, newDh) match
                case Left(_)       => (state, Vector(AppEffect.Notify(Notification.RekeyFailed)))
                case Right(result) =>
                  val acked                            = state.sessions.values
                    .filter(_.state.rekey.flatMap(_.newSessionId).contains(newSessionId))
                    .foldLeft(state) { (current, session) =>
                      val updated = session.copy(state =
                        session.state.copy(
                          rekey = session.state.rekey.map(_.copy(ackReceived = true))
                        )
                      )
                      current.copy(
                        sessions = current.sessions.updated(session.state.sessionId, updated),
                        rekeyRetryMissed = current.rekeyRetryMissed - session.state.sessionId
                      )
                    }
                  val active                           = value.copy(state = result.state, retireOldOnFirstData = false)
                  val retired                          = retirementCandidates(acked, active)
                  val survivingOld                     = acked.sessions.values
                    .filter(session =>
                      session.conversationId == active.conversationId &&
                        session.state.sessionId != newSessionId &&
                        isDirectPredecessor(acked, session.state.sessionId, newSessionId) &&
                        !retired.contains(session.state.sessionId)
                    )
                    .map(session => session.copy(state = session.state.copy(phase = SessionPhase.ReadOnly)))
                    .toVector
                  val rebindOlds                       = survivingOld
                    .filter(session => hasRebindableOutgoing(acked, session.state.sessionId))
                    .map(_.state.sessionId)
                  val readOnlyOld                      = survivingOld
                  val next                             = readOnlyOld.foldLeft(
                    retired.foldLeft(acked.copy(sessions = acked.sessions.updated(newSessionId, active))) { case (current, sessionId) =>
                      current.copy(sessions = current.sessions - sessionId)
                    }
                  ) { case (current, session) => current.copy(sessions = current.sessions.updated(session.state.sessionId, session)) }
                  val timers                           = rekeyTimersForNew(acked, newSessionId)
                  val (withAncestors, ancestorEffects) = failAncestorMessages(next, retired)
                  (
                    withAncestors.copy(timers = timers.foldLeft(withAncestors.timers)((current, timer) => current - timer)),
                    Vector(
                      AppEffect.PersistHandshake(
                        None,
                        None,
                        Vector(active) ++ readOnlyOld,
                        None,
                        None,
                        retired.map(id => id -> SessionRetirement.InitiatorAck),
                        Vector.empty
                      )
                    ) ++ ancestorEffects ++ timers.map(AppEffect.CancelTimer.apply) ++
                      retired.map(id => AppEffect.RebindPending(id, newSessionId)) ++
                      rebindOlds.map(id => AppEffect.RebindPending(id, newSessionId))
                  )

  private def isDirectPredecessor(state: AppState, oldSessionId: SessionId, newSessionId: SessionId): Boolean =
    state.sessions
      .get(oldSessionId)
      .flatMap(_.state.rekey.flatMap(_.newSessionId))
      .contains(newSessionId)

  private def retirementReason(state: AppState, sessionId: SessionId): SessionRetirement =
    state.sessions.get(sessionId).flatMap(_.state.rekey).map(_.role) match
      case Some(RekeyRole.Responder) => SessionRetirement.ResponderFirstData
      case _                         => SessionRetirement.InitiatorAck

  private def ackReceivedFor(state: AppState, newSessionId: SessionId): Boolean =
    state.sessions.values.exists(session => session.state.rekey.exists(rekey => rekey.newSessionId.contains(newSessionId) && rekey.ackReceived))

  private def expiredRekey(state: AppState, newSessionId: SessionId, nowMs: Long): Option[(SessionId, TimerId)] =
    state.sessions.values.toVector
      .flatMap(session =>
        session.state.rekey
          .filter(rekey => rekey.newSessionId.contains(newSessionId) && nowMs >= rekey.deadlineMs)
          .map(rekey =>
            val stage =
              rekey.role match
                case RekeyRole.Initiator => RekeyTimerStage.Initiator
                case RekeyRole.Responder => RekeyTimerStage.Responder
            val armed =
              if rekey.role == RekeyRole.Initiator && state.timers.contains(
                  TimerId.Rekey(session.state.sessionId, RekeyTimerStage.Confirm)
                )
              then TimerId.Rekey(session.state.sessionId, RekeyTimerStage.Confirm)
              else TimerId.Rekey(session.state.sessionId, stage)
            session.state.sessionId -> armed
          )
      )
      .headOption

  private def armedTimer(state: AppState, timer: TimerId, nowMs: Long): AppState =
    if state.timers.contains(timer) then state else state.copy(timers = state.timers.updated(timer, nowMs))

  private def failAncestorMessages(state: AppState, retired: Vector[SessionId]): (AppState, Vector[AppEffect]) =
    val messages = state.outgoing.values.toVector.filter(message =>
      message.state != OutgoingState.Failed && pointsToRetired(state, message.sessionId, retired)
    )
    messages.foldLeft((state, Vector.empty[AppEffect])) { case ((current, effects), message) =>
      val (next, added) = failRebind(current, message)
      (next, effects ++ added)
    }

  private def chainReachesMissing(state: AppState, sessionId: SessionId): Boolean =
    def loop(current: SessionId, seen: Set[SessionId]): Boolean =
      if seen.contains(current) then false
      else
        state.sessions.get(current) match
          case None          => true
          case Some(session) =>
            session.state.rekey.flatMap(_.newSessionId) match
              case Some(next) => loop(next, seen + current)
              case None       => false
    loop(sessionId, Set.empty)

  private def pointsToRetired(state: AppState, sessionId: SessionId, retired: Vector[SessionId]): Boolean =
    def loop(current: SessionId, seen: Set[SessionId]): Boolean =
      if retired.contains(current) then true
      else if seen.contains(current) then false
      else
        state.sessions.get(current).flatMap(_.state.rekey.flatMap(_.newSessionId)) match
          case Some(next) => loop(next, seen + current)
          case None       => false
    loop(sessionId, Set.empty)

  private def failRebind(state: AppState, message: OutgoingMessage): (AppState, Vector[AppEffect]) =
    val failed      = message.copy(state = OutgoingState.Failed)
    val timers      = Vector(TimerId(TimerKind.Delivery, message.id), TimerId(TimerKind.Retry, message.id))
    val cleaned     = state.copy(
      outgoing = state.outgoing.updated(message.id, failed),
      timers = timers.foldLeft(state.timers)((current, timer) => current - timer),
      timerInstallations = timers.foldLeft(state.timerInstallations)((current, timer) => current - timer)
    )
    val failedState = trimFailed(cleaned)
    val base        = Vector(
      AppEffect.UpdateMessageState(
        message.conversationId,
        message.sessionId,
        message.authorPub,
        message.devicePub,
        message.seq,
        MessageTransition.Failed
      ),
      AppEffect.Notify(Notification.MessageFailed)
    ) ++ timers.filter(state.timers.contains).map(AppEffect.CancelTimer.apply)
    val eligible    = failedState.sessions.values.toVector
      .filter(_.state.phase == SessionPhase.Active)
      .flatMap(active => retirementCandidates(failedState, active))
      .distinct
    if !eligible.contains(message.sessionId) then (failedState, base)
    else
      val removed                 = eligible.foldLeft(failedState)((current, id) => current.copy(sessions = current.sessions - id))
      val retirementTimers        = eligible.flatMap(id =>
        Vector(
          TimerId.Rekey(id, RekeyTimerStage.Initiator),
          TimerId.Rekey(id, RekeyTimerStage.Responder),
          TimerId.Rekey(id, RekeyTimerStage.Confirm)
        )
      )
      val (next, ancestorEffects) = failAncestorMessages(removed, eligible)
      (
        next.copy(
          timers = retirementTimers.foldLeft(next.timers)((current, timer) => current - timer),
          timerInstallations = retirementTimers.foldLeft(next.timerInstallations)((current, timer) => current - timer)
        ),
        base ++ Vector(
          AppEffect.PersistHandshake(
            None,
            None,
            Vector.empty,
            None,
            None,
            eligible.map(id => id -> retirementReason(failedState, id)),
            Vector.empty
          )
        ) ++ ancestorEffects ++ retirementTimers.map(AppEffect.CancelTimer.apply)
      )

  private def hasRebindableOutgoing(state: AppState, sessionId: SessionId): Boolean =
    state.outgoing.values.exists(value => value.sessionId == sessionId && value.state != OutgoingState.Failed)

  private def retirementCandidates(state: AppState, active: AppSession): Vector[SessionId] =
    state.sessions.values
      .filter(session =>
        session.conversationId == active.conversationId &&
          session.bindingEstablished &&
          session.state.sessionId != active.state.sessionId &&
          session.state.phase == SessionPhase.ReadOnly &&
          session.state.rekey.exists(rekey =>
            rekey.newSessionId.contains(active.state.sessionId) &&
              (rekey.role match
                case RekeyRole.Initiator => rekey.ackReceived
                case RekeyRole.Responder => !active.retireOldOnFirstData)
          ) &&
          !hasRebindableOutgoing(state, session.state.sessionId)
      )
      .map(_.state.sessionId)
      .toVector

  private def requiresUnlocked(event: AppEvent): Boolean =
    event match
      case AppEvent.Unlock(_, _, _) | AppEvent.Lock | AppEvent.IdleTimeout(_) | AppEvent.TimerFired(_, _, _) |
          AppEvent.TimerFiredAt(_, _, _, _) | AppEvent.ConnectionChanged(_, _) | AppEvent.InboundFrame(_, _, _, _, _, _) =>
        false
      case _ => true

  private def lock(state: AppState): (AppState, Vector[AppEffect]) =
    val cancelled  = state.timers.keys.toVector.map(AppEffect.CancelTimer.apply)
    val generation = if state.lock.value == Long.MaxValue then Long.MaxValue else state.lock.value + 1L
    val outgoing   = state.outgoing.flatMap { case (id, value) =>
      value.state match
        case OutgoingState.Persisting                    => None
        case OutgoingState.InFlight | OutgoingState.Sent => Some(id -> value.copy(state = OutgoingState.Queued))
        case _                                           => Some(id -> value)
    }
    val next       = state.copy(
      lock = LockState.Locked(generation),
      idleDeadline = None,
      timers = Map.empty,
      timerInstallations = Map.empty,
      rekeyRetryMissed = Set.empty,
      outgoing = outgoing
    )
    (next, cancelled :+ AppEffect.PersistLockGeneration(generation))

  private def unlockedGeneration(state: AppState): Option[Long] =
    state.lock match
      case LockState.Unlocked(generation) => Some(generation)
      case LockState.Locked(_)            => None

  private def activeSession(state: AppState, conversationId: ByteVector): Option[AppSession] =
    state.sessions.values
      .filter(session => session.conversationId == conversationId && session.state.phase == SessionPhase.Active && session.bindingEstablished)
      .toVector
      .sortBy(_.state.sessionId.bytes.toHex)
      .headOption

  private def outboundPayload(
    identity: LocalIdentity,
    contact: AppContact,
    body: ByteVector,
    seq: Long,
    order: Option[OrderStamp],
    quote: Option[yochat.core.QuoteRef],
    file: Option[yochat.core.FileAttachment],
    group: Option[yochat.core.GroupEnvelope] = None
  ): Option[ByteVector] =
    val binding: Option[Option[DataBinding]] =
      if seq == 1L then
        contact.peerChannelAccount.flatMap { peer =>
          SafetyNumber
            .derive(identity.user.publicKey, contact.userPub)
            .toOption
            .map(safety => Some(DataBinding(contact.channelAccount, peer, safety.digits)))
        }
      else Some(None)
    binding.flatMap(value => DataPayload.encode(DataPayload(value, body, order, quote, file.map(_.descriptor), group)).toOption)

  private def matchOutgoing(
    state: AppState,
    messageId: Long,
    generation: Long,
    allowed: Set[OutgoingState]
  ): Option[OutgoingMessage] =
    state.outgoing.get(messageId).filter(value => value.generation == generation && allowed.contains(value.state))

  private def retryOrFail(state: AppState, value: OutgoingMessage, nowMs: Long): (AppState, Vector[AppEffect]) =
    val attempts = math.min(value.attempts + 1, AppLimits.MaxSendAttempts)
    if attempts >= AppLimits.MaxSendAttempts then markFailed(state, value, attempts)
    else
      val delivery = TimerId(TimerKind.Delivery, value.id)
      val retry    = TimerId(TimerKind.Retry, value.id)
      val deadline = saturatingAdd(nowMs, AppLimits.RetryBackoffMs)
      val queued   = value.copy(state = OutgoingState.Queued, attempts = attempts)
      val hadTimer = state.timers.contains(delivery)
      val next     = state.copy(
        outgoing = state.outgoing.updated(value.id, queued),
        timers = (state.timers - delivery).updated(retry, deadline)
      )
      (
        next,
        Vector(AppEffect.PersistAttempt(queued)) ++
          (if hadTimer then Vector(AppEffect.CancelTimer(delivery)) else Vector.empty[AppEffect]) :+
          AppEffect.StartTimer(retry, deadline)
      )

  private def sendNow(state: AppState, value: OutgoingMessage, nowMs: Long): (AppState, Vector[AppEffect]) =
    if state.connection != ConnectionState.Online || !state.lock.isUnlocked then
      (state.copy(outgoing = state.outgoing.updated(value.id, value.copy(state = OutgoingState.Queued))), Vector.empty)
    else if value.attempts >= AppLimits.MaxSendAttempts then markFailed(state, value, value.attempts)
    else
      val delivery = TimerId(TimerKind.Delivery, value.id)
      val retry    = TimerId(TimerKind.Retry, value.id)
      val deadline = saturatingAdd(nowMs, AppLimits.DeliveryTimeoutMs)
      val inFlight = value.copy(state = OutgoingState.InFlight, attempts = value.attempts + 1)
      val hadRetry = state.timers.contains(retry)
      val next     = state.copy(
        outgoing = state.outgoing.updated(value.id, inFlight),
        timers = (state.timers - retry).updated(delivery, deadline)
      )
      val effects  =
        Vector(AppEffect.PersistAttempt(inFlight)) ++
          (if hadRetry then Vector(AppEffect.CancelTimer(retry)) else Vector.empty[AppEffect]) ++
          Vector(AppEffect.StartTimer(delivery, deadline), AppEffect.SendWire(value.peerDevicePub, value.id, value.generation, value.wire))
      (next, effects)

  private def markFailed(state: AppState, value: OutgoingMessage, attempts: Int): (AppState, Vector[AppEffect]) =
    val delivery = TimerId(TimerKind.Delivery, value.id)
    val retry    = TimerId(TimerKind.Retry, value.id)
    val failed   = value.copy(state = OutgoingState.Failed, attempts = attempts)
    val hadTimer = state.timers.contains(delivery) || state.timers.contains(retry)
    val next     = trimFailed(
      state.copy(
        outgoing = state.outgoing.updated(value.id, failed),
        timers = state.timers - delivery - retry,
        timerInstallations = state.timerInstallations - delivery - retry
      )
    )
    (
      next,
      Vector(
        AppEffect.Notify(Notification.MessageFailed),
        AppEffect.UpdateMessageState(
          value.conversationId,
          value.sessionId,
          value.authorPub,
          value.devicePub,
          value.seq,
          MessageTransition.Failed
        )
      ) ++ (if hadTimer then Vector(AppEffect.CancelTimer(delivery), AppEffect.CancelTimer(retry)) else Vector.empty)
    )

  private def trimFailed(state: AppState): AppState =
    val failed = state.outgoing.values.filter(_.state == OutgoingState.Failed).toVector.sortBy(_.id)
    val drop   = math.max(0, failed.size - AppLimits.MaxFailedRetained)
    failed.take(drop).foldLeft(state)((current, value) => current.copy(outgoing = current.outgoing - value.id))

  private def pump(state: AppState, nowMs: Long): (AppState, Vector[AppEffect]) =
    if state.connection != ConnectionState.Online || !state.lock.isUnlocked then (state, Vector.empty)
    else
      val slots = math.max(0, AppLimits.MaxInFlight - inFlightCount(state))
      val ready = state.outgoing.values
        .filter(value =>
          value.state == OutgoingState.Queued &&
            !state.timers.contains(TimerId(TimerKind.Retry, value.id)) &&
            activeSession(state, value.conversationId).exists(session =>
              session.state.sessionId == value.sessionId &&
                state.contacts.get(session.state.peerUserPub).exists(relationshipUsable)
            )
        )
        .toVector
        .sortBy(value => (value.seq, value.id))
        .take(slots)
      ready.foldLeft((state, Vector.empty[AppEffect])) { case ((current, effects), value) =>
        val (next, added) = sendNow(current, value, nowMs)
        (next, effects ++ added)
      }

  private def inFlightCount(state: AppState): Int =
    state.outgoing.values.count(value => value.state == OutgoingState.InFlight || value.state == OutgoingState.Sent)

  private def acknowledge(state: AppState, sessionId: SessionId, ackedSeq: Long, nowMs: Long): (AppState, Vector[AppEffect]) =
    val attempted      = state.outgoing.values.filter(value => value.sessionId == sessionId && value.attempts > 0L)
    val highest        = attempted.map(_.seq).maxOption
    val delivered      =
      if highest.exists(ackedSeq <= _) then
        attempted
          .filter(value =>
            value.seq <= ackedSeq &&
              (value.state == OutgoingState.Queued || value.state == OutgoingState.InFlight || value.state == OutgoingState.Sent ||
                value.state == OutgoingState.Failed)
          )
          .toVector
          .sortBy(_.id)
      else Vector.empty
    val timers         = delivered.flatMap(value => Vector(TimerId(TimerKind.Delivery, value.id), TimerId(TimerKind.Retry, value.id))).toSet
    val next           = state.copy(
      outgoing = delivered.foldLeft(state.outgoing)((current, value) => current - value.id),
      timers = timers.foldLeft(state.timers)((current, timer) => current - timer)
    )
    val effects        = delivered.flatMap { value =>
      Vector(
        AppEffect.CancelTimer(TimerId(TimerKind.Delivery, value.id)),
        AppEffect.CancelTimer(TimerId(TimerKind.Retry, value.id)),
        AppEffect.UpdateMessageState(
          value.conversationId,
          value.sessionId,
          value.authorPub,
          value.devicePub,
          value.seq,
          MessageTransition.Delivered
        )
      )
    }
    val (pumped, more) = pump(next, nowMs)
    (pumped, effects ++ more)

  private def requestResend(state: AppState, sessionId: SessionId, expectedSeq: Long, nowMs: Long): (AppState, Vector[AppEffect]) =
    val candidates      = state.outgoing.values
      .filter(value =>
        value.sessionId == sessionId &&
          value.seq >= expectedSeq &&
          (value.state == OutgoingState.Queued || value.state == OutgoingState.InFlight || value.state == OutgoingState.Sent)
      )
      .toVector
      .sortBy(value => (value.seq, value.id))
      .take(AppLimits.MaxInFlight)
    val reset           = candidates.foldLeft(state) { (current, value) =>
      current.copy(
        outgoing = current.outgoing.updated(value.id, value.copy(state = OutgoingState.Queued)),
        timers = current.timers - TimerId(TimerKind.Delivery, value.id) - TimerId(TimerKind.Retry, value.id)
      )
    }
    val cancels         = candidates.flatMap(value =>
      Vector(
        AppEffect.CancelTimer(TimerId(TimerKind.Delivery, value.id)),
        AppEffect.CancelTimer(TimerId(TimerKind.Retry, value.id))
      )
    )
    val (pumped, sends) = pump(reset, nowMs)
    (pumped, cancels ++ sends)

  private def decodeInboundPayload(
    state: AppState,
    session: AppSession,
    frame: WireFrame,
    result: ReceiveResult
  ): Either[CoreError, DataPayload] =
    if !session.bindingEstablished then Left(CoreError.InvalidBinding)
    else
      DataPayload.decode(result.plaintext).flatMap { payload =>
        validateRelationship(state, session).flatMap { case (identity, contact) =>
          if frame.header.seq == 1L then
            payload.binding match
              case None          => Left(CoreError.InvalidBinding)
              case Some(binding) => validateBinding(identity, contact, binding).map(_ => payload)
          else if payload.binding.isDefined then Left(CoreError.InvalidBinding)
          else Right(payload)
        }
      }

  private def validateRelationship(state: AppState, session: AppSession): Either[CoreError, (LocalIdentity, AppContact)] =
    for
      identity <- state.identity.toRight(CoreError.InvalidBinding)
      contact  <- state.contacts.get(session.state.peerUserPub).toRight(CoreError.InvalidBinding)
      _        <- if relationshipUsable(contact) then Right(()) else Left(CoreError.InvalidBinding)
    yield (identity, contact)

  private def relationshipUsable(contact: AppContact): Boolean =
    contact.safetyVerified &&
      contact.confirmation != ContactConfirmation.AccountMismatch &&
      contact.channelAccount.nonEmpty &&
      contact.peerChannelAccount.exists(_.nonEmpty)

  private def validateBinding(identity: LocalIdentity, contact: AppContact, binding: DataBinding): Either[CoreError, Unit] =
    for
      peer   <- contact.peerChannelAccount.toRight(CoreError.InvalidBinding)
      safety <- SafetyNumber.derive(identity.user.publicKey, contact.userPub)
      _      <- if binding.senderAccount == peer && binding.peerAccount == contact.channelAccount &&
                  binding.safetyDigits == safety.digits
                then Right(())
                else Left(CoreError.InvalidBinding)
    yield ()

  private def receiveSuccess(
    state: AppState,
    messageId: Long,
    sessionId: SessionId,
    session: AppSession,
    conversation: Conversation,
    frame: WireFrame,
    result: ReceiveResult,
    responseNonce: Nonce,
    nowMs: Long
  ): (AppState, Vector[AppEffect]) =
    val nextSession = session.copy(state = result.state)
    val firstData   = frame.header.kind == MessageKind.Data && session.retireOldOnFirstData
    val active      = if firstData then nextSession.copy(retireOldOnFirstData = false) else nextSession
    frame.header.kind match
      case MessageKind.Data                                       =>
        decodeInboundPayload(state, session, frame, result) match
          case Left(_)        => (state, Vector.empty)
          case Right(payload) =>
            val message                        =
              BufferedMessage(
                messageId,
                session.state.peerUserPub,
                frame.header.devicePub,
                frame.header.seq,
                payload.body,
                frame,
                payload.order,
                payload.quote,
                payload.file,
                payload.group
              )
            val inbound                        = conversation.accept(message)
            val groupBlocked                   =
              payload.group.exists(group =>
                group.kind == GroupKind.Chat &&
                  (state.groupBlocks.getOrElse(group.groupId, Set.empty).contains(session.state.peerUserPub) ||
                    state.globalGroupBlocks.contains(session.state.peerUserPub))
              )
            val effectiveActive                =
              if firstData && inbound.disposition == InboundDisposition.Overflow then nextSession else active
            val (finalSession, controlEffects) =
              controlResponse(state, sessionId, effectiveActive, inbound.conversation, inbound.gap, responseNonce)
            val withOrder                      = payload.order.fold(state) { stamp =>
              state.copy(
                order = state.order.updated(
                  conversation.id,
                  state.order.getOrElse(conversation.id, OrderClock()).observe(stamp, frame.header.devicePub, frame.header.seq)
                )
              )
            }
            val withSession                    = withOrder.copy(
              sessions = withOrder.sessions.updated(sessionId, finalSession),
              conversations = withOrder.conversations.updated(inbound.conversation.id, inbound.conversation),
              lateArrival = lateArrival(inbound, messageId, conversation.id, nowMs).orElse(withOrder.lateArrival)
            )
            val retired                        =
              if firstData && inbound.disposition != InboundDisposition.Overflow then retirementCandidates(state, finalSession)
              else Vector.empty
            val retiredBase                    = retired.foldLeft(withSession)((current, id) => current.copy(sessions = current.sessions - id))
            val (next, ancestorEffects)        = failAncestorMessages(retiredBase, retired)
            val inboundEffects                 =
              inbound.disposition match
                case InboundDisposition.Applied   =>
                  // A blocked group message is acknowledged and advances the ratchet, but is never stored or shown. The ratchet advance must
                  // still be persisted, or later frames from the same author cannot be decrypted after a restart.
                  if groupBlocked then Vector(AppEffect.PersistSession(finalSession))
                  else if retired.nonEmpty then Vector(AppEffect.PersistInboundAndRetire(message, finalSession, retired))
                  else Vector(AppEffect.PersistInbound(message, finalSession))
                case InboundDisposition.Buffered  =>
                  if groupBlocked then Vector(AppEffect.PersistSession(finalSession))
                  else if retired.nonEmpty then
                    Vector(
                      AppEffect.PersistInboundAndRetire(message, finalSession, retired),
                      AppEffect.Notify(Notification.Waiting)
                    )
                  else Vector(AppEffect.PersistInbound(message, finalSession), AppEffect.Notify(Notification.Waiting))
                case InboundDisposition.Duplicate =>
                  if firstData && retired.nonEmpty then
                    Vector(
                      AppEffect.PersistHandshake(
                        None,
                        None,
                        Vector(finalSession),
                        None,
                        None,
                        retired.map(id => id -> SessionRetirement.ResponderFirstData),
                        Vector.empty
                      )
                    )
                  else Vector.empty
                case InboundDisposition.Overflow  => Vector(AppEffect.Notify(Notification.InboundOverflow))
            val sessionEffect                  =
              inbound.disposition match
                case InboundDisposition.Duplicate | InboundDisposition.Overflow =>
                  if finalSession != session then Vector(AppEffect.PersistSession(finalSession)) else Vector.empty
                case _                                                          => Vector.empty
            (next, inboundEffects ++ ancestorEffects ++ sessionEffect ++ controlEffects)
      case MessageKind.DataAck                                    =>
        val withSession     = state.copy(sessions = state.sessions.updated(sessionId, active))
        val (next, effects) = acknowledge(withSession, sessionId, frame.header.seq, nowMs)
        val persist         = if active != session then Vector(AppEffect.PersistSession(active)) else Vector.empty
        (next, persist ++ effects)
      case MessageKind.Gap                                        =>
        val withSession     = state.copy(sessions = state.sessions.updated(sessionId, active))
        val (next, effects) = requestResend(withSession, sessionId, frame.header.seq, nowMs)
        val persist         = if active != session then Vector(AppEffect.PersistSession(active)) else Vector.empty
        (next, persist ++ effects)
      case MessageKind.RekeyConfirm | MessageKind.RekeyConfirmAck =>
        (
          state.copy(sessions = state.sessions.updated(sessionId, active)),
          if active != session then Vector(AppEffect.PersistSession(active)) else Vector.empty
        )

  private def controlResponse(
    state: AppState,
    sessionId: SessionId,
    session: AppSession,
    conversation: Conversation,
    gap: Option[Long],
    nonce: Nonce
  ): (AppSession, Vector[AppEffect]) =
    state.identity match
      case None           => (session, Vector.empty)
      case Some(identity) =>
        val highest = conversation.nextSeq.getOrElse(session.state.peerUserPub, 1L) - 1L
        gap match
          case Some(expected)       =>
            Ratchet
              .encryptGap(session.state, identity.device.publicKey, identity.device.privateKey, expected, nonce)
              .toOption
              .fold((session, Vector.empty[AppEffect])) { case (next, frame) =>
                (session.copy(state = next), Vector(AppEffect.SendGap(sessionId, session.state.peerDevicePub, frame)))
              }
          case None if highest > 0L =>
            Ratchet
              .encryptDataAck(session.state, identity.device.publicKey, identity.device.privateKey, highest, nonce)
              .toOption
              .fold((session, Vector.empty[AppEffect])) { case (next, frame) =>
                (session.copy(state = next), Vector(AppEffect.SendAck(sessionId, session.state.peerDevicePub, frame)))
              }
          case None                 => (session, Vector.empty)

  private def receiveFailure(
    state: AppState,
    sessionId: SessionId,
    session: AppSession,
    error: ReceiveError
  ): (AppState, Vector[AppEffect]) =
    val nextSession = session.copy(state = error.state)
    val persisted   = if nextSession == session then Vector.empty else Vector(AppEffect.PersistSession(nextSession))
    val rebuild     =
      error.error match
        case CoreError.RekeyRequired => Vector(AppEffect.StartRekey(sessionId))
        case CoreError.GapTooLarge   => Vector(AppEffect.Notify(Notification.ChannelRebuild), AppEffect.StartRekey(sessionId))
        case _                       => Vector.empty
    (state.copy(sessions = state.sessions.updated(sessionId, nextSession)), persisted ++ rebuild)

  /** Messages that were buffered and only now applied are late arrivals; the notice is keyed by the original message id so the same message
    * does not produce a second notice.
    */
  private def lateArrival(
    inbound: InboundResult,
    messageId: Long,
    conversationId: ByteVector,
    nowMs: Long
  ): Option[LateArrival] =
    if inbound.disposition == InboundDisposition.Applied then
      inbound.applied.filter(_.id != messageId).lastOption.map(value => LateArrival(value.id, conversationId, nowMs))
    else None

  private def idleTimers(state: AppState): Vector[AppEffect] =
    state.idleDeadline match
      case Some(deadline) if state.lock.isUnlocked => Vector(AppEffect.StartTimer(TimerId.Idle, deadline))
      case _                                       => Vector.empty

  private def startedTimers(effects: Vector[AppEffect]): Map[TimerId, Long] =
    effects.collect { case AppEffect.StartTimer(timer, deadline, _) => timer -> deadline }.toMap

  private def replyTimers(state: AppState, nowMs: Long): Vector[AppEffect] =
    state.invitations.values
      .filter(invitation => invitation.lifecycle == InvitationLifecycle.PendingReply && invitation.replyText.nonEmpty)
      .toVector
      .sortBy(_.id.toHex)
      .map(invitation => AppEffect.StartTimer(TimerId.Reply(invitation.id), saturatingAdd(nowMs, AppLimits.ReplyRetryMs)))

  private def rekeyTimers(state: AppState): Vector[AppEffect] =
    state.sessions.values.toVector
      .flatMap(session =>
        session.state.rekey
          .filter(rekey =>
            val waitingForOnlineRecovery =
              rekey.role == RekeyRole.Initiator &&
                rekey.phase == RekeyPhase.Accepted &&
                rekey.newSessionId.exists(id => state.sessions.get(id).exists(_.state.phase == SessionPhase.Pending))
            rekeyTimerAllowed(state, rekey) &&
            !state.timers.keys.exists(_.rekeySessionId.contains(session.state.sessionId)) &&
            !(waitingForOnlineRecovery && state.connection == ConnectionState.Online)
          )
          .map(rekey =>
            val stage =
              if rekey.role == RekeyRole.Initiator &&
                rekey.phase == RekeyPhase.Accepted &&
                rekey.newSessionId.exists(id => state.sessions.get(id).exists(_.state.phase == SessionPhase.Pending))
              then RekeyTimerStage.Confirm
              else
                rekey.role match
                  case RekeyRole.Initiator => RekeyTimerStage.Initiator
                  case RekeyRole.Responder => RekeyTimerStage.Responder
            AppEffect.StartTimer(TimerId.Rekey(session.state.sessionId, stage), deadlineOf(rekey))
          )
      )

  private def rekeyTimerAllowed(state: AppState, rekey: RekeyState): Boolean =
    rekey.newSessionId match
      case None     => true
      case Some(id) => state.sessions.get(id).exists(_.state.phase == SessionPhase.Pending)

  private def retryReply(state: AppState, invitationId: ByteVector, timer: TimerId): (AppState, Vector[AppEffect]) =
    state.invitations.get(invitationId) match
      case Some(invitation) if invitation.lifecycle == InvitationLifecycle.PendingReply =>
        invitation.replyText match
          case Some(text) => (state, Vector(AppEffect.SendReply(invitationId, invitation.invitation.fields.devicePub, text)))
          case None       => (state.copy(timers = state.timers - timer), Vector.empty)
      case _                                                                            =>
        (state.copy(timers = state.timers - timer), Vector.empty)

  private def abortRekey(
    state: AppState,
    sessionId: SessionId,
    stage: RekeyTimerStage,
    timer: TimerId,
    nowMs: Long
  ): (AppState, Vector[AppEffect]) =
    if !state.timers.contains(timer) then (state, Vector.empty)
    else
      state.sessions.get(sessionId) match
        case None        => (state.copy(timers = state.timers - timer), Vector.empty)
        case Some(value) =>
          value.state.rekey match
            case Some(rekey)
                if timerStage(rekey.role) == stage ||
                  (stage == RekeyTimerStage.Confirm && rekey.role == RekeyRole.Initiator) =>
              if !rekeyTimerAllowed(state, rekey) then (state.copy(timers = state.timers - timer), Vector.empty)
              else
                Rekey.abort(value.state, nowMs).toOption match
                  case None          => (state.copy(timers = state.timers - timer), Vector(AppEffect.Notify(Notification.RekeyFailed)))
                  case Some(aborted) =>
                    val active          = value.copy(state = aborted)
                    val pendingSessions = rekey.newSessionId.toVector
                    val next            = state.copy(
                      sessions = pendingSessions.foldLeft(state.sessions.updated(sessionId, active))((map, id) => map - id),
                      timers = state.timers - timer,
                      rekeyRetryMissed = state.rekeyRetryMissed - sessionId
                    )
                    val rebinds         = next.sessions.values.toVector
                      .filter(session =>
                        session.state.sessionId != sessionId &&
                          session.state.rekey.flatMap(_.newSessionId).contains(sessionId) &&
                          hasRebindableOutgoing(next, session.state.sessionId)
                      )
                      .map(session => AppEffect.RebindPending(session.state.sessionId, sessionId))
                    (
                      next,
                      Vector(
                        AppEffect.PersistHandshake(None, None, Vector(active), None, None, Vector.empty, pendingSessions),
                        AppEffect.CancelTimer(timer),
                        AppEffect.Notify(Notification.RekeyFailed)
                      ) ++ rebinds ++ Vector(AppEffect.Pump(nowMs))
                    )
            case _ => (state.copy(timers = state.timers - timer), Vector.empty)

  private def timerFired(
    state: AppState,
    timer: TimerId,
    generation: Long,
    nowMs: Long
  ): (AppState, Vector[AppEffect]) =
    val (next, effects) =
      timer match
        case TimerId.Idle                              => stepRaw(state, AppEvent.IdleTimeout(nowMs))
        case TimerId.Reply(invitationId)               =>
          if state.lock.isUnlocked then retryReply(state, invitationId, timer)
          else (state.copy(timers = state.timers - timer), Vector.empty)
        case TimerId.Rekey(_, RekeyTimerStage.Confirm) =>
          (state.copy(timers = state.timers - timer), Vector.empty)
        case TimerId.Rekey(sessionId, stage)           =>
          if state.lock.isUnlocked then abortRekey(state, sessionId, stage, timer, nowMs)
          else (state.copy(timers = state.timers - timer), Vector.empty)
        case TimerId.Message(_, _)                     =>
          matchOutgoing(state, timer.messageId, generation, Set(OutgoingState.InFlight, OutgoingState.Queued, OutgoingState.Sent)) match
            case None        => (state.copy(timers = state.timers - timer), Vector.empty)
            case Some(value) =>
              val withoutTimer    = state.copy(timers = state.timers - timer)
              val (next, effects) = sendNow(withoutTimer, value, nowMs)
              val (pumped, more)  = pump(next, nowMs)
              (pumped, effects ++ more)
    (next.copy(timerInstallations = next.timerInstallations - timer), effects)

  private def timerStage(role: RekeyRole): RekeyTimerStage =
    role match
      case RekeyRole.Initiator => RekeyTimerStage.Initiator
      case RekeyRole.Responder => RekeyTimerStage.Responder

  private def rekeyTimersForNew(state: AppState, newSessionId: SessionId): Vector[TimerId] =
    state.sessions.values
      .find(session => session.state.rekey.exists(_.newSessionId.contains(newSessionId)))
      .toVector
      .flatMap(session =>
        Vector(
          TimerId.Rekey(session.state.sessionId, RekeyTimerStage.Initiator),
          TimerId.Rekey(session.state.sessionId, RekeyTimerStage.Confirm)
        )
      )

  private def rekeyTimerForNew(state: AppState, newSessionId: SessionId, stage: RekeyTimerStage): Option[TimerId] =
    state.sessions.values
      .find(session => session.state.rekey.exists(_.newSessionId.contains(newSessionId)))
      .map(session => TimerId.Rekey(session.state.sessionId, stage))

  private def deadlineOf(rekey: RekeyState): Long =
    if rekey.deadlineMs > 0L then rekey.deadlineMs else 0L

  private def retryDeadline(rekey: RekeyState, nowMs: Long): Long =
    math.min(saturatingAdd(nowMs, AppLimits.RekeyRetryMs), deadlineOf(rekey))

  private def armTimerEffects(
    state: AppState,
    effects: Vector[AppEffect]
  ): (AppState, Vector[AppEffect]) =
    effects.foldLeft((state, Vector.empty[AppEffect])) {
      case ((current, out), effect @ AppEffect.StartTimer(timer, deadline, installation)) =>
        if installation != 0L then (current, out :+ effect)
        else
          val nextInstallation =
            if current.nextTimerInstallation == Long.MaxValue then 1L else current.nextTimerInstallation + 1L
          (
            current.copy(
              timers = current.timers.updated(timer, deadline),
              timerInstallations = current.timerInstallations.updated(timer, current.nextTimerInstallation),
              nextTimerInstallation = nextInstallation
            ),
            out :+ AppEffect.StartTimer(timer, deadline, current.nextTimerInstallation)
          )
      case ((current, out), AppEffect.CancelTimer(timer))                                 =>
        (
          current.copy(
            timers = current.timers - timer,
            timerInstallations = current.timerInstallations - timer
          ),
          out :+ AppEffect.CancelTimer(timer)
        )
      case ((current, out), effect)                                                       => (current, out :+ effect)
    }

  private def saturatingAdd(left: Long, right: Long): Long =
    if right > 0L && left > Long.MaxValue - right then Long.MaxValue else left + right
