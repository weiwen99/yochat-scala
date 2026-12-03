package yochat.store

import org.typelevel.doobie.*
import org.typelevel.doobie.free.connection as FC
import org.typelevel.doobie.implicits.*

/** Schema v10: S1–S5 plus the S6 group-chat tables (ADR-0018 §7, ADR-0019 §9, ADR-0020). */
private[store] object Schema:

  val Version: Long = 10L

  private val BaseTables = Vector("meta", "sessions", "messages", "contacts", "invitations", "conversations")
  private val V3Tables   = BaseTables ++ Vector("devices", "device_sync", "companion_messages")
  private val V4Tables   = V3Tables :+ "peer_device_lists"
  private val V5Tables   = V4Tables ++ Vector("delivery_receipts", "message_order")
  private val V6Tables   = V5Tables :+ "blocked_peers"
  private val V7Tables   = V6Tables ++ Vector("message_quotes", "companion_deletions", "contact_groups", "contact_group_members")

  private val V8Tables =
    V7Tables ++ Vector(
      "file_sends",
      "file_shares",
      "file_share_grants",
      "transfer_records",
      "transfer_progress",
      "mirror_contents",
      "mirror_registrations",
      "mirror_consents"
    )

  private val V9Tables =
    V8Tables ++ Vector(
      "groups",
      "group_ops",
      "group_invites",
      "group_blocks",
      "group_messages",
      "group_received",
      "group_author_clock",
      "group_watermarks",
      "group_join_baselines"
    )

  private val V10Tables = V9Tables :+ "group_global_blocks"

  def initialize: ConnectionIO[Unit] =
    for
      tables <- tableCount
      _      <- if tables == 0L then createSchema else validateSchema
    yield ()

  private def createSchema: ConnectionIO[Unit] =
    for
      _ <- sql"CREATE TABLE meta (key TEXT PRIMARY KEY NOT NULL, value INTEGER NOT NULL)".update.run
      _ <- sql"""CREATE TABLE sessions (
                 |  id BLOB PRIMARY KEY NOT NULL,
                 |  peer_user_pub BLOB NOT NULL,
                 |  peer_device_pub BLOB NOT NULL,
                 |  state BLOB NOT NULL,
                 |  state_version INTEGER NOT NULL,
                 |  generation INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE messages (
                 |  id INTEGER PRIMARY KEY AUTOINCREMENT,
                 |  conversation_id BLOB NOT NULL,
                 |  session_id BLOB NOT NULL,
                 |  author_pub BLOB NOT NULL,
                 |  device_pub BLOB NOT NULL,
                 |  seq INTEGER NOT NULL,
                 |  body BLOB NOT NULL,
                 |  wire BLOB NOT NULL,
                 |  state INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  attempts INTEGER NOT NULL DEFAULT 0,
                 |  sync_seq INTEGER NOT NULL DEFAULT 0,
                 |  UNIQUE(session_id, device_pub, seq)
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE contacts (
                 |  user_pub BLOB PRIMARY KEY NOT NULL,
                 |  sealed BLOB NOT NULL,
                 |  version INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE invitations (
                 |  id BLOB PRIMARY KEY NOT NULL,
                 |  sealed BLOB NOT NULL,
                 |  version INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE conversations (
                 |  id BLOB PRIMARY KEY NOT NULL,
                 |  peer_user_pub BLOB NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  last_applied_seq INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- createV3Tables
      _ <- createV4Tables
      _ <- createV5Tables
      _ <- createV6Tables
      _ <- createV7Tables
      _ <- createV8Tables
      _ <- createV9Tables
      _ <- createV10Tables
      _ <- sql"CREATE INDEX messages_conversation_order ON messages(conversation_id, author_pub, seq)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS sessions_peer_user_id ON sessions(peer_user_pub, id)".update.run
      _ <- sql"CREATE INDEX messages_sync_seq ON messages(sync_seq)".update.run
      _ <- writeMeta("schema_version", Version)
      _ <- writeMeta("lock-generation", 0L)
    yield ()

  private def validateSchema: ConnectionIO[Unit] =
    for
      version <- sql"SELECT value FROM meta WHERE key = 'schema_version'".query[Long].option
      _       <- version match
                   case Some(1L)  => baseTablesPresent.flatMap(_ => migrateFromOne)
                   case Some(2L)  => baseTablesPresent.flatMap(_ => migrateFromTwo)
                   case Some(3L)  => v3TablesPresent.flatMap(_ => migrateFromThree)
                   case Some(4L)  => v4TablesPresent.flatMap(_ => migrateFromFour)
                   case Some(5L)  => v5TablesPresent.flatMap(_ => migrateFromFive)
                   case Some(6L)  => v6TablesPresent.flatMap(_ => migrateFromSix)
                   case Some(7L)  => v7TablesPresent.flatMap(_ => migrateFromSeven)
                   case Some(8L)  => v8TablesPresent.flatMap(_ => migrateFromEight)
                   case Some(9L)  => v9TablesPresent.flatMap(_ => migrateFromNine)
                   case Some(10L) => v10TablesPresent
                   case Some(_)   => abort(StorageError.UnsupportedSchema)
                   case None      => abort(StorageError.UnsupportedSchema)
      _       <- ensureV8Indexes
      _       <- ensureV9Indexes
      lock    <- sql"SELECT value FROM meta WHERE key = 'lock-generation'".query[Long].option
      _       <- lock match
                   case Some(_) => FC.unit
                   case None    => abort(StorageError.MissingHighWater("lock-generation"))
    yield ()

  private def migrateFromOne: ConnectionIO[Unit] =
    for
      _ <- sql"ALTER TABLE messages ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0".update.run
      _ <- migrateFromTwo
    yield ()

  private def migrateFromTwo: ConnectionIO[Unit] =
    for
      _ <- createV3Tables
      _ <- createV4Tables
      _ <- createV5Tables
      _ <- createV6Tables
      _ <- sql"ALTER TABLE messages ADD COLUMN sync_seq INTEGER NOT NULL DEFAULT 0".update.run
      _ <- sql"CREATE INDEX messages_sync_seq ON messages(sync_seq)".update.run
      _ <- migrateFromSix
    yield ()

  private def createV3Tables: ConnectionIO[Unit] =
    for
      _ <- sql"""CREATE TABLE devices (
                 |  device_pub BLOB PRIMARY KEY NOT NULL,
                 |  user_pub BLOB NOT NULL,
                 |  role INTEGER NOT NULL,
                 |  name BLOB NOT NULL,
                 |  authorization BLOB NOT NULL,
                 |  version INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  revoked_at INTEGER,
                 |  join_epoch INTEGER NOT NULL,
                 |  join_manifest BLOB NOT NULL,
                 |  join_manifest_hash BLOB NOT NULL,
                 |  join_cursor_sync_seq INTEGER NOT NULL,
                 |  pairing_nonce BLOB,
                 |  request_hash BLOB,
                 |  fanout_pub BLOB
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE device_sync (
                 |  peer_device_pub BLOB PRIMARY KEY NOT NULL,
                 |  sync_root BLOB NOT NULL,
                 |  last_acked_sync_seq INTEGER NOT NULL,
                 |  last_batch_seq INTEGER NOT NULL,
                 |  last_batch_hash BLOB NOT NULL,
                 |  version INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE companion_messages (
                 |  source_id INTEGER PRIMARY KEY NOT NULL,
                 |  conversation_id BLOB NOT NULL,
                 |  author_pub BLOB NOT NULL,
                 |  device_pub BLOB NOT NULL,
                 |  seq INTEGER NOT NULL,
                 |  body BLOB NOT NULL,
                 |  state INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  sync_seq INTEGER NOT NULL,
                 |  logical_key BLOB
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX companion_messages_conversation_order ON companion_messages(conversation_id, seq, source_id)".update.run
      _ <- sql"CREATE INDEX companion_messages_sync_seq ON companion_messages(sync_seq)".update.run
    yield ()

  private def baseTablesPresent: ConnectionIO[Unit] =
    requiredTableCount(BaseTables).flatMap { count =>
      if count == BaseTables.size.toLong then FC.unit else abort(StorageError.UnsupportedSchema)
    }

  private def v3TablesPresent: ConnectionIO[Unit] =
    requiredTableCount(V3Tables).flatMap { count =>
      if count == V3Tables.size.toLong then FC.unit else abort(StorageError.UnsupportedSchema)
    }

  private def migrateFromThree: ConnectionIO[Unit] =
    for
      _ <- createV4Tables
      _ <- migrateFromFour
    yield ()

  private def v4TablesPresent: ConnectionIO[Unit] =
    requiredTableCount(V4Tables).flatMap { count =>
      if count == V4Tables.size.toLong then FC.unit else abort(StorageError.UnsupportedSchema)
    }

  private def migrateFromFour: ConnectionIO[Unit] =
    for
      _ <- addColumnIfMissing("devices", "fanout_pub", sql"ALTER TABLE devices ADD COLUMN fanout_pub BLOB".update.run.map(_ => ()))
      _ <- addColumnIfMissing(
             "companion_messages",
             "logical_key",
             sql"ALTER TABLE companion_messages ADD COLUMN logical_key BLOB".update.run.map(_ => ())
           )
      _ <- createV5Tables
      _ <- createV6Tables
      _ <-
        sql"CREATE UNIQUE INDEX IF NOT EXISTS companion_messages_logical_key ON companion_messages(logical_key) WHERE logical_key IS NOT NULL".update.run
      _ <- migrateFromSix
    yield ()

  private def addColumnIfMissing(table: String, column: String, alter: => ConnectionIO[Unit]): ConnectionIO[Unit] =
    sql"SELECT count(*) FROM pragma_table_info($table) WHERE name = $column".query[Long].unique.flatMap {
      case 0L => alter
      case _  => FC.unit
    }

  private def v5TablesPresent: ConnectionIO[Unit] =
    requiredTableCount(V5Tables).flatMap { count =>
      if count == V5Tables.size.toLong then FC.unit else abort(StorageError.UnsupportedSchema)
    }

  private def migrateFromFive: ConnectionIO[Unit] =
    for
      _ <- createV6Tables
      _ <- migrateFromSix
    yield ()

  private def v6TablesPresent: ConnectionIO[Unit] =
    requiredTableCount(V6Tables).flatMap { count =>
      if count == V6Tables.size.toLong then FC.unit else abort(StorageError.UnsupportedSchema)
    }

  private def migrateFromSix: ConnectionIO[Unit] =
    for
      _ <- createV7Tables
      _ <- migrateFromSeven
    yield ()

  private def v7TablesPresent: ConnectionIO[Unit] =
    requiredTableCount(V7Tables).flatMap { count =>
      if count == V7Tables.size.toLong then FC.unit else abort(StorageError.UnsupportedSchema)
    }

  private def migrateFromSeven: ConnectionIO[Unit] =
    for
      _ <- createV8Tables
      _ <- createV9Tables
      _ <- createV10Tables
      _ <- writeMeta("schema_version", Version)
    yield ()

  private def migrateFromEight: ConnectionIO[Unit] =
    for
      _ <- createV9Tables
      _ <- createV10Tables
      _ <- writeMeta("schema_version", Version)
    yield ()

  private def migrateFromNine: ConnectionIO[Unit] =
    for
      _ <- createV10Tables
      _ <- writeMeta("schema_version", Version)
    yield ()

  private def ensureV8Indexes: ConnectionIO[Unit] =
    for
      _ <- sql"CREATE INDEX IF NOT EXISTS file_shares_device_created ON file_shares(device_pub, created_at)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS transfer_progress_updated ON transfer_progress(updated_at)".update.run
    yield ()

  private def v8TablesPresent: ConnectionIO[Unit] =
    requiredTableCount(V8Tables).flatMap { count =>
      if count == V8Tables.size.toLong then FC.unit else abort(StorageError.UnsupportedSchema)
    }

  private def v9TablesPresent: ConnectionIO[Unit] =
    requiredTableCount(V9Tables).flatMap { count =>
      if count == V9Tables.size.toLong then FC.unit else abort(StorageError.UnsupportedSchema)
    }

  private def v10TablesPresent: ConnectionIO[Unit] =
    requiredTableCount(V10Tables).flatMap { count =>
      if count == V10Tables.size.toLong then FC.unit else abort(StorageError.UnsupportedSchema)
    }

  private def ensureV9Indexes: ConnectionIO[Unit] =
    for
      _ <- sql"CREATE INDEX IF NOT EXISTS group_ops_order ON group_ops(group_id, lamport, op_id)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_invites_group ON group_invites(group_id, direction)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_invites_peer ON group_invites(peer_user_pub, state)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_messages_group ON group_messages(group_id, author_seq, message_id)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_messages_author ON group_messages(group_id, author_pub, author_seq)".update.run
      _ <-
        sql"CREATE UNIQUE INDEX IF NOT EXISTS group_messages_inbound ON group_messages(group_id, author_pub, device_pub, author_seq) WHERE direction = 1".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_received_message ON group_received(message_id)".update.run
    yield ()

  private def createV9Tables: ConnectionIO[Unit] =
    for
      _ <- sql"""CREATE TABLE IF NOT EXISTS groups (
                 |  id BLOB PRIMARY KEY NOT NULL,
                 |  owner_pub BLOB NOT NULL,
                 |  sealed_name BLOB NOT NULL,
                 |  version INTEGER NOT NULL,
                 |  dissolved INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS group_ops (
                 |  group_id BLOB NOT NULL,
                 |  op_id BLOB NOT NULL,
                 |  author_pub BLOB NOT NULL,
                 |  lamport INTEGER NOT NULL,
                 |  sealed_op BLOB NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  PRIMARY KEY (group_id, op_id)
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_ops_order ON group_ops(group_id, lamport, op_id)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS group_invites (
                 |  invite_id BLOB PRIMARY KEY NOT NULL,
                 |  group_id BLOB NOT NULL,
                 |  direction INTEGER NOT NULL,
                 |  peer_user_pub BLOB NOT NULL,
                 |  state INTEGER NOT NULL,
                 |  sealed_meta BLOB NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_invites_group ON group_invites(group_id, direction)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_invites_peer ON group_invites(peer_user_pub, state)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS group_blocks (
                 |  group_id BLOB NOT NULL,
                 |  user_pub BLOB NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  PRIMARY KEY (group_id, user_pub)
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS group_messages (
                 |  message_id INTEGER PRIMARY KEY NOT NULL,
                 |  group_id BLOB NOT NULL,
                 |  author_pub BLOB NOT NULL,
                 |  device_pub BLOB NOT NULL,
                 |  author_seq INTEGER NOT NULL,
                 |  kind INTEGER NOT NULL,
                 |  direction INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_messages_group ON group_messages(group_id, author_seq, message_id)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_messages_author ON group_messages(group_id, author_pub, author_seq)".update.run
      _ <- sql"""CREATE UNIQUE INDEX IF NOT EXISTS group_messages_inbound
                 |ON group_messages(group_id, author_pub, device_pub, author_seq) WHERE direction = 1""".stripMargin.update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS group_received (
                 |  group_id BLOB NOT NULL,
                 |  author_pub BLOB NOT NULL,
                 |  device_pub BLOB NOT NULL,
                 |  author_seq INTEGER NOT NULL,
                 |  message_id INTEGER NOT NULL,
                 |  received_at INTEGER NOT NULL,
                 |  PRIMARY KEY (group_id, author_pub, device_pub, author_seq)
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS group_received_message ON group_received(message_id)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS group_author_clock (
                 |  group_id BLOB NOT NULL,
                 |  user_pub BLOB NOT NULL,
                 |  next_seq INTEGER NOT NULL,
                 |  PRIMARY KEY (group_id, user_pub)
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS group_watermarks (
                 |  group_id BLOB NOT NULL,
                 |  user_pub BLOB NOT NULL,
                 |  baseline_seq INTEGER NOT NULL,
                 |  PRIMARY KEY (group_id, user_pub)
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS group_join_baselines (
                 |  group_id BLOB NOT NULL,
                 |  member_pub BLOB NOT NULL,
                 |  self_seq INTEGER NOT NULL,
                 |  PRIMARY KEY (group_id, member_pub)
                 |)""".stripMargin.update.run
    yield ()

  /** ADR-0020: a group-global block is separate from the S4 `blocked_peers` transport block, so a blocked member's membership control messages
    * still arrive and the member set cannot diverge just because one member blocked another.
    */
  private def createV10Tables: ConnectionIO[Unit] =
    sql"""CREATE TABLE IF NOT EXISTS group_global_blocks (
         |  user_pub BLOB PRIMARY KEY NOT NULL,
         |  created_at INTEGER NOT NULL
         |)""".stripMargin.update.run.map(_ => ())

  private def createV8Tables: ConnectionIO[Unit] =
    for
      _ <- sql"""CREATE TABLE IF NOT EXISTS file_sends (
                 |  send_id BLOB NOT NULL,
                 |  message_id INTEGER NOT NULL,
                 |  conversation_id BLOB NOT NULL,
                 |  direction INTEGER NOT NULL,
                 |  peer_user_pub BLOB NOT NULL,
                 |  peer_device_pub BLOB NOT NULL,
                 |  status INTEGER NOT NULL,
                 |  expires_at INTEGER NOT NULL,
                 |  revision INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL,
                 |  content_tag BLOB NOT NULL,
                 |  sealed_meta BLOB NOT NULL,
                 |  sealed_chunk_hashes BLOB,
                 |  PRIMARY KEY (direction, peer_device_pub, send_id)
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS file_sends_message ON file_sends(message_id)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS file_sends_content ON file_sends(content_tag, direction)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS file_shares (
                 |  share_id BLOB PRIMARY KEY NOT NULL,
                 |  device_pub BLOB NOT NULL,
                 |  status INTEGER NOT NULL,
                 |  expires_at INTEGER,
                 |  created_at INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL,
                 |  sealed_meta BLOB NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS file_shares_device ON file_shares(device_pub, status)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS file_shares_device_created ON file_shares(device_pub, created_at)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS file_share_grants (
                 |  share_id BLOB NOT NULL,
                 |  scope_kind INTEGER NOT NULL,
                 |  scope_id BLOB NOT NULL,
                 |  PRIMARY KEY (share_id, scope_kind, scope_id)
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS file_share_grants_scope ON file_share_grants(scope_kind, scope_id)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS transfer_records (
                 |  id INTEGER PRIMARY KEY AUTOINCREMENT,
                 |  download_id BLOB,
                 |  direction INTEGER NOT NULL,
                 |  kind INTEGER NOT NULL,
                 |  content_tag BLOB,
                 |  peer_user_pub BLOB NOT NULL,
                 |  peer_device_pub BLOB NOT NULL,
                 |  started_at INTEGER NOT NULL,
                 |  ended_at INTEGER,
                 |  bytes INTEGER NOT NULL DEFAULT 0,
                 |  outcome INTEGER NOT NULL,
                 |  error_code TEXT
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS transfer_records_content ON transfer_records(content_tag, started_at)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS transfer_records_peer ON transfer_records(peer_user_pub, started_at)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS transfer_records_started ON transfer_records(started_at)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS transfer_records_download ON transfer_records(download_id, peer_device_pub)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS transfer_progress (
                 |  download_id BLOB PRIMARY KEY NOT NULL,
                 |  content_tag BLOB NOT NULL,
                 |  received_bitmap BLOB NOT NULL,
                 |  updated_at INTEGER NOT NULL,
                 |  sealed_temp BLOB NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS transfer_progress_updated ON transfer_progress(updated_at)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS mirror_contents (
                 |  content_tag BLOB NOT NULL,
                 |  mirror_device_pub BLOB NOT NULL,
                 |  source_device_pub BLOB NOT NULL,
                 |  status INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL,
                 |  sealed_meta BLOB NOT NULL,
                 |  PRIMARY KEY (content_tag, mirror_device_pub, source_device_pub)
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS mirror_contents_status ON mirror_contents(mirror_device_pub, status)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS mirror_registrations (
                 |  content_tag BLOB NOT NULL,
                 |  mirror_device_pub BLOB NOT NULL,
                 |  source_device_pub BLOB NOT NULL,
                 |  decision INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL,
                 |  PRIMARY KEY (content_tag, mirror_device_pub, source_device_pub)
                 |)""".stripMargin.update.run
      _ <-
        sql"CREATE INDEX IF NOT EXISTS mirror_registrations_source ON mirror_registrations(source_device_pub, content_tag, decision)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS mirror_consents (
                 |  content_tag BLOB NOT NULL,
                 |  mirror_device_pub BLOB NOT NULL,
                 |  requester_user_pub BLOB NOT NULL,
                 |  requester_device_pub BLOB NOT NULL,
                 |  decision INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL,
                 |  PRIMARY KEY (content_tag, mirror_device_pub, requester_user_pub, requester_device_pub)
                 |)""".stripMargin.update.run
    yield ()

  private def createV7Tables: ConnectionIO[Unit] =
    for
      _ <- sql"""CREATE TABLE IF NOT EXISTS message_quotes (
                 |  reply_message_id INTEGER PRIMARY KEY NOT NULL,
                 |  quoted_conversation_id BLOB NOT NULL,
                 |  quoted_author_pub BLOB NOT NULL,
                 |  quoted_device_pub BLOB NOT NULL,
                 |  quoted_seq INTEGER NOT NULL,
                 |  sealed_excerpt BLOB NOT NULL,
                 |  created_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <-
        sql"CREATE INDEX IF NOT EXISTS message_quotes_target ON message_quotes(quoted_conversation_id, quoted_device_pub, quoted_seq)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS companion_deletions (
                 |  conversation_id BLOB NOT NULL,
                 |  device_pub BLOB NOT NULL,
                 |  seq INTEGER NOT NULL,
                 |  received_at INTEGER NOT NULL,
                 |  state TEXT NOT NULL,
                 |  PRIMARY KEY (conversation_id, device_pub, seq)
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS companion_deletions_state ON companion_deletions(state, received_at)".update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS contact_groups (
                 |  id BLOB PRIMARY KEY NOT NULL,
                 |  sealed BLOB NOT NULL,
                 |  version INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS contact_group_members (
                 |  group_id BLOB NOT NULL,
                 |  user_pub BLOB NOT NULL,
                 |  PRIMARY KEY (group_id, user_pub)
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS contact_group_members_user ON contact_group_members(user_pub)".update.run
    yield ()

  private def createV6Tables: ConnectionIO[Unit] =
    for
      _ <- sql"""CREATE TABLE IF NOT EXISTS blocked_peers (
                 |  user_pub BLOB PRIMARY KEY NOT NULL,
                 |  version INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL
                 |)""".stripMargin.update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS conversations_peer_user_id ON conversations(peer_user_pub, id)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS sessions_peer_user_id ON sessions(peer_user_pub, id)".update.run
    yield ()

  private def createV4Tables: ConnectionIO[Unit] =
    sql"""CREATE TABLE IF NOT EXISTS peer_device_lists (
       |  user_pub BLOB PRIMARY KEY NOT NULL,
       |  version INTEGER NOT NULL,
       |  payload BLOB NOT NULL,
       |  received_at INTEGER NOT NULL
       |)""".stripMargin.update.run.flatMap(_ => FC.unit)

  private def createV5Tables: ConnectionIO[Unit] =
    for
      _ <- sql"""CREATE TABLE IF NOT EXISTS delivery_receipts (
                 |  conversation_id BLOB NOT NULL,
                 |  author_device BLOB NOT NULL,
                 |  author_seq INTEGER NOT NULL,
                 |  recipient_device BLOB NOT NULL,
                 |  logical_key BLOB NOT NULL,
                 |  state INTEGER NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  updated_at INTEGER NOT NULL,
                 |  attempts INTEGER NOT NULL,
                 |  PRIMARY KEY (conversation_id, author_device, author_seq, recipient_device)
                 |)""".stripMargin.update.run
      _ <- sql"""CREATE TABLE IF NOT EXISTS message_order (
                 |  conversation_id BLOB NOT NULL,
                 |  author_device BLOB NOT NULL,
                 |  author_seq INTEGER NOT NULL,
                 |  logical_key BLOB NOT NULL,
                 |  lamport INTEGER NOT NULL,
                 |  deps BLOB NOT NULL,
                 |  created_at INTEGER NOT NULL,
                 |  PRIMARY KEY (logical_key)
                 |)""".stripMargin.update.run
      _ <-
        sql"CREATE INDEX IF NOT EXISTS message_order_conversation ON message_order(conversation_id, lamport, author_device, author_seq)".update.run
      _ <- sql"CREATE INDEX IF NOT EXISTS delivery_receipts_pending ON delivery_receipts(state, updated_at)".update.run
      _ <-
        sql"CREATE UNIQUE INDEX IF NOT EXISTS companion_messages_logical_key ON companion_messages(logical_key) WHERE logical_key IS NOT NULL".update.run
    yield ()

  private def tableCount: ConnectionIO[Long] =
    sql"SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'".query[Long].unique

  private def requiredTableCount(names: Vector[String]): ConnectionIO[Long] =
    names.foldLeft(FC.pure(0L)) { (acc, name) =>
      acc.flatMap { total =>
        sql"SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = $name".query[Long].unique.map(total + _)
      }
    }

  private def writeMeta(key: String, value: Long): ConnectionIO[Unit] =
    sql"INSERT INTO meta(key, value) VALUES ($key, $value) ON CONFLICT(key) DO UPDATE SET value = excluded.value".update.run.flatMap { changed =>
      if changed == 1 then FC.unit else abort(StorageError.StorageFailure)
    }

  private def abort[A](error: StorageError): ConnectionIO[A] =
    FC.raiseError(new StoreAbort(error))
