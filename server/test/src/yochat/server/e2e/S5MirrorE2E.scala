package yochat.server.e2e

import java.nio.file.{Files, Path}
import java.time.Duration

import scala.util.control.NonFatal

/** S5 mirror contract: a requester registers a downloaded copy as a mirror, the source advertises it, consent gates
  * access, and the requester completes after the source goes offline.
  */
object S5MirrorE2E:

  private val label = "S5MirrorE2E"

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
      val cDir = Files.createTempDirectory("yochat-e2e-c-")
      val c    = new ServiceProcess("C", E2E.freePort(), cDir, pair.relay.port, cDir.resolve("server.log"))
      c.start()
      c.unlock()
      c.awaitOnline(online = true)
      try
        val ab = E2EEnvironment.handshake(pair)
        verify(pair.a, ab.bUser)
        verify(pair.b, ab.aUser)
        val ac = handshake(pair.a, c, "@C", "@A")
        verify(pair.a, ac.bUser)
        verify(c, ac.aUser)
        val bc = handshake(pair.b, c, "@C", "@B")
        verify(pair.b, bc.bUser)
        verify(c, bc.aUser)

        val root   = Files.createTempDirectory("yochat-s5-mirror-")
        val source = root.resolve("mirror.bin")
        val data   = Array.tabulate[Byte](32 * 1024 * 1024 + 17)(index => (index % 251).toByte)
        Files.write(source, data)
        try
          val first = send(pair.a, ac.aConversation, source)
          val firstMessage = awaitFileMessage(c, ac.bConversation, first)
          val (firstDownloadId, firstDownload) = download(c, firstMessage)
          ensure(Files.size(Path.of(firstDownload)) == data.length.toLong, "C's source copy has the wrong size")
          val mirrored = new Http().post(s"${c.base}/api/files/mirrors/$firstDownloadId/register", ujson.Obj())
          ensure(mirrored.ok, s"mirror registration failed: ${mirrored.status} ${mirrored.body}")
          Thread.sleep(2_000L)

          Thread.sleep(3_000L)
          val second = send(pair.a, ab.aConversation, source)
          val secondMessage = awaitFileMessage(pair.b, ab.bConversation, second)
          val warmup = startDownload(pair.b, secondMessage)
          ensure(warmup.ok, s"warmup download failed: ${warmup.status} ${warmup.body}")
          val consent = E2E.await("C asks for mirror consent", Duration.ofSeconds(20)) {
            val response = new Http().get(s"${c.base}/api/files/consents")
            if response.ok then response.json.arr.headOption.map(_.obj("id").str) else None
          }
          val answered = new Http().post(s"${c.base}/api/files/consents/$consent", ujson.Obj("decision" -> "always"))
          ensure(answered.ok, s"consent answer failed: ${answered.status} ${answered.body}")

          val thirdDownload = startDownload(pair.b, secondMessage)
          ensure(thirdDownload.ok, s"mirror-backed download did not start: ${thirdDownload.status} ${thirdDownload.body}")
          val thirdId = thirdDownload.json("downloadId").str
          E2E.awaitTrue("B uses two sources", Duration.ofSeconds(20)) {
            val response = new Http().get(s"${pair.b.base}/api/files/downloads")
            response.ok && response.json.arr.exists(value => value.obj("downloadId").str == thirdId && E2E.longValue(value("sources")) >= 2L)
          }
          pair.a.stop()
          val completed = awaitComplete(pair.b, thirdId)
          ensure(java.util.Arrays.equals(Files.readAllBytes(Path.of(completed)), data), "mirror-backed bytes differ")
          val summary = new Http().get(s"${c.base}/api/files/summary")
          ensure(summary.ok, s"C summary failed: ${summary.status} ${summary.body}")
          ensure(E2E.longValue(summary.json("downloads")) >= 1L, s"C did not serve the mirror: ${summary.json}")
          s"mirror=${mirrored.body} download=$completed"
        finally E2E.deleteTree(root)
      finally
        try c.stop(assertLocked = false)
        catch case NonFatal(_) => ()
        E2E.deleteTree(cDir)
    }

  private def handshake(a: ServiceProcess, b: ServiceProcess, bExpected: String, aExpected: String): Handshake =
    val aUser = a.identityUser
    val bUser = b.identityUser
    val (invitationId, text) = a.createInvitation(Some(bExpected))
    val received             = b.receiveInvitation(text, Some(aExpected))
    if received != invitationId then throw new AssertionError("invitation id mismatch")
    val accepted = b.tryAcceptInvitation(invitationId)
    ensure(accepted.ok, s"accept failed: ${accepted.status} ${accepted.body}")
    a.awaitContacts(bUser)
    b.awaitContacts(aUser)
    Handshake(aUser, bUser, a.conversationId(bUser), b.conversationId(aUser))

  private def verify(process: ServiceProcess, peer: String): Unit =
    process.verifySafety(peer)
    process.awaitSafety(peer, verified = true)

  private def send(process: ServiceProcess, conversationId: String, path: Path): String =
    val response = new Http().post(
      s"${process.base}/api/files/send",
      ujson.Obj("conversationId" -> conversationId, "path" -> path.toString, "copy" -> false, "expiryDays" -> 7, "caption" -> "")
    )
    ensure(response.ok, s"send failed: ${response.status} ${response.body}")
    response.json("sendId").str

  private def awaitFileMessage(process: ServiceProcess, conversationId: String, sendId: String): Long =
    E2E.await("file message arrived", Duration.ofSeconds(20)) {
      val response = process.tryMessages(conversationId)
      if !response.ok then None
      else
        response.json.arr.toVector.collectFirst {
          case message if message.obj.get("file").exists(_.obj.get("sendId").exists(_.str == sendId)) =>
            E2E.longValue(message("id"))
        }
    }

  private def startDownload(process: ServiceProcess, messageId: Long): HttpResult =
    new Http().post(s"${process.base}/api/files/downloads", ujson.Obj("messageId" -> messageId))

  private def downloadId(process: ServiceProcess, messageId: Long): String =
    val started = startDownload(process, messageId)
    ensure(started.ok, s"download start failed: ${started.status} ${started.body}")
    started.json("downloadId").str

  private def download(process: ServiceProcess, messageId: Long): (String, String) =
    val id = downloadId(process, messageId)
    (id, awaitComplete(process, id))

  private def awaitComplete(process: ServiceProcess, downloadId: String): String =
    E2E.await(s"download $downloadId complete", Duration.ofSeconds(60)) {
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
