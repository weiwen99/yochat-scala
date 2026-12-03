package yochat.ui

import ujson.Value

final case class Identity(userId: String, deviceId: String):
  def shortUser: String   = userId.take(8)
  def shortDevice: String = deviceId.take(8)

final case class Relay(online: Boolean, host: String, port: Int)

final case class PeerDevice(
  devicePub: String,
  role: String,
  name: String,
  revokedAt: Option[Long]
)

final case class Contact(
  userPub: String,
  devicePub: String,
  displayName: String,
  channelLabel: String,
  channelAccount: String,
  peerChannelAccount: Option[String],
  alias: Option[String],
  note: Option[String],
  safetyCode: String,
  safetyVerified: Boolean,
  confirmation: String,
  conversationId: Option[String],
  lastMessage: String,
  lastMessageAt: Long,
  blocked: Boolean,
  recreated: Boolean,
  devices: Vector[PeerDevice] = Vector.empty
)

final case class BlockedPeer(userPub: String, displayName: String)

final case class LateArrival(messageId: Long, conversationId: String)

final case class Conversation(
  id: String,
  peerUserPub: String,
  peerName: String,
  lastMessage: String,
  lastMessageAt: Long,
  unread: Boolean,
  waiting: Boolean,
  buffered: Int
)

final case class ChatGroupMember(userPub: String, role: String, displayName: String)

final case class ChatGroup(
  id: String,
  name: String,
  owner: String,
  selfRole: String,
  memberCount: Int,
  dissolved: Boolean,
  lastMessageAt: Long,
  members: Vector[ChatGroupMember],
  blocked: Vector[String] = Vector.empty,
  globalBlocked: Vector[String] = Vector.empty
)

final case class GroupChatMessage(
  messageId: Long,
  groupId: String,
  author: String,
  authorName: String,
  device: String,
  authorSeq: Long,
  body: String,
  state: String,
  createdAt: Long,
  mine: Boolean
)

final case class GroupEventView(kind: String, actor: String, target: String, role: String, name: String, at: Long)

final case class GroupGap(author: String, device: String, seqs: Vector[Long], count: Int)

final case class GroupView(
  group: ChatGroup,
  messages: Vector[GroupChatMessage],
  events: Vector[GroupEventView],
  gaps: Vector[GroupGap]
)

final case class GroupInvite(inviteId: String, groupId: String, inviter: String, expiresAt: Long, state: String)

final case class Invitation(
  id: String,
  direction: String,
  lifecycle: String,
  text: String,
  channelLabel: String,
  channelAccount: String,
  peerAccount: String,
  expectedAccount: Option[String],
  note: String,
  expiresAt: Long
)

final case class Session(id: String, conversationId: String, peerDevicePub: String, phase: String, nextSeq: Long)

final case class Device(
  devicePub: String,
  role: String,
  name: String,
  version: Long,
  revokedAt: Option[Long],
  joinEpoch: Long,
  lastSyncSeq: Long
)

final case class PairingInspection(
  devicePub: String,
  name: String,
  fingerprint: String,
  confirmation: String,
  expiresAt: Long
)

final case class SearchHit(
  messageId: Long,
  conversationId: String,
  author: String,
  peerName: String,
  snippet: String,
  createdAt: Long
)

final case class SearchResults(hits: Vector[SearchHit], scanned: Int, truncated: Boolean)

object SearchResults:

  val empty: SearchResults = SearchResults(Vector.empty, 0, false)

final case class Lock(locked: Boolean, generation: Long)

final case class AppState(
  unlocked: Boolean,
  readOnly: Boolean,
  instanceExists: Boolean,
  identity: Option[Identity],
  relay: Relay,
  fatal: Option[String],
  notification: Option[String],
  lock: Lock,
  contacts: Vector[Contact],
  conversations: Vector[Conversation],
  invitations: Vector[Invitation],
  sessions: Vector[Session],
  blockedPeers: Vector[BlockedPeer] = Vector.empty,
  lateArrival: Option[LateArrival] = None,
  groups: Vector[ContactGroup] = Vector.empty,
  chatGroups: Vector[ChatGroup] = Vector.empty,
  groupInvites: Vector[GroupInvite] = Vector.empty,
  recoveryPending: Boolean = false,
  recoveryFilePresent: Boolean = false,
  recoveryRestored: Boolean = false
):

  def contactFor(conversation: Conversation): Option[Contact] =
    contacts.find(_.userPub == conversation.peerUserPub)

  def conversationFor(contact: Contact): Option[Conversation] =
    contact.conversationId.flatMap(id => conversations.find(_.id == id))

  def activeConversation: Option[Conversation] = conversations.headOption

