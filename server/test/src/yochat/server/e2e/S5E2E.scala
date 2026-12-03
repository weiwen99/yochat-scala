package yochat.server.e2e

import java.nio.file.{Files, Path}

import scodec.bits.ByteVector
import java.time.Duration

import scala.util.control.NonFatal

/** Fixed S5 contract: send, revoke, reverse send, share browse/download, provider offline, and records isolation. */
object S5E2E:

  private val label = "S5E2E"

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
    E2EEnvironment.withPair { pair =>
      val handshake = E2EEnvironment.handshake(pair)
      pair.a.verifySafety(handshake.bUser)
      pair.b.verifySafety(handshake.aUser)
      pair.a.awaitSafety(handshake.bUser, verified = true)
      pair.b.awaitSafety(handshake.aUser, verified = true)
      val http   = new Http
      val root   = Files.createTempDirectory("yochat-s5-files-")
      val source = root.resolve("report.bin")
      val data   = Array.tabulate[Byte](1024 * 1024 + 333)(index => (index % 251).toByte)
      Files.write(source, data)

      try
        val sent = http.post(
          s"${pair.a.base}/api/files/send",
          ujson.Obj(
            "conversationId" -> handshake.aConversation,
            "path"           -> source.toString,
            "copy"           -> false,
            "expiryDays"     -> 7,
            "caption"        -> "报告"
          )
        )
        ensure(sent.ok, s"A send failed: ${sent.status} ${sent.body}")
        val sendId = sent.json("sendId").str
        ensure(E2E.longValue(sent.json("messageId")) > 0L, "send did not return a message id")

        val messageId =
          try
            E2E.await("B receives the file message", Duration.ofSeconds(20)) {
              fileMessage(pair.b, handshake.bConversation, sendId).map(_._1)
            }
          catch
            case error if NonFatal(error) =>
              println(s"A_MESSAGES=${pair.a.tryMessages(handshake.aConversation).body}")
              println(s"B_MESSAGES=${pair.b.tryMessages(handshake.bConversation).body}")
              println(s"A_STATE=${pair.a.state}")
              throw error
        val downloaded = download(pair.b, messageId)
        ensure(Files.size(Path.of(downloaded)) == data.length.toLong, "downloaded size differs")
        ensure(java.util.Arrays.equals(Files.readAllBytes(Path.of(downloaded)), data), "downloaded bytes differ")

        E2E.await("A records the download", Duration.ofSeconds(15)) {
          val value = http.get(s"${pair.a.base}/api/files/summary").json
          if E2E.longValue(value("downloads")) >= 1L && E2E.longValue(value("successes")) >= 1L then Some(value) else None
        }
        E2E.await("B records the provider download", Duration.ofSeconds(15)) {
          val value = http.get(s"${pair.b.base}/api/files/summary").json
          if E2E.longValue(value("downloads")) >= 1L then Some(value) else None
        }
        val recordsA = http.get(s"${pair.a.base}/api/files/records?limit=50").json
        ensure(recordsA.arr.nonEmpty, "A has no transfer records")

        val revoked = http.post(s"${pair.a.base}/api/files/messages/$messageId/revoke", ujson.Obj())
        ensure(revoked.ok, s"revoke failed: ${revoked.status} ${revoked.body}")
        val denied = startDownload(pair.b, messageId)
        if denied.ok then
          val failed = awaitDownloadFailure(pair.b, denied.json("downloadId").str)
          ensure(failed.contains("revoked"), s"revoked download should fail with revoked: $failed")
        else ensure(denied.body.contains("revoked"), s"revoked download rejected with another reason: ${denied.status} ${denied.body}")
        ensure(Files.exists(Path.of(downloaded)), "revoking must not delete bytes already obtained")

        val expiryFile = root.resolve("expiry.bin")
        Files.write(expiryFile, Array.tabulate[Byte](1024)(index => index.toByte))
        val expirySent = http.post(
          s"${pair.a.base}/api/files/send",
          ujson.Obj(
            "conversationId" -> handshake.aConversation,
            "path"           -> expiryFile.toString,
            "copy"           -> false,
            "expiryDays"     -> 7,
            "caption"        -> ""
          )
        )
        ensure(expirySent.ok, s"expiry send failed: ${expirySent.status} ${expirySent.body}")
        val expirySendId = expirySent.json("sendId").str
        val expiryMessageId = E2E.await("B receives the expiry file message", Duration.ofSeconds(20)) {
          fileMessage(pair.b, handshake.bConversation, expirySendId).map(_._1)
        }
        expireSend(pair.a.dataDir, expirySendId)
        val expiryDownload = startDownload(pair.b, expiryMessageId)
        if expiryDownload.ok then
          val reason = awaitDownloadFailure(pair.b, expiryDownload.json("downloadId").str)
          ensure(reason.contains("expired"), s"expired download should fail with expired: $reason")
        else ensure(expiryDownload.body.contains("expired"), s"expired download rejected with another reason: ${expiryDownload.status} ${expiryDownload.body}")

        val reverse = root.resolve("reverse.bin")
        val reverseData = Array.tabulate[Byte](256 * 1024 + 7)(index => (index % 239).toByte)
        Files.write(reverse, reverseData)
        val reverseSent = http.post(
          s"${pair.b.base}/api/files/send",
          ujson.Obj(
            "conversationId" -> handshake.bConversation,
            "path"           -> reverse.toString,
            "copy"           -> false,
            "expiryDays"     -> 7,
            "caption"        -> ""
          )
        )
        ensure(reverseSent.ok, s"B send failed: ${reverseSent.status} ${reverseSent.body}")
        val reverseSendId = reverseSent.json("sendId").str
        val reverseMessageId = E2E.await("A receives the reverse file message", Duration.ofSeconds(20)) {
          fileMessage(pair.a, handshake.aConversation, reverseSendId).map(_._1)
        }
        val reversePath = download(pair.a, reverseMessageId)
        ensure(java.util.Arrays.equals(Files.readAllBytes(Path.of(reversePath)), reverseData), "reverse bytes differ")

        val shareRoot = root.resolve("share")
        Files.createDirectories(shareRoot)
        val sharedFile = shareRoot.resolve("inside.txt")
        Files.writeString(sharedFile, "shared-content")
        val shared = http.post(
          s"${pair.a.base}/api/files/shares",
          ujson.Obj(
            "path"        -> shareRoot.toString,
            "displayName" -> "共享目录",
            "kind"        -> "dir",
            "grants"      -> ujson.Arr(ujson.Obj("scope" -> "all", "id" -> ""))
          )
        )
        ensure(shared.ok, s"share create failed: ${shared.status} ${shared.body}")
        val shareId = shared.json("shareId").str
        val browsed = E2E.await("B sees A's share", Duration.ofSeconds(15)) {
          val response = http.get(s"${pair.b.base}/api/files/browse/${handshake.aUser}")
          if response.ok && response.json.arr.exists(_.obj("shareId").str == shareId) then Some(response.json) else None
        }
        ensure(browsed.arr.size >= 1, "browse returned no shares")
        val listed = http.get(s"${pair.b.base}/api/files/browse/${handshake.aUser}/$shareId?path=")
        ensure(listed.ok, s"directory listing failed: ${listed.status} ${listed.body}")
        ensure(listed.json("entries").arr.exists(_.obj("name").str == "inside.txt"), "directory listing misses the file")

        val shareDownload = http.post(
          s"${pair.b.base}/api/files/downloads",
          ujson.Obj("peerUser" -> handshake.aUser, "shareId" -> shareId, "path" -> "inside.txt")
        )
        ensure(shareDownload.ok, s"share download failed: ${shareDownload.status} ${shareDownload.body}")
        val shareDownloadId = shareDownload.json("downloadId").str
        val sharePath = awaitDownload(pair.b, shareDownloadId)
        ensure(Files.readString(Path.of(sharePath)) == "shared-content", "shared file bytes differ")

        pair.a.stop()
        val offline = http.get(s"${pair.b.base}/api/files/browse/${handshake.aUser}")
        ensure(offline.status != 200, s"offline provider unexpectedly answered: ${offline.status} ${offline.body}")
        pair.a.start(expectExisting = true)
        pair.a.unlock()
        pair.a.awaitOnline(online = true)
        val onlineAgain = E2E.await("browse resumes after provider restart", Duration.ofSeconds(20)) {
          val response = http.get(s"${pair.b.base}/api/files/browse/${handshake.aUser}")
          if response.ok then Some(response.json) else None
        }
        ensure(onlineAgain.arr.exists(_.obj("shareId").str == shareId), "share missing after provider restart")

        val deleted = http.post(s"${pair.a.base}/api/files/records", ujson.Obj())
        ensure(deleted.ok, s"record delete failed: ${deleted.status} ${deleted.body}")
        ensure(E2E.longValue(deleted.json("deleted")) >= 1L, "record delete removed nothing")

        s"sendId=$sendId download=$downloaded reverse=$reversePath share=$shareId"
      finally E2E.deleteTree(root)
    }

  private def fileMessage(process: ServiceProcess, conversationId: String, sendId: String): Option[(Long, String)] =
    val response = process.tryMessages(conversationId)
    if !response.ok then None
    else
      response.json.arr.toVector.collectFirst {
        case message if message.obj.get("file").exists(_.obj.get("sendId").exists(_.str == sendId)) =>
          (E2E.longValue(message("id")), message("file")("displayName").str)
      }

  private def expireSend(dataDir: Path, sendId: String): Unit =
    val connection = java.sql.DriverManager.getConnection(s"jdbc:sqlite:${dataDir.resolve("data.db")}")
    try
      connection.createStatement().execute(s"PRAGMA busy_timeout = 10000")
      val statement = connection.prepareStatement("UPDATE file_sends SET expires_at = 1 WHERE send_id = ?")
      try
        statement.setBytes(1, ByteVector.fromHex(sendId).getOrElse(throw new AssertionError("send id")).toArray)
        statement.executeUpdate()
      finally statement.close()
    finally connection.close()

  private def startDownload(process: ServiceProcess, messageId: Long): HttpResult =
    new Http().post(s"${process.base}/api/files/downloads", ujson.Obj("messageId" -> messageId))

  private def download(process: ServiceProcess, messageId: Long): String =
    val started = startDownload(process, messageId)
    ensure(started.ok, s"download start failed: ${started.status} ${started.body}")
    awaitDownload(process, started.json("downloadId").str)

  private def awaitDownloadFailure(process: ServiceProcess, downloadId: String): Option[String] =
    E2E.await(s"download $downloadId failed", Duration.ofSeconds(25)) {
      val response = new Http().get(s"${process.base}/api/files/downloads")
      if !response.ok then None
      else
        response.json.arr.toVector.find(_.obj("downloadId").str == downloadId).flatMap { value =>
          value.obj.get("state").map(_.str) match
            case Some("failed") => Some(value.obj.get("error").map(_.str))
            case Some("complete") => throw new AssertionError(s"download unexpectedly completed: $value")
            case _ => None
        }
    }

  private def awaitDownload(process: ServiceProcess, downloadId: String): String =
    E2E.await(s"download $downloadId complete", Duration.ofSeconds(40)) {
      val response = new Http().get(s"${process.base}/api/files/downloads")
      if !response.ok then None
      else
        response.json.arr.toVector.find(_.obj("downloadId").str == downloadId).flatMap { value =>
          value.obj.get("state").map(_.str) match
            case Some("complete") => value.obj.get("path").map(_.str)
            case Some("failed")   => throw new AssertionError(s"download failed: $value")
            case _                => None
        }
    }

  private def ensure(condition: Boolean, message: String): Unit =
    if !condition then throw new AssertionError(message)
