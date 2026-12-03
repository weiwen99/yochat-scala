package yochat.store

import munit.FunSuite
import org.typelevel.doobie.implicits.*
import scodec.bits.ByteVector

import yochat.core.Ed25519Public

class FileStoreSpec extends FunSuite:

  private val sendId    = ByteVector.fill(16)(1.toByte)
  private val content   = ByteVector.fill(32)(2.toByte)
  private val root      = ByteVector.fill(32)(3.toByte)
  private val peerUser  = Ed25519Public.from(ByteVector.fill(32)(4.toByte)).fold(error => throw new AssertionError(error), identity)
  private val peerDevice = Ed25519Public.from(ByteVector.fill(32)(5.toByte)).fold(error => throw new AssertionError(error), identity)

  private def insert(): FileSendInsert =
    FileSendInsert(
      sendId,
      ByteVector.fill(32)(6.toByte),
      FileDirection.Inbound,
      peerUser,
      peerDevice,
      FileSendStatus.Active,
      99_999L,
      0L,
      10L,
      FileSendMeta("报告.pdf", content, 512L, 262_144, 1, root, 0L, 512L, None, copy = false),
      None
    )

  test("file sends are bound to the row and reject a conflicting descriptor") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-files-")
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          ins    <- store.insertCompanionFileSend(insert(), 42L)
          loaded <- store.loadFileSend(FileDirection.Inbound, peerDevice, sendId)
          again  <- store.insertCompanionFileSend(insert(), 42L)
          byMsg  <- store.loadFileSendByMessage(42L)
          bad    <- store.insertCompanionFileSend(insert().copy(meta = insert().meta.copy(displayName = "other.pdf")), 42L)
        yield
          val record = StoreTestSupport.right(loaded)
          assertEquals(record.messageId, 42L)
          assertEquals(record.meta.displayName, "报告.pdf")
          assert(again.isRight)
          assert(ins.isRight)
          assertEquals(StoreTestSupport.right(byMsg).map(_.sendId), Some(sendId))
          assert(bad.isLeft)
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("shares and grants are listed without leaking the root path") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-shares-")
    try
      StoreTestSupport.withStore(directory) { store =>
        val device = store.identity.devicePublic
        for
          created <- store.createFileShare(
                       device,
                       FileShareMeta("/tmp/share", "共享", FileShareKind.Directory, None, None),
                       Vector(FileShareGrant(GrantScope.All, ByteVector.fill(32)(0.toByte))),
                       None,
                       10L
                     )
          listed  <- store.listFileShares(device)
          grants  <- store.listFileShareGrants(StoreTestSupport.right(created).shareId)
          revoked <- store.updateFileShareStatus(StoreTestSupport.right(created).shareId, FileShareStatus.Revoked, 11L)
        yield
          assertEquals(StoreTestSupport.right(listed).map(_.meta.displayName), Vector("共享"))
          assertEquals(StoreTestSupport.right(grants).map(_.scope), Vector(GrantScope.All))
          assert(StoreTestSupport.right(revoked))
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("transfer records aggregate by download id and are deletable") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-records-")
    try
      StoreTestSupport.withStore(directory) { store =>
        val contentTag = store.contentTag(content)
        for
          first  <- store.startTransferRecord(Some(ByteVector.fill(16)(1.toByte)), TransferDirection.Provider, TransferKind.Download, Some(contentTag), peerUser, peerDevice, 10L)
          second <- store.startTransferRecord(Some(ByteVector.fill(16)(1.toByte)), TransferDirection.Provider, TransferKind.Download, Some(contentTag), peerUser, peerDevice, 20L)
          browse <- store.startTransferRecord(None, TransferDirection.Provider, TransferKind.Browse, Some(contentTag), peerUser, peerDevice, 30L)
          _      <- store.finishTransferRecord(StoreTestSupport.right(first), 15L, 512L, TransferOutcome.Success, None)
          _      <- store.finishTransferRecord(StoreTestSupport.right(second), 25L, 512L, TransferOutcome.Success, None)
          _      <- store.finishTransferRecord(StoreTestSupport.right(browse), 31L, 0L, TransferOutcome.Success, None)
          summary <- store.transferSummary(Some(contentTag), Some(peerUser), None, None)
          records <- store.listTransferRecords(Some(contentTag), None, None, None, 100)
          deleted <- store.deleteTransferRecords(None, None)
          after   <- store.transferSummary(Some(contentTag), None, None, None)
        yield
          val value = StoreTestSupport.right(summary)
          assertEquals(value.downloads, 1L)
          assertEquals(value.successes, 1L)
          assertEquals(value.uniqueDownloaders, 1L)
          assertEquals(value.browses, 1L)
          assertEquals(StoreTestSupport.right(records).size, 3)
          assertEquals(StoreTestSupport.right(deleted), 3L)
          assertEquals(StoreTestSupport.right(after).downloads, 0L)
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("file list and progress queries use their indexes") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-file-plans-")
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          progressPlan <- store
                            .transact(
                              sql"EXPLAIN QUERY PLAN SELECT download_id FROM transfer_progress WHERE updated_at < 1"
                                .query[(Int, Int, Int, String)]
                                .to[List]
                            )
                            .map(StoreTestSupport.right)
          sharesPlan   <- store
                            .transact(
                              sql"EXPLAIN QUERY PLAN SELECT share_id FROM file_shares WHERE device_pub = ${store.identity.devicePublic.bytes.toArray} ORDER BY created_at"
                                .query[(Int, Int, Int, String)]
                                .to[List]
                            )
                            .map(StoreTestSupport.right)
        yield
          assert(progressPlan.exists(_._4.contains("transfer_progress_updated")), progressPlan)
          assert(sharesPlan.exists(_._4.contains("file_shares_device_created")), sharesPlan)
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("progress, mirror content, registration and consent round-trip") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-mirror-")
    try
      StoreTestSupport.withStore(directory) { store =>
        val device    = store.identity.devicePublic
        val tag       = store.contentTag(content)
        val download  = ByteVector.fill(16)(7.toByte)
        for
          _         <- store.upsertTransferProgress(download, tag, ByteVector(1.toByte), "/tmp/partial", 10L)
          progress  <- store.loadTransferProgress(download)
          _         <- store.upsertMirrorContent(device, peerDevice, MirrorContentMeta(content, "/tmp/download", "a.bin", 512L, root), MirrorContentStatus.Active, 20L)
          mirrors   <- store.loadMirrorContent(tag, device)
          _         <- store.upsertMirrorRegistration(MirrorRegistrationRecord(tag, peerDevice, device, MirrorDecision.Registered, 30L))
          registrations <- store.listMirrorRegistrations(device, tag)
          _         <- store.upsertMirrorConsent(MirrorConsentRecord(tag, device, peerUser, peerDevice, MirrorConsentDecision.Always, 40L))
          consent   <- store.loadMirrorConsent(tag, device, peerUser, peerDevice)
        yield
          assertEquals(StoreTestSupport.right(progress).tempPath, "/tmp/partial")
          assertEquals(StoreTestSupport.right(mirrors).map(_.meta.displayName), Vector("a.bin"))
          assertEquals(StoreTestSupport.right(registrations).map(_.mirrorDevicePub), Vector(peerDevice))
          assertEquals(StoreTestSupport.right(consent).map(_.decision), Some(MirrorConsentDecision.Always))
      }
    finally StoreTestSupport.deleteTree(directory)
  }
