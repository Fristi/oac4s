package oac4s.grafana.besom

class ManifestSuite extends munit.FunSuite:
  private def dash(uid: String) = Dashboard.unsafeFrom(s"""{"uid":"$uid","title":"t"}""")
  private def group(name: String) = RuleGroup(name, 60, Nil)

  test("dashboard uid comes from its JSON"):
    assertEquals(dash("abc").uid, "abc")

  test("dashboards need JSON with a uid"):
    assertEquals(Dashboard.from("""{"title":"t"}"""), Left("dashboard without 'uid'"))
    assert(Dashboard.from("not json").isLeft)

  test("a valid manifest"):
    val m = Manifest.from(List(
      FolderResources(Folder("a", "A"), List(dash("d1")), List(group("g"))),
      FolderResources(Folder("b", "B"), List(dash("d2")), List(group("g")))
    ))
    assert(m.isRight, m)

  test("duplicates are rejected"):
    val m = Manifest.from(List(
      FolderResources(Folder("a", "A"), List(dash("d")), List(group("g"), group("g"))),
      FolderResources(Folder("a", "A2"), List(dash("d")))
    ))
    assertEquals(m, Left("duplicate folder uids: a; duplicate dashboard uids: d; duplicate rule group names: a/g"))
