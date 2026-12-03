package yochat.server.e2e

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.sql.{Connection, PreparedStatement}
import java.time.Duration
import java.util.concurrent.{CompletableFuture, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.control.NonFatal

import ujson.Value

/** 16-member group scale gate (ADR-0021): 120 pairwise handshakes, one at-cap group, functional fanout, and the measured 1,000-message timing
  * gate. `--perf` runs the timing gate; `--observe` records numbers on a non-baseline host without asserting the threshold.
  */
object GroupScaleE2E:

  private val Members  = 16
  private val Warmup   = 200
  private val Measured = 1_000
  private val InFlight = 32
  private val GateMs   = 120_000L
  private val SafetyMs = 300_000L
  private val PollMs   = 25L

  private val http = new Http
  private val outboundDirection = yochat.store.GroupMessageDirection.code(yochat.store.GroupMessageDirection.Outbound)
  private given ExecutionContext = ExecutionContext.global

  def main(args: Array[String]): Unit =
    val perf    = args.contains("--perf")
    val observe = args.contains("--observe")
    val label   = if perf then "GROUP-PERF" else "GROUP-E2E"
    val started = System.nanoTime()
    try
      val evidence = run(perf, observe)
      val elapsed  = (System.nanoTime() - started) / 1_000_000L
      println(s"$label PASS duration_ms=$elapsed evidence=$evidence")
    catch
      case NonFatal(error) =>
        val message = s"${error.getClass.getSimpleName}: ${Option(error.getMessage).getOrElse("")}"
        println(s"$label FAIL $message")
        error.printStackTrace()
        System.exit(1)

  private def run(perf: Boolean, observe: Boolean): String =
    withCluster { cluster =>
      val a      = cluster.a
      val others = cluster.services.tail
      val startedHandshakes = System.nanoTime()
      handshakeAll(cluster.services)
      val handshakeMs = (System.nanoTime() - startedHandshakes) / 1_000_000L
      ensure(handshakeMs < 240_000L, s"120 handshakes took ${handshakeMs}ms")

      val aUser = a.identityUser
      val aHex  = aUser
      val created = http.post(
        s"${a.base}/api/chat-groups",
        ujson.Obj("name" -> "16 人群", "members" -> ujson.Arr(others.map(service => ujson.Str(service.identityUser))*))
      )
      ensure(created.ok, s"create group failed: ${created.status} ${created.body}")
      val groupId = created.json("id").str

      others.foreach { service =>
        val invite = awaitState(service, "group invite", Duration.ofSeconds(30)) { state =>
          state.obj.get("groupInvites").flatMap(_.arr.find(_.obj("groupId").str == groupId))
          }
        val accepted = http.postEmpty(s"${service.base}/api/chat-groups/invites/${invite("inviteId").str}/accept")
        ensure(accepted.ok, s"${service.name} accept failed: ${accepted.status} ${accepted.body}")
      }
      cluster.services.foreach(service => awaitMemberCount(service, groupId, Members, Duration.ofSeconds(60)))

      val functionalBody = "group-scale-probe"
      val functional     = postGroupMessage(a, groupId, functionalBody)
      val functionalSeq  = functional("authorSeq").num.toLong
      ensure(functional("sent").num.toInt == Members - 1, s"functional send sent=${functional("sent")}")
      ensure(functional("unreachable").arr.isEmpty, s"functional send unreachable=${functional("unreachable")}")

      others.foreach { service =>
        awaitState(service, "functional message", Duration.ofSeconds(30)) { _ =>
          val response = http.get(s"${service.base}/api/chat-groups/$groupId/messages")
          if response.ok then
            val rows = response.json("messages").arr.filter(row => row.obj("authorSeq").num == functionalSeq && row.obj("author").str == aHex)
            if rows.size == 1 && rows.head.obj("body").str == functionalBody then Some(()) else None
          else None
        }
      }
      awaitState(a, "A dedupes 15 copies", Duration.ofSeconds(30)) { _ =>
        val response = http.get(s"${a.base}/api/chat-groups/$groupId/messages")
        if response.ok then
          val rows = response.json("messages").arr.filter(_.obj("authorSeq").num == functionalSeq)
          if rows.size == 1 && rows.head.obj("state").str == "delivered" then Some(()) else None
        else None
      }

      if !perf then
        val receipt = writeReceipt(
          perf = false,
          observe = observe,
          verdict = "PASS",
          fields = Map(
            "members" -> ujson.Num(Members),
            "handshakes" -> ujson.Num(120),
            "handshake_ms" -> ujson.Num(handshakeMs.toDouble),
            "sent_per_message" -> ujson.Num(Members - 1)
          )
        )
        s"members=$Members handshakes=120 group=$groupId functional=ok receipt=$receipt"
      else
        runMeasured(cluster, groupId, aHex, functionalSeq, observe)
    }

  private def runMeasured(cluster: Cluster, groupId: String, authorHex: String, functionalSeq: Long, pollerObserve: Boolean): String =
    val a          = cluster.a
    val others     = cluster.services.tail
    val warmupFrom = functionalSeq + 1
    val warmupTo   = functionalSeq + Warmup
    val from       = warmupTo + 1
    val to         = warmupTo + Measured

    sendBatches(a, groupId, (warmupFrom to warmupTo).toVector.map(seq => f"w-$seq%05d"), None)
    awaitReceivers(others, groupId, authorHex, warmupFrom, warmupTo, "warmup", SafetyMs)
    val rssBefore = cluster.services.map(service => service.name -> service.rssKb).toMap

    val poller = new DrainPoller(others, a, groupId, authorHex, from, to, observe = pollerObserve)
    try
      poller.start()
      val startedAt = System.nanoTime()
      sendBatches(a, groupId, (from to to).toVector.map(seq => f"m-$seq%05d"), Some(startedAt))
      poller.await(SafetyMs)
      val durationMs = poller.durationMs
      val rssAfter   = cluster.services.map(service => service.name -> service.rssKb).toMap
      val deltas = cluster.services.map { service =>
        val before = rssBefore.getOrElse(service.name, -1L)
        val after  = rssAfter.getOrElse(service.name, -1L)
        service.name -> (if before > 0 && after > 0 then (after - before) else -1L)
      }
      val measuredDeltas = deltas.map(_._2).filter(_ >= 0).sorted
      val medianMb = if measuredDeltas.isEmpty then 0.0 else measuredDeltas(measuredDeltas.size / 2) / 1024.0
      val maxPair  = deltas.toVector.filter(_._2 >= 0).maxByOption(_._2)
      val (frames, bytes) = ciphertextShape(a, groupId, authorHex, from)
      ensure(frames == Members - 1, s"frames per message=$frames, expected ${Members - 1}")
      val receivers = poller.receiverDurations
      ensure(receivers.forall(_ >= 0), s"receiver durations incomplete: $receivers")
      val verdict = if durationMs < GateMs || poller.observing then "PASS" else "FAIL"
      val receipt = writeReceipt(
        perf = true,
        observe = poller.observing,
        verdict = verdict,
        fields = measuredFields(poller, receivers, durationMs, medianMb, maxPair, frames, bytes)
      )
      val evidence =
        s"members=$Members messages=$Measured duration_ms=$durationMs ack_ms=${poller.ackMs} " +
          s"receivers_max_ms=${receivers.max} frames=$frames rss_median_mb=${"%.1f".format(medianMb)} receipt=$receipt"
      if verdict == "FAIL" then throw new AssertionError(s"group gate exceeded ${GateMs}ms: $evidence")
      evidence
    finally poller.close()

  private def measuredFields(
    poller: DrainPoller,
    receivers: Vector[Long],
    durationMs: Long,
    medianMb: Double,
    maxPair: Option[(String, Long)],
    frames: Int,
    bytes: Long
  ): Map[String, Value] =
    val fields = scala.collection.mutable.LinkedHashMap.empty[String, Value]
    fields("members") = ujson.Num(Members)
    fields("messages") = ujson.Num(Measured)
    fields("warmup") = ujson.Num(Warmup)
    fields("in_flight") = ujson.Num(InFlight)
    fields("duration_ms") = ujson.Num(durationMs.toDouble)
    fields("gate_ms") = ujson.Num(GateMs.toDouble)
    fields("receivers_ms") = ujson.Arr(receivers.map(value => ujson.Num(value.toDouble))*)
    fields("receivers_max_ms") = ujson.Num(receivers.max.toDouble)
    fields("receivers_median_ms") = ujson.Num(receivers.sorted.apply(receivers.size / 2).toDouble)
    fields("ack_ms") = ujson.Num(poller.ackMs.toDouble)
    fields("rss_delta_mb_median") = ujson.Num(medianMb)
    fields("rss_delta_mb_max") = ujson.Num(maxPair.map(_._2).getOrElse(-1L) / 1024.0)
    fields("rss_delta_max_process") = ujson.Str(maxPair.map(_._1).getOrElse(""))
    fields("frames_per_message") = ujson.Num(frames)
    fields("ciphertext_bytes") = ujson.Num(bytes.toDouble)
    fields("pending_outgoing_peak") = ujson.Num(poller.pendingPeak.toDouble)
    fields("sent_per_message") = ujson.Num(Members - 1)
    fields.toMap

  private def sendBatches(a: ServiceProcess, groupId: String, bodies: Vector[String], gateStart: Option[Long]): Unit =
    bodies.grouped(InFlight).foreach { batch =>
      gateStart.foreach { started =>
        val elapsed = (System.nanoTime() - started) / 1_000_000L
        if elapsed > GateMs then throw new AssertionError(s"group gate exceeded ${GateMs}ms while sending (${elapsed}ms)")
      }
      val futures = batch.map(body => http.postAsync(s"${a.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> body)))
      CompletableFuture.allOf(futures*).orTimeout(30, TimeUnit.SECONDS).join()
      futures.foreach { future =>
        val result = future.join()
        ensure(result.status == 200, s"group send failed: ${result.status} ${result.body}")
        val json = result.json
        ensure(json("sent").num.toInt == Members - 1, s"sent=${json("sent")}")
        ensure(json("unreachable").arr.isEmpty, s"unreachable=${json("unreachable")}")
      }
    }

  private def awaitReceivers(
    receivers: Vector[ServiceProcess],
    groupId: String,
    authorHex: String,
    from: Long,
    to: Long,
    label: String,
    timeoutMs: Long
  ): Unit =
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    var pending  = receivers
    while pending.nonEmpty && System.nanoTime() < deadline do
      pending = pending.filterNot(service => receiverSeqs(service, groupId, authorHex, from, to) >= (to - from + 1))
      if pending.nonEmpty then Thread.sleep(PollMs)
    ensure(pending.isEmpty, s"$label not drained: ${pending.map(_.name).mkString(",")}")

  private def receiverSeqs(service: ServiceProcess, groupId: String, authorHex: String, from: Long, to: Long): Long =
    queryLong(
      service,
      "SELECT COUNT(DISTINCT author_seq) FROM group_received WHERE group_id = ? AND author_pub = ? AND author_seq BETWEEN ? AND ?",
      statement =>
        statement.setBytes(1, hexBytes(groupId))
        statement.setBytes(2, hexBytes(authorHex))
        statement.setLong(3, from)
        statement.setLong(4, to)
    )

  private def ciphertextShape(a: ServiceProcess, groupId: String, authorHex: String, seq: Long): (Int, Long) =
    val connection = openRead(a.dataDir.resolve("data.db"))
    try
      val statement = connection.prepareStatement(
        "SELECT COUNT(*), COALESCE(SUM(LENGTH(wire)), 0) FROM messages m JOIN group_messages g ON g.message_id = m.id " +
          s"WHERE g.group_id = ? AND g.author_pub = ? AND g.author_seq = ? AND g.direction = $outboundDirection"
      )
      try
        statement.setBytes(1, hexBytes(groupId))
        statement.setBytes(2, hexBytes(authorHex))
        statement.setLong(3, seq)
        val result = statement.executeQuery()
        try
          result.next()
          (result.getInt(1), result.getLong(2))
        finally result.close()
      finally statement.close()
    finally connection.close()

  private def postGroupMessage(a: ServiceProcess, groupId: String, body: String): Value =
    val response = http.post(s"${a.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> body))
    ensure(response.ok, s"group send failed: ${response.status} ${response.body}")
    response.json

  private def awaitMemberCount(service: ServiceProcess, groupId: String, expected: Int, timeout: Duration): Unit =
    awaitState(service, s"memberCount=$expected", timeout) { state =>
      state.obj
        .get("chatGroups")
        .flatMap(_.arr.find(_.obj("id").str == groupId))
        .filter(_.obj("memberCount").num == expected)
    }

  private def awaitState[A](service: ServiceProcess, label: String, timeout: Duration)(probe: Value => Option[A]): A =
    E2E.await(s"${service.name} $label", timeout, Duration.ofMillis(PollMs)) {
      val response = http.get(s"${service.base}/api/state")
      if response.ok then probe(response.json) else None
    }

  private def handshakeAll(services: Vector[ServiceProcess]): Unit =
    schedule(services.size).foreach { round =>
      Await.result(
        Future.traverse(round.toVector) { case (left, right) => Future(handshake(services(left), services(right))) },
        180.seconds
      )
    }

  /** Circle-method schedule: `n-1` rounds of `n/2` disjoint pairs, every unordered pair exactly once. */
  private def schedule(n: Int): Vector[Vector[(Int, Int)]] =
    require(n % 2 == 0, "even member count required")
    (0 until n - 1).map { round =>
      val rotated = (0 until n - 1).map(index => 1 + ((index + round) % (n - 1)))
      val pairs   = Vector((0, rotated(0))) ++ (1 until n / 2).map(index => (rotated(index), rotated(n - 1 - index)))
      pairs
    }.toVector

  private def handshake(left: ServiceProcess, right: ServiceProcess): Unit =
    val leftUser            = left.identityUser
    val rightUser           = right.identityUser
    val (invitationId, text) = left.createInvitation(Some(s"@${right.name}"))
    val received            = right.receiveInvitation(text, Some(s"@${left.name}"))
    ensure(received == invitationId, "invitation id mismatch")
    right.acceptInvitation(invitationId)
    left.awaitContacts(rightUser)
    right.awaitContacts(leftUser)
    left.verifySafety(rightUser)
    right.verifySafety(leftUser)
    left.awaitSafety(rightUser, verified = true)
    right.awaitSafety(leftUser, verified = true)

  private final case class Cluster(services: Vector[ServiceProcess], relay: RelayHandle, directories: Vector[Path]):
    def a: ServiceProcess = services.head

    def close(): Unit =
      services.foreach(service => try service.stop(assertLocked = false) catch case NonFatal(_) => ())
      try relay.stop() catch case NonFatal(_) => ()

    def diagnostics: String =
      services.map(service => s"${service.diagnostics}\n${service.logTail(60)}").mkString("\n\n")

  private def withCluster[A](body: Cluster => A): A =
    val relay  = new RelayHandle
    relay.start(0)
    val names  = (0 until Members).map(index => ('A' + index).toChar.toString).toVector
    val dirs   = Vector.fill(Members)(Files.createTempDirectory("yochat-group-scale-"))
    val services = names.zipWithIndex.map { case (name, index) =>
      new ServiceProcess(name, E2E.freePort(), dirs(index), relay.port, dirs(index).resolve("server.log"))
    }
    val cluster = Cluster(services, relay, dirs)
    try
      services.foreach(_.start())
      services.foreach(_.unlock())
      services.foreach(_.awaitOnline(online = true, timeout = Duration.ofSeconds(30)))
      body(cluster)
    catch
      case NonFatal(error) =>
        throw new AssertionError(s"cluster failed: ${error.getMessage}\n${cluster.diagnostics}", error)
    finally
      cluster.close()
      dirs.foreach(E2E.deleteTree)

  /** Polls the receiver stores and A's outbound states while the driver keeps sending. */
  private final class DrainPoller(
    receivers: Vector[ServiceProcess],
    a: ServiceProcess,
    groupId: String,
    authorHex: String,
    from: Long,
    to: Long,
    observe: Boolean
  ):
    private val expected   = (to - from + 1).toInt
    private val connections = receivers.map(service => openRead(service.dataDir.resolve("data.db")))
    private val statements  = connections.map { connection =>
      connection.prepareStatement(
        "SELECT COUNT(DISTINCT author_seq) FROM group_received WHERE group_id = ? AND author_pub = ? AND author_seq BETWEEN ? AND ?"
      )
    }
    statements.foreach { statement =>
      statement.setBytes(1, hexBytes(groupId))
      statement.setBytes(2, hexBytes(authorHex))
      statement.setLong(3, from)
      statement.setLong(4, to)
    }
    private val aConnection = openRead(a.dataDir.resolve("data.db"))
    private val deliveredStatement = aConnection.prepareStatement(
      "SELECT COUNT(*) FROM messages m JOIN group_messages g ON g.message_id = m.id " +
        s"WHERE g.group_id = ? AND g.author_pub = ? AND g.direction = $outboundDirection AND g.author_seq BETWEEN ? AND ? AND m.state = 5"
    )
    deliveredStatement.setBytes(1, hexBytes(groupId))
    deliveredStatement.setBytes(2, hexBytes(authorHex))
    deliveredStatement.setLong(3, from)
    deliveredStatement.setLong(4, to)
    private val pendingStatement = aConnection.prepareStatement(
      "SELECT COUNT(*) FROM messages m JOIN group_messages g ON g.message_id = m.id " +
        s"WHERE g.group_id = ? AND g.direction = $outboundDirection AND m.state IN (1, 2)"
    )
    pendingStatement.setBytes(1, hexBytes(groupId))

    private val startedAt   = System.nanoTime()
    private val done        = new AtomicBoolean(false)
    private val receiverMs  = Array.fill(receivers.size)(-1L)
    @volatile private var ackValue    = -1L
    @volatile private var pendingPeakSample = 0L
    @volatile private var thread: Thread = null

    val observing: Boolean = observe

    def start(): Unit =
      thread = new Thread(() => loop(), "group-scale-drain")
      thread.setDaemon(true)
      thread.start()

    def await(timeoutMs: Long): Unit =
      thread.join(timeoutMs)
      ensure(!thread.isAlive, s"drain did not finish in ${timeoutMs}ms")

    def durationMs: Long =
      val ends = receiverMs.toVector ++ Vector(ackValue)
      ensure(ends.forall(_ >= 0), s"drain incomplete receivers=${receiverMs.mkString(",")} ack=$ackValue")
      ends.max

    def receiverDurations: Vector[Long] = receiverMs.toVector

    def ackMs: Long = ackValue

    def pendingPeak: Long = pendingPeakSample

    private def loop(): Unit =
      var tick = 0
      try
        while !done.get() do
          var index = 0
          while index < receivers.size do
            if receiverMs(index) < 0 then
              val statement = statements(index)
              val result    = statement.executeQuery()
              try if result.next() && result.getLong(1) >= expected then receiverMs(index) = elapsed()
              finally result.close()
            index += 1
          if tick % 8 == 0 then
            val result = pendingStatement.executeQuery()
            try if result.next() then pendingPeakSample = math.max(pendingPeakSample, result.getLong(1))
            finally result.close()
          if tick % 4 == 0 then
            val delivered = deliveredStatement.executeQuery()
            try
              if delivered.next() && delivered.getLong(1) >= expected.toLong * receivers.size && ackValue < 0 then ackValue = elapsed()
            finally delivered.close()
          if receiverMs.forall(_ >= 0) && ackValue >= 0 then done.set(true)
          else
            tick += 1
            Thread.sleep(PollMs)
      catch
        case NonFatal(error) =>
          println(s"GROUP-PERF poller failed: ${error.getClass.getSimpleName}: ${Option(error.getMessage).getOrElse("")}")
          done.set(true)

    private def elapsed(): Long = (System.nanoTime() - startedAt) / 1_000_000L

    def close(): Unit =
      done.set(true)
      statements.foreach(statement => try statement.close() catch case NonFatal(_) => ())
      connections.foreach(connection => try connection.close() catch case NonFatal(_) => ())
      try deliveredStatement.close() catch case NonFatal(_) => ()
      try pendingStatement.close() catch case NonFatal(_) => ()
      try aConnection.close() catch case NonFatal(_) => ()

  private def openRead(path: Path): Connection =
    val connection = java.sql.DriverManager.getConnection(s"jdbc:sqlite:$path")
    val statement  = connection.createStatement()
    try statement.execute("PRAGMA busy_timeout=5000")
    finally statement.close()
    connection

  private def queryLong(service: ServiceProcess, sql: String, bind: PreparedStatement => Unit): Long =
    val connection = openRead(service.dataDir.resolve("data.db"))
    try
      val statement = connection.prepareStatement(sql)
      try
        bind(statement)
        val result = statement.executeQuery()
        try
          if result.next() then result.getLong(1) else 0L
        finally result.close()
      finally statement.close()
    finally connection.close()

  private def hexBytes(value: String): Array[Byte] = scodec.bits.ByteVector.fromValidHex(value).toArray

  private def writeReceipt(perf: Boolean, observe: Boolean, verdict: String, fields: Map[String, Value]): String =
    val directory = receiptRoot.resolve("tmp").resolve("checks").resolve(System.currentTimeMillis().toString)
    Files.createDirectories(directory)
    val name    = if perf then "group-perf" else "group-e2e"
    val logPath = directory.resolve(s"$name.log")
    val payload = ujson.Obj()
    payload("command") = ujson.Str(if perf then "server.groupPerf" else "server.groupE2e")
    payload("head") = ujson.Str(git("rev-parse", "HEAD"))
    payload("dirty_files") = ujson.Num(gitStatusCount())
    payload("java") = ujson.Str(System.getProperty("java.version"))
    payload("scala") = ujson.Str("3.10.1")
    payload("os") = ujson.Str(s"${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}")
    payload("host") = ujson.Str(hostname())
    payload("host_role") = ujson.Str(if observe then "observation" else "baseline")
    payload("verdict_eligible") = ujson.Bool(!observe)
    payload("verdict") = ujson.Str(verdict)
    payload("log") = ujson.Str(logPath.toString)
    fields.foreach { case (key, value) => payload(key) = value }
    val jsonPath = directory.resolve(s"$name.json")
    Files.writeString(jsonPath, ujson.write(payload, indent = 2) + "\n", StandardCharsets.UTF_8)
    val header =
      s"started=${java.time.Instant.now} host=${hostname()} role=${if observe then "observation" else "baseline"} " +
        s"uptime=${commandOutput("uptime")} ulimit_n=${commandOutput("sh", "-c", "ulimit -n")} " +
        s"cpu=${commandOutput("sh", "-c", "sysctl -n machdep.cpu.brand_string 2>/dev/null || grep -m1 'model name' /proc/cpuinfo 2>/dev/null | cut -d: -f2- | xargs")}"
    Files.writeString(logPath, header + "\n" + ujson.write(payload, indent = 2) + "\n", StandardCharsets.UTF_8)
    jsonPath.toString

  private def receiptRoot: Path =
    val current = Path.of(System.getProperty("user.dir")).toAbsolutePath
    if current.getFileName.toString == "server" then current.getParent else current

  private def hostname(): String =
    try java.net.InetAddress.getLocalHost.getHostName
    catch case NonFatal(_) => "unknown"

  private def gitStatusCount(): Int =
    try commandOutput("git", "status", "--porcelain").linesIterator.count(_.nonEmpty)
    catch case NonFatal(_) => -1

  private def git(args: String*): String =
    try commandOutput(("git" +: args)*)
    catch case NonFatal(_) => "unknown"

  private def commandOutput(command: String*): String =
    val process = new ProcessBuilder(command*).redirectErrorStream(true).start()
    val output  = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    process.waitFor()
    output

  private def ensure(value: Boolean, message: => String): Unit =
    if !value then throw new AssertionError(message)
