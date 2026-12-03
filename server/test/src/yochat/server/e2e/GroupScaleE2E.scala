package yochat.server.e2e

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.sql.{Connection, PreparedStatement}
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{CompletableFuture, TimeUnit, TimeoutException}

import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.control.NonFatal

import ujson.Value

/** 16-member group scale gate (ADR-0021): 120 pairwise handshakes, one at-cap group, functional fanout, and the measured 1,000-message timing
  * gate. `--perf` runs the timing gate; `--observe` records numbers on a non-baseline host without asserting the threshold.
  */
object GroupScaleE2E:

  private val Members      = 16
  private val Warmup       = 200
  private val Measured     = 1_000
  private val InFlight     = 32
  private val GateMs       = 120_000L
  private val SafetyMs     = 300_000L
  private val SetupMs      = 240_000L
  private val PollMs       = 25L
  private val BodyBytes    = 128
  private val BaselineHost = "m1.local"
  private val LoadCeiling  = 8.0
  private val UlimitFloor  = 8_192L

  private val outboundDirection = yochat.store.GroupMessageDirection.code(yochat.store.GroupMessageDirection.Outbound)
  private val deliveredState    = yochat.store.MessageState.code(yochat.store.MessageState.Delivered)
  private val pendingStates     = Vector(yochat.store.MessageState.Pending, yochat.store.MessageState.Sent).map(yochat.store.MessageState.code)

  private val http = new Http
  private given ExecutionContext = ExecutionContext.global

  /** A classified gate outcome; `verdict` is written to the receipt and `exitCode` distinguishes FAIL (1) from INCOMPLETE (3). */
  private final case class RunFailure(verdict: String, failureClass: String, detail: String, exitCode: Int)
      extends RuntimeException(detail)

  private final class RunRecord(val perf: Boolean, val observing: Boolean):
    val host: String          = hostname()
    val baselineHost: String  = sys.env.getOrElse("YOCHAT_BASELINE_HOST", BaselineHost)
    val baseline: Boolean     = host == baselineHost
    val load1: Option[Double] = readLoad1()
    val ulimitN: Option[Long] = readUlimit()
    val preconditionsOk: Boolean =
      load1.exists(_ < LoadCeiling) && ulimitN.exists(_ >= UlimitFloor)
    val fields: mutable.LinkedHashMap[String, Value] = mutable.LinkedHashMap.empty
    var verdict: String      = "INCOMPLETE"
    var failureClass: String = ""
    var queueFull: Long      = 0L
    var diagnostics: Option[String] = None

    def put(key: String, value: Value): Unit = fields(key) = value

  def main(args: Array[String]): Unit =
    val known   = Set("--perf", "--observe")
    val unknown = args.filterNot(known)
    if unknown.nonEmpty then
      System.err.println(s"usage: GroupScaleE2E [--perf] [--observe]; unknown: ${unknown.mkString(" ")}")
      System.exit(2)
    val perf    = args.contains("--perf")
    val observe = args.contains("--observe")
    val label   = if perf then "GROUP-PERF" else "GROUP-E2E"
    val started = System.nanoTime()
    val record  = new RunRecord(perf, observe)
    try
      val evidence = run(record)
      record.verdict = if record.perf && record.observing then "OBSERVED" else "PASS"
      val receipt = writeReceipt(record)
      val elapsed = (System.nanoTime() - started) / 1_000_000L
      println(s"$label ${record.verdict} duration_ms=$elapsed evidence=$evidence receipt=$receipt")
    catch
      case failure: RunFailure =>
        record.verdict = failure.verdict
        record.failureClass = failure.failureClass
        val receipt = writeReceipt(record, Some(failure.detail))
        println(s"$label ${failure.verdict} failure=${failure.failureClass} detail=${failure.detail} receipt=$receipt")
        System.exit(failure.exitCode)
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        record.verdict = "INCOMPLETE"
        record.failureClass = "interrupted"
        val receipt = writeReceipt(record, Some("interrupted"))
        println(s"$label INCOMPLETE failure=interrupted receipt=$receipt")
        System.exit(3)
      case NonFatal(error) =>
        record.verdict = "FAIL"
        record.failureClass = "unexpected"
        val detail   = s"${error.getClass.getSimpleName}: ${Option(error.getMessage).getOrElse("")}"
        val receipt  = writeReceipt(record, Some(detail))
        println(s"$label FAIL failure=unexpected detail=$detail receipt=$receipt")
        error.printStackTrace()
        System.exit(1)

  private def run(record: RunRecord): String =
    val handshakeCount = schedule(Members).map(_.size).sum
    record.put("handshakes", ujson.Num(handshakeCount))
    record.put("load1", record.load1.map(value => ujson.Num(value)).getOrElse(ujson.Null))
    record.put("ulimit_n", record.ulimitN.map(value => ujson.Num(value.toDouble)).getOrElse(ujson.Null))
    record.put("precondition_ok", ujson.Bool(record.preconditionsOk))
    if !record.baseline && !record.observing then
      throw RunFailure(
        "INCOMPLETE",
        "host_role",
        s"host ${record.host} is not the baseline ${record.baselineHost}; pass --observe to record an observation",
        3
      )
    if record.perf && record.baseline && !record.preconditionsOk then
      throw RunFailure(
        "INCOMPLETE",
        "precondition",
        s"baseline precondition failed: load1=${record.load1.getOrElse(-1.0)} (<$LoadCeiling) " +
          s"ulimit_n=${record.ulimitN.getOrElse(-1L)} (>=$UlimitFloor)",
        3
      )

    if record.perf then record.put("body_bytes", ujson.Num(BodyBytes))

    withCluster(record) { cluster =>
      val a      = cluster.a
      val others = cluster.services.tail
      val handshakeMs = handshakeAll(cluster.services)
      record.put("handshake_ms", ujson.Num(handshakeMs.toDouble))

      val aUser   = a.identityUser
      val created = http.post(
        s"${a.base}/api/chat-groups",
        ujson.Obj("name" -> "16 人群", "members" -> ujson.Arr(others.map(service => ujson.Str(service.identityUser))*))
      )
      ensure(created.ok, s"create group failed: ${created.status} ${created.body}")
      val groupId = created.json("id").str
      record.put("group", ujson.Str(groupId))

      others.foreach { service =>
        val invite = awaitState(service, "group invite", Duration.ofSeconds(60)) { state =>
          state.obj.get("groupInvites").flatMap(_.arr.find(_.obj("groupId").str == groupId))
        }
        val accepted = http.postEmpty(s"${service.base}/api/chat-groups/invites/${invite("inviteId").str}/accept")
        ensure(accepted.ok, s"${service.name} accept failed: ${accepted.status} ${accepted.body}")
      }
      cluster.services.foreach(service => awaitMemberCount(service, groupId, Members, Duration.ofSeconds(90)))

      val functionalBody = "group-scale-probe"
      record.put("functional_body_bytes", ujson.Num(functionalBody.getBytes(StandardCharsets.UTF_8).length))
      val functional     = postGroupMessage(a, groupId, functionalBody)
      val functionalSeq  = functional("authorSeq").num.toLong
      record.put("functional_seq", ujson.Num(functionalSeq.toDouble))
      ensure(functional("sent").num.toInt == Members - 1, s"functional send sent=${functional("sent")}")
      ensure(functional("unreachable").arr.isEmpty, s"functional send unreachable=${functional("unreachable")}")

      E2E.awaitTrue("functional copies delivered", Duration.ofSeconds(30), Duration.ofMillis(50)) {
        deliveredCopies(a, groupId, aUser, functionalSeq) == Members - 1
      }
      val functionalDelivered = deliveredCopies(a, groupId, aUser, functionalSeq)
      record.put("functional_delivered", ujson.Num(functionalDelivered.toDouble))

      others.foreach { service =>
        awaitState(service, "functional message", Duration.ofSeconds(30)) { _ =>
          val response = http.get(s"${service.base}/api/chat-groups/$groupId/messages")
          if response.ok then
            val rows = response.json("messages").arr.filter(row => row.obj("authorSeq").num == functionalSeq && row.obj("author").str == aUser)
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

      if !record.perf then
        s"members=$Members handshakes=$handshakeCount group=$groupId functional=ok functional_delivered=$functionalDelivered"
      else runMeasured(record, cluster, groupId, aUser, functionalSeq)
    }

  private def runMeasured(record: RunRecord, cluster: Cluster, groupId: String, authorHex: String, functionalSeq: Long): String =
    val a          = cluster.a
    val others     = cluster.services.tail
    val warmupFrom = functionalSeq + 1
    val warmupTo   = functionalSeq + Warmup
    val from       = warmupTo + 1
    val to         = warmupTo + Measured
    record.put("members", ujson.Num(Members))
    record.put("messages", ujson.Num(Measured))
    record.put("warmup", ujson.Num(Warmup))
    record.put("in_flight", ujson.Num(InFlight))
    record.put("author_seq_from", ujson.Num(from.toDouble))
    record.put("author_seq_to", ujson.Num(to.toDouble))

    val counters = new ReceiverCounters(others, groupId, authorHex)
    try
      sendBatches(record, a, groupId, (warmupFrom to warmupTo).toVector.map(seq => body("w", seq)), None)
      awaitReceivers(others, counters, warmupFrom, warmupTo, "warmup", SafetyMs)
      val rssBefore = cluster.services.map(service => service.name -> service.rssKb).toMap

      val poller = new DrainPoller(others, counters, a, groupId, authorHex, from, to)
      try
        val startedAt = poller.begin()
        poller.start()
        sendBatches(record, a, groupId, (from to to).toVector.map(seq => body("m", seq)), Some(startedAt))
        val waitMs =
          if record.observing then SafetyMs
          else math.max(0L, GateMs - (System.nanoTime() - startedAt) / 1_000_000L)
        val finished = poller.await(waitMs)
        if !finished then
          recordPollerPartial(record, poller)
          val verdict = if record.observing then "INCOMPLETE" else "FAIL"
          val failure = if record.observing then "safety" else "gate_exceeded"
          throw RunFailure(
            verdict,
            failure,
            s"drain not finished within ${waitMs}ms",
            if record.observing then 3 else 1
          )
        poller.failure.foreach { case (failureClass, detail) =>
          val verdict = if failureClass == "duplicate" then "FAIL" else "INCOMPLETE"
          val exit    = if failureClass == "duplicate" then 1 else 3
          throw RunFailure(verdict, failureClass, detail, exit)
        }
        val durationMs = poller.durationMs.getOrElse(
          throw RunFailure("INCOMPLETE", "store", "drain durations incomplete", 3)
        )
        val receivers  = poller.receiverDurations
        val rssAfter   = cluster.services.map(service => service.name -> service.rssKb).toMap
        val deltas = cluster.services.map { service =>
          val before = rssBefore.getOrElse(service.name, -1L)
          val after  = rssAfter.getOrElse(service.name, -1L)
          service.name -> (if before > 0 && after > 0 then Some(after - before) else None)
        }
        val validDeltas  = deltas.flatMap(_._2)
        val rssAvailable = validDeltas.size == Members
        val medianMb     = if rssAvailable then median(validDeltas) / 1024.0 else Double.NaN
        val maxPair      = deltas.flatMap { case (name, delta) => delta.map(name -> _) }.maxByOption(_._2)
        val (frames, bytesP50, bytesMax) = ciphertextStats(a, groupId, authorHex, from, to)
        ensure(frames == Members - 1, s"frames per message=$frames, expected ${Members - 1}")
        val (distinctSeqs, minSeq, maxSeq) = authorSeqStats(a, groupId, authorHex, from, to)
        ensure(
          distinctSeqs == Measured && minSeq == from && maxSeq == to,
          s"author seq window distinct=$distinctSeqs min=$minSeq max=$maxSeq expected=[$from,$to]"
        )
        record.put("author_seq_distinct", ujson.Num(distinctSeqs.toDouble))
        record.put("duration_ms", ujson.Num(durationMs.toDouble))
        record.put("gate_ms", ujson.Num(GateMs.toDouble))
        record.put("receivers_ms", ujson.Arr(receivers.map(value => ujson.Num(value.toDouble))*))
        record.put("receivers_names", ujson.Arr(others.map(service => ujson.Str(service.name))*))
        record.put("receivers_max_ms", ujson.Num(receivers.max.toDouble))
        record.put("receivers_median_ms", ujson.Num(median(receivers).toDouble))
        record.put("ack_ms", ujson.Num(poller.ackMs.getOrElse(-1L).toDouble))
        record.put(
          "rss_delta_mb",
          ujson.Arr(deltas.map { case (name, delta) =>
            ujson.Obj("process" -> name, "delta_mb" -> delta.map(value => ujson.Num(value / 1024.0)).getOrElse(ujson.Null))
          }*)
        )
        record.put("rss_available", ujson.Bool(rssAvailable))
        record.put("rss_delta_mb_median", if rssAvailable then ujson.Num(medianMb) else ujson.Null)
        record.put("rss_delta_mb_max", maxPair.map(pair => ujson.Num(pair._2 / 1024.0)).getOrElse(ujson.Null))
        record.put("rss_delta_max_process", ujson.Str(maxPair.map(_._1).getOrElse("")))
        record.put("frames_per_message", ujson.Num(frames))
        record.put("ciphertext_bytes_p50", ujson.Num(bytesP50.toDouble))
        record.put("ciphertext_bytes_max", ujson.Num(bytesMax.toDouble))
        record.put("pending_outgoing_peak", ujson.Num(poller.pendingPeak.toDouble))
        record.put("pending_source", ujson.Str("db-rows-sample-200ms"))
        record.put("queue_full", ujson.Num(record.queueFull.toDouble))
        record.put("queue_full_source", ujson.Str("not-exposed-by-group-api; fanout folds queue-full into unreachable"))
        record.put("relay", ujson.Str("in-process"))
        if !record.observing && durationMs >= GateMs then
          throw RunFailure("FAIL", "gate_exceeded", s"duration_ms=$durationMs exceeds gate $GateMs", 1)
        s"members=$Members messages=$Measured duration_ms=$durationMs ack_ms=${poller.ackMs.getOrElse(-1L)} " +
          s"receivers_max_ms=${receivers.max} frames=$frames ciphertext_p50=$bytesP50 " +
          s"rss_median_mb=${if rssAvailable then "%.1f".format(medianMb) else "unavailable"} queue_full=${record.queueFull}"
      finally poller.close()
    finally counters.close()

  private def recordPollerPartial(record: RunRecord, poller: DrainPoller): Unit =
    val receivers = poller.receiverDurations
    if receivers.exists(_ >= 0) then
      record.put("receivers_ms", ujson.Arr(receivers.map(value => ujson.Num(value.toDouble))*))
      record.put("receivers_names", ujson.Arr(receivers.indices.map(index => ujson.Str(('B' + index).toChar.toString))*))
    poller.ackMs.foreach(value => record.put("ack_ms", ujson.Num(value.toDouble)))
    record.put("pending_outgoing_peak", ujson.Num(poller.pendingPeak.toDouble))
    record.put("pending_source", ujson.Str("db-rows-sample-200ms"))

  private def authorSeqStats(a: ServiceProcess, groupId: String, authorHex: String, from: Long, to: Long): (Long, Long, Long) =
    val connection = openRead(a.dataDir.resolve("data.db"))
    try
      val statement = connection.prepareStatement(
        "SELECT COUNT(DISTINCT author_seq), COALESCE(MIN(author_seq), -1), COALESCE(MAX(author_seq), -1) " +
          "FROM group_messages WHERE group_id = ? AND author_pub = ? AND direction = ? AND author_seq BETWEEN ? AND ?"
      )
      try
        statement.setBytes(1, hexBytes(groupId))
        statement.setBytes(2, hexBytes(authorHex))
        statement.setInt(3, outboundDirection)
        statement.setLong(4, from)
        statement.setLong(5, to)
        val result = statement.executeQuery()
        try if result.next() then (result.getLong(1), result.getLong(2), result.getLong(3)) else (-1L, -1L, -1L)
        finally result.close()
      finally statement.close()
    finally connection.close()

  private def sendBatches(record: RunRecord, a: ServiceProcess, groupId: String, bodies: Vector[String], gateStart: Option[Long]): Unit =
    bodies.grouped(InFlight).foreach { batch =>
      gateStart.foreach { started =>
        val elapsed = (System.nanoTime() - started) / 1_000_000L
        if !record.observing && elapsed > GateMs then
          throw RunFailure("FAIL", "gate_exceeded", s"gate exceeded while sending (${elapsed}ms)", 1)
      }
      val futures = batch.map(body => http.postAsync(s"${a.base}/api/chat-groups/$groupId/messages", ujson.Obj("body" -> body)))
      try CompletableFuture.allOf(futures*).orTimeout(30, TimeUnit.SECONDS).join()
      catch
        case error: java.util.concurrent.CompletionException
            if Option(error.getCause).exists(_.isInstanceOf[java.net.http.HttpTimeoutException]) =>
          throw RunFailure("FAIL", "request_timeout", s"a group POST exceeded its 10s client timeout", 1)
        case NonFatal(error) =>
          throw RunFailure("FAIL", "batch_timeout", s"batch did not finish in 30s: ${error.getClass.getSimpleName}", 1)
      futures.foreach { future =>
        val result = future.join()
        if result.status != 200 then
          throw RunFailure("FAIL", "non_200", s"group send returned ${result.status}: ${result.body}", 1)
        val json = result.json
        if json("unreachable").arr.nonEmpty then
          record.put("unreachable_count", ujson.Num(json("unreachable").arr.size.toDouble))
          throw RunFailure("FAIL", "unreachable", s"unreachable=${json("unreachable")}", 1)
        if json("sent").num.toInt != Members - 1 then throw RunFailure("FAIL", "sent_mismatch", s"sent=${json("sent")}", 1)
      }
    }

  private def awaitReceivers(
    receivers: Vector[ServiceProcess],
    counters: ReceiverCounters,
    from: Long,
    to: Long,
    label: String,
    timeoutMs: Long
  ): Unit =
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    val expected = to - from + 1
    var pending  = receivers.indices.toVector
    while pending.nonEmpty && System.nanoTime() < deadline do
      pending = pending.filterNot(index => counters.count(index, from, to) >= expected)
      if pending.nonEmpty then Thread.sleep(PollMs)
    if pending.nonEmpty then
      throw RunFailure("INCOMPLETE", "safety", s"$label not drained: ${pending.map(index => receivers(index).name).mkString(",")}", 3)

  private def ciphertextStats(a: ServiceProcess, groupId: String, authorHex: String, from: Long, to: Long): (Int, Long, Long) =
    val connection = openRead(a.dataDir.resolve("data.db"))
    try
      val statement = connection.prepareStatement(
        "SELECT COUNT(*), COALESCE(SUM(LENGTH(wire)), 0) FROM messages m JOIN group_messages g ON g.message_id = m.id " +
          s"WHERE g.group_id = ? AND g.author_pub = ? AND g.direction = $outboundDirection AND g.author_seq BETWEEN ? AND ? " +
          "GROUP BY g.author_seq"
      )
      try
        statement.setBytes(1, hexBytes(groupId))
        statement.setBytes(2, hexBytes(authorHex))
        statement.setLong(3, from)
        statement.setLong(4, to)
        val result = statement.executeQuery()
        try
          val counts = Vector.newBuilder[Int]
          val sizes  = Vector.newBuilder[Long]
          while result.next() do
            counts += result.getInt(1)
            sizes += result.getLong(2)
          val countValues = counts.result()
          val sizeValues  = sizes.result().sorted
          if countValues.isEmpty then throw RunFailure("FAIL", "missing_rows", "no ciphertext rows for the measured window", 1)
          (countValues.min, sizeValues(sizeValues.size / 2), sizeValues.last)
        finally result.close()
      finally statement.close()
    finally connection.close()

  private def deliveredCopies(a: ServiceProcess, groupId: String, authorHex: String, seq: Long): Long =
    queryLong(
      a,
      "SELECT COUNT(*) FROM messages m JOIN group_messages g ON g.message_id = m.id " +
        s"WHERE g.group_id = ? AND g.author_pub = ? AND g.direction = $outboundDirection AND g.author_seq = ? AND m.state = $deliveredState",
      statement =>
        statement.setBytes(1, hexBytes(groupId))
        statement.setBytes(2, hexBytes(authorHex))
        statement.setLong(3, seq)
    )

  private def body(prefix: String, seq: Long): String =
    val head = f"$prefix-$seq%06d-"
    val text = head + "x" * (BodyBytes - head.length)
    ensure(text.getBytes(StandardCharsets.UTF_8).length == BodyBytes, s"body length=${text.length}")
    text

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

  private def handshakeAll(services: Vector[ServiceProcess]): Long =
    val started  = System.nanoTime()
    val deadline = started + SetupMs * 1_000_000L
    schedule(services.size).foreach { round =>
      val remaining = deadline - System.nanoTime()
      if remaining <= 0L then throw RunFailure("INCOMPLETE", "setup_timeout", s"handshakes exceeded ${SetupMs}ms", 3)
      try
        Await.result(
          Future.traverse(round.toVector) { case (left, right) => Future(E2EEnvironment.handshake(services(left), services(right))) },
          scala.concurrent.duration.Duration.fromNanos(remaining)
        )
      catch
        case _: TimeoutException =>
          throw RunFailure("INCOMPLETE", "setup_timeout", s"handshakes exceeded ${SetupMs}ms", 3)
    }
    (System.nanoTime() - started) / 1_000_000L

  /** Circle-method schedule: `n-1` rounds of `n/2` disjoint pairs, every unordered pair exactly once. */
  private def schedule(n: Int): Vector[Vector[(Int, Int)]] =
    require(n % 2 == 0, "even member count required")
    (0 until n - 1).map { round =>
      val rotated = (0 until n - 1).map(index => 1 + ((index + round) % (n - 1)))
      val pairs   = Vector((0, rotated(0))) ++ (1 until n / 2).map(index => (rotated(index), rotated(n - 1 - index)))
      pairs
    }.toVector

  private final case class Cluster(services: Vector[ServiceProcess], relay: RelayHandle):
    private val closed = new AtomicBoolean(false)

    def a: ServiceProcess = services.head

    def close(): Unit =
      if closed.compareAndSet(false, true) then
        services.foreach(service => try service.stop(assertLocked = false) catch case NonFatal(_) => ())
        try relay.stop() catch case NonFatal(_) => ()

    def diagnostics: String =
      services.map(service => s"${service.diagnostics}\n${service.logTail(60)}").mkString("\n\n")

  private def withCluster[A](record: RunRecord)(body: Cluster => A): A =
    val relay = new RelayHandle
    relay.start(0)
    val dirs = Vector.fill(Members)(Files.createTempDirectory("yochat-group-scale-"))
    val names = (0 until Members).map(index => ('A' + index).toChar.toString).toVector
    val services = names.zipWithIndex.map { case (name, index) =>
      new ServiceProcess(name, E2E.freePort(), dirs(index), relay.port, dirs(index).resolve("server.log"))
    }
    val cluster = Cluster(services, relay)
    val hook    = new Thread(() => cluster.close(), "group-scale-cleanup")
    Runtime.getRuntime.addShutdownHook(hook)
    try
      services.foreach(_.start())
      services.foreach(_.unlock())
      services.foreach(_.awaitOnline(online = true, timeout = Duration.ofSeconds(30)))
      body(cluster)
    catch
      case failure: RunFailure =>
        record.diagnostics = Some(cluster.diagnostics)
        throw failure
      case NonFatal(error) =>
        record.diagnostics = Some(cluster.diagnostics)
        throw new AssertionError(s"cluster failed: ${error.getMessage}", error)
    finally
      try Runtime.getRuntime.removeShutdownHook(hook)
      catch case NonFatal(_) => ()
      cluster.close()
      dirs.foreach(E2E.deleteTree)

  /** Reuses one read-only connection and one prepared statement per receiver; shared by warmup and the measured window. */
  private final class ReceiverCounters(receivers: Vector[ServiceProcess], groupId: String, authorHex: String):
    private val connections = receivers.map(service => openRead(service.dataDir.resolve("data.db")))
    private val statements = connections.map { connection =>
      connection.prepareStatement(
        "SELECT COUNT(DISTINCT author_seq), COUNT(*) FROM group_received WHERE group_id = ? AND author_pub = ? AND author_seq BETWEEN ? AND ?"
      )
    }
    statements.foreach { statement =>
      statement.setBytes(1, hexBytes(groupId))
      statement.setBytes(2, hexBytes(authorHex))
    }

    def count(index: Int, from: Long, to: Long): Long =
      val statement = statements(index)
      statement.setLong(3, from)
      statement.setLong(4, to)
      val result = statement.executeQuery()
      try if result.next() then result.getLong(1) else 0L
      finally result.close()

    def duplicates(index: Int, from: Long, to: Long): Long =
      val statement = statements(index)
      statement.setLong(3, from)
      statement.setLong(4, to)
      val result = statement.executeQuery()
      try if result.next() then result.getLong(2) - result.getLong(1) else 0L
      finally result.close()

    def close(): Unit =
      statements.foreach(statement => try statement.close() catch case NonFatal(_) => ())
      connections.foreach(connection => try connection.close() catch case NonFatal(_) => ())

  /** Polls the receiver stores and A's outbound states while the driver keeps sending. */
  private final class DrainPoller(
    receivers: Vector[ServiceProcess],
    counters: ReceiverCounters,
    a: ServiceProcess,
    groupId: String,
    authorHex: String,
    from: Long,
    to: Long
  ):
    private val expected = to - from + 1
    private val aConnection = openRead(a.dataDir.resolve("data.db"))
    private val deliveredStatement = aConnection.prepareStatement(
      "SELECT COUNT(*) FROM messages m JOIN group_messages g ON g.message_id = m.id " +
        s"WHERE g.group_id = ? AND g.author_pub = ? AND g.direction = $outboundDirection " +
        s"AND g.author_seq BETWEEN ? AND ? AND m.state = $deliveredState"
    )
    deliveredStatement.setBytes(1, hexBytes(groupId))
    deliveredStatement.setBytes(2, hexBytes(authorHex))
    deliveredStatement.setLong(3, from)
    deliveredStatement.setLong(4, to)
    private val pendingStatement = aConnection.prepareStatement(
      "SELECT COUNT(*) FROM messages m JOIN group_messages g ON g.message_id = m.id " +
        s"WHERE g.group_id = ? AND g.direction = $outboundDirection AND m.state IN (${pendingStates.mkString(",")})"
    )
    pendingStatement.setBytes(1, hexBytes(groupId))

    private val done        = new AtomicBoolean(false)
    private val receiverMs  = Array.fill(receivers.size)(-1L)
    @volatile private var ackValue      = -1L
    @volatile private var pendingSample = 0L
    @volatile private var failureValue: Option[(String, String)] = None
    @volatile private var thread: Thread = null
    private var startNanos = 0L

    def begin(): Long =
      startNanos = System.nanoTime()
      startNanos

    def start(): Unit =
      thread = new Thread(() => loop(), "group-scale-drain")
      thread.setDaemon(true)
      thread.start()

    def await(timeoutMs: Long): Boolean =
      thread.join(timeoutMs)
      !thread.isAlive

    def failure: Option[(String, String)] = failureValue

    def durationMs: Option[Long] =
      val ends = receiverMs.toVector ++ Vector(ackValue)
      if ends.exists(_ < 0) then None else Some(ends.max)

    def receiverDurations: Vector[Long] = receiverMs.toVector

    def ackMs: Option[Long] = if ackValue >= 0 then Some(ackValue) else None

    def pendingPeak: Long = pendingSample

    private def loop(): Unit =
      var tick = 0
      try
        while !done.get() do
          var index = 0
          while index < receivers.size do
            if receiverMs(index) < 0 then
              if counters.duplicates(index, from, to) > 0 then
                failureValue = Some("duplicate" -> s"duplicate author sequence at receiver ${receivers(index).name}")
                done.set(true)
              else if counters.count(index, from, to) >= expected then receiverMs(index) = elapsed()
            index += 1
          if !done.get() then
            if tick % 8 == 0 then
              val result = pendingStatement.executeQuery()
              try if result.next() then pendingSample = math.max(pendingSample, result.getLong(1))
              finally result.close()
            if tick % 4 == 0 then
              val delivered = deliveredStatement.executeQuery()
              try
                if delivered.next() && delivered.getLong(1) >= expected * receivers.size && ackValue < 0 then ackValue = elapsed()
              finally delivered.close()
            if receiverMs.forall(_ >= 0) && ackValue >= 0 then done.set(true)
            else
              tick += 1
              Thread.sleep(PollMs)
      catch
        case NonFatal(error) =>
          failureValue = Some("store" -> s"poller ${error.getClass.getSimpleName}: ${Option(error.getMessage).getOrElse("")}")
          done.set(true)

    private def elapsed(): Long = (System.nanoTime() - startNanos) / 1_000_000L

    def close(): Unit =
      done.set(true)
      if thread != null then thread.join(5_000L)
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
        try if result.next() then result.getLong(1) else 0L
        finally result.close()
      finally statement.close()
    finally connection.close()

  private def median(values: Vector[Long]): Long =
    val sorted = values.sorted
    if sorted.isEmpty then 0L
    else if sorted.size % 2 == 1 then sorted(sorted.size / 2)
    else (sorted(sorted.size / 2 - 1) + sorted(sorted.size / 2)) / 2

  private def hexBytes(value: String): Array[Byte] = scodec.bits.ByteVector.fromValidHex(value).toArray

  private def writeReceipt(record: RunRecord, failureDetail: Option[String] = None): String =
    val directory = receiptRoot.resolve("tmp").resolve("checks").resolve(System.currentTimeMillis().toString)
    Files.createDirectories(directory)
    val name    = if record.perf then "group-perf" else "group-e2e"
    val logPath = directory.resolve(s"$name.log")
    val payload = ujson.Obj()
    payload("command") = ujson.Str(
      if !record.perf then "server.groupE2e" else if record.observing then "server.groupObserve" else "server.groupPerf"
    )
    payload("kind") = ujson.Str(if record.perf then "perf" else "functional")
    payload("head") = ujson.Str(git("rev-parse", "HEAD"))
    payload("dirty_files") = ujson.Num(gitStatusCount())
    payload("java") = ujson.Str(System.getProperty("java.version"))
    payload("scala") = ujson.Str(scala.util.Properties.versionNumberString)
    payload("os") = ujson.Str(s"${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}")
    payload("host") = ujson.Str(record.host)
    payload("baseline_host") = ujson.Str(record.baselineHost)
    payload("host_role") = ujson.Str(if record.observing then "observation" else if record.baseline then "baseline" else "unexpected")
    payload("verdict_eligible") = ujson.Bool(record.perf && !record.observing)
    payload("verdict") = ujson.Str(record.verdict)
    payload("failure_class") = ujson.Str(record.failureClass)
    payload("log") = ujson.Str(logPath.toString)
    record.fields.foreach { case (key, value) => payload(key) = value }
    failureDetail.foreach(detail => payload("failure_message") = ujson.Str(detail))
    record.diagnostics.foreach(_ => payload("diagnostics_in_log") = ujson.Bool(true))
    val jsonPath = directory.resolve(s"$name.json")
    Files.writeString(jsonPath, ujson.write(payload, indent = 2) + "\n", StandardCharsets.UTF_8)
    val cpu = commandOutput(
      "sh",
      "-c",
      "sysctl -n machdep.cpu.brand_string 2>/dev/null || grep -m1 'model name' /proc/cpuinfo 2>/dev/null | cut -d: -f2- | xargs"
    ).getOrElse("unknown")
    val role = if record.observing then "observation" else "baseline"
    val header =
      s"started=${java.time.Instant.now} host=${record.host} role=$role " +
        s"load1=${record.load1.getOrElse(-1.0)} ulimit_n=${record.ulimitN.getOrElse(-1L)} " +
        s"uptime=${commandOutput("uptime").getOrElse("unknown")} cpu=$cpu"
    val diagnostics = record.diagnostics.map(text => s"\n--- diagnostics ---\n$text").getOrElse("")
    val logBody     = header + "\n" + ujson.write(payload, indent = 2) + "\n" + diagnostics
    Files.writeString(logPath, logBody, StandardCharsets.UTF_8)
    jsonPath.toString

  private def receiptRoot: Path =
    val current = Path.of(System.getProperty("user.dir")).toAbsolutePath
    if current.getFileName.toString == "server" then current.getParent else current

  private def hostname(): String =
    try java.net.InetAddress.getLocalHost.getHostName
    catch case NonFatal(_) => "unknown"

  private def readLoad1(): Option[Double] =
    try
      val output =
        if System.getProperty("os.name").toLowerCase.contains("mac") then commandOutput("sysctl", "-n", "vm.loadavg")
        else Some(Files.readString(Path.of("/proc/loadavg")))
      output.flatMap(text => """\d+\.\d+""".r.findFirstIn(text).flatMap(_.toDoubleOption))
    catch case NonFatal(_) => None

  private def readUlimit(): Option[Long] =
    commandOutput("sh", "-c", "ulimit -n").flatMap(_.toLongOption)

  private def gitStatusCount(): Int =
    commandOutput("git", "status", "--porcelain").map(_.linesIterator.count(_.nonEmpty)).getOrElse(-1)

  private def git(args: String*): String =
    commandOutput(("git" +: args)*).getOrElse("unknown")

  private def commandOutput(command: String*): Option[String] =
    val process = new ProcessBuilder(command*).redirectErrorStream(true).start()
    try
      val finished = process.waitFor(5, TimeUnit.SECONDS)
      if !finished then
        process.destroyForcibly()
        None
      else Some(new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim)
    finally process.getInputStream.close()

  private def ensure(value: Boolean, message: => String): Unit =
    if !value then throw new AssertionError(message)
