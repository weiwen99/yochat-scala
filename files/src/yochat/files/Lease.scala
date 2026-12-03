package yochat.files

import java.nio.{ByteBuffer, ByteOrder}

import scodec.bits.ByteVector

import yochat.core.{Crypto, Ed25519Private, Ed25519Public, Signature}

/** A source-signed, short-lived mirror lease (ADR-0017 §4). The mirror verifies the source user and device before serving bytes. */
final case class MirrorLease(
  contentId: ByteVector,
  requesterUserPub: Ed25519Public,
  requesterDevicePub: Ed25519Public,
  sourceUserPub: Ed25519Public,
  sourceDevicePub: Ed25519Public,
  expiresAt: Long,
  nonce: ByteVector,
  signature: Signature
):

  def bytes: ByteVector =
    contentId ++ requesterUserPub.bytes ++ requesterDevicePub.bytes ++ sourceUserPub.bytes ++ sourceDevicePub.bytes ++
      FileCrypto.u64(expiresAt) ++ nonce ++ signature.bytes

  def hex: String = bytes.toHex

object Lease:

  val MaxLifetimeMs: Long = 5L * 60L * 1000L

  def create(
    contentId: ByteVector,
    requesterUserPub: Ed25519Public,
    requesterDevicePub: Ed25519Public,
    sourceUserPub: Ed25519Public,
    sourceDevicePub: Ed25519Public,
    privateKey: Ed25519Private,
    expiresAt: Long,
    now: Long
  ): Either[FileError, MirrorLease] =
    if expiresAt <= now || expiresAt - now > MaxLifetimeMs then Left(FileError.Protocol("lease-lifetime"))
    else if contentId.size != 32L then Left(FileError.Protocol("lease-content"))
    else
      val partial = MirrorLease(
        contentId,
        requesterUserPub,
        requesterDevicePub,
        sourceUserPub,
        sourceDevicePub,
        expiresAt,
        FileCrypto.randomBytes(16),
        Signature.from(ByteVector.fill(64)(0)).fold(_ => throw new IllegalStateException("signature"), identity)
      )
      Crypto
        .sign(privateKey, signingInput(partial))
        .map(signature => partial.copy(signature = signature))
        .left
        .map(_ => FileError.Protocol("lease-sign"))

  def parse(hex: String): Either[FileError, MirrorLease] =
    ByteVector.fromHex(hex) match
      case None        => Left(FileError.Protocol("lease-hex"))
      case Some(bytes) =>
        if bytes.size != (32 + 32 * 4 + 8 + 16 + 64).toLong then Left(FileError.Protocol("lease-length"))
        else
          val buffer                        = ByteBuffer.wrap(bytes.toArray).order(ByteOrder.BIG_ENDIAN)
          def take(length: Int): ByteVector =
            val array = new Array[Byte](length)
            buffer.get(array)
            ByteVector.view(array)
          val contentId                     = take(32)
          val requesterUser                 = take(32)
          val requesterDevice               = take(32)
          val sourceUser                    = take(32)
          val sourceDevice                  = take(32)
          val expiresAt                     = buffer.getLong()
          val nonce                         = take(16)
          val signatureRaw                  = take(64)
          for
            rUser <- Ed25519Public.from(requesterUser).left.map(_ => FileError.Protocol("lease"))
            rDev  <- Ed25519Public.from(requesterDevice).left.map(_ => FileError.Protocol("lease"))
            sUser <- Ed25519Public.from(sourceUser).left.map(_ => FileError.Protocol("lease"))
            sDev  <- Ed25519Public.from(sourceDevice).left.map(_ => FileError.Protocol("lease"))
            sig   <- Signature.from(signatureRaw).left.map(_ => FileError.Protocol("lease"))
          yield MirrorLease(contentId, rUser, rDev, sUser, sDev, expiresAt, nonce, sig)

  def verify(lease: MirrorLease, now: Long): Boolean =
    lease.expiresAt > now && Crypto.verify(lease.sourceDevicePub, signingInput(lease), lease.signature)

  def signingInput(lease: MirrorLease): ByteVector =
    Crypto.ascii("yochat-file-mirror-lease/v1") ++ lease.contentId ++ lease.requesterUserPub.bytes ++
      lease.requesterDevicePub.bytes ++ lease.sourceUserPub.bytes ++ lease.sourceDevicePub.bytes ++
      FileCrypto.u64(lease.expiresAt) ++ lease.nonce
