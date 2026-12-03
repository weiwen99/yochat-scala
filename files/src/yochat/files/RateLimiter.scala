package yochat.files

// Imperative boundary: streaming hash/path walking and mutable in-memory transfer state.
// scalafix:off

import scala.concurrent.duration.*

import cats.effect.{IO, Ref}
import cats.effect.std.Semaphore

/** Per-requester and global budgets from ADR-0017 §6. Token buckets refill by elapsed wall time; waits are bounded by the requested bytes. */
final class RateLimiter private (
  peers: Ref[IO, Map[String, Semaphore[IO]]],
  buckets: Ref[IO, Map[String, (Double, Long)]],
  global: Semaphore[IO],
  bursts: Ref[IO, Map[String, (Double, Long)]]
):

  private val PeerConcurrent  = 2
  private val BytesPerSecond  = 8.0 * 1024.0 * 1024.0
  private val BucketCapacity  = 8.0 * 1024.0 * 1024.0
  private val BrowsePerSecond = 1.0
  private val BrowseBurst     = 4.0

  def withTransfer[A](peer: String)(body: IO[A]): IO[Either[FileError, A]] =
    global.tryAcquire.flatMap {
      case false => IO.pure(Left(FileError.Busy))
      case true  =>
        peerSemaphore(peer).flatMap(_.tryAcquire).flatMap {
          case false => global.release.as(Left(FileError.Busy))
          case true  =>
            body.attempt.flatMap {
              case Right(value) => peerSemaphore(peer).flatMap(_.release) *> global.release *> IO.pure(Right(value))
              case Left(_)      => peerSemaphore(peer).flatMap(_.release) *> global.release *> IO.pure(Left(FileError.Storage))
            }
        }
    }

  def pace(peer: String, bytes: Long): IO[Unit] =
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
            case false =>
              IO.sleep(10.millis) *> loop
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

  private val GlobalConcurrent = 4

  def create: IO[RateLimiter] =
    for
      peers   <- Ref.of[IO, Map[String, Semaphore[IO]]](Map.empty)
      buckets <- Ref.of[IO, Map[String, (Double, Long)]](Map.empty)
      global  <- Semaphore[IO](RateLimiter.GlobalConcurrent)
      bursts  <- Ref.of[IO, Map[String, (Double, Long)]](Map.empty)
    yield new RateLimiter(peers, buckets, global, bursts)
