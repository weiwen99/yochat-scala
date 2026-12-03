package yochat.files

/** Stable S5 error codes from ADR-0017 §9. `hello`-stage authorization failures are silently dropped and never produce one of these. */
enum FileError:
  case Unavailable
  case Expired
  case Revoked
  case Changed
  case Integrity
  case Unauthorized
  case Busy
  case OutsideRoot
  case Storage
  case ConsentRequired
  case Protocol(detail: String)
  case NotFound

  def code: String =
    this match
      case Unavailable     => "unavailable"
      case Expired         => "expired"
      case Revoked         => "revoked"
      case Changed         => "changed"
      case Integrity       => "integrity"
      case Unauthorized    => "unauthorized"
      case Busy            => "busy"
      case OutsideRoot     => "outside-root"
      case Storage         => "storage"
      case ConsentRequired => "consent-required"
      case Protocol(_)     => "protocol"
      case NotFound        => "not-found"

object FileError:

  def fromCode(value: String): Option[FileError] =
    value match
      case "unavailable"      => Some(FileError.Unavailable)
      case "expired"          => Some(FileError.Expired)
      case "revoked"          => Some(FileError.Revoked)
      case "changed"          => Some(FileError.Changed)
      case "integrity"        => Some(FileError.Integrity)
      case "unauthorized"     => Some(FileError.Unauthorized)
      case "busy"             => Some(FileError.Busy)
      case "outside-root"     => Some(FileError.OutsideRoot)
      case "storage"          => Some(FileError.Storage)
      case "consent-required" => Some(FileError.ConsentRequired)
      case "not-found"        => Some(FileError.NotFound)
      case _                  => None
