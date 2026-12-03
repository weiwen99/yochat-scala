package yochat.files

// Token-bucket maps are read with Option-safe Map lookups and Ref reads.
// scalafix:off DisableSyntax.no-unsafe-get

import scala.concurrent.duration.*

import cats.effect.{IO, Ref}
import cats.effect.std.Semaphore

/** Per-requester and global budgets from ADR-0017 §6. Token buckets refill by elapsed wall time; waits are bounded by the requested bytes. */
final class RateLimiter private (
  peers: Ref[IO, Map[String, Semaphore[IO]]],
  buckets: Ref[IO, Map[String, (Double, Long)]],
  globalBucket: Ref[IO, (Double, Long)],
  global: Semaphore[IO],
  bursts: Ref[IO, Map[String, (Double, Long)]]
):

  private val PeerConcurrent       = 2
  private val BytesPerSecond       = 8.0 * 1024.0 * 1024.0
  private val BucketCapacity       = 8.0 * 1024.0 * 1024.0
  private val GlobalBytesPerSecond = 32.0 * 1024.0 * 1024.0
  private val GlobalBucketCapacity = 32.0 * 1024.0 * 1024.0
  private val BrowsePerSecond      = 1.0
  private val BrowseBurst          = 4.0

  def withTransfer[A](peer: String)(body: IO[A]): IO[Either[FileError, A]] =
    global.tryAcquire.flatMap {
      case false => IO.pure(Left(FileError.Busy))
      case true  =>
        peerSemaphore(peer).flatMap(_.tryAcquire).flatMap {
          case false => global.release.as(Left(FileError.Busy))
          case true  =>
            body
              .guarantee(peerSemaphore(peer).flatMap(_.release) *> global.release)
              .attempt
              .map {
                case Right(value) => Right(value)
                case Left(_)      => Left(FileError.Storage)
              }
        }
    }

  def pace(peer: String, bytes: Long): IO[Unit] =
    pacePeer(peer, bytes) *> paceGlobal(bytes)

  private def pacePeer(peer: String, bytes: Long): IO[Unit] =
    def loop: IO[Unit] =
      IO.realTime.map(_.toMillis).flatMap { now =>
        buckets
          .modify { current =>
            val (tokens, last) = current.getOrElse(peer, (BucketCapacity, now))
            val refilled       = math.min(BucketCapacity, tokens + (now - last).toDouble / 1_000.0 * BytesPerSecond)
            if refilled >= bytes.toDouble then (current.updated(peer, (refilled - bytes.toDouble, now)), true)
            else (current.updated(peer, (refilled, now)), false)
          }
          .flatMap {
            case true  => IO.unit
            case false => IO.sleep(10.millis) *> loop
          }
      }
    loop

  private def paceGlobal(bytes: Long): IO[Unit] =
    def loop: IO[Unit] =
      IO.realTime.map(_.toMillis).flatMap { now =>
        globalBucket
          .modify { current =>
            val (tokens, last) = current
            val refilled       = math.min(GlobalBucketCapacity, tokens + (now - last).toDouble / 1_000.0 * GlobalBytesPerSecond)
            if refilled >= bytes.toDouble then ((refilled - bytes.toDouble, now), true)
            else ((refilled, now), false)
          }
          .flatMap {
            case true  => IO.unit
            case false => IO.sleep(10.millis) *> loop
          }
      }
    loop

  def browse(peer: String): IO[Boolean] =
    IO.realTime.map(_.toMillis).flatMap { now =>
      bursts.modify { current =>
        val (tokens, last) = current.getOrElse(peer, (BrowseBurst, now))
        val refilled       = math.min(BrowseBurst, tokens + (now - last).toDouble / 1_000.0 * BrowsePerSecond)
        if refilled >= 1.0 then (current.updated(peer, (refilled - 1.0, now)), true)
        else (current.updated(peer, (refilled, now)), false)
      }
    }

  def peerSemaphore(peer: String): IO[Semaphore[IO]] =
    peers.get.flatMap(_.get(peer) match
      case Some(value) => IO.pure(value)
      case None        =>
        Semaphore[IO](PeerConcurrent).flatMap { created =>
          peers.modify(current =>
            current.get(peer) match
              case Some(existing) => (current, existing)
              case None           => (current.updated(peer, created), created)
          )
        })

object RateLimiter:

  private val GlobalConcurrent     = 4
  private val GlobalBucketCapacity = 32.0 * 1024.0 * 1024.0

  def create: IO[RateLimiter] =
    for
      peers        <- Ref.of[IO, Map[String, Semaphore[IO]]](Map.empty)
      buckets      <- Ref.of[IO, Map[String, (Double, Long)]](Map.empty)
      globalBucket <- Ref.of[IO, (Double, Long)]((RateLimiter.GlobalBucketCapacity, 0L))
      global       <- Semaphore[IO](RateLimiter.GlobalConcurrent)
      bursts       <- Ref.of[IO, Map[String, (Double, Long)]](Map.empty)
    yield new RateLimiter(peers, buckets, globalBucket, global, bursts)
