package yochat.store

import munit.FunSuite

class ContactGroupSpec extends FunSuite:

  test("groups seal names, bind versions, and hide deleted groups") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-groups-")
    val member    = StoreTestSupport.state(safetyVerified = false).peerUserPub
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          created <- store.createContactGroup("Close friends", 10L, 0L)
          group    = StoreTestSupport.right(created)
          _       <- store.addContactGroupMember(group.id, member, 11L, 0L)
          listed  <- store.listContactGroups
          renamed <- store.renameContactGroup(group.id, "Inner circle", 12L, 0L)
          _       <- store.deleteContactGroup(group.id, 13L, 0L)
          after   <- store.listContactGroups
        yield
          val first = StoreTestSupport.right(listed)
          assertEquals(first.map(_.name), List("Close friends"))
          assertEquals(first.head.members, Vector(member))
          assertEquals(StoreTestSupport.right(renamed).name, "Inner circle")
          assertEquals(StoreTestSupport.right(after), Nil)
      }
    finally StoreTestSupport.deleteTree(directory)
  }

  test("merging a higher version wins and a deleted group is not resurrected by an older record") {
    val directory = StoreTestSupport.temporaryDirectory("yochat-groups-merge-")
    val member    = StoreTestSupport.state(safetyVerified = false).peerUserPub
    try
      StoreTestSupport.withStore(directory) { store =>
        for
          created <- store.createContactGroup("One", 10L, 0L)
          group    = StoreTestSupport.right(created)
          _       <- store.mergeContactGroups(Vector((group.id, "Two", 2L, Vector(member))), 20L)
          listed  <- store.listContactGroups
          _       <- store.deleteContactGroup(group.id, 30L, 0L)
          _       <- store.mergeContactGroups(Vector((group.id, "Old", 1L, Vector.empty)), 40L)
          after   <- store.listContactGroups
        yield
          assertEquals(StoreTestSupport.right(listed).map(_.name), List("Two"))
          assertEquals(StoreTestSupport.right(listed).head.members, Vector(member))
          assertEquals(StoreTestSupport.right(after), Nil)
      }
    finally StoreTestSupport.deleteTree(directory)
  }
