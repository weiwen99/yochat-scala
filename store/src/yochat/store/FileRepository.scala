package yochat.store

import java.nio.charset.StandardCharsets
import java.security.SecureRandom

import cats.effect.IO
import cats.syntax.all.*
import org.typelevel.doobie.*
import org.typelevel.doobie.free.connection as FC
import org.typelevel.doobie.implicits.*
import scodec.bits.ByteVector

import yochat.core.Ed25519Public

/** S5 file-transfer rows (ADR-0017 §5). Only routing, time, status and public keys stay in clear; names, paths, content ids and chunk roots are
  * sealed with [[StoreKeys.fileMetaKey]] and bound to their row identity by AAD.
  */
private[store] object FileRepository:

  private val Random    = new SecureRandom()
  private val MaxPath   = 4_096
  private val MaxName   = 512
  private val MaxChunks = 32_768
  private val MaxBitmap = 4_096

  // ---- codecs -------------------------------------------------------------------------------------------------

  private def encodeSendMeta(meta: FileSendMeta): Either[StorageError, ByteVector] =
    for
      name <- bounded(meta.displayName, MaxName, "display_name")
      path <- meta.sourcePath match
                case None        => Right(None)
                case Some(value) => bounded(value, MaxPath, "source_path").map(Some(_))
      _    <- if meta.contentId.size == 32L then Right(()) else Left(StorageError.InvalidArgument("content_id"))
      _    <- if meta.chunkRoot.size == 32L then Right(()) else Left(StorageError.InvalidArgument("chunk_root"))
      _    <- if meta.chunkCount >= 0 && meta.chunkCount <= MaxChunks then Right(())
              else Left(StorageError.InvalidArgument("chunk_count"))
    yield
      val writer = CodecWriter()
        .string(name)
        .bytes(meta.contentId)
        .u64(meta.size)
        .u32(meta.chunkSize.toLong)
        .u32(meta.chunkCount.toLong)
        .bytes(meta.chunkRoot)
        .u64(meta.sourceMtime)
        .u64(meta.sourceSize)
        .u8(if path.isDefined then 1 else 0)
      path.foreach(value => writer.string(value))
      writer.u8(if meta.copy then 1 else 0).result

  private def decodeSendMeta(bytes: ByteVector): Either[StorageError, FileSendMeta] =
    val reader = CodecReader(bytes)
    for
      (name, r1)       <- reader.string(MaxName)
      (contentId, r2)  <- r1.bytes(32)
      (size, r3)       <- r2.u64
      (chunkSize, r4)  <- r3.u32
      (chunkCount, r5) <- r4.u32
      (chunkRoot, r6)  <- r5.bytes(32)
      (mtime, r7)      <- r6.u64
      (sourceSize, r8) <- r7.u64
      (hasPath, r9)    <- r8.u8
      pathTuple        <- if hasPath == 0 then Right((None, r9))
                          else if hasPath == 1 then r9.string(MaxPath).map { case (value, next) => (Some(value), next) }
                          else Left(StorageError.InvalidEnvelope)
      (copyFlag, r10)  <- pathTuple._2.u8
      copy             <- if copyFlag == 0 || copyFlag == 1 then Right(copyFlag == 1) else Left(StorageError.InvalidEnvelope)
      _                <- r10.finish
      meta             <- if size <= yochat.core.FileDescriptor.MaxSize && chunkCount <= MaxChunks.toLong then
                            Right(
                              FileSendMeta(
                                name,
                                contentId,
                                size,
                                chunkSize.toInt,
                                chunkCount.toInt,
                                chunkRoot,
                                mtime,
                                sourceSize,
                                pathTuple._1,
                                copy
                              )
                            )
                          else Left(StorageError.InvalidEnvelope)
    yield meta

  private def encodeLeaves(leaves: Vector[ByteVector]): Either[StorageError, ByteVector] =
    if leaves.size > MaxChunks then Left(StorageError.InvalidArgument("chunk_hashes"))
    else if leaves.exists(_.size != 32L) then Left(StorageError.InvalidArgument("chunk_hashes"))
    else
      val writer = CodecWriter().u32(leaves.size.toLong)
      leaves.foreach(writer.fixed)
      Right(writer.result)

  private def decodeLeaves(bytes: ByteVector): Either[StorageError, Vector[ByteVector]] =
    CodecReader(bytes).u32.flatMap { case (count, reader) =>
      if count > MaxChunks.toLong then Left(StorageError.InvalidEnvelope)
      else
        def loop(index: Long, current: CodecReader, acc: Vector[ByteVector]): Either[StorageError, Vector[ByteVector]] =
          if index == count then current.finish.map(_ => acc)
          else current.fixed(32).flatMap { case (hash, next) => loop(index + 1L, next, acc :+ hash) }
        loop(0L, reader, Vector.empty)
    }

  private def encodeShareMeta(meta: FileShareMeta): Either[StorageError, ByteVector] =
    for
      path <- bounded(meta.rootPath, MaxPath, "root_path")
      name <- bounded(meta.displayName, MaxName, "display_name")
      _    <- if meta.contentId.forall(_.size == 32L) then Right(()) else Left(StorageError.InvalidArgument("content_id"))
    yield
      val writer = CodecWriter()
        .string(path)
        .string(name)
        .u8(FileShareKind.code(meta.kind))
        .u8(if meta.contentId.isDefined then 1 else 0)
      meta.contentId.foreach(writer.bytes)
      writer.u8(if meta.size.isDefined then 1 else 0)
      meta.size.foreach(writer.u64)
      writer.result

  private def decodeShareMeta(bytes: ByteVector): Either[StorageError, FileShareMeta] =
    val reader = CodecReader(bytes)
    for
      (path, r1)       <- reader.string(MaxPath)
      (name, r2)       <- r1.string(MaxName)
      (kindCode, r3)   <- r2.u8
      kind             <- FileShareKind.fromCode(kindCode)
      (hasContent, r4) <- r3.u8
      contentTuple     <- if hasContent == 0 then Right((None, r4))
                          else if hasContent == 1 then r4.bytes(32).map { case (value, next) => (Some(value), next) }
                          else Left(StorageError.InvalidEnvelope)
      (hasSize, r5)    <- contentTuple._2.u8
      sizeTuple        <- if hasSize == 0 then Right((None, r5))
                          else if hasSize == 1 then r5.u64.map { case (value, next) => (Some(value), next) }
                          else Left(StorageError.InvalidEnvelope)
      _                <- sizeTuple._2.finish
    yield FileShareMeta(path, name, kind, contentTuple._1, sizeTuple._1)

  private def encodeMirrorMeta(meta: MirrorContentMeta): Either[StorageError, ByteVector] =
    for
      path <- bounded(meta.path, MaxPath, "path")
      name <- bounded(meta.displayName, MaxName, "display_name")
      _    <- if meta.contentId.size == 32L && meta.chunkRoot.size == 32L then Right(())
              else Left(StorageError.InvalidArgument("content"))
    yield CodecWriter()
      .bytes(meta.contentId)
      .string(path)
      .string(name)
      .u64(meta.size)
      .bytes(meta.chunkRoot)
      .result

  private def decodeMirrorMeta(bytes: ByteVector): Either[StorageError, MirrorContentMeta] =
    val reader = CodecReader(bytes)
    for
      (contentId, r1) <- reader.bytes(32)
      (path, r2)      <- r1.string(MaxPath)
      (name, r3)      <- r2.string(MaxName)
      (size, r4)      <- r3.u64
      (root, r5)      <- r4.bytes(32)
      _               <- r5.finish
    yield MirrorContentMeta(contentId, path, name, size, root)

  private def bounded(value: String, max: Int, field: String): Either[StorageError, String] =
    val size = value.getBytes(StandardCharsets.UTF_8).length
    if size > max then Left(StorageError.InvalidArgument(field))
    else if value.exists(Character.isISOControl) then Left(StorageError.InvalidArgument(field))
    else Right(value)

  private def seal(runtime: StoreRuntime, aad: ByteVector, plaintext: ByteVector): ConnectionIO[Array[Byte]] =
    FC.delay(StoreCrypto.randomNonceUnsafe()).flatMap { nonce =>
      fromEither(StoreCrypto.seal(runtime.keys.fileMetaKey, nonce, aad, plaintext))
    }

  private def open(runtime: StoreRuntime, aad: ByteVector, blob: Array[Byte]): ConnectionIO[ByteVector] =
    fromEither(StoreCrypto.open(runtime.keys.fileMetaKey, aad, blob))

  private def fromEither[A](value: Either[StorageError, A]): ConnectionIO[A] =
    value match
      case Right(result) => FC.pure(result)
      case Left(error)   => Sql.abort(error)

  private def randomId(length: Int): ByteVector =
    val bytes = new Array[Byte](length)
    Random.nextBytes(bytes)
    ByteVector.view(bytes)

  // ---- file_sends ----------------------------------------------------------------------------------------------

  def insertForMessage(
    runtime: StoreRuntime,
    insert: FileSendInsert,
    messageId: Long
  ): ConnectionIO[FileSendRecord] = insertStandalone(runtime, insert, messageId)

  def insertStandalone(
    runtime: StoreRuntime,
    insert: FileSendInsert,
    messageId: Long
  ): ConnectionIO[FileSendRecord] =
    val direction = FileDirection.code(insert.direction)
    val metaAad   = StoreCrypto.fileSendMetaAad(insert.sendId, direction, insert.peerDevicePub.bytes, insert.conversationId)
    val leavesAad = StoreCrypto.fileSendLeavesAad(insert.sendId, direction, insert.peerDevicePub.bytes, insert.conversationId)
    for
      _            <- if insert.sendId.size == 16L then FC.unit else Sql.abort(StorageError.InvalidArgument("send_id"))
      _            <- if insert.conversationId.size == 32L then FC.unit else Sql.abort(StorageError.InvalidArgument("conversation_id"))
      contentTag    = StoreCrypto.fileContentTag(runtime.keys.fileIndexKey, insert.meta.contentId)
      existing     <- sendRow(insert.direction, insert.peerDevicePub.bytes, insert.sendId)
      _            <- existing match
                        case None                                           => FC.unit
                        case Some((_, _, metaBlob, _, _, _, _, _, _, _, _)) =>
                          open(runtime, metaAad, metaBlob).flatMap { raw =>
                            decodeSendMeta(raw) match
                              case Left(error)                        => Sql.abort(error)
                              case Right(meta) if meta == insert.meta => FC.unit
                              case Right(_)                           => Sql.abort(StorageError.InvalidEnvelope)
                          }
      sealedMeta   <- seal(runtime, metaAad, encodeSendMeta(insert.meta).fold(error => throw new IllegalStateException(error.code), identity))
      sealedLeaves <- insert.leaves match
                        case None        => FC.pure(Option.empty[Array[Byte]])
                        case Some(value) =>
                          seal(runtime, leavesAad, encodeLeaves(value).fold(error => throw new IllegalStateException(error.code), identity))
                            .map(Some(_))
      _            <- sql"""INSERT INTO file_sends(send_id, message_id, conversation_id, direction, peer_user_pub, peer_device_pub,
                           |  status, expires_at, revision, created_at, updated_at, content_tag, sealed_meta, sealed_chunk_hashes)
                           |VALUES (${insert.sendId.toArray}, $messageId, ${insert.conversationId.toArray}, $direction,
                           |  ${insert.peerUserPub.bytes.toArray}, ${insert.peerDevicePub.bytes.toArray},
                           |  ${FileSendStatus.code(insert.status)}, ${insert.expiresAt}, ${insert.revision}, ${insert.createdAt},
                           |  ${insert.createdAt}, ${contentTag.toArray}, $sealedMeta, $sealedLeaves)
                           |ON CONFLICT(direction, peer_device_pub, send_id) DO NOTHING""".stripMargin.update.run
      record       <- loadProgram(runtime, insert.direction, insert.peerDevicePub, insert.sendId)
    yield record

  def load(
    runtime: StoreRuntime,
    direction: FileDirection,
    peerDevicePub: Ed25519Public,
    sendId: ByteVector
  ): IO[Either[StorageError, FileSendRecord]] =
    runtime.run(loadProgram(runtime, direction, peerDevicePub, sendId))

  private def loadProgram(
    runtime: StoreRuntime,
    direction: FileDirection,
    peerDevicePub: Ed25519Public,
    sendId: ByteVector
  ): ConnectionIO[FileSendRecord] =
    sendRow(direction, peerDevicePub.bytes, sendId).flatMap {
      case None      => Sql.abort(StorageError.NotFound("file-send"))
      case Some(row) =>
        val directionCode = FileDirection.code(direction)
        val metaAad       = StoreCrypto.fileSendMetaAad(sendId, directionCode, peerDevicePub.bytes, ByteVector.view(row._1))
        for
          user    <- fromEither(Ed25519Public.from(ByteVector.view(row._2)).left.map(_ => StorageError.InvalidEnvelope))
          metaRaw <- open(runtime, metaAad, row._3)
          meta    <- fromEither(decodeSendMeta(metaRaw))
          leaves  <- row._4 match
                       case None       => FC.pure(None)
                       case Some(blob) =>
                         val leavesAad = StoreCrypto.fileSendLeavesAad(sendId, directionCode, peerDevicePub.bytes, ByteVector.view(row._1))
                         open(runtime, leavesAad, blob).flatMap(raw => fromEither(decodeLeaves(raw)).map(Some(_)))
          status  <- fromEither(FileSendStatus.fromCode(row._5))
        yield FileSendRecord(
          sendId,
          row._6,
          ByteVector.view(row._1),
          direction,
          user,
          peerDevicePub,
          status,
          row._7,
          row._8,
          row._9,
          row._10,
          ByteVector.view(row._11),
          meta,
          leaves
        )
    }

  private def sendRow(
    direction: FileDirection,
    peerDevicePub: ByteVector,
    sendId: ByteVector
  ): ConnectionIO[Option[(Array[Byte], Array[Byte], Array[Byte], Option[Array[Byte]], Int, Long, Long, Long, Long, Long, Array[Byte])]] =
    sql"""SELECT conversation_id, peer_user_pub, sealed_meta, sealed_chunk_hashes, status, message_id, expires_at, revision, created_at, updated_at, content_tag
         |FROM file_sends WHERE direction = ${FileDirection.code(direction)} AND peer_device_pub = ${peerDevicePub.toArray}
         |AND send_id = ${sendId.toArray}""".stripMargin
      .query[(Array[Byte], Array[Byte], Array[Byte], Option[Array[Byte]], Int, Long, Long, Long, Long, Long, Array[Byte])]
      .option

  def listByConversation(runtime: StoreRuntime, conversationId: ByteVector): IO[Either[StorageError, Vector[FileSendRecord]]] =
    runtime.run {
      sql"""SELECT direction, peer_device_pub, send_id FROM file_sends WHERE conversation_id = ${conversationId.toArray}
           |ORDER BY created_at""".stripMargin
        .query[(Int, Array[Byte], Array[Byte])]
        .to[Vector]
        .flatMap(rows =>
          rows.foldLeft(FC.pure(Vector.empty[FileSendRecord])) { (acc, row) =>
            for
              values    <- acc
              direction <- fromEither(FileDirection.fromCode(row._1))
              device    <- fromEither(Ed25519Public.from(ByteVector.view(row._2)).left.map(_ => StorageError.InvalidEnvelope))
              record    <- loadProgram(runtime, direction, device, ByteVector.view(row._3))
            yield values :+ record
          }
        )
    }

  def loadByMessage(runtime: StoreRuntime, messageId: Long): IO[Either[StorageError, Option[FileSendRecord]]] =
    runtime.run {
      sql"""SELECT send_id, direction, peer_device_pub FROM file_sends WHERE message_id = $messageId LIMIT 1"""
        .query[(Array[Byte], Int, Array[Byte])]
        .option
        .flatMap {
          case None      => FC.pure(None)
          case Some(row) =>
            for
              direction <- fromEither(FileDirection.fromCode(row._2))
              device    <- fromEither(Ed25519Public.from(ByteVector.view(row._3)).left.map(_ => StorageError.InvalidEnvelope))
              record    <- loadProgram(runtime, direction, device, ByteVector.view(row._1)).map(Some(_))
            yield record
        }
    }

  def listForPeer(
    runtime: StoreRuntime,
    direction: FileDirection,
    peerDevicePub: Ed25519Public
  ): IO[Either[StorageError, Vector[FileSendRecord]]] =
    runtime.run {
      sql"""SELECT send_id FROM file_sends WHERE direction = ${FileDirection.code(direction)}
           |AND peer_device_pub = ${peerDevicePub.bytes.toArray} ORDER BY created_at""".stripMargin
        .query[Array[Byte]]
        .to[Vector]
        .flatMap(ids =>
          ids.foldLeft(FC.pure(Vector.empty[FileSendRecord])) { (acc, id) =>
            acc.flatMap(values => loadProgram(runtime, direction, peerDevicePub, ByteVector.view(id)).map(values :+ _))
          }
        )
    }

  def updateSendStatus(
    runtime: StoreRuntime,
    direction: FileDirection,
    peerDevicePub: Ed25519Public,
    sendId: ByteVector,
    status: FileSendStatus,
    expiresAt: Long,
    revision: Long,
    now: Long
  ): IO[Either[StorageError, Boolean]] =
    runtime.run {
      loadProgram(runtime, direction, peerDevicePub, sendId).flatMap { record =>
        if revision < record.revision then FC.pure(false)
        else if record.status == FileSendStatus.Revoked && status != FileSendStatus.Revoked then FC.pure(false)
        else if record.status == status && record.expiresAt == expiresAt && record.revision == revision then FC.pure(false)
        else sql"""UPDATE file_sends SET status = ${FileSendStatus.code(status)}, expires_at = $expiresAt,
               |revision = $revision, updated_at = $now
               |WHERE direction = ${FileDirection.code(direction)} AND peer_device_pub = ${peerDevicePub.bytes.toArray}
               |AND send_id = ${sendId.toArray}""".stripMargin.update.run.map(_ > 0)
      }
    }

  // ---- file_shares ---------------------------------------------------------------------------------------------

  def createShare(
    runtime: StoreRuntime,
    devicePub: Ed25519Public,
    meta: FileShareMeta,
    grants: Vector[FileShareGrant],
    expiresAt: Option[Long],
    now: Long
  ): IO[Either[StorageError, FileShareRecord]] =
    runtime.run {
      val shareId = randomId(16)
      for
        sealedMeta <- seal(
                        runtime,
                        StoreCrypto.fileShareAad(shareId, devicePub.bytes),
                        encodeShareMeta(meta).fold(error => throw new IllegalStateException(error.code), identity)
                      )
        _          <- sql"""INSERT INTO file_shares(share_id, device_pub, status, expires_at, created_at, updated_at, sealed_meta)
                     |VALUES (${shareId.toArray}, ${devicePub.bytes.toArray}, ${FileShareStatus.code(FileShareStatus.Active)},
                     |  $expiresAt, $now, $now, $sealedMeta)""".stripMargin.update.run
        _          <- insertGrants(shareId, grants)
      yield FileShareRecord(shareId, devicePub, FileShareStatus.Active, expiresAt, now, now, meta)
    }

  def loadShare(runtime: StoreRuntime, shareId: ByteVector): IO[Either[StorageError, FileShareRecord]] =
    runtime.run(loadShareProgram(runtime, shareId))

  private def loadShareProgram(runtime: StoreRuntime, shareId: ByteVector): ConnectionIO[FileShareRecord] =
    sql"""SELECT device_pub, status, expires_at, created_at, updated_at, sealed_meta FROM file_shares
         |WHERE share_id = ${shareId.toArray}""".stripMargin
      .query[(Array[Byte], Int, Option[Long], Long, Long, Array[Byte])]
      .option
      .flatMap {
        case None      => Sql.abort(StorageError.NotFound("file-share"))
        case Some(row) =>
          for
            device <- fromEither(Ed25519Public.from(ByteVector.view(row._1)).left.map(_ => StorageError.InvalidEnvelope))
            status <- fromEither(FileShareStatus.fromCode(row._2))
            raw    <- open(runtime, StoreCrypto.fileShareAad(shareId, device.bytes), row._6)
            meta   <- fromEither(decodeShareMeta(raw))
          yield FileShareRecord(shareId, device, status, row._3, row._4, row._5, meta)
      }

  def listShares(runtime: StoreRuntime, devicePub: Ed25519Public): IO[Either[StorageError, Vector[FileShareRecord]]] =
    runtime.run {
      sql"SELECT share_id FROM file_shares WHERE device_pub = ${devicePub.bytes.toArray} ORDER BY created_at"
        .query[Array[Byte]]
        .to[Vector]
        .flatMap(ids =>
          ids.foldLeft(FC.pure(Vector.empty[FileShareRecord])) { (acc, id) =>
            acc.flatMap(values => loadShareProgram(runtime, ByteVector.view(id)).map(values :+ _))
          }
        )
    }

  def updateShareStatus(
    runtime: StoreRuntime,
    shareId: ByteVector,
    status: FileShareStatus,
    now: Long
  ): IO[Either[StorageError, Boolean]] =
    runtime.run {
      sql"UPDATE file_shares SET status = ${FileShareStatus.code(status)}, updated_at = $now WHERE share_id = ${shareId.toArray}".update.run
        .map(_ > 0)
    }

  def replaceGrants(
    runtime: StoreRuntime,
    shareId: ByteVector,
    grants: Vector[FileShareGrant]
  ): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"DELETE FROM file_share_grants WHERE share_id = ${shareId.toArray}".update.run *> insertGrants(shareId, grants)
    }

  private def insertGrants(shareId: ByteVector, grants: Vector[FileShareGrant]): ConnectionIO[Unit] =
    grants.foldLeft(FC.unit) { (acc, grant) =>
      acc.flatMap(_ => sql"""INSERT INTO file_share_grants(share_id, scope_kind, scope_id) VALUES
             |(${shareId.toArray}, ${GrantScope.code(grant.scope)}, ${grant.scopeId.toArray})
             |ON CONFLICT DO NOTHING""".stripMargin.update.run.void)
    }

  def listGrants(runtime: StoreRuntime, shareId: ByteVector): IO[Either[StorageError, Vector[FileShareGrant]]] =
    runtime.run {
      sql"SELECT scope_kind, scope_id FROM file_share_grants WHERE share_id = ${shareId.toArray}"
        .query[(Int, Array[Byte])]
        .to[Vector]
        .flatMap(rows =>
          rows.foldLeft(FC.pure(Vector.empty[FileShareGrant])) { (acc, row) =>
            acc
              .flatMap(values => fromEither(GrantScope.fromCode(row._1)).map(scope => values :+ FileShareGrant(scope, ByteVector.view(row._2))))
          }
        )
    }

  // ---- transfer_records ----------------------------------------------------------------------------------------

  def startTransfer(
    runtime: StoreRuntime,
    downloadId: Option[ByteVector],
    direction: TransferDirection,
    kind: TransferKind,
    contentTag: Option[ByteVector],
    peerUserPub: Ed25519Public,
    peerDevicePub: Ed25519Public,
    startedAt: Long
  ): IO[Either[StorageError, Long]] =
    runtime.run {
      sql"""INSERT INTO transfer_records(download_id, direction, kind, content_tag, peer_user_pub, peer_device_pub, started_at, bytes, outcome)
           |VALUES (${downloadId.map(_.toArray)}, ${TransferDirection.code(direction)}, ${TransferKind.code(kind)},
           |  ${contentTag.map(_.toArray)}, ${peerUserPub.bytes.toArray}, ${peerDevicePub.bytes.toArray}, $startedAt, 0,
           |  ${TransferOutcome.code(TransferOutcome.Started)})
           |""".stripMargin.update.run *> sql"SELECT last_insert_rowid()".query[Long].unique
    }

  def finishTransfer(
    runtime: StoreRuntime,
    id: Long,
    endedAt: Long,
    bytes: Long,
    outcome: TransferOutcome,
    errorCode: Option[String]
  ): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"""UPDATE transfer_records SET ended_at = $endedAt, bytes = $bytes, outcome = ${TransferOutcome.code(outcome)},
           |error_code = $errorCode WHERE id = $id""".stripMargin.update.run.void
    }

  def listTransfers(
    runtime: StoreRuntime,
    contentTag: Option[ByteVector],
    peerUserPub: Option[Ed25519Public],
    from: Option[Long],
    to: Option[Long],
    limit: Int
  ): IO[Either[StorageError, Vector[TransferRecord]]] =
    runtime.run {
      val where = Fragments.whereAndOpt(
        contentTag.map(tag => fr"content_tag = ${tag.toArray}"),
        peerUserPub.map(pub => fr"peer_user_pub = ${pub.bytes.toArray}"),
        from.map(value => fr"started_at >= $value"),
        to.map(value => fr"started_at <= $value")
      )
      sql"""SELECT id, download_id, direction, kind, content_tag, peer_user_pub, peer_device_pub, started_at, ended_at, bytes, outcome, error_code
            |FROM transfer_records $where ORDER BY started_at DESC LIMIT ${math.max(1, limit)}""".stripMargin
        .query[
          (Long, Option[Array[Byte]], Int, Int, Option[Array[Byte]], Array[Byte], Array[Byte], Long, Option[Long], Long, Int, Option[String])
        ]
        .to[Vector]
        .flatMap(rows =>
          rows.foldLeft(FC.pure(Vector.empty[TransferRecord])) { (acc, row) =>
            for
              values    <- acc
              direction <- fromEither(TransferDirection.fromCode(row._3))
              kind      <- fromEither(TransferKind.fromCode(row._4))
              user      <- fromEither(Ed25519Public.from(ByteVector.view(row._6)).left.map(_ => StorageError.InvalidEnvelope))
              device    <- fromEither(Ed25519Public.from(ByteVector.view(row._7)).left.map(_ => StorageError.InvalidEnvelope))
              outcome   <- fromEither(TransferOutcome.fromCode(row._11))
            yield values :+ TransferRecord(
              row._1,
              row._2.map(ByteVector.view),
              direction,
              kind,
              row._5.map(ByteVector.view),
              user,
              device,
              row._8,
              row._9,
              row._10,
              outcome,
              row._12
            )
          }
        )
    }

  def summary(
    runtime: StoreRuntime,
    contentTag: Option[ByteVector],
    peerUserPub: Option[Ed25519Public],
    from: Option[Long],
    to: Option[Long]
  ): IO[Either[StorageError, TransferSummary]] =
    runtime.run {
      val where = Fragments.whereAndOpt(
        contentTag.map(tag => fr"content_tag = ${tag.toArray}"),
        peerUserPub.map(pub => fr"peer_user_pub = ${pub.bytes.toArray}"),
        from.map(value => fr"started_at >= $value"),
        to.map(value => fr"started_at <= $value")
      )
      sql"""SELECT
            |  COUNT(DISTINCT CASE WHEN kind = ${TransferKind.code(TransferKind.Download)} THEN download_id END),
            |  COUNT(DISTINCT CASE WHEN kind = ${TransferKind.code(TransferKind.Download)} THEN peer_user_pub END),
            |  COUNT(DISTINCT CASE WHEN kind = ${TransferKind.code(TransferKind.Download)}
            |    AND outcome = ${TransferOutcome.code(TransferOutcome.Success)} THEN download_id END),
            |  COUNT(DISTINCT CASE WHEN kind = ${TransferKind.code(TransferKind.Download)}
            |    AND outcome = ${TransferOutcome.code(TransferOutcome.Success)} THEN peer_user_pub END),
            |  COALESCE(SUM(CASE WHEN kind = ${TransferKind.code(TransferKind.Browse)} THEN 1 ELSE 0 END), 0),
            |  COUNT(DISTINCT CASE WHEN kind = ${TransferKind.code(TransferKind.Browse)} THEN peer_user_pub END)
            |FROM transfer_records $where""".stripMargin
        .query[(Long, Long, Long, Long, Long, Long)]
        .unique
        .map(row => TransferSummary(row._1, row._2, row._3, row._4, row._5, row._6))
    }

  def deleteTransfers(
    runtime: StoreRuntime,
    from: Option[Long],
    to: Option[Long]
  ): IO[Either[StorageError, Long]] =
    runtime.run {
      val where = Fragments.whereAndOpt(from.map(value => fr"started_at >= $value"), to.map(value => fr"started_at <= $value"))
      sql"DELETE FROM transfer_records $where".update.run.map(_.toLong)
    }

  // ---- transfer_progress ---------------------------------------------------------------------------------------

  def upsertProgress(
    runtime: StoreRuntime,
    downloadId: ByteVector,
    contentTag: ByteVector,
    bitmap: ByteVector,
    tempPath: String,
    now: Long
  ): IO[Either[StorageError, Unit]] =
    bounded(tempPath, MaxPath, "temp_path") match
      case Left(error) => IO.pure(Left(error))
      case Right(path) =>
        runtime.run {
          if downloadId.size != 16L || contentTag.size != 32L || bitmap.size > MaxBitmap.toLong then
            Sql.abort(StorageError.InvalidArgument("progress"))
          else
            for
              sealedTemp <- seal(runtime, StoreCrypto.fileProgressAad(downloadId), ByteVector.view(path.getBytes(StandardCharsets.UTF_8)))
              _          <- sql"""INSERT INTO transfer_progress(download_id, content_tag, received_bitmap, updated_at, sealed_temp)
                           |VALUES (${downloadId.toArray}, ${contentTag.toArray}, ${bitmap.toArray}, $now, $sealedTemp)
                           |ON CONFLICT(download_id) DO UPDATE SET content_tag = excluded.content_tag,
                           |received_bitmap = excluded.received_bitmap, updated_at = excluded.updated_at, sealed_temp = excluded.sealed_temp
                           |""".stripMargin.update.run
            yield ()
        }

  def loadProgress(runtime: StoreRuntime, downloadId: ByteVector): IO[Either[StorageError, TransferProgressRecord]] =
    runtime.run(loadProgressProgram(runtime, downloadId))

  private def loadProgressProgram(runtime: StoreRuntime, downloadId: ByteVector): ConnectionIO[TransferProgressRecord] =
    sql"SELECT content_tag, received_bitmap, updated_at, sealed_temp FROM transfer_progress WHERE download_id = ${downloadId.toArray}"
      .query[(Array[Byte], Array[Byte], Long, Array[Byte])]
      .option
      .flatMap {
        case None      => Sql.abort(StorageError.NotFound("transfer-progress"))
        case Some(row) =>
          open(runtime, StoreCrypto.fileProgressAad(downloadId), row._4).map { raw =>
            TransferProgressRecord(
              downloadId,
              ByteVector.view(row._1),
              ByteVector.view(row._2),
              row._3,
              new String(raw.toArray, StandardCharsets.UTF_8)
            )
          }
      }

  def deleteProgress(runtime: StoreRuntime, downloadId: ByteVector): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"DELETE FROM transfer_progress WHERE download_id = ${downloadId.toArray}".update.run.void
    }

  def listStaleProgress(runtime: StoreRuntime, before: Long): IO[Either[StorageError, Vector[TransferProgressRecord]]] =
    runtime.run {
      sql"SELECT download_id FROM transfer_progress WHERE updated_at < $before".query[Array[Byte]].to[Vector].flatMap { ids =>
        ids.foldLeft(FC.pure(Vector.empty[TransferProgressRecord])) { (acc, id) =>
          acc.flatMap(values => loadProgressProgram(runtime, ByteVector.view(id)).map(values :+ _).handleErrorWith(_ => FC.pure(values)))
        }
      }
    }

  // ---- mirrors -------------------------------------------------------------------------------------------------

  def upsertMirrorContent(
    runtime: StoreRuntime,
    mirrorDevicePub: Ed25519Public,
    sourceDevicePub: Ed25519Public,
    meta: MirrorContentMeta,
    status: MirrorContentStatus,
    now: Long
  ): IO[Either[StorageError, MirrorContentRecord]] =
    runtime.run {
      val contentTag = StoreCrypto.fileContentTag(runtime.keys.fileIndexKey, meta.contentId)
      val aad        = StoreCrypto.mirrorContentAad(contentTag, mirrorDevicePub.bytes, sourceDevicePub.bytes)
      seal(runtime, aad, encodeMirrorMeta(meta).fold(error => throw new IllegalStateException(error.code), identity)).flatMap { sealedMeta =>
        sql"""INSERT INTO mirror_contents(content_tag, mirror_device_pub, source_device_pub, status, created_at, updated_at, sealed_meta)
             |VALUES (${contentTag.toArray}, ${mirrorDevicePub.bytes.toArray}, ${sourceDevicePub.bytes.toArray},
             |  ${MirrorContentStatus.code(status)}, $now, $now, $sealedMeta)
             |ON CONFLICT(content_tag, mirror_device_pub, source_device_pub) DO UPDATE SET
             |status = excluded.status, updated_at = excluded.updated_at, sealed_meta = excluded.sealed_meta
             |""".stripMargin.update.run
          .map(_ => MirrorContentRecord(contentTag, mirrorDevicePub, sourceDevicePub, status, now, now, meta))
      }
    }

  def loadMirrorContent(
    runtime: StoreRuntime,
    contentTag: ByteVector,
    mirrorDevicePub: Ed25519Public
  ): IO[Either[StorageError, Vector[MirrorContentRecord]]] =
    runtime.run(loadMirrorContentProgram(runtime, contentTag, mirrorDevicePub))

  private def loadMirrorContentProgram(
    runtime: StoreRuntime,
    contentTag: ByteVector,
    mirrorDevicePub: Ed25519Public
  ): ConnectionIO[Vector[MirrorContentRecord]] =
    sql"""SELECT source_device_pub, status, created_at, updated_at, sealed_meta FROM mirror_contents
           |WHERE content_tag = ${contentTag.toArray} AND mirror_device_pub = ${mirrorDevicePub.bytes.toArray}""".stripMargin
      .query[(Array[Byte], Int, Long, Long, Array[Byte])]
      .to[Vector]
      .flatMap(rows =>
        rows.foldLeft(FC.pure(Vector.empty[MirrorContentRecord])) { (acc, row) =>
          for
            values <- acc
            source <- fromEither(Ed25519Public.from(ByteVector.view(row._1)).left.map(_ => StorageError.InvalidEnvelope))
            status <- fromEither(MirrorContentStatus.fromCode(row._2))
            raw    <- open(runtime, StoreCrypto.mirrorContentAad(contentTag, mirrorDevicePub.bytes, source.bytes), row._5)
            meta   <- fromEither(decodeMirrorMeta(raw))
          yield values :+ MirrorContentRecord(contentTag, mirrorDevicePub, source, status, row._3, row._4, meta)
        }
      )

  def listMirrorContents(runtime: StoreRuntime, mirrorDevicePub: Ed25519Public): IO[Either[StorageError, Vector[MirrorContentRecord]]] =
    runtime.run {
      sql"SELECT content_tag FROM mirror_contents WHERE mirror_device_pub = ${mirrorDevicePub.bytes.toArray}"
        .query[Array[Byte]]
        .to[Vector]
        .flatMap(tags =>
          tags.foldLeft(FC.pure(Vector.empty[MirrorContentRecord])) { (acc, tag) =>
            acc.flatMap(values => loadMirrorContentProgram(runtime, ByteVector.view(tag), mirrorDevicePub).map(values ++ _))
          }
        )
    }

  def updateMirrorContentStatus(
    runtime: StoreRuntime,
    contentTag: ByteVector,
    mirrorDevicePub: Ed25519Public,
    status: MirrorContentStatus,
    now: Long
  ): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"""UPDATE mirror_contents SET status = ${MirrorContentStatus.code(status)}, updated_at = $now
           |WHERE content_tag = ${contentTag.toArray} AND mirror_device_pub = ${mirrorDevicePub.bytes.toArray}""".stripMargin.update.run.void
    }

  def upsertMirrorRegistration(
    runtime: StoreRuntime,
    registration: MirrorRegistrationRecord
  ): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"""INSERT INTO mirror_registrations(content_tag, mirror_device_pub, source_device_pub, decision, updated_at)
           |VALUES (${registration.contentTag.toArray}, ${registration.mirrorDevicePub.bytes.toArray},
           |  ${registration.sourceDevicePub.bytes.toArray}, ${MirrorDecision.code(registration.decision)}, ${registration.updatedAt})
           |ON CONFLICT(content_tag, mirror_device_pub, source_device_pub) DO UPDATE SET
           |decision = excluded.decision, updated_at = excluded.updated_at""".stripMargin.update.run.void
    }

  def listMirrorRegistrations(
    runtime: StoreRuntime,
    sourceDevicePub: Ed25519Public,
    contentTag: ByteVector
  ): IO[Either[StorageError, Vector[MirrorRegistrationRecord]]] =
    runtime.run {
      sql"""SELECT mirror_device_pub, decision, updated_at FROM mirror_registrations
           |WHERE source_device_pub = ${sourceDevicePub.bytes.toArray} AND content_tag = ${contentTag.toArray}
           |AND decision = ${MirrorDecision.code(MirrorDecision.Registered)}""".stripMargin
        .query[(Array[Byte], Int, Long)]
        .to[Vector]
        .flatMap(rows =>
          rows.foldLeft(FC.pure(Vector.empty[MirrorRegistrationRecord])) { (acc, row) =>
            for
              values   <- acc
              device   <- fromEither(Ed25519Public.from(ByteVector.view(row._1)).left.map(_ => StorageError.InvalidEnvelope))
              decision <- fromEither(MirrorDecision.fromCode(row._2))
            yield values :+ MirrorRegistrationRecord(contentTag, device, sourceDevicePub, decision, row._3)
          }
        )
    }

  def upsertMirrorConsent(
    runtime: StoreRuntime,
    consent: MirrorConsentRecord
  ): IO[Either[StorageError, Unit]] =
    runtime.run {
      sql"""INSERT INTO mirror_consents(content_tag, mirror_device_pub, requester_user_pub, requester_device_pub, decision, updated_at)
           |VALUES (${consent.contentTag.toArray}, ${consent.mirrorDevicePub.bytes.toArray}, ${consent.requesterUserPub.bytes.toArray},
           |  ${consent.requesterDevicePub.bytes.toArray}, ${MirrorConsentDecision.code(consent.decision)}, ${consent.updatedAt})
           |ON CONFLICT(content_tag, mirror_device_pub, requester_user_pub, requester_device_pub) DO UPDATE SET
           |decision = excluded.decision, updated_at = excluded.updated_at""".stripMargin.update.run.void
    }

  def loadMirrorConsent(
    runtime: StoreRuntime,
    contentTag: ByteVector,
    mirrorDevicePub: Ed25519Public,
    requesterUserPub: Ed25519Public,
    requesterDevicePub: Ed25519Public
  ): IO[Either[StorageError, Option[MirrorConsentRecord]]] =
    runtime.run {
      sql"""SELECT decision, updated_at FROM mirror_consents
           |WHERE content_tag = ${contentTag.toArray} AND mirror_device_pub = ${mirrorDevicePub.bytes.toArray}
           |AND requester_user_pub = ${requesterUserPub.bytes.toArray} AND requester_device_pub = ${requesterDevicePub.bytes.toArray}""".stripMargin
        .query[(Int, Long)]
        .option
        .flatMap {
          case None      => FC.pure(None)
          case Some(row) =>
            fromEither(MirrorConsentDecision.fromCode(row._1))
              .map(decision => Some(MirrorConsentRecord(contentTag, mirrorDevicePub, requesterUserPub, requesterDevicePub, decision, row._2)))
        }
    }