object AppState:

  val empty: AppState = AppState(
    unlocked = false,
    readOnly = false,
    instanceExists = false,
    identity = None,
    relay = Relay(online = false, host = "127.0.0.1", port = 7654),
    fatal = None,
    notification = None,
    lock = Lock(locked = true, generation = 0L),
    contacts = Vector.empty,
    conversations = Vector.empty,
    invitations = Vector.empty,
    sessions = Vector.empty,
    blockedPeers = Vector.empty,
    lateArrival = None,
    groups = Vector.empty,
    chatGroups = Vector.empty,
    groupInvites = Vector.empty,
    recoveryPending = false,
    recoveryFilePresent = false,
    recoveryRestored = false
  )

final case class QuoteRef(excerpt: String, device: String, seq: Long)

final case class PendingDeletion(conversationId: String, devicePub: String, seq: Long)

final case class ContactGroup(id: String, name: String, version: Long, members: Vector[String])

final case class FileCard(
  sendId: String,
  displayName: String,
  size: Long,
  expiresAt: Long,
  revision: Long,
  status: String,
  copy: Boolean,
  direction: String,
  readOnly: Boolean = false
)

final case class DownloadInfo(
  downloadId: String,
  contentId: String,
  displayName: String,
  size: Long,
  receivedChunks: Int,
  chunkCount: Int,
  bytes: Long,
  state: String,
  error: Option[String],
  sources: Int,
  path: Option[String]
)

final case class ShareInfo(shareId: String, displayName: String, kind: String, status: String, size: Option[Long], expiresAt: Option[Long])

final case class BrowseEntryView(name: String, isDir: Boolean, size: Long)
final case class BrowseView(entries: Vector[BrowseEntryView], next: Option[String], skipped: Int)

final case class FileStats(rejected: Long, queued: Long, activeTransfers: Vector[ActiveTransfer], consents: Vector[ConsentInfo])

final case class ActiveTransfer(
  transferId: String,
  peerUser: String,
  peerDevice: String,
  bytes: Long,
  rate: Long,
  relativePath: String,
  startedAt: Long,
  network: String
)

final case class ConsentInfo(id: String, contentTag: String, requesterUser: String, requesterDevice: String, displayName: String, size: Long)

final case class ChatMessage(
  id: Long,
  conversationId: String,
  author: String,
  body: String,
  state: String,
  createdAt: Long,
  seq: Long,
  quote: Option[QuoteRef] = None,
  file: Option[FileCard] = None
)

