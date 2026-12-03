package yochat.core

import java.nio.charset.StandardCharsets

import scodec.bits.ByteVector

import yochat.core.s2.OrderStamp

/** AEAD-plaintext envelope for `MessageKind.Data`. The first Data from an author carries the account/safety binding required by ADR-0006 §3.3;
  * later Data carries only the user body. The header and relay-visible bytes are unchanged.
  */
final case class DataBinding(senderAccount: String, peerAccount: String, safetyDigits: String):

  override def toString: String = "DataBinding(<redacted>)"

final case class QuoteRef(authorPub: Ed25519Public, devicePub: Ed25519Public, seq: Long, excerpt: String):

  override def toString: String = s"QuoteRef(seq=$seq, excerptBytes=${excerpt.length})"

final case class GroupEnvelope(groupId: ByteVector, kind: GroupKind, authorSeq: Long):

  override def toString: String = s"GroupEnvelope(kind=$kind, authorSeq=$authorSeq)"

final case class DataPayload(
  binding: Option[DataBinding],
  body: ByteVector,
  order: Option[OrderStamp] = None,
  quote: Option[QuoteRef] = None,
  file: Option[FileDescriptor] = None,
  group: Option[GroupEnvelope] = None
):

  override def toString: String =
    s"DataPayload(binding=${binding.isDefined}, quote=${quote.isDefined}, file=${file.isDefined}, bodyBytes=${body.size})"

