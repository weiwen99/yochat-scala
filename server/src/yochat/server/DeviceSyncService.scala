package yochat.server

import cats.effect.{IO, Ref}
import scodec.bits.ByteVector

import yochat.core.{Ed25519Public, Key32}
import yochat.core.s2.{JoinManifest, LogicalKey, ManifestKey, OrderStamp}
import yochat.core.FileDescriptor
import yochat.store.{ContactRecord, ConversationRecord, MessageRecord, MessageState, Store}
import yochat.transport.{RelayClient, RelayPayload}

/** S2-A primary sender. It sends contacts/conversations plus messages whose `sync_seq` is above the A2 checkpoint. */
final class DeviceSyncService(
  store: Store,
  relay: RelayClient,
  peerDevicePub: Ed25519Public,
  authHash: ByteVector,
  syncRoot: Key32,
  lastAckedSyncSeq: Long,
  joinManifest: JoinManifest,
  state: Ref[IO, (Long, ByteVector)]
):

  private val MaxBatchMessages: Int = 256
  private val MaxBatchBytes: Int    = yochat.transport.RelayPayload.MaxPayload - 4_096

  private def readState: IO[(Long, ByteVector)] =
    state.get // scalafix:ok DisableSyntax.no-unsafe-get

  def buildSnapshot: IO[Either[String, ByteVector]] =
    for
      syncSeqs <- store.messageSyncSeqs(lastAckedSyncSeq)
      snapshot <- store.snapshot
      orders   <- store.listAllMessageOrders
      contacts <- store.listContactsForSync
      blocked  <- store.listBlockedPeers
      groups   <- store.listContactGroups
      result   <- (syncSeqs, snapshot, orders, contacts, blocked, groups) match
                    case (Left(error), _, _, _, _, _)                                                                           => IO.pure(Left(error.code))
                    case (_, Left(error), _, _, _, _)                                                                           => IO.pure(Left(error.code))
                    case (_, _, Left(error), _, _, _)                                                                           => IO.pure(Left(error.code))
                    case (_, _, _, Left(error), _, _)                                                                           => IO.pure(Left(error.code))
                    case (_, _, _, _, Left(error), _)                                                                           => IO.pure(Left(error.code))
                    case (_, _, _, _, _, Left(error))                                                                           => IO.pure(Left(error.code))
                    case (Right(seqs), Right(value), Right(orderMap), Right(contactRows), Right(blockedRows), Right(groupRows)) =>
                      val blockedSet = blockedRows.map(_.userPub).toSet
                      val candidates = value.messages.values.flatten
                        .flatMap(message => seqs.get(message.id).map(seq => message -> seq))
                        .toVector
                        .sortBy { case (message, seq) => (seq, message.id) }
                      val messages   = candidates
                        .filter { case (message, _) =>
                          !joinManifest.covers(ManifestKey(message.conversationId, message.authorPub, message.devicePub), message.seq)
                        }
                        .filterNot { case (message, _) => value.groupMessages.contains(message.id) }
                        .take(MaxBatchMessages)
                      val base       = ujson.Obj(
                        "contacts"      -> ujson.Arr(contactRows.map(contactJson(_, blockedSet))*),
                        "conversations" -> ujson.Arr(value.conversations.map(conversationJson)*),
                        "groups"        -> ujson.Arr(groupRows.map(groupJson)*),
                        "messages"      -> ujson.Arr()
                      )
                      val baseSize   = ujson.write(base).getBytes("UTF-8").length
                      val packed     = messages.foldLeft((Vector.empty[(MessageRecord, Long)], baseSize)) { case ((acc, size), (message, seq)) =>
                        val order   = orderMap.get(LogicalKey(message.conversationId, message.devicePub, message.seq))
                        val encoded = ujson.write(messageJson(message, seq, order)).getBytes("UTF-8").length
                        if size + encoded + 1 <= MaxBatchBytes then (acc :+ (message, seq), size + encoded + 1)
                        else (acc, size)
                      }
                      val selected   = packed._1
                      val first      = selected.headOption.map(_._2).getOrElse(lastAckedSyncSeq)
                      val last       = selected.lastOption.map(_._2).orElse(candidates.lastOption.map(_._2)).getOrElse(lastAckedSyncSeq)
                      if baseSize > MaxBatchBytes || (messages.nonEmpty && selected.isEmpty) then IO.pure(Left("batch-too-large"))
                      else
                        for
                          descriptors          <- selected.foldLeft(IO.pure(Map.empty[Long, FileDescriptor])) { case (acc, (message, _)) =>
                                                    acc.flatMap(values =>
                                                      store.loadFileSendByMessage(message.id).map {
                                                        case Right(Some(record)) =>
                                                          descriptorOf(record) match
                                                            case Some(value) => values.updated(message.id, value)
                                                            case None        => values
                                                        case _                   => values
                                                      }
                                                    )
                                                  }
                          records               = ujson.Obj(
                                                    "contacts"      -> base("contacts"),
                                                    "conversations" -> base("conversations"),
                                                    "groups"        -> base("groups"),
                                                    "messages"      -> ujson.Arr(selected.map { case (message, seq) =>
                                                      messageJson(
                                                        message,
                                                        seq,
                                                        orderMap.get(LogicalKey(message.conversationId, message.devicePub, message.seq)),
                                                        descriptors.get(message.id)
                                                      )
                                                    }*)
                                                  )
                          (batchSeq, previous) <- readState
                          encoded              <- IO.fromEither(
                                                    DeviceSyncProtocol
                                                      .seal(
                                                        syncRoot,
                                                        store.identity.devicePrivate,
                                                        authHash,
                                                        batchSeq,
                                                        previous,
                                                        first,
                                                        last,
                                                        records
                                                      )
                                                      .left
                                                      .map(message => new IllegalArgumentException(message))
                                                  ).attempt
                        yield encoded.left.map(_ => "seal")
    yield result

  def sendSnapshot: IO[Either[String, Unit]] =
    buildSnapshot.flatMap {
      case Left(error)                                          => IO.pure(Left(error))
      case Right(bytes) if bytes.size > RelayPayload.MaxPayload => IO.pure(Left("batch-too-large"))
      case Right(bytes)                                         =>
        for
          (batchSeq, _) <- readState
          _             <- relay.send(peerDevicePub, RelayPayload.DeviceSync(bytes)).attempt
          _             <- state.set((batchSeq + 1L, DeviceSyncProtocol.batchHash(bytes)))
        yield Right(())
    }

  private def contactJson(record: ContactRecord, blocked: Set[Ed25519Public]): ujson.Value =
    ujson.Obj(
      "userPub"            -> record.userPub.bytes.toHex,
      "channelLabel"       -> record.data.channelLabel,
      "channelAccount"     -> record.data.channelAccount,
      "peerChannelAccount" -> record.data.peerChannelAccount.map(ujson.Str.apply).getOrElse(ujson.Null),
      "alias"              -> record.data.alias.map(ujson.Str.apply).getOrElse(ujson.Null),
      "note"               -> record.data.note.map(ujson.Str.apply).getOrElse(ujson.Null),
      "safetyVerified"     -> record.data.safetyVerified,
      "confirmation"       -> confirmationCode(record),
      "state"              -> (if record.isActive then "active" else "deleted"),
      "recreated"          -> record.data.recreated,
      "blocked"            -> blocked.contains(record.userPub)
    )

  private def groupJson(record: yochat.store.ContactGroupRecord): ujson.Value =
    ujson.Obj(
      "id"      -> record.id.toHex,
      "name"    -> record.name,
      "version" -> record.version,
      "members" -> ujson.Arr(record.members.map(member => ujson.Str(member.bytes.toHex))*)
    )

  private def conversationJson(record: ConversationRecord): ujson.Value =
    ujson.Obj(
      "id"          -> record.id.toHex,
      "peerUserPub" -> record.peerUserPub.bytes.toHex,
      "createdAt"   -> record.createdAt
    )

  private def descriptorOf(record: yochat.store.FileSendRecord): Option[FileDescriptor] =
    val source = if record.direction == yochat.store.FileDirection.Outbound then store.identity.devicePublic else record.peerDevicePub
    FileDescriptor
      .validate(
        FileDescriptor(
          record.sendId,
          record.meta.contentId,
          record.meta.size,
          record.meta.chunkSize,
          record.meta.chunkCount,
          record.meta.chunkRoot,
          record.expiresAt,
          source,
          record.meta.copy,
          record.meta.displayName
        )
      )
      .toOption

  private def messageJson(record: MessageRecord, syncSeq: Long, order: Option[OrderStamp], file: Option[FileDescriptor] = None): ujson.Value =
    val deleted = record.state == MessageState.Deleted
    val base    = ujson.Obj(
      "sourceId"       -> record.id,
      "conversationId" -> record.conversationId.toHex,
      "authorPub"      -> record.authorPub.bytes.toHex,
      "devicePub"      -> record.devicePub.bytes.toHex,
      "seq"            -> record.seq,
      "deleted"        -> deleted,
      "state"          -> stateCode(record.state),
      "createdAt"      -> record.createdAt,
      "syncSeq"        -> syncSeq,
      "lamport"        -> order.map(_.lamport).getOrElse(record.seq),
      "deps"           -> ujson.Arr(order.toVector.flatMap(_.deps).map(dep => ujson.Arr(ujson.Str(dep.device.bytes.toHex), ujson.Num(dep.seq.toDouble)))*)
    )
    if !deleted then base("body") = new String(record.body.toArray, "UTF-8")
    base("file") =
      file.flatMap(value => FileDescriptor.encode(value).toOption).map(hex => ujson.Str(hex.toHex): ujson.Value).getOrElse(ujson.Null)
    base

  private def confirmationCode(record: ContactRecord): Int =
    record.data.confirmationState match
      case yochat.store.ContactConfirmation.Pending         => 1
      case yochat.store.ContactConfirmation.Confirmed       => 2
      case yochat.store.ContactConfirmation.AccountMismatch => 3

  private def stateCode(state: MessageState): Int =
    MessageState.code(state)

object DeviceSyncService:

  def create(
    store: Store,
    relay: RelayClient,
    peerDevicePub: Ed25519Public,
    authHash: ByteVector,
    syncRoot: Key32,
    lastAckedSyncSeq: Long,
    lastBatchSeq: Long,
    lastBatchHash: ByteVector,
    joinManifest: JoinManifest
  ): IO[DeviceSyncService] =
    Ref.of[IO, (Long, ByteVector)]((lastBatchSeq + 1L, lastBatchHash)).map { state =>
      new DeviceSyncService(store, relay, peerDevicePub, authHash, syncRoot, lastAckedSyncSeq, joinManifest, state)
    }
