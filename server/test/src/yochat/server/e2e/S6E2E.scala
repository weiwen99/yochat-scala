package yochat.server.e2e

import java.nio.file.{Files, Path}
import java.time.Duration

import scala.util.Using
import scala.util.control.NonFatal

import ujson.Value

/** Fixed S6 contract: create, invite/accept, fanout, gap/resend, roles, removal and dissolve over three real processes. */
object S6E2E:

  private val label = "S6E2E"
  private val http  = new Http

  def main(args: Array[String]): Unit =
    val started  = System.nanoTime()
    val evidence =
      try run()
      catch
        case NonFatal(error) =>
          println(s"$label FAIL ${error.getClass.getSimpleName}: ${Option(error.getMessage).getOrElse("")}")
          error.printStackTrace()
          System.exit(1)
          ""
    val elapsed = (System.nanoTime() - started) / 1_000_000L
    println(s"$label PASS duration_ms=$elapsed evidence=$evidence")

  private def run(): String =
    withTrio { trio =>
      val handshakes = Vector(
        handshake(trio.a, trio.b),
        handshake(trio.a, trio.c),
        handshake(trio.b, trio.c)
      )
      val aUser = trio.a.identityUser
      val bUser = trio.b.identityUser
      val cUser = trio.c.identityUser

      val aConversation = trio.a.conversationId(bUser)
      val bConversation = trio.b.conversationId(aUser)
      trio.a.sendMessage(aConversation, "plain probe")
      E2E.awaitTrue("plain probe reaches B", Duration.ofSeconds(20)) {
        trio.b.messages(bConversation).exists(_._4 == "plain probe")
      }
      val created = http.post(
        s"${trio.a.base}/api/chat-groups",
        ujson.Obj("name" -> "三人群", "members" -> ujson.Arr(bUser, cUser))
      )
      ensure(created.ok, s"A create group failed: ${created.status} ${created.body}")
      val groupId = created.json("id").str

      val inviteB = awaitValue(trio.b, "B invite") { state =>
        state.obj.get("groupInvites").flatMap(_.arr.headOption)
      }
      val inviteC = awaitValue(trio.c, "C invite") { state =>
        state.obj.get("groupInvites").flatMap(_.arr.headOption)
      }
      ensure(http.postEmpty(s"${trio.b.base}/api/chat-groups/invites/${inviteB("inviteId").str}/accept").ok, "B accept failed")
      awaitValue(trio.a, "A sees B join") { state =>
        state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == groupId)).filter(_.obj("memberCount").num == 2)
      }
      // Sent while C is not yet a member: C must never receive it, even through a later resend request.
      ensure(http.post(s"${trio.a.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "before join")).ok, "pre-join send failed")
      ensure(http.postEmpty(s"${trio.c.base}/api/chat-groups/invites/${inviteC("inviteId").str}/accept").ok, "C accept failed")

      awaitValue(trio.a, "A sees 3 members") { state =>
        state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == groupId)).filter(_.obj("memberCount").num == 3)
      }
      awaitValue(trio.b, "B sees group") { state =>
        state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == groupId))
      }
      awaitValue(trio.c, "C sees group") { state =>
        state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == groupId))
      }
      val cJoinView = http.get(s"${trio.c.base}/api/chat-groups/$groupId/messages").json
      ensure(!cJoinView("messages").arr.exists(_.obj("body").str == "before join"), "C saw a pre-join message")
      ensure(cJoinView("gaps").arr.isEmpty, s"C reports a false gap at join: ${cJoinView("gaps")}")
      val cRowsAtJoin = groupRows(trio.c, groupId)
      val floorRequest = http.post(
        s"${trio.c.base}/api/chat-groups/$groupId/resend",
        ujson.Obj("author" -> aUser, "seqs" -> ujson.Arr(1))
      )
      ensure(floorRequest.ok, s"below-watermark resend refused at HTTP: ${floorRequest.status} ${floorRequest.body}")
      Thread.sleep(1_500L)
      ensure(groupRows(trio.c, groupId) == cRowsAtJoin, "a pre-join message was resent below the watermark")

      val sent = http.post(s"${trio.a.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "hello group"))
      ensure(sent.ok, s"A group send failed: ${sent.status} ${sent.body}")
      Vector(trio.b, trio.c).foreach { service =>
        awaitValue(service, s"${service.name} receives group message") { _ =>
          val response = http.get(s"${service.base}/api/chat-groups/$groupId/messages")
          if response.ok && response.json("messages").arr.exists(_.obj("body").str == "hello group") then Some(response.json) else None
        }
      }

      // Blocking is local: A stops storing C's messages, without telling C anything.
      ensure(http.post(s"${trio.a.base}/api/chat-groups/$groupId/block", ujson.Obj("userPub" -> cUser)).ok, "block C failed")
      ensure(
        http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages").json("group")("blocked").arr.exists(_.str == cUser),
        "the group view does not show the local block, so it cannot be undone from the UI"
      )
      val aRowsBeforeBlock = groupRows(trio.a, groupId)
      ensure(http.post(s"${trio.c.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "blocked words")).ok, "C send failed")
      Thread.sleep(1_500L)
      ensure(groupRows(trio.a, groupId) == aRowsBeforeBlock, "A stored a blocked member's message")
      ensure(!http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages").json("messages").arr.exists(_.obj("body").str == "blocked words"), "A displayed a blocked message")
      ensure(http.post(s"${trio.a.base}/api/chat-groups/$groupId/unblock", ujson.Obj("userPub" -> cUser)).ok, "unblock C failed")
      ensure(
        !http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages").json("group")("blocked").arr.exists(_.str == cUser),
        "the group view still lists C as blocked after unblock"
      )
      ensure(http.post(s"${trio.c.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "after unblock")).ok, "C send after unblock failed")
      awaitValue(trio.a, "A receives C after unblock") { _ =>
        val response = http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages")
        if response.ok && response.json("messages").arr.exists(_.obj("body").str == "after unblock") then Some(response.json) else None
      }

      // A global block applies to every common group, not just this one.
      ensure(http.post(s"${trio.a.base}/api/chat-groups/$groupId/block", ujson.Obj("userPub" -> cUser, "scope" -> "global")).ok, "global block C failed")
      ensure(
        http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages").json("group")("globalBlocked").arr.exists(_.str == cUser),
        "the group view does not show the global group block"
      )
      val aRowsBeforeGlobal = groupRows(trio.a, groupId)
      ensure(http.post(s"${trio.c.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "globally blocked")).ok, "C send failed")
      Thread.sleep(1_500L)
      ensure(groupRows(trio.a, groupId) == aRowsBeforeGlobal, "A stored a globally blocked member's message")
      ensure(
        !http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages").json("messages").arr.exists(_.obj("body").str == "globally blocked"),
        "A displayed a globally blocked message"
      )
      ensure(http.post(s"${trio.a.base}/api/chat-groups/$groupId/unblock", ujson.Obj("userPub" -> cUser, "scope" -> "global")).ok, "global unblock C failed")
      ensure(
        !http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages").json("group")("globalBlocked").arr.exists(_.str == cUser),
        "the group view still lists C as globally blocked after unblock"
      )
      ensure(http.post(s"${trio.c.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "after global unblock")).ok, "C send after global unblock failed")
      awaitValue(trio.a, "A receives C after global unblock") { _ =>
        val response = http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages")
        if response.ok && response.json("messages").arr.exists(_.obj("body").str == "after global unblock") then Some(response.json) else None
      }

      val bSent = http.post(s"${trio.b.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "from b"))
      ensure(bSent.ok, s"B group send failed: ${bSent.status} ${bSent.body}")
      awaitValue(trio.a, "A receives B") { _ =>
        val response = http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages")
        if response.ok && response.json("messages").arr.exists(_.obj("body").str == "from b") then Some(response.json) else None
      }

      // Drop the second message on B only, then observe a gap and repair it through resend-request.
      val beforeDrop = http.get(s"${trio.b.base}/api/chat-groups/$groupId/messages").json
      val seqs       = beforeDrop("messages").arr.toVector.filter(_.obj("author").str == aUser).map(_.obj("authorSeq").num.toLong).sorted
      ensure(seqs.nonEmpty, "B has no A message to drop")
      val droppedSeq = seqs.head
      Using.resource(java.sql.DriverManager.getConnection(s"jdbc:sqlite:${trio.b.dataDir.resolve("data.db")}")) { connection =>
        Using.resource(connection.prepareStatement("DELETE FROM group_messages WHERE group_id = ? AND author_pub = ? AND author_seq = ?")) { statement =>
          statement.setBytes(1, scodec.bits.ByteVector.fromValidHex(groupId).toArray)
          statement.setBytes(2, scodec.bits.ByteVector.fromValidHex(aUser).toArray)
          statement.setLong(3, droppedSeq)
          statement.executeUpdate()
        }
        Using.resource(connection.prepareStatement("DELETE FROM group_received WHERE group_id = ? AND author_pub = ? AND author_seq = ?")) { statement =>
          statement.setBytes(1, scodec.bits.ByteVector.fromValidHex(groupId).toArray)
          statement.setBytes(2, scodec.bits.ByteVector.fromValidHex(aUser).toArray)
          statement.setLong(3, droppedSeq)
          statement.executeUpdate()
        }
      }
      // A later message keeps the hole detectable.
      ensure(http.post(s"${trio.a.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "after hole")).ok, "A follow-up failed")
      val gap = awaitValue(trio.b, "B sees gap") { _ =>
        val response = http.get(s"${trio.b.base}/api/chat-groups/$groupId/messages")
        if response.ok && response.json("gaps").arr.exists(_.obj("count").num > 0) then Some(response.json) else None
      }
      val gapMessage = gap("gaps").arr.head
      val resent = http.post(
        s"${trio.b.base}/api/chat-groups/$groupId/resend",
        ujson.Obj("author" -> gapMessage("author").str, "seqs" -> gapMessage("seqs"))
      )
      ensure(resent.ok, s"resend request failed: ${resent.status} ${resent.body}")
      awaitValue(trio.b, "B gap closes") { _ =>
        val response = http.get(s"${trio.b.base}/api/chat-groups/$groupId/messages")
        if response.ok && response.json("gaps").arr.isEmpty then Some(response.json) else None
      }

      // Roles: A promotes B; B removes C; C cannot send; A's next message does not reach C.
      ensure(http.post(s"${trio.a.base}/api/chat-groups/$groupId/members/role", ujson.Obj("userPub" -> bUser, "role" -> "admin")).ok, "promote B failed")
      awaitValue(trio.b, "B is admin") { _ =>
        val response = http.get(s"${trio.b.base}/api/chat-groups/$groupId/messages")
        val admin    = response.ok && response.json("group")("members").arr.exists { member =>
          member("userPub").str == bUser && member("role").str == "admin"
        }
        if admin then Some(response.json) else None
      }
      ensure(http.post(s"${trio.b.base}/api/chat-groups/$groupId/members/remove", ujson.Obj("userPub" -> cUser)).ok, "B remove C failed")
      awaitValue(trio.c, "C loses group") { state =>
        if state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == groupId)).isEmpty then Some(state) else None
      }
      val cSend = http.post(s"${trio.c.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "still here"))
      ensure(!cSend.ok, "C could send after removal")
      val cCountBefore = groupRows(trio.c, groupId)
      ensure(http.post(s"${trio.a.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "after removal")).ok, "A send after removal failed")
      ensure(groupRows(trio.c, groupId) == cCountBefore, "C received a message after removal")

      val dissolved = http.postEmpty(s"${trio.a.base}/api/chat-groups/$groupId/dissolve")
      ensure(dissolved.ok, s"dissolve failed: ${dissolved.status} ${dissolved.body}")
      awaitValue(trio.b, "B sees dissolved") { _ =>
        val response = http.get(s"${trio.b.base}/api/chat-groups/$groupId/messages")
        if response.ok && response.json("group")("dissolved").bool then Some(response.json) else None
      }
      val afterDissolve = http.post(s"${trio.b.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> "late"))
      ensure(!afterDissolve.ok, "B could send after dissolve")

      // Deleting local history clears message rows but keeps the op log and membership.
      val opsBeforeDelete = groupOps(trio.a, groupId)
      val historyDeleted  = http.delete(s"${trio.a.base}/api/chat-groups/$groupId/messages")
      ensure(historyDeleted.ok, s"delete history failed: ${historyDeleted.status} ${historyDeleted.body}")
      val cleared = http.get(s"${trio.a.base}/api/chat-groups/$groupId/messages")
      ensure(cleared.ok && cleared.json("messages").arr.isEmpty, "history deletion left messages visible")
      ensure(groupOps(trio.a, groupId) == opsBeforeDelete, "history deletion removed membership ops")
      awaitValue(trio.a, "group survives history deletion") { state =>
        state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == groupId))
      }

      // A second group exercises a plain member leaving.
      val second = http.post(s"${trio.a.base}/api/chat-groups", ujson.Obj("name" -> "二人群", "members" -> ujson.Arr(bUser)))
      ensure(second.ok, s"second group create failed: ${second.status} ${second.body}")
      val secondId   = second.json("id").str
      val secondInv  = awaitValue(trio.b, "B second invite") { state =>
        state.obj.get("groupInvites").flatMap(_.arr.find(_.obj("groupId").str == secondId))
      }
      ensure(http.postEmpty(s"${trio.b.base}/api/chat-groups/invites/${secondInv("inviteId").str}/accept").ok, "B accept second failed")
      awaitValue(trio.a, "A sees second group full") { state =>
        state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == secondId)).filter(_.obj("memberCount").num == 2)
      }
      awaitValue(trio.b, "B sees second group full") { state =>
        state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == secondId)).filter(_.obj("memberCount").num == 2)
      }
      ensure(http.postEmpty(s"${trio.b.base}/api/chat-groups/$secondId/leave").ok, "B leave failed")
      awaitValue(trio.a, "A sees B leave") { state =>
        state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == secondId)).filter(_.obj("memberCount").num == 1)
      }
      awaitValue(trio.b, "B loses second group") { state =>
        if state.obj.get("chatGroups").flatMap(_.arr.find(_.obj("id").str == secondId)).isEmpty then Some(state) else None
      }

      s"group=$groupId members=3 preJoinHidden=ok block=ok globalBlock=ok resent=$droppedSeq removal=ok dissolve=ok history=ok leave=ok handshakes=${handshakes.size}"
    }

  private def dbCounts(service: ServiceProcess): String =
    Using.resource(java.sql.DriverManager.getConnection(s"jdbc:sqlite:${service.dataDir.resolve("data.db")}")) { connection =>
      def count(sql: String): Long =
        Using.resource(connection.createStatement()) { statement =>
          Using.resource(statement.executeQuery(sql)) { result =>
            result.next()
            result.getLong(1)
          }
        }
      s"messages=${count("SELECT COUNT(*) FROM messages")} group_messages=${count("SELECT COUNT(*) FROM group_messages")} " +
        s"invites=${count("SELECT COUNT(*) FROM group_invites")} ops=${count("SELECT COUNT(*) FROM group_ops")}"
    }

  private def groupOps(service: ServiceProcess, groupId: String): Long =
    Using.resource(java.sql.DriverManager.getConnection(s"jdbc:sqlite:${service.dataDir.resolve("data.db")}")) { connection =>
      Using.resource(connection.prepareStatement("SELECT COUNT(*) FROM group_ops WHERE group_id = ?")) { statement =>
        statement.setBytes(1, scodec.bits.ByteVector.fromValidHex(groupId).toArray)
        Using.resource(statement.executeQuery()) { result =>
          result.next()
          result.getLong(1)
        }
      }
    }

  private def groupRows(service: ServiceProcess, groupId: String): Long =
    Using.resource(java.sql.DriverManager.getConnection(s"jdbc:sqlite:${service.dataDir.resolve("data.db")}")) { connection =>
      Using.resource(connection.prepareStatement("SELECT COUNT(*) FROM group_received WHERE group_id = ?")) { statement =>
        statement.setBytes(1, scodec.bits.ByteVector.fromValidHex(groupId).toArray)
        Using.resource(statement.executeQuery()) { result =>
          result.next()
          result.getLong(1)
        }
      }
    }

  private def awaitValue(service: ServiceProcess, label: String)(probe: Value => Option[Value]): Value =
    E2E.await(s"${service.name} $label", Duration.ofSeconds(30)) {
      val response = http.get(s"${service.base}/api/state")
      if response.ok then probe(response.json) else None
    }

  private def ensure(value: Boolean, message: => String): Unit =
    if !value then throw new AssertionError(message)

  private final case class HandshakeResult(aUser: String, bUser: String)

  private def handshake(a: ServiceProcess, b: ServiceProcess): HandshakeResult =
    val aUser              = a.identityUser
    val bUser              = b.identityUser
    val (invitationId, text) = a.createInvitation(Some(s"@${b.name}"))
    val received            = b.receiveInvitation(text, Some(s"@${a.name}"))
    ensure(received == invitationId, "invitation id mismatch")
    b.acceptInvitation(invitationId)
    a.awaitContacts(bUser)
    b.awaitContacts(aUser)
    a.verifySafety(bUser)
    b.verifySafety(aUser)
    a.awaitSafety(bUser, verified = true)
    b.awaitSafety(aUser, verified = true)
    HandshakeResult(aUser, bUser)

  private final case class Trio(a: ServiceProcess, b: ServiceProcess, c: ServiceProcess, relay: RelayHandle):
    def close(): Unit =
      Vector(a, b, c).foreach(service => try service.stop(assertLocked = false) catch case NonFatal(_) => ())
      try relay.stop() catch case NonFatal(_) => ()

    def diagnostics: String =
      Vector(a, b, c).map(service => s"${service.diagnostics}\n${dbCounts(service)}\n${service.logTail(80)}").mkString("\n\n")

  private def withTrio[A](body: Trio => A): A =
    val relay = new RelayHandle
    relay.start(0)
    val dirs  = Vector.fill(3)(Files.createTempDirectory("yochat-s6-"))
    val trio  =
      Trio(
        new ServiceProcess("A", E2E.freePort(), dirs(0), relay.port, dirs(0).resolve("server.log")),
        new ServiceProcess("B", E2E.freePort(), dirs(1), relay.port, dirs(1).resolve("server.log")),
        new ServiceProcess("C", E2E.freePort(), dirs(2), relay.port, dirs(2).resolve("server.log")),
        relay
      )
    try
      trio.a.start()
      trio.b.start()
      trio.c.start()
      trio.a.unlock()
      trio.b.unlock()
      trio.c.unlock()
      trio.a.awaitOnline(online = true)
      trio.b.awaitOnline(online = true)
      trio.c.awaitOnline(online = true)
      body(trio)
    catch
      case NonFatal(error) =>
        throw new AssertionError(s"trio failed: ${error.getMessage}\n${trio.diagnostics}", error)
    finally
      trio.close()
      dirs.foreach(E2E.deleteTree)