object DataPayload:

  val Version: Int            = 3
  val FileVersion: Int        = 4
  val GroupVersion: Int       = 5
  val OrderVersion: Int       = 2
  val QuoteVersion: Int       = 3
  val LegacyVersion: Int      = 1
  val FlagsBinding: Int       = 1
  val FlagsOrder: Int         = 2
  val FlagsQuote: Int         = 4
  val FlagsFile: Int          = 8
  val FlagsGroup: Int         = 16
  val SafetyDigitsLength: Int = 39
  val MaxBodyBytes: Int       = 262_144
  val MaxExcerptBytes: Int    = 512

  def encode(payload: DataPayload): Either[CoreError, ByteVector] =
    for
      _       <- if payload.body.size <= MaxBodyBytes.toLong then Right(())
                 else Left(CoreError.InvalidLength("body", MaxBodyBytes, payload.body.size))
      encoded <- payload.group match
                   case Some(group) => encodeGroup(payload, group)
                   case None        =>
                     payload.file match
                       case Some(file) => encodeFile(payload, file)
                       case None       =>
                         if payload.quote.isDefined then encodeQuoted(payload)
                         else
                           payload.order match
                             case None        =>
                               payload.binding match
                                 case None        => Right(CanonicalWriter().u8(LegacyVersion).u8(0).bytes(payload.body).result)
                                 case Some(value) => encodeBinding(LegacyVersion, value, None, payload.body)
                             case Some(order) =>
                               payload.binding match
                                 case None        =>
                                   Right(CanonicalWriter().u8(OrderVersion).u8(FlagsOrder).bytes(order.bytes).bytes(payload.body).result)
                                 case Some(value) => encodeBinding(OrderVersion, value, Some(order), payload.body)
    yield encoded

  private def encodeGroup(payload: DataPayload, group: GroupEnvelope): Either[CoreError, ByteVector] =
    for
      _       <- if group.groupId.size == GroupOps.GroupIdLength.toLong then Right(())
                 else Left(CoreError.InvalidLength("group_id", GroupOps.GroupIdLength, group.groupId.size))
      _       <- if payload.order.isEmpty && payload.quote.isEmpty && payload.file.isEmpty then Right(())
                 else Left(CoreError.InvalidEncoding)
      _       <- if group.kind == GroupKind.Chat then validChatSeq(group.authorSeq) else validControlSeq(group.authorSeq)
      binding <- payload.binding.map(value => encodeBindingOnly(value)).getOrElse(Right(ByteVector.empty))
      flags    = FlagsGroup | (if payload.binding.isDefined then FlagsBinding else 0)
      writer   = CanonicalWriter().u8(GroupVersion).u8(flags)
      _        = if binding.nonEmpty then writer.fixed(binding)
      _        = writer.fixed(group.groupId).u8(GroupKind.code(group.kind)).u64(group.authorSeq)
    yield writer.bytes(payload.body).result

  private def encodeQuoted(payload: DataPayload): Either[CoreError, ByteVector] =
    payload.quote match
      case None        => Left(CoreError.InvalidEncoding)
      case Some(quote) =>
        for
          excerpt <- Text.normalize(quote.excerpt, "quote_excerpt")
          encoded <- Text.encode(excerpt)
          _       <- if encoded.size <= MaxExcerptBytes.toLong then Right(())
                     else Left(CoreError.InvalidLength("quote_excerpt", MaxExcerptBytes, encoded.size))
          binding <- payload.binding.map(value => encodeBindingOnly(value)).getOrElse(Right(ByteVector.empty))
          _       <- if payload.body.size <= MaxBodyBytes.toLong then Right(())
                     else Left(CoreError.InvalidLength("body", MaxBodyBytes, payload.body.size))
        yield
          val writer = CanonicalWriter()
            .u8(Version)
            .u8(FlagsQuote | (if payload.binding.isDefined then FlagsBinding else 0) | (if payload.order.isDefined then FlagsOrder else 0))
          payload.order.foreach(value => writer.bytes(value.bytes))
          writer
            .fixed(quote.authorPub.bytes)
            .fixed(quote.devicePub.bytes)
            .u64(quote.seq)
            .string(excerpt)
          if binding.nonEmpty then writer.bytes(binding)
          writer.bytes(payload.body).result

  private def encodeFile(payload: DataPayload, file: FileDescriptor): Either[CoreError, ByteVector] =
    for
      encodedFile <- FileDescriptor.encode(file)
      excerpt     <- payload.quote match
                       case None        => Right("")
                       case Some(quote) =>
                         for
                           normalized <- Text.normalize(quote.excerpt, "quote_excerpt")
                           bytes      <- Text.encode(normalized)
                           _          <- if bytes.size <= MaxExcerptBytes.toLong then Right(())
                                         else Left(CoreError.InvalidLength("quote_excerpt", MaxExcerptBytes, bytes.size))
                         yield normalized
      binding     <- payload.binding.map(value => encodeBindingOnly(value)).getOrElse(Right(ByteVector.empty))
      flags        = FlagsFile |
                       (if payload.binding.isDefined then FlagsBinding else 0) |
                       (if payload.order.isDefined then FlagsOrder else 0) |
                       (if payload.quote.isDefined then FlagsQuote else 0)
      writer       = CanonicalWriter().u8(FileVersion).u8(flags)
      _            = payload.order.foreach(value => writer.bytes(value.bytes))
      _            = payload.quote.foreach { quote =>
                       writer
                         .fixed(quote.authorPub.bytes)
                         .fixed(quote.devicePub.bytes)
                         .u64(quote.seq)
                         .string(excerpt)
                     }
      _            = writer.bytes(encodedFile)
      _            = if binding.nonEmpty then writer.fixed(binding)
    yield writer.bytes(payload.body).result

  private def encodeBindingOnly(binding: DataBinding): Either[CoreError, ByteVector] =
    for
      sender <- account(binding.senderAccount, "sender_account")
      peer   <- account(binding.peerAccount, "peer_account")
      digits <- validateDigits(binding.safetyDigits)
    yield CanonicalWriter().string(sender).string(peer).fixed(ByteVector.view(digits.getBytes(StandardCharsets.US_ASCII))).result

  private def encodeBinding(
    version: Int,
    binding: DataBinding,
    order: Option[OrderStamp],
    body: ByteVector
  ): Either[CoreError, ByteVector] =
    for
      sender <- account(binding.senderAccount, "sender_account")
      peer   <- account(binding.peerAccount, "peer_account")
      digits <- validateDigits(binding.safetyDigits)
    yield
      val writer = CanonicalWriter()
        .u8(version)
        .u8(FlagsBinding | order.fold(0)(_ => FlagsOrder))
      order.foreach(value => writer.bytes(value.bytes))
      writer
        .string(sender)
        .string(peer)
        .fixed(ByteVector.view(digits.getBytes(StandardCharsets.US_ASCII)))
        .bytes(body)
        .result

  def decode(value: ByteVector): Either[CoreError, DataPayload] =
    for
      (version, r1) <- CanonicalReader(value).u8
      _             <-
        if version == LegacyVersion || version == OrderVersion || version == Version || version == FileVersion ||
          version == GroupVersion
        then Right(())
        else Left(CoreError.InvalidVersion(version))
      (flags, r2)   <- r1.u8
      validFlags     =
        if version == LegacyVersion then flags == 0 || flags == FlagsBinding
        else if version == 2 then (flags & ~(FlagsBinding | FlagsOrder)) == 0
        else if version == 3 then (flags & ~(FlagsBinding | FlagsOrder | FlagsQuote)) == 0
        else if version == FileVersion then (flags & ~(FlagsBinding | FlagsOrder | FlagsQuote | FlagsFile)) == 0 && (flags & FlagsFile) != 0
        else (flags & ~(FlagsBinding | FlagsGroup)) == 0 && (flags & FlagsGroup) != 0
      _             <- if validFlags then Right(()) else Left(CoreError.InvalidEncoding)
      _             <- if (flags & FlagsQuote) != 0 && version != QuoteVersion && version != FileVersion then Left(CoreError.InvalidEncoding)
                       else Right(())
      (order, r3)   <- decodeOrder(flags, r2)
      quote         <- if (flags & FlagsQuote) != 0 then decodeQuote(r3) else Right((None, r3))
      file          <- if (flags & FlagsFile) != 0 then decodeFile(quote._2) else Right((None, quote._2))
      binding       <- if (flags & FlagsBinding) != 0 then decodeBinding(file._2) else Right((None, file._2))
      group         <- if version == GroupVersion then decodeGroup(binding._2) else Right((None, binding._2))
      (body, r4)    <- group._2.bytes(MaxBodyBytes)
      _             <- r4.finish
      _             <- if version == LegacyVersion && order.isDefined then Left(CoreError.InvalidEncoding) else Right(())
    yield DataPayload(binding._1, body, order, quote._1, file._1, group._1)

  private def decodeOrder(
    flags: Int,
    reader: CanonicalReader
  ): Either[CoreError, (Option[OrderStamp], CanonicalReader)] =
    if (flags & FlagsOrder) == 0 then Right((None, reader))
    else
      reader.bytes(1_024).flatMap { case (raw, next) =>
        OrderStamp.fromBytes(raw).map(value => (Some(value), next))
      }

  private def decodeQuote(reader: CanonicalReader): Either[CoreError, (Option[QuoteRef], CanonicalReader)] =
    for
      (authorRaw, r1) <- reader.fixed(32)
      author          <- Ed25519Public.from(authorRaw)
      (deviceRaw, r2) <- r1.fixed(32)
      device          <- Ed25519Public.from(deviceRaw)
      (seq, r3)       <- r2.u64
      (excerpt, r4)   <- r3.string(MaxExcerptBytes)
      normalized      <- Text.normalize(excerpt, "quote_excerpt")
      encoded         <- Text.encode(normalized)
      _               <- if encoded.size <= MaxExcerptBytes.toLong then Right(())
                         else Left(CoreError.InvalidLength("quote_excerpt", MaxExcerptBytes, encoded.size))
      _               <- if normalized == excerpt then Right(()) else Left(CoreError.InvalidEncoding)
    yield (Some(QuoteRef(author, device, seq, normalized)), r4)

  private def decodeFile(reader: CanonicalReader): Either[CoreError, (Option[FileDescriptor], CanonicalReader)] =
    reader.bytes(1024).flatMap { case (raw, rest) =>
      FileDescriptor.decode(raw) match
        case Left(error)                   => Left(error)
        case Right((descriptor, trailing)) =>
          if trailing.isEmpty then Right((Some(descriptor), rest)) else Left(CoreError.InvalidEncoding)
    }

  private def validChatSeq(value: Long): Either[CoreError, Unit] =
    if value >= 1L then Right(()) else Left(CoreError.InvalidEncoding)

  private def validControlSeq(value: Long): Either[CoreError, Unit] =
    if value == 0L then Right(()) else Left(CoreError.InvalidEncoding)

  private def decodeGroup(reader: CanonicalReader): Either[CoreError, (Option[GroupEnvelope], CanonicalReader)] =
    for
      (groupId, r1)   <- reader.fixed(GroupOps.GroupIdLength)
      _               <- if groupId.size == GroupOps.GroupIdLength.toLong then Right(()) else Left(CoreError.InvalidEncoding)
      (kindCode, r2)  <- r1.u8
      kind            <- GroupKind.fromCode(kindCode)
      (authorSeq, r3) <- r2.u64
      _               <- if kind == GroupKind.Chat then validChatSeq(authorSeq) else validControlSeq(authorSeq)
    yield (Some(GroupEnvelope(groupId, kind, authorSeq)), r3)

  private def decodeBinding(reader: CanonicalReader): Either[CoreError, (Option[DataBinding], CanonicalReader)] =
    for
      (sender, r1)    <- reader.string(Text.MaxFieldBytes)
      senderClean     <- canonical(sender, "sender_account")
      (peer, r2)      <- r1.string(Text.MaxFieldBytes)
      peerClean       <- canonical(peer, "peer_account")
      (digitsRaw, r3) <- r2.fixed(SafetyDigitsLength)
      digits          <- decodeDigits(digitsRaw)
    yield (Some(DataBinding(senderClean, peerClean, digits)), r3)

  private def account(value: String, field: String): Either[CoreError, String] =
    Text.normalize(value, field).flatMap { normalized =>
      if normalized.nonEmpty then Right(normalized) else Left(CoreError.InvalidBinding)
    }

  private def canonical(value: String, field: String): Either[CoreError, String] =
    Text.normalize(value, field).flatMap { normalized =>
      if normalized == value && normalized.nonEmpty then Right(normalized) else Left(CoreError.InvalidBinding)
    }

  private def validateDigits(value: String): Either[CoreError, String] =
    if value.length == SafetyDigitsLength && value.forall(character => character >= '0' && character <= '9') then Right(value)
    else Left(CoreError.InvalidEncoding)

  private def decodeDigits(value: ByteVector): Either[CoreError, String] =
    val digits = new String(value.toArray, StandardCharsets.US_ASCII)
    validateDigits(digits)
