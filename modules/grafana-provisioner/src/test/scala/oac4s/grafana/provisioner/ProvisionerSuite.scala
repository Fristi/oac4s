package oac4s.grafana.provisioner

import java.nio.file.Files

class ProvisionerSuite extends munit.FunSuite:
  private def m(d: String, a: String) = Json.matches(Json.parse(d), Json.parse(a))

  test("fields Grafana adds on save are ignored"):
    assert(m("""{"uid":"x","panels":[{"id":1}]}""", """{"uid":"x","id":7,"version":3,"panels":[{"id":1,"pluginVersion":"11"}]}"""))

  test("changed values, array lengths and missing fields are differences"):
    assert(!m("""{"title":"a"}""", """{"title":"b"}"""))
    assert(!m("""{"panels":[{},{}]}""", """{"panels":[{}]}"""))
    assert(!m("""{"title":"a"}""", """{}"""))

  test("null in the definition means unset; numbers compare by value"):
    assert(m("""{"provenance":null,"interval":10}""", """{"provenance":"api","interval":10.0}"""))

  test("labels, annotations and tags must match exactly"):
    assert(!m("""{"labels":{"a":"1"}}""", """{"labels":{"a":"1","b":"2"}}"""))
    assert(m("""{"labels":{"a":"1"}}""", """{"labels":{"a":"1"}}"""))

  test("server-assigned rule fields are dropped before comparing"):
    val desired = Json.withoutServerRuleFields(Json.parse("""{"rules":[{"uid":"r","orgID":0,"provenance":null}]}"""))
    assert(Json.matches(desired, Json.parse("""{"rules":[{"uid":"r","orgID":1,"id":5,"provenance":"api"}]}""")))

  test("managed tag is added once"):
    val tagged = Json.withTag(Json.withTag(Json.parse("""{"tags":["a"]}"""), "m"), "m")
    assertEquals(Json.compact(tagged), """{"tags":["a","m"]}""")

  test("lock dir round-trips and write removes stale files"):
    val dir = Files.createTempDirectory("lockdir")
    val manifest = Manifest.unsafeFrom(List(FolderResources(
      Folder("f", "F"),
      dashboards = List("""{"uid":"d","title":"D"}"""),
      ruleGroups = List("""{"title":"my group","folderUid":"f","rules":[]}""")
    )))
    Files.createDirectories(dir.resolve("old"))
    Files.writeString(dir.resolve("old/stale.json"), "{}")
    LockDir.write(dir, manifest)
    assertEquals(LockDir.files(dir), LockDir.render(manifest))
    assertEquals(LockDir.render(manifest).keySet, Set("f/folder.json", "f/dashboards/d.json", "f/alerting/my_group.json"))
    val read = LockDir.read(dir).toOption.get
    assertEquals(read.folders.map(_.folder), List(Folder("f", "F")))
    assertEquals(read.folders.flatMap(_.ruleGroupsByName.map(_._1)), List("my group"))

  test("cli: a token wins over basic auth, flags over the environment"):
    val env  = Map("GRAFANA_TOKEN" -> "env-token", "GRAFANA_USER" -> "u", "GRAFANA_PASSWORD" -> "p")
    val args = ProvisionerMain.parse(List("--dir", "d", "--user", "admin", "--password", "admin", "--prune")).toOption.get
    assert(args.prune && !args.dryRun)
    assertEquals(ProvisionerMain.auth(args, env.get), Right(GrafanaAuth.Token("env-token")))
    assertEquals(ProvisionerMain.auth(args, _ => None), Right(GrafanaAuth.Basic("admin", "admin")))
    assert(ProvisionerMain.auth(ProvisionerMain.Args(), _ => None).isLeft)
    assert(ProvisionerMain.parse(List("--bogus")).isLeft)
