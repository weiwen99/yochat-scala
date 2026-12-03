package yochat.store

import java.nio.file.{Files, Path, StandardCopyOption}
import java.time.Clock

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.syntax.all.*
import com.zaxxer.hikari.HikariConfig
import org.sqlite.{SQLiteConfig, SQLiteDataSource}
import org.typelevel.doobie.free.connection as FC
import org.typelevel.doobie.hikari.HikariTransactor
import org.typelevel.doobie.implicits.*
import org.typelevel.doobie.ConnectionIO
import scodec.bits.ByteVector

import yochat.core.{Ed25519Public, RatchetState, SessionId}
import yochat.core.s2.{JoinManifest, ManifestKey}

enum RebindOutcome:
  case Migrated, Skipped

/** The production store boundary. Every public operation returns a stable error code, never a JDBC message. */
final class Store private[store] (
  private[store] val runtime: StoreRuntime,
  private[store] val master: MasterKey,
  val isNew: Boolean,
  val identity: IdentityKeys,
  private val blockedPeers: Ref[IO, Set[Ed25519Public]]
):

  /** The in-memory blocklist is a read-through cache of `blocked_peers`; every write goes through this store, so the cache cannot drift from
    * the row in the same process.
    */
  def isBlocked(userPub: Ed25519Public): IO[Boolean] =
    blockedPeers.get.map(_.contains(userPub)) // scalafix:ok DisableSyntax.no-unsafe-get

  def blockPeer(userPub: Ed25519Public, expectedLockGeneration: Long): IO[Either[StorageError, Boolean]] =
    BlockedPeerRepository.block(runtime, userPub, expectedLockGeneration).flatMap {
      case Right(changed) => blockedPeers.update(_ + userPub).as(Right(changed))
      case Left(error)    => IO.pure(Left(error))
    }

  def unblockPeer(userPub: Ed25519Public, expectedLockGeneration: Long): IO[Either[StorageError, Boolean]] =
    BlockedPeerRepository.unblock(runtime, userPub, expectedLockGeneration).flatMap {
      case Right(changed) => blockedPeers.update(_ - userPub).as(Right(changed))
      case Left(error)    => IO.pure(Left(error))
    }

  def listBlockedPeers: IO[Either[StorageError, List[BlockedPeerRecord]]] =
    BlockedPeerRepository.list(runtime)

  def insertSession(state: RatchetState, expectedLockGeneration: Long): IO[Either[StorageError, SessionRecord]] =
    SessionRepository.insert(runtime, state, expectedLockGeneration)

  def loadSession(sessionId: SessionId): IO[Either[StorageError, SessionRecord]] =
    SessionRepository.load(runtime, sessionId)

  def adoptLockGeneration(expectedLockGeneration: Long): IO[Either[StorageError, Unit]] =
    SessionRepository.adoptLockGeneration(runtime, expectedLockGeneration)

  def updateSession(
    state: RatchetState,
    expectedVersion: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, SessionRecord]] =
    SessionRepository.update(runtime, state, expectedVersion, expectedLockGeneration)

  def appendOutbound(
    state: RatchetState,
    expectedVersion: Long,
    expectedLockGeneration: Long,
    conversationId: ByteVector,
    authorPub: Ed25519Public,
    devicePub: Ed25519Public,
    seq: Long,
    body: ByteVector,
    wire: ByteVector,
    messageState: MessageState,
    attempts: Int = 0,
    order: Option[yochat.core.s2.OrderStamp] = None,
    file: Option[FileSendInsert] = None,
    group: Option[GroupMessageInsert] = None
  ): IO[Either[StorageError, AppendResult]] =
    MessageRepository.appendOutbound(
      runtime,
      state,
      expectedVersion,
      expectedLockGeneration,
      conversationId,
      authorPub,
      devicePub,
      seq,
      body,
      wire,
      messageState,
      attempts,
      order,
      file,
      group
    )

  def appendInboundAndRetire(
    state: RatchetState,
    expectedVersion: Long,
    expectedLockGeneration: Long,
    conversationId: ByteVector,
    authorPub: Ed25519Public,
    devicePub: Ed25519Public,
    seq: Long,
    body: ByteVector,
    wire: ByteVector,
    retired: Vector[(SessionId, CutoverRole, CutoverEvidence)],
    order: Option[yochat.core.s2.OrderStamp] = None,
    file: Option[FileSendInsert] = None,
    group: Option[GroupMessageInsert] = None
  ): IO[Either[StorageError, AppendResult]] =
    MessageRepository.appendInboundAndRetire(
      runtime,
      state,
      expectedVersion,
      expectedLockGeneration,
      conversationId,
      authorPub,
      devicePub,
      seq,
      body,
      wire,
      retired,
      order,
      file,
      group
    )

  def appendInbound(
    state: RatchetState,
    expectedVersion: Long,
    expectedLockGeneration: Long,
    conversationId: ByteVector,
    authorPub: Ed25519Public,
    devicePub: Ed25519Public,
    seq: Long,
    body: ByteVector,
    wire: ByteVector,
    order: Option[yochat.core.s2.OrderStamp] = None,
    file: Option[FileSendInsert] = None,
    group: Option[GroupMessageInsert] = None
  ): IO[Either[StorageError, AppendResult]] =
    MessageRepository.appendInbound(
      runtime,
      state,
      expectedVersion,
      expectedLockGeneration,
      conversationId,
      authorPub,
      devicePub,
      seq,
      body,
      wire,
      order,
      file,
      group
    )

  def loadMessage(
    conversationId: ByteVector,
    sessionId: SessionId,
    authorPub: Ed25519Public,
    devicePub: Ed25519Public,
    seq: Long
  ): IO[Either[StorageError, MessageRecord]] =
    MessageRepository.load(runtime, conversationId, sessionId, authorPub, devicePub, seq)

  def loadMessageById(messageId: Long): IO[Either[StorageError, MessageRecord]] =
    MessageRepository.loadById(runtime, messageId)

  def loadMessageByLogicalKey(key: yochat.core.s2.LogicalKey): IO[Either[StorageError, MessageRecord]] =
    MessageRepository.loadByLogicalKey(runtime, key)

  def s2bSeen: IO[Either[StorageError, Boolean]] =
    runtime.run(Sql.meta(Store.S2bSeenKey)).map(_.map(_.exists(_ == 1L)))

  def markS2bSeen: IO[Either[StorageError, Unit]] =
    runtime.run(Sql.writeMeta(Store.S2bSeenKey, 1L))

  def listMessageOrders(
    conversationId: ByteVector
  ): IO[Either[StorageError, List[(yochat.core.s2.LogicalKey, yochat.core.s2.OrderStamp)]]] =
    MessageOrderRepository.list(runtime, conversationId)

  def listAllMessageOrders: IO[Either[StorageError, Map[yochat.core.s2.LogicalKey, yochat.core.s2.OrderStamp]]] =
    MessageOrderRepository.listAll(runtime)

  def upsertMessageOrder(
    key: yochat.core.s2.LogicalKey,
    stamp: yochat.core.s2.OrderStamp,
    createdAt: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Unit]] =
    MessageOrderRepository.upsert(runtime, key, stamp, createdAt, expectedLockGeneration)

  def listMessages(
    conversationId: ByteVector,
    authorPub: Ed25519Public,
    limit: Int
  ): IO[Either[StorageError, List[MessageRecord]]] =
    MessageRepository.list(runtime, conversationId, authorPub, limit)

  def setMessageState(
    messageId: Long,
    expected: MessageState,
    next: MessageState,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Unit]] =
    MessageRepository.setState(runtime, messageId, expected, next, expectedLockGeneration)

  def setMessageStateByKey(
    conversationId: ByteVector,
    sessionId: SessionId,
    authorPub: Ed25519Public,
    devicePub: Ed25519Public,
    seq: Long,
    expected: MessageState,
    next: MessageState,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Unit]] =
    MessageRepository.setStateByKey(
      runtime,
      conversationId,
      sessionId,
      authorPub,
      devicePub,
      seq,
      expected,
      next,
      expectedLockGeneration
    )

  def setAttemptsByKey(
    conversationId: ByteVector,
    sessionId: SessionId,
    authorPub: Ed25519Public,
    devicePub: Ed25519Public,
    seq: Long,
    attempts: Int,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Unit]] =
    MessageRepository.setAttemptsByKey(
      runtime,
      conversationId,
      sessionId,
      authorPub,
      devicePub,
      seq,
      attempts,
      expectedLockGeneration
    )

  def rebindOutbound(
    state: RatchetState,
    expectedVersion: Long,
    expectedLockGeneration: Long,
    oldSessionId: SessionId,
    conversationId: ByteVector,
    authorPub: Ed25519Public,
    devicePub: Ed25519Public,
    oldSeq: Long,
    seq: Long,
    body: ByteVector,
    wire: ByteVector
  ): IO[Either[StorageError, RebindOutcome]] =
    MessageRepository.rebindOutbound(
      runtime,
      state,
      expectedVersion,
      expectedLockGeneration,
      oldSessionId,
      conversationId,
      authorPub,
      devicePub,
      oldSeq,
      seq,
      body,
      wire
    )

  def pendingCount(sessionId: SessionId): IO[Either[StorageError, Long]] =
    MessageRepository.pendingCount(runtime, sessionId)

  def retireSession(
    sessionId: SessionId,
    expectedVersion: Long,
    expectedLockGeneration: Long,
    role: CutoverRole,
    evidence: CutoverEvidence
  ): IO[Either[StorageError, Unit]] =
    SessionRepository.retire(runtime, sessionId, expectedVersion, expectedLockGeneration, role, evidence)

  def insertContact(
    userPub: Ed25519Public,
    data: ContactData,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, ContactRecord]] =
    ContactRepository.insert(runtime, userPub, data, expectedLockGeneration)

  def loadContact(userPub: Ed25519Public): IO[Either[StorageError, ContactRecord]] =
    ContactRepository.load(runtime, userPub)

  def loadContactForSync(userPub: Ed25519Public): IO[Either[StorageError, Option[ContactRecord]]] =
    ContactRepository.loadForSync(runtime, userPub)

  def listContactsForSync: IO[Either[StorageError, List[ContactRecord]]] =
    ContactRepository.listAll(runtime)

  /** Applies one synchronized contact record and its block flag in a single transaction, so A2 never exposes a half-applied relationship.
    */
  def applyContactFromSync(
    userPub: Ed25519Public,
    data: ContactData,
    blocked: Boolean,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Unit]] =
    runtime.now
      .flatMap { now =>
        runtime.run {
          for
            _        <- Sql.checkLock(expectedLockGeneration)
            existing <- ContactRepository.loadOptionProgram(runtime, userPub)
            _        <- data.state match
                          case ContactState.Deleted =>
                            existing match
                              case Some(record) if record.isActive =>
                                ContactRepository.deleteProgram(runtime, userPub, record.version, expectedLockGeneration)
                              case _                               => FC.unit
                          case ContactState.Active  =>
                            ContactRepository.upsertFromSyncProgram(runtime, userPub, data, expectedLockGeneration, now).map(_ => ())
            _        <- if blocked then BlockedPeerRepository.blockProgram(userPub, now) else BlockedPeerRepository.unblockProgram(userPub)
          yield ()
        }
      }
      .flatMap {
        case Right(_)    => blockedPeers.update(set => if blocked then set + userPub else set - userPub).as(Right(()))
        case Left(error) => IO.pure(Left(error))
      }

  def updateContact(
    userPub: Ed25519Public,
    data: ContactData,
    expectedVersion: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, ContactRecord]] =
    ContactRepository.update(runtime, userPub, data, expectedVersion, expectedLockGeneration)

  def setSafetyVerified(
    userPub: Ed25519Public,
    verified: Boolean,
    expectedVersion: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, ContactRecord]] =
    ContactRepository.setSafetyVerified(runtime, userPub, verified, expectedVersion, expectedLockGeneration)

  def deleteContact(
    userPub: Ed25519Public,
    expectedVersion: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Unit]] =
    ContactRepository.delete(runtime, userPub, expectedVersion, expectedLockGeneration)

  /** Ends a relationship. Keeping history leaves sessions, messages and the conversation in place so the app can restore the archived thread;
    * deleting history also removes the peer's sessions, because `conversations` has no peer-device column and a session without a conversation
    * would make the next open fail.
    */
  def deleteRelationship(
    userPub: Ed25519Public,
    expectedVersion: Long,
    deleteHistory: Boolean,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Unit]] =
    RelationshipRepository.delete(runtime, userPub, expectedVersion, deleteHistory, expectedLockGeneration)

  def insertDevice(
    record: DeviceRecord,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, DeviceRecord]] =
    DeviceRepository.insert(runtime, record, expectedLockGeneration)

  def loadDevice(devicePub: Ed25519Public): IO[Either[StorageError, DeviceRecord]] =
    DeviceRepository.load(runtime, devicePub)

  def listDevices: IO[Either[StorageError, List[DeviceRecord]]] =
    DeviceRepository.list(runtime)

  def revokeDevice(
    devicePub: Ed25519Public,
    expectedVersion: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, DeviceRecord]] =
    DeviceRepository.revoke(runtime, devicePub, expectedVersion, expectedLockGeneration)

  def insertDeviceSync(
    record: DeviceSyncRecord,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, DeviceSyncRecord]] =
    DeviceSyncRepository.insert(runtime, record, expectedLockGeneration)

  def loadDeviceSync(peerDevicePub: Ed25519Public): IO[Either[StorageError, DeviceSyncRecord]] =
    DeviceSyncRepository.load(runtime, peerDevicePub)

  def updateDeviceSync(
    record: DeviceSyncRecord,
    expectedVersion: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, DeviceSyncRecord]] =
    DeviceSyncRepository.update(runtime, record, expectedVersion, expectedLockGeneration)

  def deleteDeviceSync(
    peerDevicePub: Ed25519Public,
    expectedVersion: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Unit]] =
    DeviceSyncRepository.delete(runtime, peerDevicePub, expectedVersion, expectedLockGeneration)

  def upsertCompanionMessage(
    record: CompanionMessageRecord,
    order: Option[yochat.core.s2.OrderStamp] = None
  ): IO[Either[StorageError, CompanionMessageRecord]] =
    CompanionMessageRepository.upsert(runtime, record, order)

  def loadCompanionMessage(sourceId: Long): IO[Either[StorageError, CompanionMessageRecord]] =
    CompanionMessageRepository.load(runtime, sourceId)

  def listCompanionMessages(
    conversationId: ByteVector,
    limit: Int
  ): IO[Either[StorageError, List[CompanionMessageRecord]]] =
    CompanionMessageRepository.list(runtime, conversationId, limit)

  def countCompanionMessages(conversationId: ByteVector): IO[Either[StorageError, Long]] =
    CompanionMessageRepository.count(runtime, conversationId)

  def upsertDeliveryReceipt(
    receipt: DeliveryReceipt,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, DeliveryReceipt]] =
    DeliveryReceiptRepository.upsert(runtime, receipt, expectedLockGeneration)

  def markDeliveryAcked(
    logicalKey: yochat.core.s2.LogicalKey,
    recipientDevice: Ed25519Public,
    now: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Boolean]] =
    DeliveryReceiptRepository.markAcked(runtime, logicalKey, recipientDevice, now, expectedLockGeneration)

  def listPendingDeliveryReceipts(limit: Int): IO[Either[StorageError, List[DeliveryReceipt]]] =
    DeliveryReceiptRepository.listPending(runtime, limit)

  def loadDeliveryReceipt(
    logicalKey: yochat.core.s2.LogicalKey,
    recipientDevice: Ed25519Public
  ): IO[Either[StorageError, DeliveryReceipt]] =
    DeliveryReceiptRepository.load(runtime, logicalKey, recipientDevice)

  def insertInvitation(
    id: ByteVector,
    data: InvitationData,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, InvitationRecord]] =
    InvitationRepository.insert(runtime, id, data, expectedLockGeneration)

  def loadInvitation(id: ByteVector): IO[Either[StorageError, InvitationRecord]] =
    InvitationRepository.load(runtime, id)

  def updateInvitation(
    id: ByteVector,
    data: InvitationData,
    expectedVersion: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, InvitationRecord]] =
    InvitationRepository.update(runtime, id, data, expectedVersion, expectedLockGeneration)

  def deleteInvitation(
    id: ByteVector,
    expectedVersion: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Unit]] =
    InvitationRepository.delete(runtime, id, expectedVersion, expectedLockGeneration)

  def createConversation(
    id: ByteVector,
    peerUserPub: Ed25519Public,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, ConversationRecord]] =
    ConversationRepository.create(runtime, id, peerUserPub, expectedLockGeneration)

  def loadConversation(id: ByteVector): IO[Either[StorageError, ConversationRecord]] =
    ConversationRepository.load(runtime, id)

  def advanceLastAppliedSeq(
    id: ByteVector,
    expected: Long,
    next: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, ConversationRecord]] =
    ConversationRepository.advance(runtime, id, expected, next, expectedLockGeneration)

  def lockGeneration: IO[Either[StorageError, Long]] =
    runtime.run(Sql.lockGeneration)

  def bumpLockGeneration(expected: Long): IO[Either[StorageError, Long]] =
    MetaRepository.bumpLockGeneration(runtime, expected)

  def advanceLockGeneration(target: Long): IO[Either[StorageError, Long]] =
    MetaRepository.advanceLockGeneration(runtime, target)

  def persistHandshake(write: HandshakeWrite): IO[Either[StorageError, Unit]] =
    for
      lock   <- lockGeneration
      now    <- runtime.now
      result <- lock match
                  case Left(error)  => IO.pure(Left(error))
                  case Right(value) => runtime.transact(HandshakeRepository.persist(runtime, write, value, now))
    yield result

  def listContacts: IO[Either[StorageError, List[ContactRecord]]] =
    ContactRepository.list(runtime)

  def listInvitations: IO[Either[StorageError, List[InvitationRecord]]] =
    InvitationRepository.list(runtime)

  def listSessions: IO[Either[StorageError, List[SessionRecord]]] =
    SessionRepository.list(runtime)

  /** Best-effort main device for a peer user, taken from an established session. */
  def peerDeviceFor(userPub: Ed25519Public): IO[Either[StorageError, Option[Ed25519Public]]] =
    SessionRepository
      .list(runtime)
      .map(_.map(_.collectFirst {
        case record if record.state.peerUserPub == userPub => record.state.peerDevicePub
      }))

  def listConversations: IO[Either[StorageError, List[ConversationRecord]]] =
    ConversationRepository.list(runtime)

  def listRecentMessages(conversationId: ByteVector, limit: Int): IO[Either[StorageError, List[MessageRecord]]] =
    MessageRepository.listRecent(runtime, conversationId, limit)

  def messageById(messageId: Long): IO[Either[StorageError, Option[MessageRecord]]] =
    MessageRepository.findById(runtime, messageId)

  def listAllMessages(conversationId: ByteVector): IO[Either[StorageError, List[MessageRecord]]] =
    MessageRepository.listAll(runtime, conversationId, 100_000)

  def searchMessages(needle: String, limit: Int): IO[Either[StorageError, SearchOutcome]] =
    MessageRepository.search(runtime, needle, limit)

  def upsertPeerDeviceList(
    list: yochat.core.s2.PeerDeviceList,
    receivedAt: Long
  ): IO[Either[StorageError, yochat.core.s2.PeerDeviceList]] =
    PeerDeviceListRepository.upsert(runtime, list, receivedAt)

  def loadPeerDeviceList(userPub: Ed25519Public): IO[Either[StorageError, yochat.core.s2.PeerDeviceList]] =
    PeerDeviceListRepository.load(runtime, userPub)

  def nextPeerDeviceListVersion: IO[Either[StorageError, Long]] =
    runtime.run {
      Sql.meta(Store.PeerDeviceListVersionKey).flatMap {
        case Some(value) if value == Long.MaxValue => Sql.abort(StorageError.InvalidStateVersion)
        case Some(value)                           =>
          val next = value + 1L
          Sql.writeMeta(Store.PeerDeviceListVersionKey, next).flatMap(_ => FC.pure(next))
        case None                                  =>
          Sql.writeMeta(Store.PeerDeviceListVersionKey, 1L).flatMap(_ => FC.pure(1L))
      }
    }

  def maxMessageId: IO[Either[StorageError, Long]] =
    runtime.run(sql"SELECT COALESCE(MAX(id), 0) FROM messages".query[Long].unique)

  def maxMessageSyncSeq: IO[Either[StorageError, Long]] =
    runtime.run(sql"SELECT COALESCE(MAX(sync_seq), 0) FROM messages".query[Long].unique)

  def joinManifest: IO[Either[StorageError, JoinManifest]] =
    runtime
      .run(
        sql"""SELECT conversation_id, author_pub, device_pub, MAX(seq)
             |FROM messages GROUP BY conversation_id, author_pub, device_pub""".stripMargin
          .query[(Array[Byte], Array[Byte], Array[Byte], Long)]
          .to[List]
      )
      .map {
        case Left(error) => Left(error)
        case Right(rows) =>
          rows
            .foldLeft[Either[StorageError, Map[ManifestKey, Long]]](Right(Map.empty)) {
              case (Left(error), _)                                  => Left(error)
              case (Right(acc), (conversation, author, device, seq)) =>
                (
                  ByteVector.view(conversation),
                  Ed25519Public.from(ByteVector.view(author)),
                  Ed25519Public.from(ByteVector.view(device))
                ) match
                  case (conv, Right(authorPub), Right(devicePub)) if conv.size == 32L =>
                    Right(acc.updated(ManifestKey(conv, authorPub, devicePub), seq))
                  case _                                                              => Left(StorageError.InvalidEnvelope)
            }
            .flatMap(entries => JoinManifest.create(entries).left.map(_ => StorageError.InvalidEnvelope))
      }

  def messageSyncSeqs(after: Long): IO[Either[StorageError, Map[Long, Long]]] =
    runtime
      .run(
        sql"SELECT id, sync_seq FROM messages WHERE sync_seq > $after ORDER BY sync_seq"
          .query[(Long, Long)]
          .to[List]
      )
      .map(_.map(_.toMap))

  def snapshot: IO[Either[StorageError, StoreSnapshot]] =
    runtime.transact(SnapshotRepository.load(runtime))

  def backup(target: Path): IO[Either[StorageError, Unit]] =
    Backup.create(runtime, target)

  private[store] def transact[A](program: ConnectionIO[A]): IO[Either[StorageError, A]] =
    runtime.transact(program)

  /** Verify a passphrase against the open instance without exposing the master. */
  def verifyPassphrase(passphrase: Array[Char]): IO[Either[StorageError, Boolean]] =
    KeyFile.unlock(runtime.paths.keyFile, passphrase).map {
      case Left(error)   => Left(error)
      case Right(master) =>
        val keys = StoreKeys.from(master)
        Right(yochat.core.Crypto.constantTimeEqual(keys.identityKey.bytes, runtime.keys.identityKey.bytes))
    }

  def recoveryFilePresent: IO[Boolean] =
    IO.delay(RecoveryFile.isPresent(runtime.paths.recoveryFile))

  def recoveryAck: IO[Either[StorageError, Boolean]] =
    runtime.run(Sql.meta("recovery-ack")).map(_.map(_.contains(1L)))

  def recoveryRestored: IO[Either[StorageError, Boolean]] =
    runtime.run(Sql.meta("recovery-restored")).map(_.map(_.contains(1L)))

  def markRecoveryAck: IO[Either[StorageError, Unit]] =
    runtime.run(Sql.writeMeta("recovery-ack", 1L))

  def recoveryChallenge: IO[Either[StorageError, Option[Store.RecoveryChallenge]]] =
    runtime
      .run(
        for
          first    <- Sql.meta("recovery-challenge-pos1")
          second   <- Sql.meta("recovery-challenge-pos2")
          third    <- Sql.meta("recovery-challenge-pos3")
          created  <- Sql.meta("recovery-challenge-at")
          attempts <- Sql.meta("recovery-challenge-attempts")
        yield for
          a <- first
          b <- second
          c <- third
          t <- created
        yield Store.RecoveryChallenge(Vector(a.toInt, b.toInt, c.toInt), t, attempts.getOrElse(0L).toInt)
      )
      .map(_.map(_.filter(challenge => challenge.positions.forall(value => value >= 0 && value < RecoveryPhrase.WordCount))))

  def writeRecoveryChallenge(challenge: Store.RecoveryChallenge): IO[Either[StorageError, Unit]] =
    runtime.run(
      for
        _ <- Sql.writeMeta("recovery-challenge-pos1", challenge.positions(0).toLong)
        _ <- Sql.writeMeta("recovery-challenge-pos2", challenge.positions(1).toLong)
        _ <- Sql.writeMeta("recovery-challenge-pos3", challenge.positions(2).toLong)
        _ <- Sql.writeMeta("recovery-challenge-at", challenge.createdAtMs)
        _ <- Sql.writeMeta("recovery-challenge-attempts", challenge.attempts.toLong)
      yield ()
    )

  def clearRecoveryChallenge: IO[Either[StorageError, Unit]] =
    runtime.run(
      FC.delay(()).flatMap { _ =>
        val keys = Vector(
          "recovery-challenge-pos1",
          "recovery-challenge-pos2",
          "recovery-challenge-pos3",
          "recovery-challenge-at",
          "recovery-challenge-attempts"
        )
        keys.foldLeft(FC.pure(())) { (acc, key) =>
          acc.flatMap(_ => sql"DELETE FROM meta WHERE key = $key".update.run.map(_ => ()))
        }
      }
    )

  def createRecoveryFile(phrase: Vector[String]): IO[Either[StorageError, Unit]] =
    identity.userPrivate match
      case None        => IO.pure(Left(StorageError.InvalidArgument("recovery_primary_only")))
      case Some(value) =>
        RecoveryFile.create(
          runtime.paths.recoveryFile,
          phrase,
          master,
          value,
          identity.userPublic,
          runtime.keys.identityKey
        )

  def revealRecoveryPhrase: IO[Either[StorageError, Vector[String]]] =
    RecoveryFile.revealPhrase(runtime.paths.recoveryFile, runtime.keys.identityKey)

  def recoveryFileBytes: IO[Either[StorageError, ByteVector]] =
    RecoveryFile.readBytes(runtime.paths.recoveryFile)

  def deleteMessage(
    conversationId: ByteVector,
    messageId: Long,
    propagate: Boolean,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Option[MessageRepository.DeleteOutcome]]] =
    MessageRepository.deleteMessage(runtime, conversationId, messageId, propagate, expectedLockGeneration)

  def deleteMessageRange(
    conversationId: ByteVector,
    afterMs: Option[Long],
    beforeMs: Option[Long],
    propagate: Boolean,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, MessageRepository.DeleteOutcome]] =
    MessageRepository.deleteRange(runtime, conversationId, afterMs, beforeMs, propagate, expectedLockGeneration)

  def previewMessageDeletion(
    conversationId: ByteVector,
    afterMs: Option[Long],
    beforeMs: Option[Long]
  ): IO[Either[StorageError, MessageRepository.DeletePreview]] =
    MessageRepository.previewDeletion(runtime, conversationId, afterMs, beforeMs)

  def upsertQuote(
    replyMessageId: Long,
    quotedConversationId: ByteVector,
    quotedAuthorPub: ByteVector,
    quotedDevicePub: ByteVector,
    quotedSeq: Long,
    excerpt: String,
    createdAt: Long
  ): IO[Either[StorageError, Unit]] =
    MessageQuoteRepository.upsert(
      runtime,
      replyMessageId,
      quotedConversationId,
      quotedAuthorPub,
      quotedDevicePub,
      quotedSeq,
      excerpt,
      createdAt
    )

  def loadQuotes(replyMessageIds: Vector[Long]): IO[Either[StorageError, Map[Long, MessageQuoteRecord]]] =
    MessageQuoteRepository.loadMany(runtime, replyMessageIds)

  def recordCompanionDeletion(
    conversationId: ByteVector,
    devicePub: ByteVector,
    seq: Long,
    now: Long
  ): IO[Either[StorageError, Unit]] =
    CompanionDeletionRepository.record(runtime, conversationId, devicePub, seq, now)

  def pendingCompanionDeletions: IO[Either[StorageError, List[CompanionDeletionRepository.Pending]]] =
    CompanionDeletionRepository.listPending(runtime)

  def confirmCompanionDeletion(
    conversationId: ByteVector,
    devicePub: ByteVector,
    seq: Long
  ): IO[Either[StorageError, Boolean]] =
    Ed25519Public.from(devicePub) match
      case Left(_)       => IO.pure(Left(StorageError.InvalidArgument("device_pub")))
      case Right(device) =>
        CompanionMessageRepository
          .deleteByKey(runtime, yochat.core.s2.LogicalKey(conversationId, device, seq))
          .flatMap {
            case Left(error) => IO.pure(Left(error))
            case Right(_)    => CompanionDeletionRepository.confirm(runtime, conversationId, devicePub, seq)
          }

  def dismissCompanionDeletion(
    conversationId: ByteVector,
    devicePub: ByteVector,
    seq: Long
  ): IO[Either[StorageError, Boolean]] =
    CompanionDeletionRepository.dismiss(runtime, conversationId, devicePub, seq)

  def confirmAllCompanionDeletions: IO[Either[StorageError, Int]] =
    pendingCompanionDeletions.flatMap {
      case Left(error)   => IO.pure(Left(error))
      case Right(values) =>
        values.foldLeft(IO.pure[Either[StorageError, Int]](Right(0))) { (acc, entry) =>
          acc.flatMap {
            case Left(error)  => IO.pure(Left(error))
            case Right(total) =>
              confirmCompanionDeletion(entry.conversationId, entry.devicePub, entry.seq).map(_.map(value => total + (if value then 1 else 0)))
          }
        }
    }

  def dismissAllCompanionDeletions: IO[Either[StorageError, Int]] =
    CompanionDeletionRepository.dismissAll(runtime)

  def listContactGroups: IO[Either[StorageError, List[ContactGroupRecord]]] =
    ContactGroupRepository.list(runtime)

  def createContactGroup(name: String, now: Long, expectedLockGeneration: Long): IO[Either[StorageError, ContactGroupRecord]] =
    ContactGroupRepository.create(runtime, name, now, expectedLockGeneration)

  def renameContactGroup(
    id: ByteVector,
    name: String,
    now: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, ContactGroupRecord]] =
    ContactGroupRepository.rename(runtime, id, name, now, expectedLockGeneration)

  def deleteContactGroup(id: ByteVector, now: Long, expectedLockGeneration: Long): IO[Either[StorageError, Boolean]] =
    ContactGroupRepository.delete(runtime, id, now, expectedLockGeneration)

  def addContactGroupMember(
    id: ByteVector,
    member: Ed25519Public,
    now: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Boolean]] =
    ContactGroupRepository.addMember(runtime, id, member, now, expectedLockGeneration)

  def removeContactGroupMember(
    id: ByteVector,
    member: Ed25519Public,
    now: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Boolean]] =
    ContactGroupRepository.removeMember(runtime, id, member, now, expectedLockGeneration)

  def mergeContactGroups(
    groups: Vector[(ByteVector, String, Long, Vector[Ed25519Public])],
    now: Long
  ): IO[Either[StorageError, Unit]] =
    ContactGroupRepository.merge(runtime, groups, now)

  // ---- S6 group chat -------------------------------------------------------------------------------------------

  def createGroup(record: GroupRecord): IO[Either[StorageError, Unit]] =
    runtime.run(GroupRepository.createGroup(runtime, record))

  def loadGroup(id: ByteVector): IO[Either[StorageError, GroupRecord]] =
    GroupRepository.loadGroup(runtime, id)

  def listGroups: IO[Either[StorageError, Vector[GroupRecord]]] =
    GroupRepository.listGroups(runtime)

  def syncGroupOps(groupId: ByteVector, ops: Vector[yochat.core.GroupOp], now: Long): IO[Either[StorageError, Option[GroupRecord]]] =
    GroupRepository.syncOps(runtime, groupId, ops, now)

  def groupNextAuthorSeq(groupId: ByteVector, user: Ed25519Public): IO[Either[StorageError, Long]] =
    GroupRepository.nextAuthorSeq(runtime, groupId, user)

  def groupWatermarks(groupId: ByteVector): IO[Either[StorageError, Map[Ed25519Public, Long]]] =
    GroupRepository.readWatermarks(runtime, groupId)

  def putGroupWatermarks(groupId: ByteVector, values: Map[Ed25519Public, Long]): IO[Either[StorageError, Unit]] =
    GroupRepository.watermarks(runtime, groupId, values)

  def groupMaxAuthorSeq(groupId: ByteVector, user: Ed25519Public): IO[Either[StorageError, Long]] =
    GroupRepository.maxAuthorSeq(runtime, groupId, user)

  def putGroupJoinBaselines(groupId: ByteVector, values: Map[Ed25519Public, Long]): IO[Either[StorageError, Unit]] =
    runtime.run(GroupRepository.writeJoinBaselines(groupId, values))

  def groupJoinBaselines(groupId: ByteVector): IO[Either[StorageError, Map[Ed25519Public, Long]]] =
    GroupRepository.readJoinBaselines(runtime, groupId)

  def listGroupMessages(groupId: ByteVector, limit: Int): IO[Either[StorageError, Vector[GroupMessageRow]]] =
    GroupRepository.listGroupMessages(runtime, groupId, limit)

  def listGroupAuthorSeqs(groupId: ByteVector): IO[Either[StorageError, Map[(Ed25519Public, Ed25519Public), Vector[Long]]]] =
    GroupRepository.listAuthorSeqs(runtime, groupId)

  def deleteGroupHistory(groupId: ByteVector): IO[Either[StorageError, Unit]] =
    GroupRepository.deleteHistory(runtime, groupId)

  def groupBlocks: IO[Either[StorageError, Map[ByteVector, Set[Ed25519Public]]]] =
    GroupRepository.listBlocks(runtime)

  def groupGlobalBlocks: IO[Either[StorageError, Set[Ed25519Public]]] =
    GroupRepository.listGlobalBlocks(runtime)

  def blockGlobalGroupPeer(user: Ed25519Public, now: Long): IO[Either[StorageError, Unit]] =
    GroupRepository.blockGlobal(runtime, user, now)

  def unblockGlobalGroupPeer(user: Ed25519Public): IO[Either[StorageError, Unit]] =
    GroupRepository.unblockGlobal(runtime, user)

  def blockGroupPeer(groupId: ByteVector, user: Ed25519Public, now: Long): IO[Either[StorageError, Unit]] =
    GroupRepository.block(runtime, groupId, user, now)

  def unblockGroupPeer(groupId: ByteVector, user: Ed25519Public): IO[Either[StorageError, Unit]] =
    GroupRepository.unblock(runtime, groupId, user)

  def createGroupInvite(record: GroupInviteRecord): IO[Either[StorageError, Unit]] =
    GroupRepository.createInvite(runtime, record)

  def loadGroupInvite(inviteId: ByteVector): IO[Either[StorageError, GroupInviteRecord]] =
    GroupRepository.loadInvite(runtime, inviteId)

  def listGroupInvites(direction: GroupInviteDirection): IO[Either[StorageError, Vector[GroupInviteRecord]]] =
    GroupRepository.listInvites(runtime, direction)

  def updateGroupInviteState(inviteId: ByteVector, state: GroupInviteState, now: Long): IO[Either[StorageError, Boolean]] =
    GroupRepository.updateInviteState(runtime, inviteId, state, now)

  private[store] def claimGroupInbound(
    insert: GroupMessageInsert,
    messageId: Long,
    now: Long,
    author: Ed25519Public,
    device: Ed25519Public
  ): IO[Either[StorageError, Option[Long]]] =
    runtime.run(GroupRepository.claimInbound(insert, messageId, now, author, device))

  def groupMessageMeta(messageId: Long): IO[Either[StorageError, Option[GroupMessageMeta]]] =
    GroupRepository.loadMessageMeta(runtime, messageId)

  def listAllGroupMessageMeta: IO[Either[StorageError, Map[Long, GroupMessageMeta]]] =
    GroupRepository.listAllMessageMeta(runtime)

  // ---- S5 file transfer ----------------------------------------------------------------------------------------

  def insertCompanionFileSend(insert: FileSendInsert, messageId: Long): IO[Either[StorageError, Unit]] =
    runtime.run(FileRepository.insertStandalone(runtime, insert, messageId).void)

  def loadFileSend(direction: FileDirection, peerDevicePub: Ed25519Public, sendId: ByteVector): IO[Either[StorageError, FileSendRecord]] =
    FileRepository.load(runtime, direction, peerDevicePub, sendId)

  def listFileSendsForConversation(conversationId: ByteVector): IO[Either[StorageError, Vector[FileSendRecord]]] =
    FileRepository.listByConversation(runtime, conversationId)

  def loadFileSendByMessage(messageId: Long): IO[Either[StorageError, Option[FileSendRecord]]] =
    FileRepository.loadByMessage(runtime, messageId)

  def listFileSends(direction: FileDirection, peerDevicePub: Ed25519Public): IO[Either[StorageError, Vector[FileSendRecord]]] =
    FileRepository.listForPeer(runtime, direction, peerDevicePub)

  def updateFileSendStatus(
    direction: FileDirection,
    peerDevicePub: Ed25519Public,
    sendId: ByteVector,
    status: FileSendStatus,
    expiresAt: Long,
    revision: Long,
    now: Long
  ): IO[Either[StorageError, Boolean]] =
    FileRepository.updateSendStatus(runtime, direction, peerDevicePub, sendId, status, expiresAt, revision, now)

  def createFileShare(
    devicePub: Ed25519Public,
    meta: FileShareMeta,
    grants: Vector[FileShareGrant],
    expiresAt: Option[Long],
    now: Long
  ): IO[Either[StorageError, FileShareRecord]] =
    FileRepository.createShare(runtime, devicePub, meta, grants, expiresAt, now)

  def loadFileShare(shareId: ByteVector): IO[Either[StorageError, FileShareRecord]] =
    FileRepository.loadShare(runtime, shareId)

  def listFileShares(devicePub: Ed25519Public): IO[Either[StorageError, Vector[FileShareRecord]]] =
    FileRepository.listShares(runtime, devicePub)

  def updateFileShareStatus(shareId: ByteVector, status: FileShareStatus, now: Long): IO[Either[StorageError, Boolean]] =
    FileRepository.updateShareStatus(runtime, shareId, status, now)

  def replaceFileShareGrants(shareId: ByteVector, grants: Vector[FileShareGrant]): IO[Either[StorageError, Unit]] =
    FileRepository.replaceGrants(runtime, shareId, grants)

  def listFileShareGrants(shareId: ByteVector): IO[Either[StorageError, Vector[FileShareGrant]]] =
    FileRepository.listGrants(runtime, shareId)

  def startTransferRecord(
    downloadId: Option[ByteVector],
    direction: TransferDirection,
    kind: TransferKind,
    contentTag: Option[ByteVector],
    peerUserPub: Ed25519Public,
    peerDevicePub: Ed25519Public,
    startedAt: Long
  ): IO[Either[StorageError, Long]] =
    FileRepository.startTransfer(runtime, downloadId, direction, kind, contentTag, peerUserPub, peerDevicePub, startedAt)

  def finishTransferRecord(
    id: Long,
    endedAt: Long,
    bytes: Long,
    outcome: TransferOutcome,
    errorCode: Option[String]
  ): IO[Either[StorageError, Unit]] =
    FileRepository.finishTransfer(runtime, id, endedAt, bytes, outcome, errorCode)

  def listTransferRecords(
    contentTag: Option[ByteVector],
    peerUserPub: Option[Ed25519Public],
    from: Option[Long],
    to: Option[Long],
    limit: Int
  ): IO[Either[StorageError, Vector[TransferRecord]]] =
    FileRepository.listTransfers(runtime, contentTag, peerUserPub, from, to, limit)

  def transferSummary(
    contentTag: Option[ByteVector],
    peerUserPub: Option[Ed25519Public],
    from: Option[Long],
    to: Option[Long]
  ): IO[Either[StorageError, TransferSummary]] =
    FileRepository.summary(runtime, contentTag, peerUserPub, from, to)

  def deleteTransferRecords(from: Option[Long], to: Option[Long]): IO[Either[StorageError, Long]] =
    FileRepository.deleteTransfers(runtime, from, to)

  def upsertTransferProgress(
    downloadId: ByteVector,
    contentTag: ByteVector,
    bitmap: ByteVector,
    tempPath: String,
    now: Long
  ): IO[Either[StorageError, Unit]] =
    FileRepository.upsertProgress(runtime, downloadId, contentTag, bitmap, tempPath, now)

  def loadTransferProgress(downloadId: ByteVector): IO[Either[StorageError, TransferProgressRecord]] =
    FileRepository.loadProgress(runtime, downloadId)

  def deleteTransferProgress(downloadId: ByteVector): IO[Either[StorageError, Unit]] =
    FileRepository.deleteProgress(runtime, downloadId)

  def listStaleTransferProgress(before: Long): IO[Either[StorageError, Vector[TransferProgressRecord]]] =
    FileRepository.listStaleProgress(runtime, before)

  def upsertMirrorContent(
    mirrorDevicePub: Ed25519Public,
    sourceDevicePub: Ed25519Public,
    meta: MirrorContentMeta,
    status: MirrorContentStatus,
    now: Long
  ): IO[Either[StorageError, MirrorContentRecord]] =
    FileRepository.upsertMirrorContent(runtime, mirrorDevicePub, sourceDevicePub, meta, status, now)

  def loadMirrorContent(contentTag: ByteVector, mirrorDevicePub: Ed25519Public): IO[Either[StorageError, Vector[MirrorContentRecord]]] =
    FileRepository.loadMirrorContent(runtime, contentTag, mirrorDevicePub)

  def listMirrorContents(mirrorDevicePub: Ed25519Public): IO[Either[StorageError, Vector[MirrorContentRecord]]] =
    FileRepository.listMirrorContents(runtime, mirrorDevicePub)

  def updateMirrorContentStatus(
    contentTag: ByteVector,
    mirrorDevicePub: Ed25519Public,
    status: MirrorContentStatus,
    now: Long
  ): IO[Either[StorageError, Unit]] =
    FileRepository.updateMirrorContentStatus(runtime, contentTag, mirrorDevicePub, status, now)

  def upsertMirrorRegistration(registration: MirrorRegistrationRecord): IO[Either[StorageError, Unit]] =
    FileRepository.upsertMirrorRegistration(runtime, registration)

  def listMirrorRegistrations(
    sourceDevicePub: Ed25519Public,
    contentTag: ByteVector
  ): IO[Either[StorageError, Vector[MirrorRegistrationRecord]]] =
    FileRepository.listMirrorRegistrations(runtime, sourceDevicePub, contentTag)

  def upsertMirrorConsent(consent: MirrorConsentRecord): IO[Either[StorageError, Unit]] =
    FileRepository.upsertMirrorConsent(runtime, consent)

  def loadMirrorConsent(
    contentTag: ByteVector,
    mirrorDevicePub: Ed25519Public,
    requesterUserPub: Ed25519Public,
    requesterDevicePub: Ed25519Public
  ): IO[Either[StorageError, Option[MirrorConsentRecord]]] =
    FileRepository.loadMirrorConsent(runtime, contentTag, mirrorDevicePub, requesterUserPub, requesterDevicePub)

  def contentTag(contentId: ByteVector): ByteVector =
    StoreCrypto.fileContentTag(runtime.keys.fileIndexKey, contentId)

