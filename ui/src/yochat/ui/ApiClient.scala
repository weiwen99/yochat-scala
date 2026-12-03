package yochat.ui

import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js
import scala.util.{Failure, Success, Try}

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import ujson.Value

final class ApiClient:

  private given ExecutionContext = ExecutionContext.global

  val state: Var[AppState]                            = Var(AppState.empty)
  val unlocked: Var[Boolean]                          = Var(false)
  val loading: Var[Boolean]                           = Var(true)
  val error: Var[Option[String]]                      = Var(None)
  val notice: Var[Option[String]]                     = Var(None)
  val messages: Var[Vector[ChatMessage]]              = Var(Vector.empty)
  val activeConversation: Var[Option[String]]         = Var(None)
  val activeChatGroup: Var[Option[String]]            = Var(None)
  val groupView: Var[Option[GroupView]]               = Var(None)
  val selectedConversation: Var[Option[Conversation]] = Var(None)
  val selectedContact: Var[Option[Contact]]           = Var(None)
  val canSend: Var[Boolean]                           = Var(false)
  val devices: Var[Vector[Device]]                    = Var(Vector.empty)
  val lateNotice: Var[Option[LateArrival]]            = Var(None)
  val notifyBody: Var[Boolean]                        = Var(ApiClient.readFlag("yochat.notifyBody"))

  private val socket: Var[Option[dom.WebSocket]]               = Var(None)
  private val dismissedNotice: Var[Option[String]]             = Var(None)
  private val dismissedLateArrival: Var[Option[Long]]          = Var(None)
  private val serverExited: Var[Boolean]                       = Var(false)
  private val sessionRequestId: Var[Long]                      = Var(0L)
  private val mutedConversations: Var[Set[String]]             = Var(ApiClient.readMuted())
  private val notificationHandler: Var[Option[String => Unit]] = Var(None)

  def start(onNotification: String => Unit = _ => ()): Unit =
    notificationHandler.set(Some(onNotification))
    listenForServerExit()
    listenForNotificationClick()
    loadSession()
    connectSocket()

  def mutedSignal(conversationId: String): Signal[Boolean] =
    mutedConversations.signal.map(_.contains(conversationId))

  def setMuted(conversationId: String, muted: Boolean): Unit =
    val next = if muted then mutedConversations.now() + conversationId else mutedConversations.now() - conversationId
    mutedConversations.set(next)
    dom.window.localStorage.setItem("yochat.muted", next.toVector.sorted.mkString(","))

  def setNotifyBody(value: Boolean): Unit =
    notifyBody.set(value)
    dom.window.localStorage.setItem("yochat.notifyBody", if value then "1" else "0")

  def dismissNotice(): Unit =
    dismissedNotice.set(notice.now())
    notice.set(None)

  def dismissLateArrival(): Unit =
    dismissedLateArrival.set(lateNotice.now().map(_.messageId))
    lateNotice.set(None)

  def selectConversation(id: Option[String]): Unit =
    activeConversation.set(id)
    activeChatGroup.set(None)
    groupView.set(None)
    updateSelection(state.now())
    id.foreach(loadMessages)

  def selectChatGroup(id: String): Unit =
    activeChatGroup.set(Some(id))
    activeConversation.set(None)
    updateSelection(state.now())
    loadGroupView(id)

  def loadSession(): Unit =
    val requestId = sessionRequestId.now() + 1L
    sessionRequestId.set(requestId)
    request("GET", "/api/session", None).onComplete {
      case Success(value) if sessionRequestId.now() == requestId   =>
        val next = Json.parseState(value)
        state.set(next)
        updateNotice(next.notification)
        updateLateArrival(next.lateArrival)
        if unlocked.now() != next.unlocked then unlocked.set(next.unlocked)
        if loading.now() then loading.set(false)
        if !serverExited.now() then error.set(None)
        if next.unlocked then
          val selected = activeConversation.now().filter(id => next.conversations.exists(_.id == id))
          val target   = selected.orElse(next.conversations.headOption.map(_.id))
          if activeConversation.now() != target then activeConversation.set(target)
          updateSelection(next)
          target.foreach(loadMessages)
          loadDevices()
        else
          messages.set(Vector.empty)
          selectedConversation.set(None)
          selectedContact.set(None)
          canSend.set(false)
      case Failure(failure) if sessionRequestId.now() == requestId =>
        loading.set(false)
        if !serverExited.now() then error.set(Some(message(failure)))
      case _                                                       => ()
    }

  def unlock(passphrase: String): Future[Unit] =
    post("/api/unlock", ujson.Obj("passphrase" -> passphrase)).map { _ =>
      error.set(None)
      loadSession()
    }

  def unlockWithPhrase(phrase: String): Future[Unit] =
    post("/api/unlock", ujson.Obj("recoveryPhrase" -> phrase)).map { _ =>
      error.set(None)
      loadSession()
    }

  final case class RecoverySetup(words: Vector[String], positions: Vector[Int])

  def createRecovery(): Future[RecoverySetup] =
    post("/api/recovery/create", ujson.Obj()).map { value =>
      val words     = value.obj
        .get("words")
        .collect { case ujson.Arr(items) => items.toVector.collect { case ujson.Str(word) => word } }
        .getOrElse(Vector.empty)
      val positions = value.obj
        .get("positions")
        .collect { case ujson.Arr(items) => items.toVector.collect { case ujson.Num(number) => number.toInt } }
        .getOrElse(Vector.empty)
      RecoverySetup(words, positions)
    }

  def confirmRecovery(words: Seq[String]): Future[Unit] =
    post("/api/recovery/confirm", ujson.Obj("words" -> ujson.Arr(words.map(ujson.Str.apply)*))).map(_ => loadSession())

  def ackRecovery(passphrase: String): Future[Unit] =
    post("/api/recovery/ack", ujson.Obj("passphrase" -> passphrase)).map(_ => loadSession())

  def revealRecovery(passphrase: String): Future[Vector[String]] =
    post("/api/recovery/reveal", ujson.Obj("passphrase" -> passphrase)).map { value =>
      value.obj
        .get("words")
        .collect { case ujson.Arr(items) => items.toVector.collect { case ujson.Str(word) => word } }
        .getOrElse(Vector.empty)
    }

  def exportRecovery(passphrase: String): Future[String] =
    post("/api/recovery/file", ujson.Obj("passphrase" -> passphrase)).map { value =>
      value.obj.get("recoveryFile").collect { case ujson.Str(encoded) => encoded }.getOrElse("")
    }

  def importRecoveryFile(encoded: String): Future[Unit] =
    post("/api/recovery/file", ujson.Obj("recoveryFile" -> encoded)).map(_ => ())

  def restoreInstance(phrase: String, newPassphrase: String, recoveryFile: Option[String]): Future[Unit] =
    post(
      "/api/recovery/restore",
      ujson.Obj(
        "recoveryPhrase" -> phrase,
        "newPassphrase"  -> newPassphrase,
        "recoveryFile"   -> recoveryFile.getOrElse("")
      )
    ).map(_ => loadSession())

  def resetInstance(confirmation: String): Future[Unit] =
    post("/api/instance/reset", ujson.Obj("confirmation" -> confirmation)).map(_ => loadSession())

  def lock(): Unit =
    post("/api/lock", ujson.Obj()).onComplete {
      case Success(_)    =>
        unlocked.set(false)
        messages.set(Vector.empty)
        state.set(AppState.empty)
        selectedConversation.set(None)
        selectedContact.set(None)
        canSend.set(false)
        devices.set(Vector.empty)
        if !serverExited.now() then error.set(None)
        notice.set(None)
        dismissedNotice.set(None)
        lateNotice.set(None)
        dismissedLateArrival.set(None)
        loadSession()
      case Failure(fail) => if !serverExited.now() then error.set(Some(message(fail)))
    }

  def createInvitation(
    channelLabel: String,
    channelAccount: String,
    expectedAccount: Option[String],
    note: String,
    ttlHours: Int
  ): Future[Invitation] =
    post(
      "/api/invitations",
      ujson.Obj(
        "channelLabel"    -> channelLabel,
        "channelAccount"  -> channelAccount,
        "expectedAccount" -> expectedAccount.map(value => ujson.Str(value)).getOrElse(ujson.Null),
        "note"            -> note,
        "ttlHours"        -> ttlHours
      )
    ).map(value =>
      Invitation(
        id = Json.string(value, "id").getOrElse(""),
        direction = "issued",
        lifecycle = "issued",
        text = Json.string(value, "text").getOrElse(""),
        channelLabel = Json.string(value, "channelLabel").getOrElse(channelLabel),
        channelAccount = Json.string(value, "channelAccount").getOrElse(channelAccount),
        peerAccount = "",
        expectedAccount = expectedAccount,
        note = Json.string(value, "note").getOrElse(note),
        expiresAt = Json.long(value, "expiresAt").getOrElse(0L)
      )
    )

  def receiveInvitation(text: String, expectedAccount: Option[String]): Future[Invitation] =
    post(
      "/api/invitations/receive",
      ujson.Obj(
        "text"            -> text,
        "expectedAccount" -> expectedAccount.map(value => ujson.Str(value)).getOrElse(ujson.Null)
      )
    ).map(value =>
      Invitation(
        id = Json.string(value, "id").getOrElse(""),
        direction = "received",
        lifecycle = "awaiting-reply",
        text = Json.string(value, "text").getOrElse(text),
        channelLabel = Json.string(value, "channelLabel").getOrElse(""),
        channelAccount = Json.string(value, "channelAccount").getOrElse(""),
        peerAccount = Json.string(value, "channelAccount").getOrElse(""),
        expectedAccount = expectedAccount,
        note = Json.string(value, "note").getOrElse(""),
        expiresAt = Json.long(value, "expiresAt").getOrElse(0L)
      )
    )

  def acceptInvitation(
    invitationId: String,
    channelLabel: String,
    channelAccount: String,
    note: String
  ): Future[String] =
    post(
      s"/api/invitations/$invitationId/accept",
      ujson.Obj("channelLabel" -> channelLabel, "channelAccount" -> channelAccount, "note" -> note)
    ).map(value => Json.string(value, "replyText").getOrElse(""))

  def rejectInvitation(invitationId: String): Future[Unit] =
    post(s"/api/invitations/$invitationId/reject", ujson.Obj()).map(_ => ())

  def setAlias(userPub: String, alias: Option[String]): Future[Unit] =
    post(
      s"/api/contacts/$userPub/alias",
      ujson.Obj("alias" -> alias.map(value => ujson.Str(value)).getOrElse(ujson.Null))
    ).map(_ => ())

  def verifySafety(userPub: String): Future[Unit] =
    post(s"/api/contacts/$userPub/safety", ujson.Obj()).map(_ => ())

  def blockContact(userPub: String): Future[Unit] =
    post(s"/api/contacts/$userPub/block", ujson.Obj()).map(_ => loadSession())

  def unblockContact(userPub: String): Future[Unit] =
    post(s"/api/contacts/$userPub/unblock", ujson.Obj()).map(_ => loadSession())

  def setNote(userPub: String, note: Option[String]): Future[Unit] =
    post(
      s"/api/contacts/$userPub/note",
      ujson.Obj("note" -> note.map(value => ujson.Str(value)).getOrElse(ujson.Null))
    ).map(_ => ())

  def deleteContact(userPub: String, deleteHistory: Boolean): Future[Boolean] =
    post(s"/api/contacts/$userPub/delete", ujson.Obj("deleteHistory" -> deleteHistory)).map { value =>
      Json.bool(value, "blockRecordKept").getOrElse(false)
    }

  def startRekey(sessionId: String): Future[Unit] =
    post(s"/api/rekey/$sessionId", ujson.Obj()).map(_ => ())

  final case class DeletionResult(deleted: Int, boundary: String, cancelled: Int)

  def deleteMessage(conversationId: String, messageId: Long, propagate: Boolean): Future[DeletionResult] =
    post(
      s"/api/conversations/$conversationId/messages/delete",
      ujson.Obj("messageId" -> messageId, "propagate" -> propagate)
    ).map { value =>
      loadMessages(conversationId)
      parseDeletion(value)
    }

  def previewDeletion(conversationId: String, afterMs: Option[Long], beforeMs: Option[Long]): Future[(Int, Option[Long], Option[Long])] =
    val query = (afterMs.map(value => s"after=$value").toVector ++ beforeMs.map(value => s"before=$value").toVector).mkString("&")
    request("GET", s"/api/conversations/$conversationId/messages/delete-preview" + (if query.isEmpty then "" else s"?$query"), None).map {
      value =>
        val count = value.obj.get("count").collect { case ujson.Num(number) => number.toInt }.getOrElse(0)
        val first = value.obj.get("firstAt").collect { case ujson.Num(number) => number.toLong }
        val last  = value.obj.get("lastAt").collect { case ujson.Num(number) => number.toLong }
        (count, first, last)
    }

  def deleteRange(
    conversationId: String,
    afterMs: Option[Long],
    beforeMs: Option[Long],
    propagate: Boolean
  ): Future[DeletionResult] =
    val body = ujson.Obj("propagate" -> propagate, "deleteAll" -> (afterMs.isEmpty && beforeMs.isEmpty))
    afterMs.foreach(value => body("afterMs") = value)
    beforeMs.foreach(value => body("beforeMs") = value)
    post(s"/api/conversations/$conversationId/messages/delete", body).map { value =>
      loadMessages(conversationId)
      parseDeletion(value)
    }

  private def parseDeletion(value: Value): DeletionResult =
    DeletionResult(
      value.obj.get("deleted").collect { case ujson.Num(number) => number.toInt }.getOrElse(0),
      value.obj.get("boundary").collect { case ujson.Str(text) => text }.getOrElse("none"),
      value.obj.get("cancelled").collect { case ujson.Num(number) => number.toInt }.getOrElse(0)
    )

  def createChatGroup(name: String, members: Seq[String]): Future[Unit] =
    post("/api/chat-groups", ujson.Obj("name" -> name, "members" -> ujson.Arr(members.map(ujson.Str.apply)*))).map(_ => loadSession())

  def loadGroupView(groupId: String): Unit =
    request("GET", s"/api/chat-groups/$groupId/messages?limit=200", None).onComplete {
      case Success(value) =>
        Json.parseGroupView(value) match
          case Some(view) => groupView.set(Some(view))
          case None       => dom.window.console.warn(s"group view for $groupId has no group header")
      case Failure(_)     => ()
    }

  def sendGroupMessage(groupId: String, body: String): Future[Unit] =
    post(s"/api/chat-groups/$groupId/messages", ujson.Obj("body" -> body)).map { _ =>
      loadGroupView(groupId)
      ()
    }

  def inviteChatGroupMember(groupId: String, userPub: String): Future[Unit] =
    post(s"/api/chat-groups/$groupId/invite", ujson.Obj("userPub" -> userPub)).map(_ => loadGroupView(groupId))

  def acceptChatGroupInvite(inviteId: String): Future[Unit] =
    post(s"/api/chat-groups/invites/$inviteId/accept", ujson.Obj()).map(_ => loadSession())

  def rejectChatGroupInvite(inviteId: String): Future[Unit] =
    post(s"/api/chat-groups/invites/$inviteId/reject", ujson.Obj()).map(_ => loadSession())

  def removeChatGroupMember(groupId: String, userPub: String): Future[Unit] =
    post(s"/api/chat-groups/$groupId/members/remove", ujson.Obj("userPub" -> userPub)).map(_ => loadGroupView(groupId))

  def setChatGroupRole(groupId: String, userPub: String, role: String): Future[Unit] =
    post(s"/api/chat-groups/$groupId/members/role", ujson.Obj("userPub" -> userPub, "role" -> role)).map(_ => loadGroupView(groupId))

  def renameChatGroup(groupId: String, name: String): Future[Unit] =
    post(s"/api/chat-groups/$groupId/rename", ujson.Obj("name" -> name)).map { _ =>
      loadGroupView(groupId)
      loadSession()
    }

  def leaveChatGroup(groupId: String): Future[Unit] =
    post(s"/api/chat-groups/$groupId/leave", ujson.Obj()).map { _ =>
      activeChatGroup.set(None)
      groupView.set(None)
      loadSession()
    }

  def dissolveChatGroup(groupId: String): Future[Unit] =
    post(s"/api/chat-groups/$groupId/dissolve", ujson.Obj()).map { _ =>
      loadGroupView(groupId)
      loadSession()
    }

  def blockChatGroupMember(groupId: String, userPub: String, scope: String = "group"): Future[Unit] =
    post(s"/api/chat-groups/$groupId/block", ujson.Obj("userPub" -> userPub, "scope" -> scope)).map(_ => loadGroupView(groupId))

  def unblockChatGroupMember(groupId: String, userPub: String, scope: String = "group"): Future[Unit] =
    post(s"/api/chat-groups/$groupId/unblock", ujson.Obj("userPub" -> userPub, "scope" -> scope)).map(_ => loadGroupView(groupId))

  def deleteChatGroupHistory(groupId: String): Future[Unit] =
    request("DELETE", s"/api/chat-groups/$groupId/messages", None).map { _ =>
      loadGroupView(groupId)
      ()
    }

  def requestGroupResend(groupId: String, author: String, seqs: Vector[Long]): Future[Unit] =
    post(s"/api/chat-groups/$groupId/resend", ujson.Obj("author" -> author, "seqs" -> ujson.Arr(seqs.map(value => ujson.Num(value.toDouble))*)))
      .map(_ => loadGroupView(groupId))

  def createGroup(name: String): Future[Unit] =
    post("/api/groups", ujson.Obj("name" -> name)).map(_ => loadSession())

  def renameGroup(id: String, name: String): Future[Unit] =
    post(s"/api/groups/$id/rename", ujson.Obj("name" -> name)).map(_ => loadSession())

  def deleteGroup(id: String): Future[Unit] =
    post(s"/api/groups/$id/delete", ujson.Obj()).map(_ => loadSession())

  def addGroupMember(id: String, userPub: String): Future[Unit] =
    post(s"/api/groups/$id/members", ujson.Obj("userPub" -> userPub)).map(_ => loadSession())

  def removeGroupMember(id: String, userPub: String): Future[Unit] =
    post(s"/api/groups/$id/remove-member", ujson.Obj("userPub" -> userPub)).map(_ => loadSession())

  def pendingDeletions(): Future[Vector[PendingDeletion]] =
    request("GET", "/api/deletions/pending", None).map { value =>
      value.obj
        .get("pending")
        .collect { case ujson.Arr(items) =>
          items.toVector.flatMap { item =>
            for
              conversation <- item.obj.get("conversationId").collect { case ujson.Str(text) => text }
              device       <- item.obj.get("devicePub").collect { case ujson.Str(text) => text }
              seq          <- item.obj.get("seq").collect { case ujson.Num(number) => number.toLong }
            yield PendingDeletion(conversation, device, seq)
          }
        }
        .getOrElse(Vector.empty)
    }

  def settleDeletion(pending: PendingDeletion, confirm: Boolean, all: Boolean): Future[Unit] =
    post(
      if confirm then "/api/deletions/confirm" else "/api/deletions/dismiss",
      ujson.Obj(
        "conversationId" -> pending.conversationId,
        "devicePub"      -> pending.devicePub,
        "seq"            -> pending.seq,
        "all"            -> all
      )
    ).map(_ => loadSession())

  def sendMessage(conversationId: String, body: String, quoteMessageId: Option[Long] = None): Future[Unit] =
    val payload = ujson.Obj("body" -> body)
    quoteMessageId.foreach(value => payload("quoteMessageId") = value)
    post(s"/api/conversations/$conversationId/messages", payload).map { _ =>
      loadMessages(conversationId)
      ()
    }

  def sendFile(conversationId: String, path: String, copy: Boolean, expiryDays: Long, caption: String): Future[Unit] =
    post(
      "/api/files/send",
      ujson.Obj(
        "conversationId" -> conversationId,
        "path"           -> path,
        "copy"           -> copy,
        "expiryDays"     -> expiryDays,
        "caption"        -> caption
      )
    ).map { _ =>
      loadMessages(conversationId)
      ()
    }

  def uploadFile(file: dom.File): Future[String] =
    val promise = js.Promise[String] { (resolve, reject) =>
      val reader = new dom.FileReader()
      reader.onload = _ =>
        val body = reader.result.asInstanceOf[js.typedarray.ArrayBuffer] // scalafix:ok DisableSyntax.asInstanceOf
        val init = js.Dynamic.literal(
          method = "POST",
          headers = js.Dictionary("X-Yochat-Filename" -> file.name, "Content-Type" -> "application/octet-stream"),
          body = body
        )
        dom
          .fetch("/api/files/upload", init.asInstanceOf[dom.RequestInit]) // scalafix:ok DisableSyntax.asInstanceOf
          .toFuture
          .flatMap(response => response.text().toFuture)
          .onComplete {
            case Success(text)  =>
              Try(ujson.read(text)).toOption.flatMap(value => Json.string(value, "path")) match
                case Some(path) => resolve(path)
                case None       => reject(new ApiException("upload"))
            case Failure(error) => reject(error)
          }
      reader.onerror = _ => reject(new ApiException("upload-read"))
      reader.readAsArrayBuffer(file)
    }
    promise.toFuture

  def startFileDownload(messageId: Long): Future[String] =
    post("/api/files/downloads", ujson.Obj("messageId" -> messageId)).map(value => Json.string(value, "downloadId").getOrElse(""))

  def fileDownloads(): Future[Vector[DownloadInfo]] =
    request("GET", "/api/files/downloads", None).map(Json.parseDownloads)

  def cancelFileDownload(downloadId: String): Future[Unit] =
    post(s"/api/files/downloads/$downloadId/cancel", ujson.Obj()).map(_ => ())

  def registerMirror(downloadId: String): Future[Unit] =
    post(s"/api/files/mirrors/$downloadId/register", ujson.Obj()).map(_ => ())

  def revokeFileSend(messageId: Long, conversationId: String): Future[Unit] =
    post(s"/api/files/messages/$messageId/revoke", ujson.Obj()).map(_ => loadMessages(conversationId))

  def extendFileSend(messageId: Long, conversationId: String, expiryDays: Long): Future[Unit] =
    post(s"/api/files/messages/$messageId/extend", ujson.Obj("expiryDays" -> expiryDays)).map(_ => loadMessages(conversationId))

  def fileShares(): Future[Vector[ShareInfo]] =
    request("GET", "/api/files/shares", None).map(Json.parseShares)

  def registerFileShare(
    path: String,
    displayName: String,
    kind: String,
    grants: Vector[(String, String)],
    expiresAt: Option[Long]
  ): Future[String] =
    val body = ujson.Obj(
      "path"        -> path,
      "displayName" -> displayName,
      "kind"        -> kind,
      "grants"      -> ujson.Arr(grants.map { case (scope, id) => ujson.Obj("scope" -> scope, "id" -> id) }*)
    )
    expiresAt.foreach(value => body("expiresAt") = value)
    post("/api/files/shares", body).map(value => Json.string(value, "shareId").getOrElse(""))

  def revokeFileShare(shareId: String): Future[Unit] =
    post(s"/api/files/shares/$shareId/revoke", ujson.Obj()).map(_ => ())

  def browseShares(peerUser: String): Future[Vector[ShareInfo]] =
    request("GET", s"/api/files/browse/$peerUser", None).map(Json.parseShares)

  def browseDirectory(peerUser: String, shareId: String, path: String, cursor: Option[String]): Future[BrowseView] =
    val query = s"?path=${java.net.URLEncoder.encode(path, "UTF-8")}" + cursor
      .map(value => s"&cursor=${java.net.URLEncoder.encode(value, "UTF-8")}")
      .getOrElse("")
    request("GET", s"/api/files/browse/$peerUser/$shareId$query", None).map(Json.parseBrowse)

  def startShareDownload(peerUser: String, shareId: String, path: String, expectedContentId: Option[String]): Future[String] =
    val body = ujson.Obj("peerUser" -> peerUser, "shareId" -> shareId, "path" -> path)
    expectedContentId.foreach(value => body("expectedContentId") = value)
    post("/api/files/downloads", body).map(value => Json.string(value, "downloadId").getOrElse(""))

  def fileStats(): Future[FileStats] =
    request("GET", "/api/files/stats", None).map(Json.parseFileStats)

  def mirrorConsents(): Future[Vector[ConsentInfo]] =
    request("GET", "/api/files/consents", None).map(Json.parseConsents)

  def answerConsent(id: String, decision: String): Future[Unit] =
    post(s"/api/files/consents/$id", ujson.Obj("decision" -> decision)).map(_ => ())

  def transferSummary(): Future[ujson.Value] =
    request("GET", "/api/files/summary", None)

  def deleteTransferRecords(): Future[Long] =
    post("/api/files/records", ujson.Obj()).map(value => Json.long(value, "deleted").getOrElse(0L))

  def reloadMessages(conversationId: String): Unit = loadMessages(conversationId)

  def search(query: String, limit: Int = 20): Future[SearchResults] =
    request("GET", s"/api/search?q=${java.net.URLEncoder.encode(query, "UTF-8")}&limit=$limit", None).map(Json.parseSearch)

  def refresh(): Unit = loadSession()

  def createPairingInvite(): Future[String] =
    post("/api/devices/pairing", ujson.Obj()).map(value => Json.string(value, "code").getOrElse(""))

  def inspectPairing(requestCode: String): Future[PairingInspection] =
    post("/api/devices/pairing/inspect", ujson.Obj("requestCode" -> requestCode)).map { value =>
      Json.parsePairingInspection(value).getOrElse(throw new IllegalStateException("pairing-inspection"))
    }

  def confirmPairing(requestCode: String, confirmation: String): Future[String] =
    post("/api/devices/pairing/confirm", ujson.Obj("requestCode" -> requestCode, "confirmation" -> confirmation))
      .map { value =>
        loadDevices()
        Json.string(value, "authCode").getOrElse("")
      }

  def syncDevice(devicePub: String): Future[Unit] =
    post(s"/api/devices/$devicePub/sync", ujson.Obj()).map(_ => ())

  def revokeDevice(devicePub: String): Future[Unit] =
    post(s"/api/devices/$devicePub/revoke", ujson.Obj()).map(_ => loadDevices())

  def describeError(failure: Throwable): String = message(failure)

  private def loadDevices(): Unit =
    request("GET", "/api/devices", None).onComplete {
      case Success(value)   => devices.set(Json.parseDevices(value))
      case Failure(failure) => error.set(Some(message(failure)))
    }

  private def updateSelection(current: AppState): Unit =
    val id      = activeConversation.now()
    val conv    = id.flatMap(value => current.conversations.find(_.id == value))
    val contact = conv.flatMap(value => current.contactFor(value))
    if selectedConversation.now() != conv then selectedConversation.set(conv)
    if selectedContact.now() != contact then selectedContact.set(contact)
    val allowed = !current.readOnly && conv.isDefined && contact.exists(value => value.safetyVerified && !value.blocked)
    if canSend.now() != allowed then canSend.set(allowed)

  private def loadMessages(conversationId: String): Unit =
    request("GET", s"/api/conversations/$conversationId/messages?limit=300", None).onComplete {
      case Success(value) =>
        val next = Json.parseMessages(value)
        val old  = messages.now()
        messages.set(next)
        if next.exists(message => message.author == "peer" && !old.exists(_.id == message.id)) then
          val title  = state.now().contacts.find(_.conversationId.contains(conversationId)).map(_.displayName).getOrElse("YoChat")
          val latest = next.filter(_.author == "peer").lastOption.map(_.body).getOrElse("")
          notifyNative(conversationId, title, latest)
      case Failure(fail)  =>
        if !serverExited.now() then error.set(Some(message(fail)))
    }

  private def connectSocket(): Unit =
    val protocol    = if dom.window.location.protocol == "https:" then "wss" else "ws"
    val socketValue = new dom.WebSocket(s"$protocol://${dom.window.location.host}/api/events")
    socketValue.onopen = _ =>
      if !serverExited.now() then error.set(None)
      loadSession()
    socketValue.onmessage = event =>
      Try(ujson.read(event.data.toString)).toOption.foreach { value =>
        if Json.string(value, "type").contains("state") then loadSession()
      }
    socketValue.onclose = _ =>
      socket.set(None)
      if !serverExited.now() then error.set(Some("本机服务连接已断开，正在重连。"))
      scheduleReconnect()
    socketValue.onerror = _ => socketValue.close()
    socket.set(Some(socketValue))

  private def scheduleReconnect(): Unit =
    js.timers.setTimeout(750) {
      if socket.now().isEmpty then connectSocket()
    }

  private def updateLateArrival(value: Option[LateArrival]): Unit =
    value match
      case None                                                              => lateNotice.set(None)
      case Some(item) if dismissedLateArrival.now().contains(item.messageId) => ()
      case Some(item)                                                        => lateNotice.set(Some(item))

  private def updateNotice(value: Option[String]): Unit =
    if value.isEmpty then
      dismissedNotice.set(None)
      notice.set(None)
    else if value != dismissedNotice.now() then
      dismissedNotice.set(None)
      notice.set(value)

  private def listenForServerExit(): Unit =
    if js.typeOf(js.Dynamic.global.yochat) != "undefined" then
      val bridge = js.Dynamic.global.yochat
      if js.typeOf(bridge.onServerExited) == "function" then
        bridge.applyDynamic("onServerExited")((() => {
          serverExited.set(true)
          loading.set(false)
          error.set(Some("本机服务已退出。请重启 YoChat。"))
        }): js.Function0[Unit])

  private def request(method: String, path: String, body: Option[String]): Future[Value] =
    val init = js.Dynamic.literal(method = method, headers = js.Dictionary("Content-Type" -> "application/json"))
    body.foreach(value => init.body = value)
    dom
      .fetch(path, init.asInstanceOf[dom.RequestInit]) // scalafix:ok DisableSyntax.asInstanceOf
      .toFuture
      .flatMap { response =>
        response.text().toFuture.flatMap { text =>
          val parsed = Try(ujson.read(text)).toOption
          if response.ok then
            parsed match
              case Some(value) =>
                Json.errorCode(value) match
                  case Some(code) => Future.failed(new ApiException(code))
                  case None       => Future.successful(value)
              case None        => Future.failed(new ApiException("invalid-json"))
          else
            val code = parsed.flatMap(Json.errorCode).getOrElse(s"http-${response.status}")
            Future.failed(new ApiException(code))
        }
      }

  private def post(path: String, body: Value): Future[Value] =
    request("POST", path, Some(ujson.write(body)))

  private def notifyNative(conversationId: String, title: String, body: String): Unit =
    if dom.document.hidden && !mutedConversations.now().contains(conversationId) &&
      js.typeOf(js.Dynamic.global.yochat) != "undefined"
    then
      val payload = js.Dynamic.literal(conversationId = conversationId, title = title)
      if notifyBody.now() && body.nonEmpty then payload.updateDynamic("body")(body)
      js.Dynamic.global.yochat.applyDynamic("notify")(payload)

  private def listenForNotificationClick(): Unit =
    if js.typeOf(js.Dynamic.global.yochat) != "undefined" then
      val bridge = js.Dynamic.global.yochat
      if js.typeOf(bridge.onNotificationClick) == "function" then
        val handler: js.Function1[String, Unit] = conversationId =>
          if conversationId.nonEmpty then notificationHandler.now().foreach(callback => callback(conversationId))
        bridge.applyDynamic("onNotificationClick")(handler)

  private def message(failure: Throwable): String =
    failure match
      case api: ApiException => codeMessage(api.code)
      case _                 => "本机服务暂时不可用。请确认 YoChat 服务已经启动。"

  private def codeMessage(code: String): String =
    code match
      case "queue-full" | "bad-request:queue-full" | "send-refused:queue-full"                =>
        "待发消息已满，请等中继恢复后再发送。"
      case "bad-request:send-rejected" | "send-refused:send-rejected"                         =>
        "现在不能发送：安全码或关系状态不允许。"
      case "send-refused:send-timeout"                                                        =>
        "发送状态未确认，请先查看聊天记录后再决定是否重发。"
      case "bad-request:event-queue-full"                                                     => "本机处理队列已满，请稍后重试。"
      case "locked"                                                                           => "本机已锁定，请重新解锁。"
      case "unlock-failed"                                                                    => "口令不正确，或这台设备的密钥无法打开。"
      case "weak-passphrase"                                                                  => "本机口令至少需要 8 个字符。"
      case "session-unavailable"                                                              => "本机会话已不可用，请重新解锁。"
      case value if value.startsWith("runtime-fatal:") || value.startsWith("runtime-failed:") =>
        "本机服务遇到无法恢复的错误。请重启 YoChat。"
      case value if value.startsWith("send-refused:")                                         => s"发送被拒绝：${value.stripPrefix("send-refused:")}"
      case value if value.startsWith("bad-request:")                                          => s"操作被拒绝：${value.stripPrefix("bad-request:")}"
      case value                                                                              => s"操作失败（$value）"

object ApiClient:

  def readFlag(key: String): Boolean =
    try dom.window.localStorage.getItem(key) == "1"
    catch case _: Exception => false

  def readMuted(): Set[String] =
    try
      Option(dom.window.localStorage.getItem("yochat.muted"))
        .map(_.split(",").iterator.map(_.trim).filter(_.nonEmpty).toSet)
        .getOrElse(Set.empty)
    catch case _: Exception => Set.empty

final private[ui] class ApiException(val code: String) extends RuntimeException(code)
