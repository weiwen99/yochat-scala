package yochat.store

import java.nio.charset.StandardCharsets
import java.security.SecureRandom

import cats.effect.IO
import org.typelevel.doobie.*
import org.typelevel.doobie.free.connection as FC
import org.typelevel.doobie.implicits.*
import scodec.bits.ByteVector

import yochat.core.Ed25519Public

/** Local contact groups. The name is sealed with the group id and the row version; members are public keys. Nothing here is sent to a contact.
  */
private[store] object ContactGroupRepository:

  private val Random = new SecureRandom()

  private def highWaterKey(id: ByteVector): String = s"contact-group-version/${id.toHex}"

  def create(runtime: StoreRuntime, name: String, now: Long, expectedLockGeneration: Long): IO[Either[StorageError, ContactGroupRecord]] =
    validateName(name) match
      case Left(error)  => IO.pure(Left(error))
      case Right(clean) =>
        val id = ByteVector.view {
          val bytes = new Array[Byte](32)
          Random.nextBytes(bytes)
          bytes
        }
        runtime.run {
          for
            _          <- Sql.checkLock(expectedLockGeneration)
            sealedName <- seal(runtime, id, 1L, clean, deleted = false)
            _          <- sql"""INSERT INTO contact_groups(id, sealed, version, created_at, updated_at)
                          |VALUES (${id.toArray}, $sealedName, 1, $now, $now)""".stripMargin.update.run
            _          <- Sql.writeMeta(highWaterKey(id), 1L)
          yield ContactGroupRecord(id, clean, 1L, Vector.empty, now, now, deleted = false)
        }

  def rename(
    runtime: StoreRuntime,
    id: ByteVector,
    name: String,
    now: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, ContactGroupRecord]] =
    validateName(name) match
      case Left(error)  => IO.pure(Left(error))
      case Right(clean) =>
        runtime.run {
          for
            _          <- Sql.checkLock(expectedLockGeneration)
            loaded     <- loadRow(runtime, id)
            record      = loaded
            next        = record.version + 1L
            _          <- Sql.checkHighWater(highWaterKey(id), record.version)
            sealedBlob <- seal(runtime, id, next, clean, deleted = false)
            _          <- sql"UPDATE contact_groups SET sealed = $sealedBlob, version = $next, updated_at = $now WHERE id = ${id.toArray}".update.run
            _          <- Sql.writeMeta(highWaterKey(id), next)
          yield record.copy(name = clean, version = next, updatedAt = now)
        }

  def delete(
    runtime: StoreRuntime,
    id: ByteVector,
    now: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Boolean]] =
    runtime.run {
      for
        _          <- Sql.checkLock(expectedLockGeneration)
        loaded     <- loadRow(runtime, id)
        record      = loaded
        next        = record.version + 1L
        _          <- Sql.checkHighWater(highWaterKey(id), record.version)
        sealedBlob <- seal(runtime, id, next, "", deleted = true)
        _          <- sql"UPDATE contact_groups SET sealed = $sealedBlob, version = $next, updated_at = $now WHERE id = ${id.toArray}".update.run
        _          <- Sql.writeMeta(highWaterKey(id), next)
        _          <- sql"DELETE FROM contact_group_members WHERE group_id = ${id.toArray}".update.run
      yield true
    }

  def addMember(
    runtime: StoreRuntime,
    id: ByteVector,
    member: Ed25519Public,
    now: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Boolean]] =
    runtime.run {
      for
        _       <- Sql.checkLock(expectedLockGeneration)
        record  <- loadRow(runtime, id)
        _       <- if record.deleted then FC.raiseError(new StoreAbort(StorageError.NotFound("group"))) else FC.unit
        changed <-
          sql"INSERT INTO contact_group_members(group_id, user_pub) VALUES (${id.toArray}, ${member.bytes.toArray}) ON CONFLICT DO NOTHING".update.run
        _       <- sql"UPDATE contact_groups SET updated_at = $now WHERE id = ${id.toArray}".update.run
      yield changed > 0
    }

  def removeMember(
    runtime: StoreRuntime,
    id: ByteVector,
    member: Ed25519Public,
    now: Long,
    expectedLockGeneration: Long
  ): IO[Either[StorageError, Boolean]] =
    runtime.run {
      for
        _          <- Sql.checkLock(expectedLockGeneration)
        record     <- loadRow(runtime, id)
        _          <- if record.deleted then FC.raiseError(new StoreAbort(StorageError.NotFound("group"))) else FC.unit
        next        = record.version + 1L
        _          <- Sql.checkHighWater(highWaterKey(id), record.version)
        sealedBlob <- seal(runtime, id, next, record.name, deleted = false)
        changed    <- sql"DELETE FROM contact_group_members WHERE group_id = ${id.toArray} AND user_pub = ${member.bytes.toArray}".update.run
        updated    <- sql"""UPDATE contact_groups SET sealed = $sealedBlob, version = $next, updated_at = $now
                          |WHERE id = ${id.toArray} AND version = ${record.version}""".stripMargin.update.run
        _          <- Sql.changed(updated)
        _          <- Sql.writeMeta(highWaterKey(id), next)
      yield changed > 0
    }

  def list(runtime: StoreRuntime): IO[Either[StorageError, List[ContactGroupRecord]]] =
    runtime
      .run(
        sql"SELECT id, sealed, version, created_at, updated_at FROM contact_groups ORDER BY created_at"
          .query[(Array[Byte], Array[Byte], Long, Long, Long)]
          .to[List]
      )
      .flatMap {
        case Left(error) => IO.pure(Left(error))
        case Right(rows) =>
          rows.foldLeft(IO.pure[Either[StorageError, List[ContactGroupRecord]]](Right(List.empty))) { (acc, row) =>
            acc.flatMap {
              case Left(error)   => IO.pure(Left(error))
              case Right(values) =>
                val id = ByteVector.view(row._1)
                runtime.run(loadRow(runtime, id)).map {
                  case Right(record) if !record.deleted => Right(values :+ record)
                  case Right(_)                         => Right(values)
                  case Left(_)                          => Right(values)
                }
            }
          }
      }

  /** Merge a batch from the primary device. Deletions are not applied here (ADR-0015): only present groups with a higher version win. */
  def merge(
    runtime: StoreRuntime,
    groups: Vector[(ByteVector, String, Long, Vector[Ed25519Public])],
    now: Long
  ): IO[Either[StorageError, Unit]] =
    runtime.run {
      groups.foldLeft(FC.pure(())) { (acc, group) =>
        acc.flatMap { _ =>
          val (id, name, version, members) = group
          for
            existing <- sql"SELECT version FROM contact_groups WHERE id = ${id.toArray}".query[Long].option
            apply    <- existing match
                          case Some(current) if current >= version => FC.pure(())
                          case _                                   =>
                            for
                              sealedBlob <- seal(runtime, id, version, name, deleted = false)
                              _          <- sql"""INSERT INTO contact_groups(id, sealed, version, created_at, updated_at)
                                            |VALUES (${id.toArray}, $sealedBlob, $version, $now, $now)
                                            |ON CONFLICT(id) DO UPDATE SET sealed = excluded.sealed, version = excluded.version, updated_at = excluded.updated_at""".stripMargin.update.run
                              _          <- sql"DELETE FROM contact_group_members WHERE group_id = ${id.toArray}".update.run
                              _          <-
                                members.foldLeft(FC.pure(())) { (inner, member) =>
                                  inner.flatMap(_ =>
                                    sql"INSERT INTO contact_group_members(group_id, user_pub) VALUES (${id.toArray}, ${member.bytes.toArray}) ON CONFLICT DO NOTHING".update.run
                                      .map(_ => ())
                                  )
                                }
                              _          <- Sql.writeMeta(highWaterKey(id), version)
                            yield ()
          yield apply
        }
      }
    }

  def snapshot(runtime: StoreRuntime): IO[Either[StorageError, List[ContactGroupRecord]]] = list(runtime)

  private def loadRow(runtime: StoreRuntime, id: ByteVector): ConnectionIO[ContactGroupRecord] =
    sql"SELECT sealed, version, created_at, updated_at FROM contact_groups WHERE id = ${id.toArray}"
      .query[(Array[Byte], Long, Long, Long)]
      .option
      .flatMap {
        case None      => FC.raiseError(new StoreAbort(StorageError.NotFound("group")))
        case Some(row) =>
          membersOf(id).flatMap(members => decode(runtime, id, row._1, row._2, row._3, row._4, members))
      }

  private def membersOf(id: ByteVector): ConnectionIO[Vector[Ed25519Public]] =
    sql"SELECT user_pub FROM contact_group_members WHERE group_id = ${id.toArray} ORDER BY user_pub"
      .query[Array[Byte]]
      .to[List]
      .flatMap(rows =>
        rows.foldLeft(FC.pure[Vector[Ed25519Public]](Vector.empty)) { (acc, raw) =>
          acc.flatMap { current =>
            Ed25519Public.from(ByteVector.view(raw)) match
              case Right(value) => FC.pure(current :+ value)
              case Left(_)      => FC.raiseError(new StoreAbort(StorageError.InvalidEnvelope))
          }
        }
      )

  private def decode(
    runtime: StoreRuntime,
    id: ByteVector,
    sealedBlob: Array[Byte],
    version: Long,
    createdAt: Long,
    updatedAt: Long,
    members: Vector[Ed25519Public]
  ): ConnectionIO[ContactGroupRecord] =
    for
      plain  <- fromEither(StoreCrypto.open(runtime.keys.groupKey, aad(id, version), sealedBlob))
      parsed <- FC.delay {
                  if plain.isEmpty then Left(StorageError.InvalidEnvelope)
                  else
                    val deleted = (plain(0) & 1) != 0
                    Right((new String(plain.drop(1).toArray, StandardCharsets.UTF_8), deleted))
                }
      record <- fromEither(parsed)
    yield ContactGroupRecord(id, record._1, version, members, createdAt, updatedAt, record._2)

  private def seal(
    runtime: StoreRuntime,
    id: ByteVector,
    version: Long,
    name: String,
    deleted: Boolean
  ): ConnectionIO[Array[Byte]] =
    for
      nonce      <- FC.delay(StoreCrypto.randomNonceUnsafe())
      payload     = ByteVector((if deleted then 1 else 0).toByte) ++ ByteVector.view(name.getBytes(StandardCharsets.UTF_8))
      sealedBlob <- fromEither(StoreCrypto.seal(runtime.keys.groupKey, nonce, aad(id, version), payload))
    yield sealedBlob

  private def aad(id: ByteVector, version: Long): ByteVector =
    StoreCrypto.aad("yochat-store/contact-group/v1", id, StoreCrypto.u64(version))

  private def validateName(name: String): Either[StorageError, String] =
    val clean = name.trim
    if clean.isEmpty || clean.length > 64 then Left(StorageError.InvalidArgument("group_name")) else Right(clean)

  private def fromEither[A](value: Either[StorageError, A]): ConnectionIO[A] =
    value match
      case Right(result) => FC.pure(result)
      case Left(error)   => FC.raiseError(new StoreAbort(error))