object Store:
  private[store] val PeerDeviceListVersionKey: String = "peer-device-list-version"
  private[store] val S2bSeenKey: String               = "s2b-peer-seen"

  import ArtifactState.*

  final private case class Prepared(
    paths: StorePaths,
    keys: StoreKeys,
    master: MasterKey,
    identity: IdentityKeys,
    isNew: Boolean,
    clock: Clock
  )

  /** Open an instance. A partial-instance or unlock failure is returned without opening the database. */
  def open(config: StoreConfig): Resource[IO, Either[StorageError, Store]] =
    Resource.eval(prepare(config)).flatMap {
      case Left(error)     => Resource.pure(Left(error))
      case Right(prepared) =>
        HikariTransactor.fromHikariConfig[IO](hikari(prepared.paths.database)).flatMap { transactor =>
          Resource.eval(create(prepared, transactor))
        }
    }

  /** Open a companion database created for an already-known user public key. It never creates or loads a user private key. */
  def openCompanion(config: StoreConfig, userPublic: Ed25519Public): Resource[IO, Either[StorageError, Store]] =
    Resource.eval(prepareCompanion(config, userPublic)).flatMap {
      case Left(error)     => Resource.pure(Left(error))
      case Right(prepared) =>
        HikariTransactor.fromHikariConfig[IO](hikari(prepared.paths.database)).flatMap { transactor =>
          Resource.eval(create(prepared, transactor))
        }
    }

  private def prepare(config: StoreConfig): IO[Either[StorageError, Prepared]] =
    IO.blocking(artifactState(config.paths)).flatMap {
      case AllAbsent           =>
        config.keySource match
          case KeySource.KeyFile(passphrase) =>
            for
              _        <- SecureFiles.ensureDirectory(config.paths.directory)
              master   <- KeyFile.create(config.paths.keyFile, passphrase)
              prepared <- master match
                            case Left(error) => IO.pure(Left(error))
                            case Right(key)  => createInstance(config, key)
            yield prepared
          case KeySource.New(provider)       =>
            for
              _        <- SecureFiles.ensureDirectory(config.paths.directory)
              loaded   <- provider.load.attempt
              prepared <- loaded match
                            case Left(_)    => IO.pure(Left(StorageError.UnlockFailed))
                            case Right(key) => createInstance(config, key)
            yield prepared
          case KeySource.Existing(_)         => IO.pure(Left(StorageError.InstancePartiallyPresent))
          case KeySource.RecoveryPhrase(_)   => IO.pure(Left(StorageError.UnlockFailed))
      case CompleteFiles       =>
        config.keySource match
          case KeySource.KeyFile(passphrase)    => unlockInstance(config, passphrase)
          case KeySource.RecoveryPhrase(phrase) => unlockInstanceWithPhrase(config, phrase)
          case KeySource.Existing(provider)     => loadExisting(config, provider)
          case KeySource.New(_)                 => IO.pure(Left(StorageError.InstancePartiallyPresent))
      case DatabaseAndIdentity =>
        config.keySource match
          case KeySource.Existing(provider)     => loadExisting(config, provider)
          case KeySource.RecoveryPhrase(phrase) => unlockInstanceWithPhrase(config, phrase)
          case KeySource.KeyFile(_)             => IO.pure(Left(StorageError.InstancePartiallyPresent))
          case KeySource.New(_)                 => IO.pure(Left(StorageError.InstancePartiallyPresent))
      case IdentityAndKey      =>
        config.keySource match
          case KeySource.KeyFile(passphrase)    => unlockInstance(config, passphrase)
          case KeySource.Existing(provider)     => loadExisting(config, provider)
          case KeySource.RecoveryPhrase(phrase) => unlockInstanceWithPhrase(config, phrase)
          case KeySource.New(_)                 => IO.pure(Left(StorageError.InstancePartiallyPresent))
      case PartialArtifacts    => IO.pure(Left(StorageError.InstancePartiallyPresent))
    }

  private def prepareCompanion(config: StoreConfig, userPublic: Ed25519Public): IO[Either[StorageError, Prepared]] =
    IO.blocking(artifactState(config.paths)).flatMap {
      case AllAbsent           =>
        config.keySource match
          case KeySource.KeyFile(passphrase) =>
            for
              _        <- SecureFiles.ensureDirectory(config.paths.directory)
              master   <- KeyFile.create(config.paths.keyFile, passphrase)
              prepared <- master match
                            case Left(error) => IO.pure(Left(error))
                            case Right(key)  => createCompanionInstance(config, key, userPublic)
            yield prepared
          case KeySource.New(provider)       =>
            for
              _        <- SecureFiles.ensureDirectory(config.paths.directory)
              loaded   <- provider.load.attempt
              prepared <- loaded match
                            case Left(_)    => IO.pure(Left(StorageError.UnlockFailed))
                            case Right(key) => createCompanionInstance(config, key, userPublic)
            yield prepared
          case KeySource.Existing(_)         => IO.pure(Left(StorageError.InstancePartiallyPresent))
          case KeySource.RecoveryPhrase(_)   => IO.pure(Left(StorageError.UnlockFailed))
      case CompleteFiles       =>
        config.keySource match
          case KeySource.KeyFile(passphrase) => unlockCompanion(config, passphrase, userPublic)
          case KeySource.Existing(provider)  => loadCompanion(config, provider, userPublic)
          case KeySource.RecoveryPhrase(_)   => IO.pure(Left(StorageError.UnlockFailed))
          case KeySource.New(_)              => IO.pure(Left(StorageError.InstancePartiallyPresent))
      case DatabaseAndIdentity =>
        config.keySource match
          case KeySource.Existing(provider) => loadCompanion(config, provider, userPublic)
          case KeySource.KeyFile(_)         => IO.pure(Left(StorageError.InstancePartiallyPresent))
          case KeySource.RecoveryPhrase(_)  => IO.pure(Left(StorageError.UnlockFailed))
          case KeySource.New(_)             => IO.pure(Left(StorageError.InstancePartiallyPresent))
      case IdentityAndKey      =>
        config.keySource match
          case KeySource.KeyFile(passphrase) => unlockCompanion(config, passphrase, userPublic)
          case KeySource.Existing(provider)  => loadCompanion(config, provider, userPublic)
          case KeySource.RecoveryPhrase(_)   => IO.pure(Left(StorageError.UnlockFailed))
          case KeySource.New(_)              => IO.pure(Left(StorageError.InstancePartiallyPresent))
      case PartialArtifacts    => IO.pure(Left(StorageError.InstancePartiallyPresent))
    }

  private def createCompanionInstance(
    config: StoreConfig,
    master: MasterKey,
    userPublic: Ed25519Public
  ): IO[Either[StorageError, Prepared]] =
    val keys = StoreKeys.from(master)
    for
      identity <- IdentityFile.generateCompanion(userPublic)
      created  <- IdentityFile.create(config.paths.identityFile, identity, keys.identityKey)
    yield created.map(_ => Prepared(config.paths, keys, master, identity, isNew = true, config.clock))

  private def unlockCompanion(
    config: StoreConfig,
    passphrase: Array[Char],
    userPublic: Ed25519Public
  ): IO[Either[StorageError, Prepared]] =
    KeyFile.unlock(config.paths.keyFile, passphrase).flatMap {
      case Left(error)   => IO.pure(Left(error))
      case Right(master) => loadCompanionIdentity(config, master, userPublic)
    }

  private def loadCompanion(
    config: StoreConfig,
    provider: MasterKeyProvider,
    userPublic: Ed25519Public
  ): IO[Either[StorageError, Prepared]] =
    provider.load.attempt.flatMap {
      case Left(_)       => IO.pure(Left(StorageError.UnlockFailed))
      case Right(master) => loadCompanionIdentity(config, master, userPublic)
    }

  private def loadCompanionIdentity(
    config: StoreConfig,
    master: MasterKey,
    userPublic: Ed25519Public
  ): IO[Either[StorageError, Prepared]] =
    val keys = StoreKeys.from(master)
    IdentityFile
      .load(config.paths.identityFile, keys.identityKey)
      .map(_.flatMap { identity =>
        if identity.role == IdentityRole.Companion && identity.userPublic == userPublic && !identity.hasUserPrivate then
          Right(Prepared(config.paths, keys, master, identity, isNew = false, config.clock))
        else Left(StorageError.InvalidEnvelope)
      })

  private def createInstance(config: StoreConfig, master: MasterKey): IO[Either[StorageError, Prepared]] =
    val keys = StoreKeys.from(master)
    for
      identity <- IdentityFile.generate
      created  <- IdentityFile.create(config.paths.identityFile, identity, keys.identityKey)
    yield created.map(_ => Prepared(config.paths, keys, master, identity, isNew = true, config.clock))

  private def unlockInstance(config: StoreConfig, passphrase: Array[Char]): IO[Either[StorageError, Prepared]] =
    KeyFile.unlock(config.paths.keyFile, passphrase).flatMap {
      case Left(error)   => IO.pure(Left(error))
      case Right(master) =>
        val keys = StoreKeys.from(master)
        IdentityFile
          .load(config.paths.identityFile, keys.identityKey)
          .map(_.map(identity => Prepared(config.paths, keys, master, identity, isNew = false, config.clock)))
    }

  private def unlockInstanceWithPhrase(config: StoreConfig, phrase: Array[Char]): IO[Either[StorageError, Prepared]] =
    val words = RecoveryPhrase.normalize(new String(phrase)).split(" ").toVector.filter(_.nonEmpty)
    if RecoveryPhrase.decode(RecoveryPhrase.normalize(new String(phrase))).isLeft then IO.pure(Left(StorageError.UnlockFailed))
    else
      RecoveryFile.unlockWithPhrase(config.paths.recoveryFile, words).flatMap {
        case Left(error)   => IO.pure(Left(error))
        case Right(master) =>
          val keys = StoreKeys.from(master)
          IdentityFile.load(config.paths.identityFile, keys.identityKey).map {
            case Right(identity) if identity.hasUserPrivate =>
              Right(Prepared(config.paths, keys, master, identity, isNew = false, config.clock))
            case _                                          => Left(StorageError.UnlockFailed)
          }
      }

  private def loadExisting(config: StoreConfig, provider: MasterKeyProvider): IO[Either[StorageError, Prepared]] =
    provider.load.attempt.flatMap {
      case Left(_)       => IO.pure(Left(StorageError.UnlockFailed))
      case Right(master) =>
        val keys = StoreKeys.from(master)
        IdentityFile
          .load(config.paths.identityFile, keys.identityKey)
          .map(_.map(identity => Prepared(config.paths, keys, master, identity, isNew = false, config.clock)))
    }

  private def create(prepared: Prepared, transactor: org.typelevel.doobie.util.transactor.Transactor[IO]): IO[Either[StorageError, Store]] =
    Semaphore[IO](1).flatMap { semaphore =>
      val runtime = new StoreRuntime(transactor, semaphore, prepared.keys, prepared.clock, prepared.paths)
      for
        initialized <- runtime.run(Schema.initialize)
        blocked     <- initialized match
                         case Left(error) => IO.pure(Left(error))
                         case Right(_)    => runtime.run(BlockedPeerRepository.loadAll)
        cache       <- blocked match
                         case Right(values) => Ref.of[IO, Set[Ed25519Public]](values).map(Right(_))
                         case Left(error)   => IO.pure(Left(error))
      yield cache.map(values => new Store(runtime, prepared.master, prepared.isNew, prepared.identity, values))
    }

  final case class RecoveryChallenge(positions: Vector[Int], createdAtMs: Long, attempts: Int)

  /** Create a fresh instance from a recovery file and phrase. Admission is the absence of database, identity and keystore; the recovery file is
    * an input, not an instance artifact for this check. The new instance gets a new master and a new device key; only the user key is carried
    * over.
    */
  def restore(
    config: StoreConfig,
    phrase: Vector[String],
    newPassphrase: Array[Char],
    blob: Option[ByteVector]
  ): Resource[IO, Either[StorageError, Store]] =
    Resource.eval(prepareRestore(config.paths, phrase, newPassphrase, blob)).flatMap {
      case Left(error)  => Resource.pure(Left(error))
      case Right(true)  => open(config.copy(keySource = KeySource.KeyFile(newPassphrase)))
      case Right(false) => Resource.pure(Left(StorageError.InstancePartiallyPresent))
    }

  private def prepareRestore(
    paths: StorePaths,
    phrase: Vector[String],
    newPassphrase: Array[Char],
    blob: Option[ByteVector]
  ): IO[Either[StorageError, Boolean]] =
    IO.blocking {
      val occupied = Files.exists(paths.database) || IdentityFile.isPresent(paths.identityFile) || KeyFile.isPresent(paths.keyFile)
      if occupied then Left(StorageError.InstancePartiallyPresent) else Right(())
    }.flatMap {
      case Left(error) => IO.pure(Left(error))
      case Right(_)    =>
        val writeBlob = blob match
          case None        => IO.pure(Right(()))
          case Some(value) => RecoveryFile.writeBytes(paths.recoveryFile, value)
        writeBlob.flatMap {
          case Left(error) => IO.pure(Left(error))
          case Right(_)    =>
            RecoveryFile.restoreKeys(paths.recoveryFile, phrase).flatMap {
              case Left(error)                   => IO.pure(Left(error))
              case Right((userPrivate, userPub)) =>
                // Stage every artifact beside its final name, then move into place, so a failure never leaves a half-restored instance
                // that the next unlock would mistake for an existing one.
                val suffix         = s".restore-${java.lang.System.nanoTime()}"
                val stagedId       = paths.identityFile.resolveSibling(paths.identityFile.getFileName.toString + suffix)
                val stagedKey      = paths.keyFile.resolveSibling(paths.keyFile.getFileName.toString + suffix)
                val stagedRecovery = paths.recoveryFile.resolveSibling(paths.recoveryFile.getFileName.toString + suffix)
                val cleanup        = IO.blocking {
                  List(stagedId, stagedKey, stagedRecovery, paths.identityFile, paths.keyFile)
                    .foreach(path => Files.deleteIfExists(path))
                }
                (for
                  _               <- SecureFiles.ensureDirectory(paths.directory)
                  master          <- MasterKey.random
                  identity        <- IdentityFile.generateWithUser(userPrivate, userPub)
                  keys             = StoreKeys.from(master)
                  createdIdentity <- IdentityFile.create(stagedId, identity, keys.identityKey)
                  createdKey      <- createdIdentity match
                                       case Left(error) => IO.pure(Left(error))
                                       case Right(_)    => KeyFile.createWith(stagedKey, newPassphrase, master)
                  createdRecovery <- createdKey match
                                       case Left(error) => IO.pure(Left(error))
                                       case Right(_)    =>
                                         RecoveryFile.create(stagedRecovery, phrase, master, userPrivate, userPub, keys.identityKey)
                  moved           <- createdRecovery match
                                       case Left(error) => IO.pure(Left(error))
                                       case Right(_)    =>
                                         IO.blocking {
                                           Files.move(stagedId, paths.identityFile, StandardCopyOption.REPLACE_EXISTING)
                                           Files.move(stagedKey, paths.keyFile, StandardCopyOption.REPLACE_EXISTING)
                                           Files.move(stagedRecovery, paths.recoveryFile, StandardCopyOption.REPLACE_EXISTING)
                                           true
                                         }.attempt
                                           .map {
                                             case Right(_) => Right(true)
                                             case Left(_)  => Left(StorageError.StorageFailure)
                                           }
                yield moved)
                  .flatMap {
                    case Right(value) => IO.pure(Right(value))
                    case Left(error)  => cleanup.as(Left(error))
                  }
                  .handleErrorWith(_ => cleanup.as(Left(StorageError.StorageFailure)))
            }
        }
    }

  /** Move the four instance artifacts aside. Nothing is erased; the caller must tell the user that old copies remain readable with the old
    * passphrase and that the keychain entry is cleared by the shell.
    */
  def resetInstance(directory: Path, nowMs: Long): IO[Either[StorageError, Path]] =
    IO.blocking {
      val paths   = StorePaths.under(directory)
      val wal     = paths.database.resolveSibling(paths.database.getFileName.toString + "-wal")
      val shm     = paths.database.resolveSibling(paths.database.getFileName.toString + "-shm")
      val files   = Vector(paths.database, wal, shm, paths.identityFile, paths.keyFile, paths.recoveryFile)
      val present = files.filter(Files.exists(_))
      if present.isEmpty then Left(StorageError.NotFound("instance"))
      else
        val target = directory.resolve(s"reset-$nowMs")
        Files.createDirectories(target)
        present.foreach(file => Files.move(file, target.resolve(file.getFileName), StandardCopyOption.REPLACE_EXISTING))
        Right(target)
    }.handleError(_ => Left(StorageError.StorageFailure))

  private def hikari(database: Path): HikariConfig =
    val sqlite     = new SQLiteConfig()
    sqlite.setJournalMode(SQLiteConfig.JournalMode.WAL)
    sqlite.setSynchronous(SQLiteConfig.SynchronousMode.FULL)
    sqlite.setBusyTimeout(5_000)
    sqlite.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE)
    sqlite.setPragma(SQLiteConfig.Pragma.SECURE_DELETE, "ON")
    val dataSource = new SQLiteDataSource(sqlite)
    dataSource.setUrl(s"jdbc:sqlite:${database.toAbsolutePath}")
    val hikari     = new HikariConfig()
    hikari.setDataSource(dataSource)
    hikari.setMaximumPoolSize(1)
    hikari.setMinimumIdle(1)
    hikari.setAutoCommit(true)
    hikari.setConnectionTimeout(5_000L)
    hikari.setPoolName("yochat-store")
    hikari

  private enum ArtifactState:
    case AllAbsent, CompleteFiles, DatabaseAndIdentity, IdentityAndKey, PartialArtifacts

  private def artifactState(paths: StorePaths): ArtifactState =
    val database = SecureFiles.exists(paths.database)
    val identity = IdentityFile.isPresent(paths.identityFile)
    val keyFile  = KeyFile.isPresent(paths.keyFile)
    (database, identity, keyFile) match
      case (false, false, false) => ArtifactState.AllAbsent
      case (true, true, true)    => ArtifactState.CompleteFiles
      case (true, true, false)   => ArtifactState.DatabaseAndIdentity
      case (false, true, true)   => ArtifactState.IdentityAndKey
      case _                     => ArtifactState.PartialArtifacts