object Json:

  def parseState(value: Value): AppState =
    AppState(
      unlocked = bool(value, "unlocked").getOrElse(false),
      readOnly = bool(value, "readOnly").getOrElse(false),
      instanceExists = bool(value, "instanceExists").getOrElse(false),
      identity = field(value, "identity").flatMap(parseIdentity),
      relay = field(value, "relay").map(parseRelay).getOrElse(Relay(false, "127.0.0.1", 7654)),
      fatal = string(value, "fatal"),
      notification = string(value, "notification"),
      lock = field(value, "lock").map(parseLock).getOrElse(Lock(locked = true, generation = 0L)),
      contacts = array(value, "contacts").flatMap(parseContact),
      conversations = array(value, "conversations").flatMap(parseConversation),
      invitations = array(value, "invitations").flatMap(parseInvitation),
      sessions = array(value, "sessions").flatMap(parseSession),
      blockedPeers = array(value, "blockedPeers").flatMap(parseBlockedPeer),
      lateArrival = field(value, "lateArrival").flatMap(parseLateArrival),
      groups = array(value, "groups").flatMap(parseGroup),
      chatGroups = array(value, "chatGroups").flatMap(parseChatGroup),
      groupInvites = array(value, "groupInvites").flatMap(parseGroupInvite),
      recoveryPending = bool(value, "recoveryPending").getOrElse(false),
      recoveryFilePresent = bool(value, "recoveryFilePresent").getOrElse(false),
      recoveryRestored = bool(value, "recoveryRestored").getOrElse(false)
    )

  /** Returns None when the response carries no group header: a read failure must not turn into a fabricated empty group. */
  def parseGroupView(value: Value): Option[GroupView] =
    field(value, "group").flatMap(parseChatGroup).map { group =>
      GroupView(
        group = group,
        messages = array(value, "messages").flatMap(parseGroupMessage),
        events = array(value, "events").flatMap(parseGroupEvent),
        gaps = array(value, "gaps").flatMap(parseGroupGap)
      )
    }

  private def parseChatGroup(value: Value): Option[ChatGroup] =
    for
      id   <- string(value, "id")
      name <- string(value, "name")
    yield ChatGroup(
      id,
      name,
      string(value, "owner").getOrElse(""),
      string(value, "selfRole").getOrElse("none"),
      int(value, "memberCount").getOrElse(0),
      bool(value, "dissolved").getOrElse(false),
      long(value, "lastMessageAt").getOrElse(0L),
      array(value, "members").flatMap { item =>
        string(item, "userPub").map(user =>
          ChatGroupMember(user, string(item, "role").getOrElse("member"), string(item, "displayName").getOrElse(user.take(8)))
        )
      },
      blocked = stringArray(value, "blocked"),
      globalBlocked = stringArray(value, "globalBlocked")
    )

  private def stringArray(value: Value, name: String): Vector[String] =
    array(value, name).collect { case ujson.Str(text) => text }

  private def parseGroupMessage(value: Value): Option[GroupChatMessage] =
    for
      id    <- long(value, "messageId")
      group <- string(value, "groupId")
      body  <- string(value, "body")
    yield GroupChatMessage(
      id,
      group,
      string(value, "author").getOrElse(""),
      string(value, "authorName").getOrElse(""),
      string(value, "device").getOrElse(""),
      long(value, "authorSeq").getOrElse(0L),
      body,
      string(value, "state").getOrElse("received"),
      long(value, "createdAt").getOrElse(0L),
      bool(value, "mine").getOrElse(false)
    )

  private def parseGroupEvent(value: Value): Option[GroupEventView] =
    string(value, "kind").map(kind =>
      GroupEventView(
        kind,
        string(value, "actor").getOrElse(""),
        string(value, "target").getOrElse(""),
        string(value, "role").getOrElse(""),
        string(value, "name").getOrElse(""),
        long(value, "at").getOrElse(0L)
      )
    )

  private def parseGroupGap(value: Value): Option[GroupGap] =
    string(value, "author").map(author =>
      GroupGap(
        author,
        string(value, "device").getOrElse(""),
        array(value, "seqs").flatMap(item => item match { case ujson.Num(number) => Some(number.toLong); case _ => None }),
        int(value, "count").getOrElse(0)
      )
    )

  private def parseGroupInvite(value: Value): Option[GroupInvite] =
    for
      id    <- string(value, "inviteId")
      group <- string(value, "groupId")
    yield GroupInvite(
      id,
      group,
      string(value, "inviter").getOrElse(""),
      long(value, "expiresAt").getOrElse(0L),
      string(value, "state").getOrElse("pending")
    )

  private def parseGroup(value: Value): Option[ContactGroup] =
    for
      id      <- string(value, "id")
      name    <- string(value, "name")
      version <- long(value, "version")
      members  = array(value, "members").collect { case ujson.Str(member) => member }
    yield ContactGroup(id, name, version, members)

  def parseDevices(value: Value): Vector[Device] =
    array(value, "devices").flatMap { item =>
      for
        device <- string(item, "devicePub")
        role   <- string(item, "role")
        name   <- string(item, "name")
      yield Device(
        device,
        role,
        name,
        long(item, "version").getOrElse(0L),
        long(item, "revokedAt"),
        long(item, "joinEpoch").getOrElse(0L),
        long(item, "lastSyncSeq").getOrElse(0L)
      )
    }

  def parsePairingInspection(value: Value): Option[PairingInspection] =
    for
      device       <- string(value, "devicePub")
      name         <- string(value, "name")
      fingerprint  <- string(value, "fingerprint")
      confirmation <- string(value, "confirmation")
    yield PairingInspection(device, name, fingerprint, confirmation, long(value, "expiresAt").getOrElse(0L))

  def parseMessages(value: Value): Vector[ChatMessage] =
    array(value, "messages") match
      case values if values.nonEmpty => values.flatMap(parseMessage)
      case _                         => arrayValue(value).flatMap(parseMessage)

  def parseSearch(value: Value): SearchResults =
    SearchResults(
      hits = array(value, "results").flatMap(parseSearchHit),
      scanned = int(value, "scanned").getOrElse(0),
      truncated = bool(value, "truncated").getOrElse(false)
    )

  private def parseSearchHit(value: Value): Option[SearchHit] =
    for
      messageId      <- long(value, "messageId")
      conversationId <- string(value, "conversationId")
      snippet        <- string(value, "snippet")
    yield SearchHit(
      messageId,
      conversationId,
      string(value, "author").getOrElse("peer"),
      string(value, "peerName").getOrElse(""),
      snippet,
      long(value, "createdAt").getOrElse(0L)
    )

  def errorCode(value: Value): Option[String] =
    string(value, "error")

  private def parseIdentity(value: Value): Option[Identity] =
    for
      user   <- string(value, "userId")
      device <- string(value, "deviceId")
    yield Identity(user, device)

  private def parseRelay(value: Value): Relay =
    Relay(
      online = bool(value, "online").getOrElse(false),
      host = string(value, "host").getOrElse("127.0.0.1"),
      port = int(value, "port").getOrElse(7654)
    )

  private def parseLock(value: Value): Lock =
    Lock(bool(value, "locked").getOrElse(true), long(value, "generation").getOrElse(0L))

  private def parseContact(value: Value): Option[Contact] =
    for
      user   <- string(value, "userPub")
      device <- string(value, "devicePub")
      name   <- string(value, "displayName")
    yield Contact(
      user,
      device,
      name,
      string(value, "channelLabel").getOrElse(""),
      string(value, "channelAccount").getOrElse(""),
      string(value, "peerChannelAccount"),
      string(value, "alias"),
      string(value, "note"),
      string(value, "safetyCode").getOrElse(""),
      bool(value, "safetyVerified").getOrElse(false),
      string(value, "confirmation").getOrElse("pending"),
      string(value, "conversationId"),
      string(value, "lastMessage").getOrElse(""),
      long(value, "lastMessageAt").getOrElse(0L),
      bool(value, "blocked").getOrElse(false),
      bool(value, "recreated").getOrElse(false),
      value.obj.get("devices").toVector.flatMap(_.arr).flatMap(parsePeerDevice)
    )

  private def parseBlockedPeer(value: Value): Option[BlockedPeer] =
    string(value, "userPub").map(user => BlockedPeer(user, string(value, "displayName").getOrElse(user.take(8))))

  private def parseLateArrival(value: Value): Option[LateArrival] =
    for
      messageId      <- long(value, "messageId")
      conversationId <- string(value, "conversationId")
    yield LateArrival(messageId, conversationId)

  private def parsePeerDevice(value: Value): Option[PeerDevice] =
    string(value, "devicePub").map(device =>
      PeerDevice(
        device,
        string(value, "role").getOrElse("companion"),
        string(value, "name").getOrElse(""),
        long(value, "revokedAt")
      )
    )

  private def parseConversation(value: Value): Option[Conversation] =
    for
      id   <- string(value, "id")
      peer <- string(value, "peerUserPub")
      name <- string(value, "peerName")
    yield Conversation(
      id,
      peer,
      name,
      string(value, "lastMessage").getOrElse(""),
      long(value, "lastMessageAt").getOrElse(0L),
      bool(value, "unread").getOrElse(false),
      bool(value, "waiting").getOrElse(false),
      int(value, "buffered").getOrElse(0)
    )

  private def parseInvitation(value: Value): Option[Invitation] =
    for
      id   <- string(value, "id")
      text <- string(value, "text")
    yield Invitation(
      id,
      string(value, "direction").getOrElse("issued"),
      string(value, "lifecycle").getOrElse("issued"),
      text,
      string(value, "channelLabel").getOrElse(""),
      string(value, "channelAccount").getOrElse(""),
      string(value, "peerAccount").getOrElse(""),
      string(value, "expectedAccount"),
      string(value, "note").getOrElse(""),
      long(value, "expiresAt").getOrElse(0L)
    )

  private def parseSession(value: Value): Option[Session] =
    for
      id   <- string(value, "id")
      conv <- string(value, "conversationId")
    yield Session(
      id,
      conv,
      string(value, "peerDevicePub").getOrElse(""),
      string(value, "phase").getOrElse("read-only"),
      long(value, "nextSeq").getOrElse(1L)
    )

  private def parseMessage(value: Value): Option[ChatMessage] =
    for
      id   <- long(value, "id")
      conv <- string(value, "conversationId")
      body <- string(value, "body")
    yield ChatMessage(
      id,
      conv,
      string(value, "author").getOrElse("peer"),
      body,
      string(value, "state").getOrElse("received"),
      long(value, "createdAt").getOrElse(0L),
      long(value, "seq").getOrElse(0L),
      field(value, "quote").flatMap(parseQuote),
      field(value, "file").flatMap(parseFileCard)
    )

  private def parseFileCard(value: Value): Option[FileCard] =
    for
      sendId <- string(value, "sendId")
      name   <- string(value, "displayName")
    yield FileCard(
      sendId,
      name,
      long(value, "size").getOrElse(0L),
      long(value, "expiresAt").getOrElse(0L),
      long(value, "revision").getOrElse(0L),
      string(value, "status").getOrElse("Active"),
      bool(value, "copy").getOrElse(false),
      string(value, "direction").getOrElse("Inbound"),
      bool(value, "readOnly").getOrElse(false)
    )

  def parseDownloads(value: Value): Vector[DownloadInfo] =
    arrayValue(value).flatMap { item =>
      for
        downloadId <- string(item, "downloadId")
        state      <- string(item, "state")
      yield DownloadInfo(
        downloadId,
        string(item, "contentId").getOrElse(""),
        string(item, "displayName").getOrElse("文件"),
        long(item, "size").getOrElse(0L),
        int(item, "receivedChunks").getOrElse(0),
        int(item, "chunkCount").getOrElse(0),
        long(item, "bytes").getOrElse(0L),
        state,
        string(item, "error"),
        int(item, "sources").getOrElse(1),
        string(item, "path")
      )
    }

  def parseShares(value: Value): Vector[ShareInfo] =
    arrayValue(value).flatMap { item =>
      for shareId <- string(item, "shareId")
      yield ShareInfo(
        shareId,
        string(item, "displayName").getOrElse("共享"),
        string(item, "kind").getOrElse("dir"),
        string(item, "status").getOrElse("Active"),
        long(item, "size"),
        long(item, "expiresAt")
      )
    }

  def parseBrowse(value: Value): BrowseView =
    BrowseView(
      array(value, "entries").map(item =>
        BrowseEntryView(string(item, "name").getOrElse(""), bool(item, "isDir").getOrElse(false), long(item, "size").getOrElse(0L))
      ),
      string(value, "next"),
      int(value, "skipped").getOrElse(0)
    )

  def parseFileStats(value: Value): FileStats =
    val active = array(value, "activeTransfers").flatMap { item =>
      for transferId <- string(item, "transferId")
      yield ActiveTransfer(
        transferId,
        string(item, "peerUser").getOrElse(""),
        string(item, "peerDevice").getOrElse(""),
        long(item, "bytes").getOrElse(0L),
        long(item, "rate").getOrElse(0L),
        string(item, "relativePath").getOrElse(""),
        long(item, "startedAt").getOrElse(0L),
        string(item, "network").getOrElse("经中继 · 请求方地址不可见")
      )
    }
    FileStats(
      long(value, "rejected").getOrElse(0L),
      long(value, "queued").getOrElse(0L),
      active,
      Vector.empty
    )

  def parseConsents(value: Value): Vector[ConsentInfo] =
    arrayValue(value).flatMap { item =>
      for id <- string(item, "id")
      yield ConsentInfo(
        id,
        string(item, "contentTag").getOrElse(""),
        string(item, "requesterUser").getOrElse(""),
        string(item, "requesterDevice").getOrElse(""),
        string(item, "displayName").getOrElse("文件"),
        long(item, "size").getOrElse(0L)
      )
    }

  private def parseQuote(value: Value): Option[QuoteRef] =
    for
      excerpt <- string(value, "excerpt")
      device  <- string(value, "device")
      seq     <- long(value, "seq")
    yield QuoteRef(excerpt, device, seq)

  def field(value: Value, name: String): Option[Value] =
    value match
      case ujson.Obj(values) => values.collectFirst { case (key, child) if key == name => child }
      case _                 => None

  def string(value: Value, name: String): Option[String] =
    field(value, name) match
      case Some(ujson.Str(text)) => Some(text)
      case _                     => None

  def bool(value: Value, name: String): Option[Boolean] =
    field(value, name) match
      case Some(ujson.Bool(flag)) => Some(flag)
      case Some(ujson.Str(text))  => text.toBooleanOption
      case _                      => None

  def long(value: Value, name: String): Option[Long] =
    field(value, name) match
      case Some(ujson.Num(number)) if number.isWhole => Some(number.toLong)
      case Some(ujson.Str(text))                     => text.toLongOption
      case _                                         => None

  def int(value: Value, name: String): Option[Int] =
    long(value, name).map(_.toInt)

  def array(value: Value, name: String): Vector[Value] =
    field(value, name).map(arrayValue).getOrElse(Vector.empty)

  def arrayValue(value: Value): Vector[Value] =
    value match
      case ujson.Arr(values) => values.toVector
      case _                 => Vector.empty
